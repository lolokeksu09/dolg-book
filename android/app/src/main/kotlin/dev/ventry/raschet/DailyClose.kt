package dev.ventry.raschet

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId

/** Review of the existing period report; not a cash register, lock or financial transaction. */
internal object DailyClose {
    data class Day(
        val date: LocalDate, val opening: Long, val closing: Long, val debts: Long,
        val payments: Long, val debtReversals: Long, val paymentReversals: Long,
        val operations: Int, val customers: Int, val fingerprint: String
    ) {
        val net: Long get() = Math.subtractExact(closing, opening)
    }
    data class Review(val current: Day, val previous: Day)

    fun review(entries: List<LedgerStore.Entry>, day: LocalDate, today: LocalDate, zone: ZoneId): Review {
        require(!day.isAfter(today)) { "Будущий день закрыть нельзя." }
        return Review(project(entries, day, zone), project(entries, day.minusDays(1), zone))
    }

    private fun project(entries: List<LedgerStore.Entry>, day: LocalDate, zone: ZoneId): Day {
        val report = PeriodReport.build(entries, day, day, zone)
        val digest = MessageDigest.getInstance("SHA-256")
        fun part(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        part("daily-close-v1")
        part(day.toString())
        part(zone.id)
        // Include all financial entries through the reviewed date, in insertion order.
        // Later ordinary activity does not invalidate earlier days; backdating does.
        for (entry in entries) {
            if (PeriodReport.dateOf(entry, zone).isAfter(day)) continue
            part(entry.id); part(entry.clientId); part(entry.type); part(entry.amount.toString())
            part(entry.date); part(entry.reverses)
        }
        val fingerprint = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return Day(day, report.opening, report.closing, report.totals.debts, report.totals.payments,
            report.totals.debtReversals, report.totals.paymentReversals, report.totals.count,
            report.activeCustomers, fingerprint)
    }
}

/** Local review markers, deliberately outside portable financial backups. No names/phones/notes. */
internal class DailyCloseJournal(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("raschet_daily_close", Context.MODE_PRIVATE))
    data class Record(val day: DailyClose.Day, val revision: Int, val savedAt: Long)
    companion object {
        private val lock = Any()
        private const val MAX_DAYS = 3660
        private const val PREFIX = "day:"
    }

    fun dates(): List<LocalDate> = synchronized(lock) {
        prefs.all.keys.filter { it.startsWith(PREFIX) }
            .map { LocalDate.parse(it.removePrefix(PREFIX)) }.sortedDescending()
    }
    fun read(date: LocalDate): Record? = synchronized(lock) {
        prefs.getString(PREFIX + date, null)?.let { raw ->
            val j = JSONObject(raw)
            require(j.getInt("format") == 1 && j.getString("date") == date.toString())
            val day = DailyClose.Day(date, j.getLong("opening"), j.getLong("closing"),
                j.getLong("debts"), j.getLong("payments"), j.getLong("debtReversals"),
                j.getLong("paymentReversals"), j.getInt("operations"), j.getInt("customers"), j.getString("fingerprint"))
            val revision = j.getInt("revision")
            require(revision > 0 && day.fingerprint.matches(Regex("[0-9a-f]{64}")))
            Record(day, revision, j.getLong("savedAt"))
        }
    }

    /** Idempotent repeat; explicit replacement only of the revision the user reviewed. */
    fun save(day: DailyClose.Day, expected: Record?, now: Long): Record = synchronized(lock) {
        val previous = read(day.date)
        if (previous?.day == day) return@synchronized previous
        require(previous == expected) { "Итог уже изменился. Обновите сводку." }
        require(previous != null || dates().size < MAX_DAYS) { "Журнал заполнен; новые итоги не записаны." }
        val record = Record(day, Math.incrementExact(previous?.revision ?: 0), now)
        val json = JSONObject().put("format", 1).put("date", day.date.toString())
            .put("opening", day.opening).put("closing", day.closing).put("debts", day.debts)
            .put("payments", day.payments).put("debtReversals", day.debtReversals)
            .put("paymentReversals", day.paymentReversals).put("operations", day.operations)
            .put("customers", day.customers).put("fingerprint", day.fingerprint)
            .put("revision", record.revision).put("savedAt", now)
        check(prefs.edit().putString(PREFIX + day.date, json.toString()).commit()) { "Не удалось сохранить итог дня." }
        record
    }
}
