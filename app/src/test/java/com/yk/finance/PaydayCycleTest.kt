package com.yk.finance

import com.yk.finance.data.Budget
import com.yk.finance.data.CycleBoundary
import com.yk.finance.data.CycleState
import com.yk.finance.data.Txn
import com.yk.finance.domain.BudgetEvaluator
import com.yk.finance.domain.BudgetResolver
import com.yk.finance.domain.CycleBackfill
import com.yk.finance.domain.CycleCalculator
import com.yk.finance.domain.Periods
import com.yk.finance.parser.Direction
import com.yk.finance.ui.FinanceViewModel
import com.yk.finance.widget.WidgetFigures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

/** The owner's rule: salary comes on the last weekday of the month, and the cycle starts there. */
class PaydayCycleTest {

    private fun millis(y: Int, m: Int, d: Int) = CycleCalculator.startOfDayMillis(LocalDate.of(y, m, d))
    private val hour = 3_600_000L

    private fun learned(start: Long) = CycleState(
        cycleStartMillis = start, salaryBank = "ICICI", salaryPayee = "ACME PAYROLL",
        salaryAmountPaise = 50_000_00, lastRollMillis = start,
    )

    private fun InMemoryDao.salary(accountId: Long, at: Long, paise: Long = 50_000_00, payee: String = "ACME PAYROLL") = runBlocking {
        insertTxn(
            Txn(accountId = accountId, direction = Direction.CREDIT, amountPaise = paise, occurredAt = at,
                payee = payee, reference = null, countsAsSpending = false),
        )
    }

    /** The app's period, the budget alerts' and the widget's label have to be the same cycle. */
    private fun InMemoryDao.startEverywhere(now: Long): LocalDate = runBlocking {
        val app = FinanceViewModel.derivePeriods(allTransactions(), allBoundaries(), cycleState(), allAccounts(), now)
            .single { it.isOpen }.startMillis
        assertEquals("alerts", app, BudgetEvaluator(this@startEverywhere).currentPeriodStart(now))
        assertEquals("widget", Periods.labelFor(app).substringBefore(','), WidgetFigures.read(this@startEverywhere, now).periodLabel)
        CycleCalculator.toLocalDate(app)
    }

    @Test
    fun `with no salary message the cycle still starts on the last weekday`() = runBlocking {
        val dao = InMemoryDao()
        dao.bank("Savings", "ICICI")
        dao.cycle = learned(millis(2026, 11, 30))
        assertEquals(LocalDate.of(2026, 11, 30), dao.startEverywhere(millis(2026, 12, 30)))
        assertEquals(LocalDate.of(2026, 12, 31), dao.startEverywhere(millis(2026, 12, 31)))
        assertEquals(LocalDate.of(2026, 12, 31), dao.startEverywhere(millis(2027, 1, 28)))
        assertEquals(LocalDate.of(2027, 1, 29), dao.startEverywhere(millis(2027, 1, 29)))
    }

    @Test
    fun `the first message after a quiet payday does not become the start`() = runBlocking {
        val dao = InMemoryDao()
        dao.bank("Savings", "ICICI")
        dao.cycle = learned(millis(2026, 11, 30))
        CycleBackfill.sync(dao, millis(2027, 1, 3) + hour)
        assertEquals(millis(2026, 12, 31), dao.cycle!!.cycleStartMillis)
    }

    @Test
    fun `a start an earlier version wrote down late is ignored`() = runBlocking {
        val dao = InMemoryDao()
        dao.bank("Savings", "ICICI")
        val late = millis(2026, 12, 2)
        dao.cycle = learned(late)
        dao.insertBoundary(CycleBoundary(startMillis = late, source = "SALARY", inferred = false))
        assertEquals(LocalDate.of(2026, 11, 30), dao.startEverywhere(millis(2026, 12, 26)))
        CycleBackfill.sync(dao, millis(2026, 12, 26))
        assertEquals(millis(2026, 11, 30), dao.cycle!!.cycleStartMillis)
    }

    @Test
    fun `a salary paid early for a holiday opens the cycle, a late one does not move it`() = runBlocking {
        val early = InMemoryDao()
        early.cycle = learned(millis(2026, 11, 30))
        early.salary(early.bank("Savings", "ICICI").id, millis(2026, 12, 29) + 10 * hour)
        assertEquals(LocalDate.of(2026, 12, 29), early.startEverywhere(millis(2026, 12, 29) + 11 * hour))

        val late = InMemoryDao()
        late.cycle = learned(millis(2026, 11, 30))
        late.salary(late.bank("Savings", "ICICI").id, millis(2027, 1, 2) + 10 * hour)
        assertEquals(LocalDate.of(2026, 12, 31), late.startEverywhere(millis(2027, 1, 5)))
    }

