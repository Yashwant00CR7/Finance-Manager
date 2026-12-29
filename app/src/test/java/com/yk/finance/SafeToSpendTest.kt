package com.yk.finance

import com.yk.finance.data.Account
import com.yk.finance.data.AccountKind
import com.yk.finance.data.Budget
import com.yk.finance.data.CycleBoundary
import com.yk.finance.data.Txn
import com.yk.finance.domain.AutoPays
import com.yk.finance.domain.CycleCalculator
import com.yk.finance.domain.Periods
import com.yk.finance.domain.SafeToSpend
import com.yk.finance.domain.SpendingPlan
import com.yk.finance.parser.Channel
import com.yk.finance.parser.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate

/** Payday 29 Jan 2027 (a Friday), cycle from Thursday 31 Dec 2026. */
class SafeToSpendTest {

    private var id = 1L
    private fun at(y: Int, m: Int, d: Int) = CycleCalculator.startOfDayMillis(LocalDate.of(y, m, d)) + 12 * 3_600_000L
    private fun jan(d: Int) = at(2027, 1, d)

    private fun account(id: Long, balance: Long, kind: AccountKind = AccountKind.BANK) =
        Account(id = id, displayName = "Account $id", bank = "B$id", accountToken = "$id", kind = kind, currentBalancePaise = balance)

    private fun txn(
        account: Long, rupees: Long, at: Long, direction: Direction = Direction.DEBIT,
        transfer: String? = null, channel: Channel = Channel.UPI, payee: String? = null,
    ) = Txn(
        id = id++, accountId = account, direction = direction, amountPaise = rupees * 100, occurredAt = at,
        payee = payee, reference = null, channel = channel, transferGroupId = transfer,
        countsAsSpending = direction == Direction.DEBIT && transfer == null,
    )

    private val periods = listOf(at(2026, 10, 30), at(2026, 11, 30), at(2026, 12, 31))
        .map { CycleBoundary(startMillis = it - 12 * 3_600_000L, source = "SALARY", inferred = false) }

    private fun safe(
        now: Long, accounts: List<Account>, txns: List<Txn> = emptyList(),
        plan: SpendingPlan = SpendingPlan(), budgets: List<Budget> = emptyList(),
    ) = SafeToSpend.of(
        txns, accounts, Periods.from(periods, now), budgets,
        AutoPays.summarise(emptyList(), txns), plan, CycleCalculator.LAST_WEEKDAY, now,
    )!!

    /** Eight weeks where every weekday costs 100 and nothing else is spent. */
    private val weekdayHistory = (1..56L).map { LocalDate.of(2027, 1, 18).minusDays(it) }
        .filter { it.dayOfWeek !in SpendingPlan.WEEKEND }
        .map { txn(1, 100, CycleCalculator.startOfDayMillis(it) + 1000) }

    @Test
    fun `weekdays keep what they usually cost and the weekends share the rest`() {
        // Monday 18 Jan: weekdays 18-22 and 25-28 are nine, one weekend (23-24) is left.
        val s = safe(jan(18), listOf(account(1, 5_000_00)), weekdayHistory)
        assertEquals("safe this weekend", s.label)
        assertEquals(100_00L, s.ordinaryDayPaise)
        assertEquals(4_100_00L, s.amountPaise)
        assertEquals(LocalDate.of(2027, 1, 29), s.payday)
    }

    @Test
    fun `one week with rent does not make every weekday dear`() {
        val rent = txn(1, 12_000, at(2027, 1, 5))
        assertEquals(4_100_00L, safe(jan(18), listOf(account(1, 5_000_00)), weekdayHistory + rent).amountPaise)
    }

    @Test
    fun `an ordinary weekday's snack does not touch the weekend, a big one does`() {
        fun weekend(spent: Long) =
            safe(jan(18), listOf(account(1, (5_000 - spent) * 100)), weekdayHistory + txn(1, spent, jan(18))).amountPaise
        assertEquals(4_100_00L, weekend(80))
        assertEquals(3_600_00L, weekend(600))
    }

    @Test
    fun `spending at the weekend comes straight off, on both days`() {
        // The balance already reflects what was spent.
        val saturday = safe(jan(23), listOf(account(1, 4_600_00)), weekdayHistory)
        val afterDinner = safe(jan(23), listOf(account(1, 3_600_00)), weekdayHistory + txn(1, 1_000, jan(23)))
        val sunday = safe(jan(24), listOf(account(1, 3_600_00)), weekdayHistory + txn(1, 1_000, jan(23)))
        assertEquals(saturday.amountPaise - 1_000_00, afterDinner.amountPaise)
        assertEquals(afterDinner.amountPaise, sunday.amountPaise)
    }

    @Test
    fun `overspending the weekend goes below zero while other money is left`() {
        // Saturday 16 Jan, two weekends left.
        val s = safe(jan(16), listOf(account(1, 1_000_00)), listOf(txn(1, 9_000, jan(16))))
        assertTrue(s.amountPaise < 0)
        assertEquals(1_000_00L, s.moneyLeftPaise)
    }

