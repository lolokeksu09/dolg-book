package dev.ventry.raschet

import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Descriptive, device-only metrics. The statement remains the authority for paid balances.
 * FIFO matching below only attributes receipt dates to fully settled entries; it never writes money.
 */
internal object ClientIntelligence {
    data class Profile(
        val debts30Days: Int,
        val settledSample: Int,
        val averageDays: Long?,
        val timelyPromises: Int,
        val evaluatedPromises: Int,
        val suggestedLimit: Long?,
        val overdue: Boolean
    ) {
        val timelyPercent: Int? get() = if (evaluatedPromises == 0) null
            else (100L * timelyPromises / evaluatedPromises).toInt()
    }

    fun analyze(
        ownInInsertionOrder: List<LedgerStore.Entry>,
        canceled: Set<String>,
        remaining: Map<String, Long>,
        promises: List<PromiseHistory.Status>,
        today: LocalDate,
        zone: ZoneId,
        overdue: Boolean
    ): Profile {
        val active = ownInInsertionOrder.filter { it.id !in canceled }
        val debts = active.filter { it.type == "debt" }
        val receipts = active.filter { it.type == "payment" }
        val first = today.minusDays(29)
        val count30 = debts.count { PeriodReport.dateOf(it, zone) in first..today }
        var paymentIndex = 0
        var available = receipts.firstOrNull()?.amount ?: 0L
        val durations = mutableListOf<Long>()
        val settledAmounts = mutableListOf<Long>()
        // Allocate in the same insertion order as BookDays. Do not sort by receipt date.
        for (debt in debts) {
            val debtDate = PeriodReport.dateOf(debt, zone)
            var left = debt.amount
            var last = debtDate
            var datesValid = !debtDate.isAfter(today)
            while (left > 0L && paymentIndex < receipts.size) {
                val receiptDate = PeriodReport.dateOf(receipts[paymentIndex], zone)
                val applied = minOf(left, available)
                if (applied > 0L) {
                    if (receiptDate.isBefore(debtDate) || receiptDate.isAfter(today)) datesValid = false
                    if (receiptDate.isAfter(last)) last = receiptDate
                }
                left -= applied
                available -= applied
                if (available == 0L) {
                    paymentIndex++
                    available = receipts.getOrNull(paymentIndex)?.amount ?: 0L
                }
            }
            if (left == 0L && remaining[debt.id] == 0L && datesValid) {
                durations += ChronoUnit.DAYS.between(debtDate, last)
                settledAmounts += debt.amount
            }
        }
        val timely = promises.count { it == PromiseHistory.Status.TIMELY }
        val evaluated = promises.count { it == PromiseHistory.Status.TIMELY ||
            it == PromiseHistory.Status.LATE || it == PromiseHistory.Status.MISSED }
        // Conservative historical reference, not a risk prediction or an applied credit limit.
        val suggested = if (!overdue && settledAmounts.size >= 3)
            settledAmounts.sorted()[(settledAmounts.size - 1) / 2] else null
        return Profile(count30, durations.size,
            if (durations.isEmpty()) null else durations.sum() / durations.size,
            timely, evaluated, suggested, overdue)
    }
}
