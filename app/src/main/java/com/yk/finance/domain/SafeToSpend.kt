package com.yk.finance.domain

import com.yk.finance.data.Account
import com.yk.finance.data.AccountKind
import com.yk.finance.data.Budget
import com.yk.finance.data.Txn
import com.yk.finance.data.TxnSource
import com.yk.finance.parser.Direction
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * How somebody wants their money to last until payday. All of it is theirs to set.
 *
 * [bigDays] are the days most of the spending happens. A weekend for most people, but not for
 * someone who works weekends, and none at all is a fair answer: then every day counts the same.
 */
data class SpendingPlan(
    val goalPaise: Long = 0L,
    val savingsAccountId: Long? = null,
    val bigDays: Set<DayOfWeek> = WEEKEND,
) {
    companion object {
        val WEEKEND = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
    }
}

/**
 * How this cycle's saving is going.
 *
 * Saved is what you moved into the account from another of yours. The same account may be paid
 * by other people and pay for things too, so money received there covers payments from it
 * first, and only spending beyond that counts as dipping into the saving.
 */
data class SavingsProgress(
    val accountName: String,
    val goalPaise: Long,
    val movedPaise: Long,
    val receivedPaise: Long,
    val paidPaise: Long,
) {
    val toMovePaise: Long get() = (goalPaise - movedPaise).coerceAtLeast(0)
    val dippedPaise: Long get() = (paidPaise - receivedPaise).coerceAtLeast(0)
    val keptPaise: Long get() = (movedPaise - dippedPaise).coerceAtLeast(0)
    val onTrack: Boolean get() = keptPaise >= goalPaise
}

/**
 * What can be spent without running short before payday, planned around the big days.
 *
 * Splitting the money evenly over the days is wrong for anyone whose weekdays are cheap and
 * whose weekends are not. So ordinary days are given what they usually cost, and the rest is
 * shared equally between the big days left before payday.
 */
