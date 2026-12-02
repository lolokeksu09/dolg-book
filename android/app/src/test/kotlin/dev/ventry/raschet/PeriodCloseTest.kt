package dev.ventry.raschet

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class PeriodCloseTest {
    private val zone = ZoneId.of("UTC")
    private fun d(value: String) = LocalDate.parse(value)
    @Test fun currentWeekComparesEqualElapsedDaysAcrossYear() {
        val s = PeriodClose.select(PeriodClose.Kind.WEEK, 0, d("2026-01-01"))
        assertEquals(PeriodClose.Range(d("2025-12-29"), d("2026-01-01")), s.current)
        assertEquals(PeriodClose.Range(d("2025-12-22"), d("2025-12-25")), s.previous)
        assertEquals(4L, s.current.days)
        assertEquals(s.current.days, s.previous.days)
        val past = PeriodClose.select(PeriodClose.Kind.WEEK, 1, d("2026-01-01"))
        assertEquals(7L, past.current.days)
        assertEquals(d("2025-12-28"), past.current.to)
    }
    @Test fun monthClampsShortPreviousMonthAndHandlesLeapYear() {
        val s = PeriodClose.select(PeriodClose.Kind.MONTH, 0, d("2024-03-31"))
        assertEquals(d("2024-02-29"), s.previous.to)
        assertEquals(31L, s.current.days)
        assertEquals(29L, s.previous.days)
        val short = PeriodClose.select(PeriodClose.Kind.MONTH, 0, d("2026-03-03"))
        assertEquals(d("2026-02-03"), short.previous.to)
        val past = PeriodClose.select(PeriodClose.Kind.MONTH, 1, d("2026-01-02"))
        assertEquals(d("2025-12-01"), past.current.from)
        assertEquals(d("2025-12-31"), past.current.to)
    }
    @Test fun comparisonReusesReportAndIncludesReversalOnItsDate() {
        fun e(id: String, type: String, amount: Long, date: String, reverses: String = "") =
            LedgerStore.Entry(id, "client", type, amount, "${date}T12:00:00Z", "", "", reverses)
        val entries = listOf(e("a","debt",35000L,"2026-11-25"),
            e("b","payment",10000L,"2026-11-26"),
            e("c","reversal",10000L,"2026-12-01","b"),
            e("d","payment",5000L,"2026-12-02"))
        val selection = PeriodClose.select(PeriodClose.Kind.WEEK, 0, d("2026-12-02"))
        val c = PeriodClose.compare(entries, selection, zone)
        assertEquals(35000L, c.previous.totals.debts)
        assertEquals(25000L, c.current.opening)
        assertEquals(10000L, c.current.totals.paymentReversals)
        assertEquals(30000L, c.current.closing)
        assertEquals(5000L, c.current.totals.net())
        assertTrue(c.current.csv().contains("300,00"))
        val empty = PeriodClose.compare(emptyList(), selection, zone)
        assertEquals(0L, empty.current.closing)
        assertEquals(0, empty.previous.totals.count)
    }
}
