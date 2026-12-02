package dev.ventry.raschet

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class DailyCloseTest {
    private val zone = ZoneId.of("UTC")
    private val day = LocalDate.of(2026, 12, 2)
    private fun e(id: String, type: String, amount: Long, date: String, reverses: String = "") =
        LedgerStore.Entry(id, "client", type, amount, "${date}T12:00:00Z", "", "", reverses)

    @Test fun exactDailyTotalsUseOriginalDatesAndReversalDates() {
        val entries = listOf(e("a", "debt", 35000, "2026-12-01"),
            e("b", "payment", 10000, "2026-12-01"),
            e("c", "debt", 5000, "2026-12-02"),
            e("d", "reversal", 10000, "2026-12-02", "b"),
            e("p", "payment", 3000, "2026-12-02"))
        val review = DailyClose.review(entries, day, day, zone)
        assertEquals(25000L, review.current.opening)
        assertEquals(37000L, review.current.closing)
        assertEquals(12000L, review.current.net)
        assertEquals(5000L, review.current.debts)
        assertEquals(3000L, review.current.payments)
        assertEquals(10000L, review.current.paymentReversals)
        assertEquals(3, review.current.operations)
        assertEquals(1, review.current.customers)
        assertEquals(25000L, review.previous.closing)
    }

    @Test fun backdatingInvalidatesButLaterActivityDoesNot() {
        val initial = listOf(e("a", "debt", 10000, "2026-12-01"))
        fun current(list: List<LedgerStore.Entry>) = DailyClose.review(list, day, day.plusDays(1), zone).current
        val before = current(initial)
        assertEquals(before, current(initial + e("later", "debt", 5000, "2026-12-03")))
        val backdated = current(initial + e("older", "debt", 5000, "2026-12-01"))
        assertNotEquals(before.fingerprint, backdated.fingerprint)
        val replaced = current(listOf(e("other", "debt", 10000, "2026-12-01")))
        assertEquals(before.closing, replaced.closing)
        assertNotEquals(before.fingerprint, replaced.fingerprint)
    }

    @Test fun emptyDayAndFutureGuard() {
        val empty = DailyClose.review(emptyList(), day, day, zone).current
        assertEquals(0L, empty.closing)
        assertEquals(0, empty.operations)
        try { DailyClose.review(emptyList(), day.plusDays(1), day, zone); fail("Future day") }
        catch (_: IllegalArgumentException) {}
    }
}