    @Test
    fun `with no weekend left the money is shared over the days`() {
        // Monday 25 Jan: four days to go.
        val s = safe(jan(25), listOf(account(1, 2_000_00)))
        assertEquals("safe today", s.label)
        assertEquals(500_00L, s.amountPaise)
    }

    @Test
    fun `someone else's big days, or none`() {
        val fridays = safe(jan(18), listOf(account(1, 5_000_00)), plan = SpendingPlan(bigDays = setOf(DayOfWeek.FRIDAY)))
        assertEquals("safe for Fri", fridays.label)
        val three = SpendingPlan(bigDays = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY, DayOfWeek.MONDAY))
        assertEquals("safe Sat to Mon", safe(jan(20), listOf(account(1, 5_000_00)), plan = three).label)
        listOf(emptySet(), DayOfWeek.entries.toSet()).forEach { days ->
            val even = safe(jan(18), listOf(account(1, 1_100_00)), plan = SpendingPlan(bigDays = days))
            assertEquals("safe today", even.label)
            assertEquals(100_00L, even.amountPaise)
        }
    }

    // ---------- savings ----------

    private val plan = SpendingPlan(goalPaise = 4_000_00, savingsAccountId = 2)
    private fun moved(rupees: Long, day: Int = 1) = listOf(
        txn(1, rupees, jan(day), transfer = "t"),
        txn(2, rupees, jan(day), Direction.CREDIT, transfer = "t"),
    )

    @Test
    fun `savings are held back before the move and left alone after it`() {
        val before = safe(jan(25), listOf(account(1, 10_000_00), account(2, 7_000_00)), plan = plan)
        val after = safe(jan(25), listOf(account(1, 6_000_00), account(2, 11_000_00)), moved(4_000), plan)
        assertEquals(6_000_00L, before.moneyLeftPaise)
        assertEquals(6_000_00L, after.moneyLeftPaise)
        assertEquals(4_000_00L, before.savings!!.toMovePaise)
        assertTrue(after.savings!!.onTrack)
    }

    @Test
    fun `money received in the savings account covers payments from it first`() {
        val received = txn(2, 500, jan(5), Direction.CREDIT)
        val covered = safe(jan(25), listOf(account(1, 6_000_00), account(2, 11_100_00)), moved(4_000) + received + txn(2, 400, jan(6)), plan)
        assertTrue(covered.savings!!.onTrack)
        assertEquals("what is left of it can be spent", 6_100_00L, covered.moneyLeftPaise)

        val dipped = safe(jan(25), listOf(account(1, 6_000_00), account(2, 10_600_00)), moved(4_000) + received + txn(2, 900, jan(6)), plan)
        assertFalse(dipped.savings!!.onTrack)
        assertEquals(400_00L, dipped.savings!!.dippedPaise)
        assertEquals(3_600_00L, dipped.savings!!.keptPaise)
        assertEquals("held back so it can be put back", 5_600_00L, dipped.moneyLeftPaise)
    }

    @Test
    fun `nothing is assumed about savings until they are set`() {
        val s = safe(jan(25), listOf(account(1, 1_000_00), account(2, 1_000_00)))
        assertNull(s.savings)
        assertEquals(2_000_00L, s.moneyLeftPaise)
        val noAccount = safe(jan(25), listOf(account(1, 5_000_00)), plan = SpendingPlan(goalPaise = 4_000_00))
        assertEquals("the goal is still held back", 1_000_00L, noAccount.moneyLeftPaise)
    }

    // ---------- what else is already spoken for ----------

    @Test
    fun `a monthly auto pay not yet taken is held back, a taken or one-off one is not`() {
        fun pay(at: Long, payee: String = "NETFLIX", rupees: Long = 649) = txn(1, rupees, at, channel = Channel.AUTOPAY, payee = payee)
        val monthly = listOf(pay(at(2026, 11, 15)), pay(at(2026, 12, 15)))
        val yearly = pay(at(2026, 12, 20), "INSURANCE", 9_000)
        assertEquals(649_00L, safe(jan(10), listOf(account(1, 5_000_00)), monthly + yearly).autoPaysDuePaise)
        assertEquals(0L, safe(jan(20), listOf(account(1, 5_000_00)), monthly + pay(jan(15))).autoPaysDuePaise)
    }

    @Test
    fun `card spending and a budget both lower what is left`() {
        val card = account(3, 0, AccountKind.CREDIT_CARD)
        assertEquals(4_000_00L, safe(jan(25), listOf(account(1, 5_000_00), card), listOf(txn(3, 1_000, jan(9)))).moneyLeftPaise)
        val cap = Budget(id = 1, categoryId = null, limitPaise = 3_000_00)
        assertEquals(2_000_00L, safe(jan(25), listOf(account(1, 5_000_00)), listOf(txn(1, 1_000, jan(9))), budgets = listOf(cap)).moneyLeftPaise)
    }
}