    @Test
    fun `money that is not the salary never opens a cycle early`() = runBlocking {
        val dao = InMemoryDao()
        dao.cycle = learned(millis(2026, 11, 30))
        val account = dao.bank("Savings", "ICICI").id
        dao.salary(account, millis(2026, 12, 29), paise = 3_000_00)
        dao.salary(account, millis(2026, 12, 29), payee = "R SRINIVASAN")
        assertEquals(LocalDate.of(2026, 11, 30), dao.startEverywhere(millis(2026, 12, 30)))
    }

    @Test
    fun `an early salary is remembered after the salary changes`() = runBlocking {
        val dao = InMemoryDao()
        dao.cycle = learned(millis(2026, 11, 30))
        dao.salary(dao.bank("Savings", "ICICI").id, millis(2026, 12, 29) + hour)
        CycleBackfill.sync(dao, millis(2026, 12, 29) + 2 * hour)
        dao.cycle = dao.cycle!!.copy(salaryPayee = "NEW EMPLOYER", salaryAmountPaise = 90_000_00)
        assertEquals(LocalDate.of(2026, 12, 29), dao.startEverywhere(millis(2027, 1, 10)))
    }

    @Test
    fun `a message caught up late does not move the cycle back`() = runBlocking {
        val dao = InMemoryDao()
        dao.bank("Savings", "ICICI")
        dao.cycle = learned(millis(2026, 12, 31))
        CycleBackfill.sync(dao, millis(2026, 12, 20))
        assertEquals(millis(2026, 12, 31), dao.cycle!!.cycleStartMillis)
    }

    @Test
    fun `tagging an old salary does not take the app back to that month`() = runBlocking {
        val dao = InMemoryDao()
        val account = dao.bank("Savings", "ICICI")
        val old = dao.salary(account.id, millis(2026, 9, 30) + hour)
        dao.repository().markAsSalary(dao.txnById(old)!!)
        val expected = CycleCalculator.seed(System.currentTimeMillis()).cycleStartMillis
        assertEquals(expected, dao.cycle!!.cycleStartMillis)
        assertEquals(50_000_00L, dao.cycle!!.salaryAmountPaise)
    }

    @Test
    fun `whatever the payday, every cycle has its own month and leads to the next`() {
        (0..31).forEach { paydayDay ->
            var month = YearMonth.of(2026, 1)
            var label = Periods.labelledMonth(CycleCalculator.paydayIn(month.minusMonths(1), paydayDay))
            repeat(30) {
                val payday = CycleCalculator.paydayIn(month, paydayDay)
                assertEquals("payday $paydayDay", label.plusMonths(1), Periods.labelledMonth(payday))
                label = Periods.labelledMonth(payday)
                // Paid early or on the day, it is the same cycle and ends on the same payday.
                (0L..6L).forEach { early ->
                    val start = CycleCalculator.cycleStart(month, listOf(payday.minusDays(early)), paydayDay)
                    assertEquals(label, Periods.labelledMonth(start))
                    assertEquals(
                        CycleCalculator.paydayIn(month.plusMonths(1), paydayDay),
                        CycleCalculator.nextPayday(CycleCalculator.startOfDayMillis(start), paydayDay),
                    )
                }
                month = month.plusMonths(1)
            }
        }
    }

    @Test
    fun `someone paid on the 10th gets cycles from the 10th`() = runBlocking {
        val dao = InMemoryDao()
        dao.bank("Savings", "HDFC")
        dao.cycle = CycleCalculator.seed(millis(2026, 12, 26), 10)
        assertEquals(LocalDate.of(2026, 12, 10), dao.startEverywhere(millis(2026, 12, 26)))
        val widget = WidgetFigures.read(dao, millis(2026, 12, 26))
        assertEquals("December", widget.periodLabel)
        assertEquals(15, widget.daysToPayday)
    }

    @Test
    fun `changing payday moves the stored cycle and nothing in the ledger`() = runBlocking {
        val dao = InMemoryDao()
        dao.bank("Savings", "HDFC")
        dao.repository().setPaydayDay(1)
        assertEquals(1, CycleCalculator.toLocalDate(dao.cycle!!.cycleStartMillis).dayOfMonth)
        dao.repository().setPaydayDay(CycleCalculator.LAST_WEEKDAY)
        assertEquals(CycleCalculator.seed(System.currentTimeMillis()).cycleStartMillis, dao.cycle!!.cycleStartMillis)
        assertTrue(dao.txns.isEmpty())
    }

    @Test
    fun `a budget set for one month survives its start moving`() {
        val pinned = Budget(id = 1, categoryId = 7, limitPaise = 5_000_00, periodStart = millis(2026, 12, 31))
        assertTrue(BudgetResolver.effective(listOf(pinned), millis(2026, 12, 29)).single().isOverride)
        assertTrue(BudgetResolver.effective(listOf(pinned), millis(2027, 1, 29)).isEmpty())
    }
}
