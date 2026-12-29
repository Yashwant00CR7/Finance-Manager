package com.yk.finance.domain

import com.yk.finance.data.CycleState
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

val IST: ZoneId = ZoneId.of("Asia/Kolkata")

/** A salary credit may vary (bonus, arrears, deductions) but not wildly. */
const val SALARY_TOLERANCE = 0.20

object CycleCalculator {

    /** The payday setting for "the last weekday of the month", the common one and the default. */
    const val LAST_WEEKDAY = 0

    /**
     * Payday in [month], and so the day a cycle starts.
     *
     * [paydayDay] is a day of the month, cut to the month's length so 31 always means the last
     * day, or [LAST_WEEKDAY]. It cannot see bank holidays, which is the one thing [cycleStart]
     * adds to it.
     */
    fun paydayIn(month: YearMonth, paydayDay: Int): LocalDate =
        if (paydayDay == LAST_WEEKDAY) lastWorkingDayOf(month.year, month.monthValue)
        else month.atDay(paydayDay.coerceIn(1, month.lengthOfMonth()))

    fun lastWorkingDayOf(year: Int, month: Int): LocalDate {
        var date = LocalDate.of(year, month, 1).withDayOfMonth(
            LocalDate.of(year, month, 1).lengthOfMonth(),
        )
        while (date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY) {
            date = date.minusDays(1)
        }
        return date
    }

    fun startOfDayMillis(date: LocalDate): Long =
        date.atStartOfDay(IST).toInstant().toEpochMilli()

    fun toLocalDate(millis: Long): LocalDate =
        Instant.ofEpochMilli(millis).atZone(IST).toLocalDate()

    /**
     * How far ahead of payday a salary may land and still open the cycle. Enough for a
     * holiday beside a weekend.
     */
    const val EARLY_SALARY_DAYS = 4L

    /**
     * The day the cycle paid for in [month] starts.
     *
     * Payday, always, with one exception: a salary that landed a few days *before* it,
     * because payday was a holiday. A salary that arrives late does not move the start - the
     * cycle began on payday whether or not the money was on time. Nor does one early enough
     * to change what the cycle is called; see [Periods.labelledMonth].
     */
    fun cycleStart(month: YearMonth, salaryDays: Collection<LocalDate>, paydayDay: Int = LAST_WEEKDAY): LocalDate {
        val payday = paydayIn(month, paydayDay)
        return salaryDays
            .filter { !it.isAfter(payday) && !it.isBefore(payday.minusDays(EARLY_SALARY_DAYS)) }
            .filter { Periods.labelledMonth(it) == Periods.labelledMonth(payday) }
            .maxOrNull()
            ?: payday
    }

    /** The payday that ends the cycle starting at [cycleStartMillis]. */
    fun nextPayday(cycleStartMillis: Long, paydayDay: Int = LAST_WEEKDAY): LocalDate {
        val start = toLocalDate(cycleStartMillis)
        return generateSequence(YearMonth.from(start)) { it.plusMonths(1) }
            .map { paydayIn(it, paydayDay) }
            // After an early salary, the payday it was early for is not the next one.
            .first { it.isAfter(start) && Periods.labelledMonth(it) != Periods.labelledMonth(start) }
    }

    /** First-run seed: the current cycle began at the latest payday. */
    fun seed(now: Long, paydayDay: Int = LAST_WEEKDAY): CycleState {
        val today = toLocalDate(now)
        val month = YearMonth.from(today)
        val start = paydayIn(month, paydayDay).takeIf { !today.isBefore(it) }
            ?: paydayIn(month.minusMonths(1), paydayDay)
        return CycleState(
            cycleStartMillis = startOfDayMillis(start),
            lastRollMillis = startOfDayMillis(start),
            paydayDay = paydayDay,
        )
    }
}
