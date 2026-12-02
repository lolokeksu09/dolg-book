package dev.ventry.raschet

import android.app.DatePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DailyCloseUi(val review: DailyClose.Review, val saved: DailyCloseJournal.Record?, val dates: List<LocalDate>)

@Composable
internal fun DailyClosePanel(entries: List<LedgerStore.Entry>, today: LocalDate) {
    val context = LocalContext.current
    val app = context.applicationContext
    val journal = remember(app) { DailyCloseJournal(app) }
    val scope = rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var dayText by rememberSaveable(today.toString()) { mutableStateOf(today.toString()) }
    val day = LocalDate.parse(dayText)
    var model by remember(entries, day) { mutableStateOf<DailyCloseUi?>(null) }
    var failure by remember(entries, day) { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var shown by rememberSaveable { mutableIntStateOf(7) }
    LaunchedEffect(expanded, entries, day, refresh) {
        if (!expanded) return@LaunchedEffect
        try {
            val loaded = withContext(Dispatchers.IO) {
                DailyCloseUi(DailyClose.review(entries, day, today, ZoneId.systemDefault()), journal.read(day), journal.dates())
            }
            model = loaded
            failure = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { model = null; failure = "Не удалось прочитать итоги дня." }
    }
    Column(Modifier.fillMaxWidth().background(ledgerPanel, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { expanded = !expanded }, enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("daily-close-toggle")) {
            Text(if (expanded) "Скрыть итоги дня" else "Закрытие рабочего дня")
        }
        if (expanded) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { dayText = day.minusDays(1).toString() }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("‹ День") }
                OutlinedButton(onClick = {
                    DatePickerDialog(context, { _, year, month, date ->
                        val chosen = LocalDate.of(year, month + 1, date)
                        if (!chosen.isAfter(today)) dayText = chosen.toString()
                    }, day.year, day.monthValue - 1, day.dayOfMonth).apply {
                        datePicker.maxDate = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }.show()
                }, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(ledgerLongDate.format(day))
                }
                TextButton(onClick = { dayText = day.plusDays(1).toString() }, enabled = !busy && day.isBefore(today),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("День ›") }
            }
            val current = model
            if (current == null) {
                if (failure == null) CircularProgressIndicator()
                else {
                    Text(failure.orEmpty(), color = ledgerAlert)
                    OutlinedButton(onClick = { failure = null; refresh++ }) { Text("Повторить") }
                }
            } else {
                val d = current.review.current
                val old = current.saved
                val confirmed = old?.day == d
                Text(when {
                    confirmed -> "Итог подтверждён · редакция " + old?.revision
                    old != null -> "Книга изменилась — требуется повторное подтверждение"
                    else -> "Итог ещё не подтверждён"
                }, color = if (confirmed) ledgerAccent else ledgerAlert, fontWeight = FontWeight.Medium)
                DailyCloseValue("Долги за день", d.debts)
                DailyCloseValue("Получено оплат", d.payments)
                DailyCloseValue("Отменено долгов", d.debtReversals)
                DailyCloseValue("Отменено оплат", d.paymentReversals)
                HorizontalDivider(color = ledgerBorder)
                DailyCloseValue("Остаток на начало", d.opening)
                DailyCloseValue("Изменение задолженности", d.net)
                LedgerTotal("Остаток на конец", d.closing)
                Text("Операций: " + d.operations + " · клиентов: " + d.customers, color = ledgerMuted, fontSize = 12.sp)
                HorizontalDivider(color = ledgerBorder)
                Text("К предыдущему дню", color = ledgerText, fontWeight = FontWeight.Medium)
                DailyCloseValue("Разница по долгам", d.debts - current.review.previous.debts)
                DailyCloseValue("Разница по оплатам", d.payments - current.review.previous.payments)
                if (old != null && !confirmed) {
                    Text("Сохранённый итог не совпадает с текущими данными. Повторное подтверждение заменит итог этой даты новой редакцией.",
                        color = ledgerAlert, fontSize = 12.sp)
                }
                Button(onClick = {
                    busy = true
                    failure = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                // Read the actual committed book again; reject a stale displayed review.
                                val fresh = LedgerStore(app).use { book ->
                                    DailyClose.review(book.readSnapshot().entries, day, LocalDate.now(), ZoneId.systemDefault()).current
                                }
                                require(fresh == d) { "Книга изменилась. Откройте отчёт заново." }
                                journal.save(d, old, System.currentTimeMillis())
                            }
                            refresh++
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (e: Exception) { failure = e.message ?: "Не удалось сохранить итог." }
                        finally { busy = false }
                    }
                }, enabled = !busy && !confirmed, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("daily-close-confirm")) {
                    Text(if (busy) "Сохранение…" else if (confirmed) "Итог сохранён" else if (old == null) "Подтвердить итог дня" else "Подтвердить новую редакцию")
                }
                failure?.let { Text(it, color = ledgerAlert, fontSize = 12.sp) }
                Text("Подтверждение не блокирует книгу и не является кассовым закрытием. Журнал локальный: не входит в резервную копию и не переносится на другой телефон. После восстановления книги старые отметки могут не совпадать.",
                    color = ledgerMuted, fontSize = 12.sp)
                HorizontalDivider(color = ledgerBorder)
                Text("Журнал подтверждений", color = ledgerText, fontWeight = FontWeight.Medium)
                if (current.dates.isEmpty()) Text("Пока нет сохранённых итогов.", color = ledgerMuted)
                current.dates.take(shown).forEach { savedDay ->
                    TextButton(onClick = { dayText = savedDay.toString() }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(ledgerLongDate.format(savedDay) + if (savedDay == day) " · открыто" else " · открыть")
                    }
                }
                if (current.dates.size > shown) TextButton(onClick = { shown += 14 }) { Text("Показать ещё") }
            }
        }
    }
}

@Composable
private fun DailyCloseValue(label: String, amount: Long) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, modifier = Modifier.weight(1f), color = ledgerMuted, fontSize = 13.sp)
        Text(ledgerMoney(amount), color = ledgerText, fontWeight = FontWeight.Medium)
    }
}
