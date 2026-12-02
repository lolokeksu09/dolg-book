package dev.ventry.raschet

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PeriodClosePanel(entries: List<LedgerStore.Entry>, today: LocalDate,
    export: (LocalDate, LocalDate) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var monthly by rememberSaveable { mutableStateOf(false) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    val selection = remember(monthly, offset, today) {
        PeriodClose.select(if (monthly) PeriodClose.Kind.MONTH else PeriodClose.Kind.WEEK, offset, today)
    }
    var comparison by remember(entries, selection) { mutableStateOf<PeriodClose.Comparison?>(null) }
    var error by remember(entries, selection) { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(expanded, entries, selection, attempt) {
        if (!expanded) return@LaunchedEffect
        try {
            comparison = withContext(Dispatchers.Default) {
                PeriodClose.compare(entries, selection, ZoneId.systemDefault())
            }
            error = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
    }
    Column(Modifier.fillMaxWidth().background(ledgerPanel, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("period-close-toggle")) {
            Text(if (expanded) "Скрыть итоги периода" else "Итоги недели и месяца")
        }
        if (expanded) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { monthly = false; offset = 0 }, enabled = monthly,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Неделя") }
                OutlinedButton(onClick = { monthly = true; offset = 0 }, enabled = !monthly,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Месяц") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { offset++ }, enabled = offset < 1200,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("‹ Раньше") }
                TextButton(onClick = { offset = 0 }, enabled = offset > 0,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Текущий") }
                TextButton(onClick = { offset-- }, enabled = offset > 0,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Позже ›") }
            }
            val result = comparison
            if (result == null) {
                if (error) {
                    Text("Не удалось построить сводку.", color = ledgerAlert)
                    OutlinedButton(onClick = { error = false; attempt++ }) { Text("Повторить") }
                } else CircularProgressIndicator()
            } else {
                PeriodCloseSummary("Выбранный период", result.current)
                HorizontalDivider(color = ledgerBorder)
                PeriodCloseSummary("Предыдущий сопоставимый период", result.previous)
                if (selection.current.days != selection.previous.days) {
                    Text("Разное число дней: " + selection.current.days + " и " + selection.previous.days +
                        ". Предыдущий месяц короче. Сравнение абсолютных сумм.", color = ledgerMuted, fontSize = 12.sp)
                }
                HorizontalDivider(color = ledgerBorder)
                Text("Разница с предыдущим периодом", color = ledgerText, fontWeight = FontWeight.Medium)
                PeriodCloseValue("Долги", result.current.totals.debts - result.previous.totals.debts)
                PeriodCloseValue("Оплаты", result.current.totals.payments - result.previous.totals.payments)
                PeriodCloseValue("Изменение задолженности", result.current.totals.net() - result.previous.totals.net())
                OutlinedButton(onClick = { export(selection.current.from, selection.current.to) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("period-close-export-current")) {
                    Text("Экспорт выбранного периода CSV")
                }
                OutlinedButton(onClick = { export(selection.previous.from, selection.previous.to) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("period-close-export-previous")) {
                    Text("Экспорт предыдущего периода CSV")
                }
                Text("Периоды рассчитаны по текущей книге, а не по сохранённым отметкам закрытия. CSV строится из актуальных записей при сохранении. Отмены отражаются по дате отмены. Это движение задолженности, не кассовый оборот.",
                    color = ledgerMuted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PeriodCloseSummary(title: String, report: PeriodReport) {
    Text(title, color = ledgerText, fontWeight = FontWeight.Medium)
    Text(ledgerLongDate.format(report.from) + " — " + ledgerLongDate.format(report.to),
        color = ledgerMuted, fontSize = 12.sp)
    PeriodCloseValue("На начало", report.opening)
    PeriodCloseValue("Выдано в долг", report.totals.debts)
    PeriodCloseValue("Получено оплат", report.totals.payments)
    PeriodCloseValue("Отменено долгов", report.totals.debtReversals)
    PeriodCloseValue("Отменено оплат", report.totals.paymentReversals)
    PeriodCloseValue("Изменение задолженности", report.totals.net())
    LedgerTotal("На конец", report.closing)
    Text("Операций: " + report.totals.count + " · клиентов: " + report.activeCustomers,
        color = ledgerMuted, fontSize = 12.sp)
}

@Composable
private fun PeriodCloseValue(label: String, amount: Long) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, modifier = Modifier.weight(1f), color = ledgerMuted, fontSize = 13.sp)
        Text(ledgerMoney(amount), color = ledgerText, fontWeight = FontWeight.Medium)
    }
}
