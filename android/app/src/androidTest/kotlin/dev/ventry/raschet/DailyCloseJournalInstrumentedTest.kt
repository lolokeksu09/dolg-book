package dev.ventry.raschet

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyCloseJournalInstrumentedTest {
    @Test fun savesReopensAndRejectsStaleRevision() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("daily-close-qa-only", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val date = LocalDate.of(2026, 12, 2)
            val zone = ZoneId.of("UTC")
            val journal = DailyCloseJournal(prefs)
            val first = DailyClose.review(emptyList(), date, date, zone).current
            val saved = journal.save(first, null, 123L)
            assertEquals(1, saved.revision)
            assertEquals(saved, DailyCloseJournal(prefs).read(date))
            assertEquals(saved, journal.save(first, null, 124L))
            val debt = LedgerStore.Entry("a", "client", "debt", 10000L, "2026-12-02T12:00:00Z", "", "", "")
            val changed = DailyClose.review(listOf(debt), date, date, zone).current
            try { journal.save(changed, null, 125L); fail("Stale revision accepted") }
            catch (_: IllegalArgumentException) {}
            assertEquals(saved, journal.read(date))
            val confirmed = journal.save(changed, saved, 126L)
            assertEquals(2, confirmed.revision)
            assertEquals(10000L, confirmed.day.closing)
            assertEquals(listOf(date), journal.dates())
            assertEquals(confirmed, DailyCloseJournal(prefs).read(date))
        } finally { prefs.edit().clear().commit() }
    }
}