data class SafeToSpend(
    /** "safe this weekend", in the words the widget has room for. */
    val label: String,
    /** What is still safe. Negative once the plan has been overspent. */
    val amountPaise: Long,
    /** Held for each ordinary day still to come. Zero when no day is treated differently. */
    val ordinaryDayPaise: Long,
    /** Everything there is to spend until payday, after savings and auto pays. */
    val moneyLeftPaise: Long,
    val autoPaysDuePaise: Long,
    val savings: SavingsProgress?,
    val payday: LocalDate,
) {
    companion object {

        private const val WEEKS_OF_HISTORY = 8L
        private const val WEEKS_NEEDED = 3

        /** Without enough history, a big day is taken to cost this many ordinary ones. */
        private const val BIG_DAY_WEIGHT = 4

        private fun LocalDate.monday() = minusDays((dayOfWeek.value - 1).toLong())
        private val Txn.day: LocalDate get() = CycleCalculator.toLocalDate(occurredAt)

        fun of(
            transactions: List<Txn>,
            accounts: List<Account>,
            periods: List<Period>,
            budgets: List<Budget>,
            autoPays: List<AutoPaySummary>,
            plan: SpendingPlan,
            paydayDay: Int,
            now: Long,
        ): SafeToSpend? {
            val current = periods.firstOrNull { it.isOpen } ?: return null
            if (accounts.isEmpty()) return null
            val today = CycleCalculator.toLocalDate(now)
            val cycleStart = CycleCalculator.toLocalDate(current.startMillis)
            val payday = CycleCalculator.nextPayday(current.startMillis, paydayDay)
            val inCycle = transactions.filter { current.contains(it.occurredAt) }

            val savings = accounts.firstOrNull { it.id == plan.savingsAccountId }
                ?.takeIf { plan.goalPaise > 0 }?.let { progress(it, plan.goalPaise, inCycle) }
            val due = autoPaysDue(autoPays, periods)

            // What the savings account held before is not for spending. What it has received and
            // paid this cycle is, and below zero it is the saving that has to be put back.
            val balances = accounts
                .filter { it.kind != AccountKind.CREDIT_CARD && (savings == null || it.id != plan.savingsAccountId) }
                .sumOf { it.currentBalancePaise } + (savings?.let { it.receivedPaise - it.paidPaise } ?: 0)
            // Card spending leaves no account yet, but the bill is coming.
            val cards = accounts.filter { it.kind == AccountKind.CREDIT_CARD }.map { it.id }.toSet()
            val onCards = inCycle.filter { it.accountId in cards && Ledger.isExpense(it) }.sumOf { it.amountPaise }
            val limit = BudgetResolver.effective(budgets, current.startMillis)
                .firstOrNull { it.budget.categoryId == null }?.budget?.limitPaise
            // Savings are held back from the money, not from a budget, which never held them.
            val money = balances - onCards - (savings?.toMovePaise ?: plan.goalPaise.coerceAtLeast(0))
            val left = minOf(money, limit?.let { it - Ledger.totals(inCycle).expensePaise } ?: money) - due

            // Auto pays were set aside above, so one being taken is not spending from the plan.
            val spending = transactions.filter { Ledger.isExpense(it) && !AutoPays.isAutoPay(it) }
            fun spentSince(day: LocalDate) = spending.filter { it.day in day..today }.sumOf { it.amountPaise }

            val daysLeft = generateSequence(today) { it.plusDays(1) }.takeWhile { it < payday }.toList()
                .ifEmpty { listOf(today) }
            val spentToday = spentSince(today)
            // All seven being big is the same as none being.
            val bigDays = plan.bigDays.takeIf { it.size < DayOfWeek.entries.size }.orEmpty()
            fun LocalDate.isBig() = dayOfWeek in bigDays

            if (daysLeft.none { it.isBig() }) {
                val each = (left + spentToday) / daysLeft.size
                return SafeToSpend("safe today", each - spentToday, 0, left, due, savings, payday)
            }

            // On a Sunday the plan is still the whole weekend's, so Saturday counts too.
            val begun = generateSequence(today) { it.minusDays(1) }
                .takeWhile { it.isBig() && it >= cycleStart }.lastOrNull()
            val spentInRun = begun?.let(::spentSince) ?: 0L
            val pool = left + spentInRun
            val first = begun ?: daysLeft.first { it.isBig() }
            val planned = generateSequence(first) { it.plusDays(1) }.takeWhile { it < payday || it == today }
                .filter { it.isBig() }.toList()
            val run = generateSequence(first) { it.plusDays(1) }.takeWhile { it in planned }.toList()

            val ordinary = daysLeft.count { !it.isBig() }
            val usual = usualDay(spending, bigDays, today)
                ?: (pool.coerceAtLeast(0) / (ordinary + BIG_DAY_WEIGHT * planned.size))
            val spentOfToday = if (today.isBig()) 0L else minOf(spentToday, usual)
            // Never more than half: a run of dear weekdays must not hide the weekend's share.
            val held = (usual * ordinary - spentOfToday).coerceIn(0, pool.coerceAtLeast(0) / 2)

            return SafeToSpend(
                label = labelFor(run, bigDays),
                amountPaise = (pool - held) * run.size / planned.size - spentInRun,
                ordinaryDayPaise = if (ordinary == 0) 0 else minOf(usual, (held + spentOfToday) / ordinary),
                moneyLeftPaise = left,
                autoPaysDuePaise = due,
                savings = savings,
                payday = payday,
            )
        }

        private fun labelFor(run: List<LocalDate>, bigDays: Set<DayOfWeek>): String {
            fun name(day: LocalDate) = day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
            return when {
                bigDays == SpendingPlan.WEEKEND -> "safe this weekend"
                run.size == 1 -> "safe for ${name(run.first())}"
                else -> "safe ${name(run.first())} to ${name(run.last())}"
            }
        }

        private fun progress(account: Account, goal: Long, inCycle: List<Txn>): SavingsProgress {
            // A balance correction is not money moving.
            val rows = inCycle.filter { it.accountId == account.id && it.source != TxnSource.ADJUSTMENT }
            val (credits, debits) = rows.partition { it.direction == Direction.CREDIT }
            val (moved, received) = credits.partition { it.transferGroupId != null }
            return SavingsProgress(
                accountName = account.displayName,
                goalPaise = goal,
                movedPaise = moved.sumOf { it.amountPaise },
                receivedPaise = received.sumOf { it.amountPaise },
                paidPaise = debits.sumOf { it.amountPaise },
            )
        }

        /**
         * Auto pays taken in each of the last two cycles and not yet in this one. Two, so that
         * a yearly payment is not expected again the month after.
         */
        private fun autoPaysDue(autoPays: List<AutoPaySummary>, periods: List<Period>): Long {
            val (before, previous, current) = periods.takeLast(3).takeIf { it.size == 3 } ?: return 0
            return autoPays.filter { !it.isEnded }.sumOf { autoPay ->
                fun last(p: Period) = autoPay.payments.firstOrNull { p.contains(it.occurredAt) }
                val expected = last(previous)
                if (expected != null && last(before) != null && last(current) == null) expected.amountPaise else 0L
            }
        }

        /**
         * What an ordinary day usually costs: the middle week of the last few, over its days.
         * The middle one rather than the average, so rent does not make every day dear.
         */
        private fun usualDay(spending: List<Txn>, bigDays: Set<DayOfWeek>, today: LocalDate): Long? {
            val thisWeek = today.monday()
            val firstDay = spending.minOfOrNull { it.occurredAt }?.let(CycleCalculator::toLocalDate) ?: return null
            val byWeek = spending.filter { it.day.dayOfWeek !in bigDays }.groupBy { it.day.monday() }
            val weeks = (1..WEEKS_OF_HISTORY).map { thisWeek.minusWeeks(it) }
                .filter { it >= firstDay }
                .map { week -> byWeek[week].orEmpty().sumOf { it.amountPaise } }
                .sorted()
            val days = DayOfWeek.entries.size - bigDays.size
            return if (weeks.size < WEEKS_NEEDED) null else weeks[(weeks.size - 1) / 2] / days
        }
    }
}
