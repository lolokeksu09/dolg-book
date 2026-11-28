package dev.ventry.raschet.bridge

import dev.ventry.raschet.domain.AnalyticsProjection
import dev.ventry.raschet.domain.CollectionProjection
import java.time.LocalDate

/** Decodes sparse Rust analytics; directory-only owners have no historical movement. */
internal object NativeAnalytics {
    const val HEADER = 17
    const val CUSTOMER = 18
    const val DAY = 10

    private val none = NativeLedger.NONE
    private val emptyMovement = AnalyticsProjection.Movement(0, 0, 0, 0, 0, 0, 0, 0)
    private val emptyEffective = AnalyticsProjection.Effective(0, 0, 0, 0, null)

    fun size(ownerCount: Int, reference: AnalyticsProjection.Snapshot): Int =
        HEADER + ownerCount * CUSTOMER + (reference.daily.size + reference.focusedDaily.size) * DAY

    fun decode(raw: LongArray, owners: Map<String, Int>, directory: Collection<String>,
               range: AnalyticsProjection.Range, today: LocalDate,
               statuses: Map<String, CollectionProjection.Status>): AnalyticsProjection.Snapshot {
        fun date(value: Long) = value.takeUnless { it == none }?.let(LocalDate::ofEpochDay)
        fun movement(offset: Int) = AnalyticsProjection.Movement(
            raw[offset], raw[offset + 1], raw[offset + 2], raw[offset + 3],
            Math.toIntExact(raw[offset + 4]), Math.toIntExact(raw[offset + 5]),
            Math.toIntExact(raw[offset + 6]), Math.toIntExact(raw[offset + 7]))
        fun effective(offset: Int) = AnalyticsProjection.Effective(
            raw[offset], raw[offset + 1], Math.toIntExact(raw[offset + 2]),
            Math.toIntExact(raw[offset + 3]), raw[offset + 4].takeUnless { it == none })
        val dailyCount = Math.toIntExact(raw[15])
        val focusCount = Math.toIntExact(raw[16])
        check(dailyCount >= 0 && focusCount >= 0 &&
            raw.size == HEADER + owners.size * CUSTOMER + (dailyCount + focusCount) * DAY)
        val ids = LinkedHashSet<String>().apply { addAll(directory); addAll(owners.keys) }
        val customers = ids.map { id ->
            val status = statuses[id] ?: CollectionProjection.EMPTY
            val current = AnalyticsProjection.Current(status.balance, status.overdue, status.upcoming)
            val index = owners[id]
            if (index == null) {
                AnalyticsProjection.Customer(id, current, 0, 0, emptyMovement, emptyEffective, null, null, null)
            } else {
                val at = HEADER + index * CUSTOMER
                AnalyticsProjection.Customer(id, current, raw[at], raw[at + 1],
                    movement(at + 2), effective(at + 10), date(raw[at + 15]), date(raw[at + 16]), date(raw[at + 17]))
            }
        }
        fun days(start: Int, count: Int) = List(count) { index ->
            val at = start + index * DAY
            AnalyticsProjection.Day(LocalDate.ofEpochDay(raw[at]), movement(at + 1), raw[at + 9])
        }
        val dailyStart = HEADER + owners.size * CUSTOMER
        fun sum(selector: (AnalyticsProjection.Customer) -> Long): Long =
            customers.fold(0L) { total, customer -> Math.addExact(total, selector(customer)) }
        return AnalyticsProjection.Snapshot(range, today,
            AnalyticsProjection.Current(sum { it.current.balance }, sum { it.current.overdue }, sum { it.current.upcoming }),
            customers.count { it.current.balance > 0L }, customers.count { it.current.overdue > 0L },
            raw[0], raw[1], customers.count { it.opening > 0L }, customers.count { it.closing > 0L },
            movement(2), effective(10), customers.count { it.movement.count > 0 },
            customers.count { it.effective.debtCount > 0 },
            customers.count { it.firstDebtAsOfEnd?.let { value -> !value.isBefore(range.from) } == true },
            customers.count { it.opening > 0L && it.closing == 0L },
            customers, days(dailyStart, dailyCount), days(dailyStart + dailyCount * DAY, focusCount))
    }
}
