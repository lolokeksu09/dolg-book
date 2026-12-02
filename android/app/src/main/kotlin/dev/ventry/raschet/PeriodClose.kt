package dev.ventry.raschet

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** Calendar summaries use the same report authority as daily close and CSV export. */
internal object PeriodClose {
    enum class Kind { WEEK, MONTH }
    data class Range(val from: LocalDate, val to: LocalDate) {
        val days: Long get() = ChronoUnit.DAYS.between(from, to) + 1L
    }
    data class Selection(val current: Range, val previous: Range)
    data class Comparison(val selection: Selection, val current: PeriodReport, val previous: PeriodReport)

    fun select(kind: Kind, offset: Int, today: LocalDate): Selection {
        require(offset in 0..1200)
        val start = when (kind) {
            Kind.WEEK -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(offset.toLong())
            Kind.MONTH -> today.withDayOfMonth(1).minusMonths(offset.toLong())
        }
        val next = when (kind) {
            Kind.WEEK -> start.plusWeeks(1)
            Kind.MONTH -> start.plusMonths(1)
        }
        val previous = when (kind) {
            Kind.WEEK -> start.minusWeeks(1)
            Kind.MONTH -> start.minusMonths(1)
        }
        val range = Range(start, minOf(today, next.minusDays(1)))
        // A shorter previous month cannot provide the same number of calendar days.
        return Selection(range, Range(previous, minOf(start.minusDays(1), previous.plusDays(range.days - 1))))
    }

    fun compare(entries: List<LedgerStore.Entry>, selection: Selection, zone: ZoneId): Comparison =
        Comparison(selection,
            PeriodReport.build(entries, selection.current.from, selection.current.to, zone),
            PeriodReport.build(entries, selection.previous.from, selection.previous.to, zone))
}
