package com.yk.finance.domain

import com.yk.finance.data.Account
import com.yk.finance.data.CycleBoundary
import com.yk.finance.data.CycleState
import com.yk.finance.data.FinanceDao
import com.yk.finance.data.Txn
import com.yk.finance.parser.Direction
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * Where every salary cycle starts, past and present.
 *
 * One rule for the whole app - [CycleCalculator.cycleStart] - applied month by month to the
 * salary credits in the ledger. The Records header, the budgets, their alerts and the widget
 * all ask here, so none of them can be in a different cycle from the others. They used to be:
 * the stored cycle rolled only when a bank message happened to arrive, and started on the day
 * it did, so a quiet payday opened the new cycle late or left it a month behind.
 *
 * [CycleState] and the cycle_history table are kept in step by [sync]. The state is a cache;
 * the table remembers early salaries that a later change of salary would stop recognising.
 */
object CycleBackfill {

    /** How far either side of payday a salary credit still belongs to it. */
    const val MATCH_WINDOW_DAYS = 10L

    data class SalaryCandidate(
        val txnId: Long,
        val occurredAt: Long,
        val amountPaise: Long,
        val payee: String?,
        val bank: String?,
    )

    data class Boundary(
        val startMillis: Long,
        val source: String,
        val inferred: Boolean,
        val txnId: Long? = null,
    )

    fun candidates(transactions: List<Txn>, accounts: List<Account>): List<SalaryCandidate> {
        val banks = accounts.associate { it.id to it.bank }
        return transactions.filter { it.direction == Direction.CREDIT }.map { txn ->
            SalaryCandidate(
                txnId = txn.id,
                occurredAt = txn.occurredAt,
                amountPaise = txn.amountPaise,
                payee = txn.payee,
                bank = banks[txn.accountId],
            )
        }
    }

    private suspend fun boundaries(dao: FinanceDao, now: Long): List<Boundary> {
        val transactions = dao.allTransactions()
        return derive(
            credits = candidates(transactions, dao.allAccounts()),
            state = dao.cycleState(),
            earliestTxnMillis = transactions.minOfOrNull { it.occurredAt },
            now = now,
            recorded = dao.allBoundaries(),
        )
    }

    /** The start of the cycle [now] falls in. */
    suspend fun currentStart(dao: FinanceDao, now: Long): Long =
        boundaries(dao, now).last().startMillis

    /**
     * Brings the stored cycle and its history up to date. Safe to run any number of times.
     *
     * [now] is when the message being handled arrived, which during a catch-up can be days
     * ago; the stored cycle is never moved back for that. [mayGoBack] is for the one caller
     * that has just changed what counts as salary or when payday is.
     */
    suspend fun sync(dao: FinanceDao, now: Long, mayGoBack: Boolean = false) {
        val state = dao.cycleState() ?: CycleCalculator.seed(now).also { dao.upsertCycle(it) }
        val at = if (mayGoBack) now else maxOf(now, state.cycleStartMillis)
        val found = boundaries(dao, at)

        val known = dao.allBoundaries().associateBy { it.startMillis }
        found.forEach { b ->
            val row = known[b.startMillis]
            if (row != null && (!row.inferred || b.inferred)) return@forEach
            // The salary behind an estimated start has now been seen.
            if (row != null) dao.deleteBoundary(row.startMillis)
            dao.insertBoundary(
                CycleBoundary(startMillis = b.startMillis, source = b.source, inferred = b.inferred, txnId = b.txnId),
            )
        }

        val start = found.last().startMillis
        if (start != state.cycleStartMillis) {
            dao.upsertCycle(state.copy(cycleStartMillis = start, lastRollMillis = start))
        }
    }

    /**
     * The pure half: one boundary per month, from the month before the ledger starts up to
     * now, so every transaction lands inside some period. Never empty.
     *
     * A boundary is inferred when no salary credit was seen near it. [recorded] starts count
     * as salary days only where they were read from a real credit, and only by the same rule
     * as any other: one written late by an earlier version is ignored.
     */
    fun derive(
        credits: List<SalaryCandidate>,
        state: CycleState?,
        earliestTxnMillis: Long?,
        now: Long,
        recorded: List<CycleBoundary> = emptyList(),
    ): List<Boundary> {
        val learned = state?.salaryAmountPaise
        val salaries = if (learned == null) emptyList() else credits
            .filter { it.occurredAt <= now && matches(it, state, learned) }
            .sortedBy { it.occurredAt }
        val seen = recorded.filter { !it.inferred && it.startMillis <= now }
            .map { CycleCalculator.toLocalDate(it.startMillis) }
        val salaryDays = salaries.map { CycleCalculator.toLocalDate(it.occurredAt) } + seen

        val thisMonth = YearMonth.from(CycleCalculator.toLocalDate(now))
        val first = YearMonth.from(CycleCalculator.toLocalDate(minOf(earliestTxnMillis ?: now, now)))

        val found = mutableListOf<Boundary>()
        var month = first.minusMonths(1)
        while (month <= thisMonth) {
            val start = CycleCalculator.cycleStart(month, salaryDays, state?.paydayDay ?: CycleCalculator.LAST_WEEKDAY)
            val startMillis = CycleCalculator.startOfDayMillis(start)
            if (startMillis <= now) {
                val salary = salaries.firstOrNull { CycleCalculator.toLocalDate(it.occurredAt) == start }
                    ?: salaries.firstOrNull { near(it.occurredAt, startMillis) }
                val paid = salary != null || start in seen
                found += Boundary(
                    startMillis = startMillis,
                    source = if (paid) "SALARY" else "FALLBACK",
                    inferred = !paid,
                    txnId = salary?.txnId,
                )
            }
            month = month.plusMonths(1)
        }
        return found
    }

    private fun near(a: Long, b: Long): Boolean = abs(
        ChronoUnit.DAYS.between(CycleCalculator.toLocalDate(a), CycleCalculator.toLocalDate(b)),
    ) <= MATCH_WINDOW_DAYS

    /**
     * Whether a credit looks like the salary you tagged: same bank, a recognisable payer and
     * an amount within tolerance. All three, so that a refund or money from family landing
     * just before payday does not open the cycle early.
     */
    private fun matches(candidate: SalaryCandidate, state: CycleState, learned: Long): Boolean {
        if (state.salaryBank != null && !state.salaryBank.equals(candidate.bank, ignoreCase = true)) {
            return false
        }
        state.salaryPayee?.let { learnedPayee ->
            val incoming = candidate.payee?.trim().orEmpty()
            if (incoming.isBlank()) return false
            val hit = incoming.equals(learnedPayee, ignoreCase = true) ||
                incoming.contains(learnedPayee, ignoreCase = true) ||
                learnedPayee.contains(incoming, ignoreCase = true)
            if (!hit) return false
        }
        if (learned <= 0) return false
        val drift = abs(candidate.amountPaise - learned).toDouble() / learned.toDouble()
        return drift <= SALARY_TOLERANCE
    }
}
