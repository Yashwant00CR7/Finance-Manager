package com.yk.finance.domain

import com.yk.finance.data.CycleBoundary
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * One salary cycle, as the interface presents it.
 *
 * [startMillis] is the real boundary - the day salary landed. [fromInclusive] is what
 * filtering actually uses, and differs for the earliest period only: anything older
 * than the first known boundary belongs to it, so an imported row from before the app
 * existed cannot fall through every period and become invisible.
 */
data class Period(
    val startMillis: Long,
    val fromInclusive: Long,
    val toExclusive: Long,
    val label: String,
    /** The boundary was arithmetic, not an observed salary credit. */
    val inferred: Boolean,
    /** The cycle you are in now: it has no end yet. */
    val isOpen: Boolean,
) {
    fun contains(millis: Long): Boolean = millis >= fromInclusive && millis < toExclusive
}

/**
 * The periods the app can show, in both flavours it knows about.
 *
 * [months] is what the interface walks: plain calendar months, which is what a figure
 * labelled "September" has to mean if it is to be trusted. [from] builds the older
 * salary-cycle periods and is still read by Settings, where the detected cycles are
 * shown as information about your payroll rather than as the app's idea of a month.
 *
 * For what a cycle is called, see [labelledMonth].
 */
object Periods {

    /** From this day of the month on, a cycle is mostly the next month's, and is named for it. */
    private const val NAMED_FOR_NEXT_MONTH_FROM = 16

    private val LABEL: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMMM, yyyy", Locale.ENGLISH)

    fun labelFor(startMillis: Long): String =
        labelledMonth(CycleCalculator.toLocalDate(startMillis)).atDay(1).format(LABEL)

    /**
     * The month a cycle starting on [start] is called after: the one most of it falls in.
     * Paid on 30 September is October, and paid on the 5th or the 10th is that same month.
     */
    fun labelledMonth(start: LocalDate): YearMonth =
        YearMonth.from(start).plusMonths(if (start.dayOfMonth >= NAMED_FOR_NEXT_MONTH_FROM) 1 else 0)

    /**
     * Ascending periods, oldest first, the last one open.
     *
     * Boundaries arrive already unique (the table enforces it) but not necessarily
     * sorted, and a boundary in the future - a salary credit dated ahead - would
     * otherwise open a period nothing can be recorded into, so those are dropped.
     */
    fun from(boundaries: List<CycleBoundary>, now: Long): List<Period> {
        val starts = boundaries
            .filter { it.startMillis <= now }
            .distinctBy { it.startMillis }
            .sortedBy { it.startMillis }

        if (starts.isEmpty()) {
            val seeded = CycleCalculator.seed(now).cycleStartMillis
            return listOf(
                Period(
                    startMillis = seeded,
                    fromInclusive = Long.MIN_VALUE,
                    toExclusive = Long.MAX_VALUE,
                    label = labelFor(seeded),
                    inferred = true,
                    isOpen = true,
                ),
            )
        }

        return starts.mapIndexed { index, boundary ->
            val next = starts.getOrNull(index + 1)
            Period(
                startMillis = boundary.startMillis,
                fromInclusive = if (index == 0) Long.MIN_VALUE else boundary.startMillis,
                toExclusive = next?.startMillis ?: Long.MAX_VALUE,
                label = labelFor(boundary.startMillis),
                inferred = boundary.inferred,
                isOpen = next == null,
            )
        }
    }

    // ----- calendar months, which is what the interface actually walks -----

    /**
     * The months the period strip offers, oldest first.
     *
     * Bounded by the ledger rather than by arithmetic: a month exists because something
     * happened in it, or because it is the one we are in. That is why the arrows can go
     * dead at the ends - "there is nothing older" is a fact worth stating, and is a very
     * different thing from a screen full of zeroes that leaves you guessing whether the
     * app is empty or broken.
     *
     * [latestMillis] extends the range forward so a future-dated entry always has a
     * month you can reach. Without it the row would count in Accounts while being
     * invisible in Records, which is the one way a transaction can go missing here.
     */
    fun months(earliestMillis: Long?, latestMillis: Long?, now: Long): List<Period> {
        val current = YearMonth.from(CycleCalculator.toLocalDate(now))
        val oldest = earliestMillis?.let { YearMonth.from(CycleCalculator.toLocalDate(it)) }
        val newest = latestMillis?.let { YearMonth.from(CycleCalculator.toLocalDate(it)) }

        val first = if (oldest != null && oldest < current) oldest else current
        val last = if (newest != null && newest > current) newest else current

        val out = mutableListOf<Period>()
        var month = first
        while (month <= last) {
            out.add(monthPeriod(month, current))
            month = month.plusMonths(1)
        }
        return out
    }

    private fun monthPeriod(month: YearMonth, current: YearMonth): Period = Period(
        startMillis = CycleCalculator.startOfDayMillis(month.atDay(1)),
        fromInclusive = CycleCalculator.startOfDayMillis(month.atDay(1)),
        toExclusive = CycleCalculator.startOfDayMillis(month.plusMonths(1).atDay(1)),
        label = month.atDay(1).format(LABEL),
        // A calendar month has no estimated start. Nothing here is guessed, so nothing
        // here gets the "start estimated" warning the cycle model needed.
        inferred = false,
        isOpen = month == current,
    )

    /** First of the month containing [millis], at 00:00 IST. */
    fun monthStartOf(millis: Long): Long =
        CycleCalculator.startOfDayMillis(
            CycleCalculator.toLocalDate(millis).withDayOfMonth(1),
        )

    /**
     * The month a cycle starting at [cycleStartMillis] was *labelled* with.
     *
     * A cycle opening on 31 Aug was shown to you as "September, 2026" - the +7 day rule
     * in [labelFor]. When a cycle-pinned thing has to become a month-pinned thing, this
     * is the honest mapping: the month you were looking at when you set it, not the
     * month the boundary arithmetic happened to land in.
     */
    fun labelledMonthStart(cycleStartMillis: Long): Long =
        CycleCalculator.startOfDayMillis(labelledMonth(CycleCalculator.toLocalDate(cycleStartMillis)).atDay(1))
}
