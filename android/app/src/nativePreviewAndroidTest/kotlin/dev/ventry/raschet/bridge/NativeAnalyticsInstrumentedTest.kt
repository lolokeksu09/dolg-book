package dev.ventry.raschet.bridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ventry.raschet.BuildConfig
import dev.ventry.raschet.domain.AnalyticsProjection
import dev.ventry.raschet.domain.DatedLedgerRecord
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class NativeAnalyticsInstrumentedTest {
    private data class Row(
        override val entryId: String, override val ownerId: String, override val operation: String,
        override val amountKopecks: Long, override val recordedAt: String,
        override val dueDate: String = "", override val reversedId: String = ""
    ): DatedLedgerRecord

    @Test fun sparsePeriodsAndReversalsMatchKotlin() {
        assertTrue(BuildConfig.RUST_PREVIEW)
        val zone = ZoneId.of("Europe/Moscow")
        val today = LocalDate.parse("2026-11-25")
        val rows = listOf(
            Row("a", "я", "debt", 35000, "2026-11-10T22:30:00Z", "2026-11-12"),
            Row("b", "я", "payment", 10000, "2026-11-12T10:00:00Z"),
            Row("c", "я", "reversal", 10000, "2026-11-20T10:00:00Z", reversedId = "b"),
            Row("d", "другой", "debt", 5000, "2026-11-09T10:00:00Z")
        )
        val ranges = listOf(AnalyticsProjection.Range(LocalDate.parse("2000-01-01"), today),
            AnalyticsProjection.Range(LocalDate.parse("2026-11-11"), LocalDate.parse("2026-11-15")))
        val ids = listOf("empty", "другой", "я")
        val snapshots = NativeLedgerEngine.analytics(rows, ids, ranges, today, zone, "я", null)
        assertEquals(40000L, snapshots[0].closing)
        assertEquals(30000L, snapshots[1].closing)
        assertEquals(1, snapshots[1].effective.paymentCount)
        assertEquals(2, snapshots[1].focusedDaily.size)
        assertEquals(ids, snapshots[1].customers.map { it.id })
        assertEquals(35000L, snapshots[1].customers.last().current.balance)
        val empty = NativeLedgerEngine.analytics(emptyList(), ids, ranges, today, zone, "empty", null)
        assertTrue(empty.all { it.daily.isEmpty() && it.closing == 0L && it.customers.size == 3 })
        try {
            NativeLedgerEngine.analytics(rows + rows[0], ids, ranges, today, zone, "я", null)
            fail("Duplicate accepted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun largeBookAndCancellation() {
        val today = LocalDate.parse("2026-11-25")
        val zone = ZoneId.of("UTC")
        val range = AnalyticsProjection.Range(today.minusDays(30), today)
        val rows = List(10000) { index ->
            Row("e$index", "c${index % 100}", "debt", 100, "2026-11-15T12:00:00Z")
        }
        val ids = List(100) { "c$it" }
        val start = System.nanoTime()
        val snapshot = NativeLedgerEngine.analytics(rows, ids, listOf(range), today, zone, null, null).single()
        val elapsed = (System.nanoTime() - start) / 1_000_000
        assertEquals(1000000L, snapshot.closing)
        assertEquals(100, snapshot.currentDebtors)
        assertEquals(10000, snapshot.effective.debtCount)
        android.util.Log.i("RASCHET_ANALYTICS_BENCH", "rows=10000 parity_path_ms=$elapsed")
        try {
            NativeLedgerEngine.analytics(rows, ids, listOf(range), today, zone, null,
                Runnable { throw java.util.concurrent.CancellationException("test") })
            fail("Cancellation ignored")
        } catch (_: java.util.concurrent.CancellationException) { }
    }
}
