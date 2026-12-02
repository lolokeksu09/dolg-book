package dev.ventry.raschet

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ClientIntelligenceTest {
    private val today = LocalDate.of(2026, 12, 2)
    private val zone = ZoneId.of("UTC")
    private fun entry(id: String, kind: String, cents: Long, day: String, reverses: String = "") =
        LedgerStore.Entry(id, "client", kind, cents, "${day}T12:00:00Z", "", "", reverses)
    private fun analyze(entries: List<LedgerStore.Entry>, promises: List<PromiseHistory.Status> = emptyList(), overdue: Boolean = false): ClientIntelligence.Profile {
        val statement = ClientStatement.build(entries, "client", zone)
        return ClientIntelligence.analyze(entries, statement.canceled, statement.remaining, promises, today, zone, overdue)
    }

    @Test fun fifoPartialAndCombinedPaymentsUseOnlySettledDebts() {
        val entries = listOf(
            entry("a", "debt", 10000L, "2026-11-20"),
            entry("b", "debt", 20000L, "2026-11-21"),
            entry("p1", "payment", 5000L, "2026-11-22"),
            entry("p2", "payment", 25000L, "2026-11-24"),
            entry("c", "debt", 30000L, "2026-11-25"),
            entry("p3", "payment", 30000L, "2026-11-30"),
            entry("d", "debt", 40000L, "2026-12-01")
        )
        val p = analyze(entries, listOf(PromiseHistory.Status.TIMELY, PromiseHistory.Status.LATE,
            PromiseHistory.Status.MISSED, PromiseHistory.Status.WAITING, PromiseHistory.Status.CANCELED,
            PromiseHistory.Status.REVIEW))
        assertEquals(4, p.debts30Days)
        assertEquals(3, p.settledSample)
        assertEquals(4L, p.averageDays)
        assertEquals(1, p.timelyPromises)
        assertEquals(3, p.evaluatedPromises)
        assertEquals(33, p.timelyPercent)
        assertEquals(20000L, p.suggestedLimit)
        assertNull(analyze(entries, overdue = true).suggestedLimit)
    }

    @Test fun canceledReceiptsAndBackdatedAllocationsCannotInflateEvidence() {
        val entries = listOf(
            entry("a", "debt", 10000L, "2026-11-20"),
            entry("p", "payment", 10000L, "2026-11-21"),
            entry("r", "reversal", 10000L, "2026-11-22", "p"),
            entry("p2", "payment", 10000L, "2026-11-19"),
            entry("b", "debt", 10000L, "2026-12-01")
        )
        val p = analyze(entries)
        assertEquals(2, p.debts30Days)
        assertEquals(0, p.settledSample)
        assertNull(p.averageDays)
        assertNull(p.timelyPercent)
        assertNull(p.suggestedLimit)
    }

    @Test fun emptyHistoryHasNoInventedScoreOrLimit() {
        val p = analyze(emptyList())
        assertEquals(0, p.debts30Days)
        assertEquals(0, p.settledSample)
        assertNull(p.averageDays)
        assertNull(p.timelyPercent)
        assertNull(p.suggestedLimit)
    }
}
