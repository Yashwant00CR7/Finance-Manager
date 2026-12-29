package com.yk.finance.domain

import com.yk.finance.data.AutoPay
import com.yk.finance.data.FinanceDao
import com.yk.finance.data.Txn
import com.yk.finance.parser.AutoPayNotice
import com.yk.finance.parser.Channel
import com.yk.finance.parser.Direction
import com.yk.finance.parser.mentionsAutoPay

/** One merchant's auto pay: what was agreed, and what has been taken since. */
data class AutoPaySummary(
    val merchant: String,
    /** The latest message about it. Null when only its payments have been seen. */
    val setUp: AutoPay?,
    /** Newest first. */
    val payments: List<Txn>,
    /** Payments the bank did not call an auto pay, matched on the merchant's name alone. */
    val matchedByName: Int,
) {
    val totalPaise: Long get() = payments.sumOf { it.amountPaise }
    val isEnded: Boolean get() = setUp?.endedAt != null
}

/**
 * Auto pays, from both ends: the message that set one up and the payments it led to.
 *
 * Either can be missing. An auto pay agreed before the app was installed is only ever seen
 * as payments, and Union's payment alerts name the merchant but never say "auto pay". So a
 * payment belongs to an auto pay when the bank called it one, or when it went to the same
 * merchant after the set-up and within the agreed limit.
 */
object AutoPays {

    fun isAutoPay(txn: Txn): Boolean =
        txn.direction == Direction.DEBIT && txn.transferGroupId == null &&
            // The message is asked as well, for rows recorded before the channel existed.
            (txn.channel == Channel.AUTOPAY || txn.rawMessage?.let(::mentionsAutoPay) == true)

    fun summarise(setUps: List<AutoPay>, transactions: List<Txn>): List<AutoPaySummary> {
        val debits = transactions.filter { it.direction == Direction.DEBIT && it.transferGroupId == null }
        val taken = mutableSetOf<Long>()

        val agreed = groupBy(setUps.sortedByDescending { it.endedAt ?: it.setUpAt ?: 0L }) { it.merchant }
            .map { group ->
                val latest = group.first()
                val since = group.mapNotNull { it.setUpAt }.minOrNull()
                    ?.let { CycleCalculator.startOfDayMillis(CycleCalculator.toLocalDate(it)) }
                val limit = group.mapNotNull { it.limitPaise }.maxOrNull()
                val rows = debits.filter { txn ->
                    txn.id !in taken && sameMerchant(txn.payee, latest.merchant) &&
                        (isAutoPay(txn) || matchesByName(txn, since, latest.endedAt, limit))
                }
                taken += rows.map { it.id }
                summary(latest.merchant, latest, rows)
            }

        val seenOnly = groupBy(debits.filter { it.id !in taken && isAutoPay(it) }) { it.payee }
            .map { rows -> summary(rows.first().payee ?: "Merchant not named", null, rows) }

        return (agreed + seenOnly).sortedWith(
            compareBy<AutoPaySummary> { it.isEnded }.thenByDescending { it.totalPaise },
        )
    }

    /**
     * Only with a set-up to point at, and only up to its limit. Without a limit there is
     * nothing to tell a subscription from an ordinary purchase at the same shop.
     */
    private fun matchesByName(txn: Txn, since: Long?, until: Long?, limit: Long?): Boolean =
        since != null && limit != null && Ledger.isExpense(txn) &&
            txn.occurredAt >= since && (until == null || txn.occurredAt <= until) &&
            txn.amountPaise <= limit

    private fun summary(merchant: String, setUp: AutoPay?, rows: List<Txn>) = AutoPaySummary(
        merchant = merchant,
        setUp = setUp,
        payments = rows.sortedByDescending { it.occurredAt },
        matchedByName = rows.count { !isAutoPay(it) },
    )

    private fun <T> groupBy(items: List<T>, name: (T) -> String?): List<List<T>> {
        val groups = mutableListOf<MutableList<T>>()
        items.forEach { item ->
            val home = groups.firstOrNull { sameMerchant(name(it.first()), name(item)) || (name(it.first()) == null && name(item) == null) }
            if (home != null) home += item else groups += mutableListOf(item)
        }
        return groups
    }

    /**
     * Banks cut names short, each at its own length: "Netflix Entertainment Ser" is paid under
     * a mandate for "Netflix Entertainment Services India LLP".
     */
    fun sameMerchant(a: String?, b: String?): Boolean {
        val x = key(a)
        val y = key(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        val (short, long) = if (x.length < y.length) x to y else y to x
        return short.length >= MIN_PREFIX && long.startsWith(short)
    }

    private const val MIN_PREFIX = 6

    private fun key(name: String?): String = name.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    /** Writes a notice down. Returns the row it landed in. */
    suspend fun record(
        dao: FinanceDao,
        notice: AutoPayNotice,
        bank: String,
        body: String,
        receivedAt: Long,
    ): AutoPay {
        val open = dao.allAutoPays().filter { it.endedAt == null && it.bank == bank }
        val existing = open.firstOrNull { it.reference != null && it.reference == notice.reference && sameMerchant(it.merchant, notice.merchant) }
            ?: open.firstOrNull {
                sameMerchant(it.merchant, notice.merchant) &&
                    // Two set-ups are only the same one when they agree on the terms.
                    (notice.kind == AutoPayNotice.Kind.ENDED || (it.reference == notice.reference && it.limitPaise == notice.limitPaise))
            }

        val row = when (notice.kind) {
            AutoPayNotice.Kind.SET_UP -> existing ?: fromNotice(notice, bank, body).copy(setUpAt = receivedAt)
            AutoPayNotice.Kind.ENDED -> (existing ?: fromNotice(notice, bank, body)).copy(endedAt = receivedAt)
        }
        if (row == existing) return row
        val id = dao.upsertAutoPay(row)
        return if (row.id == 0L) row.copy(id = id) else row
    }

    private fun fromNotice(notice: AutoPayNotice, bank: String, body: String) = AutoPay(
        merchant = notice.merchant,
        bank = bank,
        accountToken = notice.accountToken,
        limitPaise = notice.limitPaise,
        frequency = notice.frequency,
        reference = notice.reference,
        isGuess = notice.isGuess,
        rawMessage = body,
    )
}
