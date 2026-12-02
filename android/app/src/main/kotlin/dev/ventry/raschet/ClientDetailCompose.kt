package dev.ventry.raschet

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ventry.raschet.presentation.BookScreenData
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.function.Consumer
import java.util.function.IntConsumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private val bg = Color(LedgerTheme.BG)
private val panel = Color(LedgerTheme.PANEL)
private val ink = Color(LedgerTheme.TEXT)
private val dim = Color(LedgerTheme.MUTED)
private val green = Color(LedgerTheme.ACCENT)
private val amber = Color(LedgerTheme.ALERT)
private val red = Color(LedgerTheme.RED)
private val line = Color(LedgerTheme.BORDER)
private val dateFormat = DateTimeFormatter.ofPattern("dd.MM.yy", Locale("ru", "RU"))
private fun rubles(cents: Long) = String.format(Locale("ru", "RU"), "%,.2f ₽", cents / 100.0).replace('\u00a0', ' ')

internal data class DetailNotice(val text: String, val color: Color)
internal data class DetailEntry(
    val entry: LedgerStore.Entry, val date: LocalDate, val canceled: Boolean, val remaining: Long?
)
internal data class DetailDraft(val kind: String, val caption: String)
internal data class DetailData(
    val status: CollectionsInsights.CustomerStatus,
    val archived: Boolean,
    val notices: List<DetailNotice>,
    val drafts: List<DetailDraft>,
    val rows: List<DetailEntry>,
    val historyCount: Int,
    val intelligence: ClientIntelligence.Profile? = null
)
internal data class DetailActions(
    val back: () -> Unit, val more: (Boolean) -> Unit, val debt: () -> Unit,
    val payment: () -> Unit, val restore: () -> Unit, val filter: () -> Unit,
    val open: (String) -> Unit, val purchase: (LedgerStore.Entry) -> Unit,
    val limit: (Int) -> Unit, val analytics: (() -> Unit)? = null
)

/** Financial projection shares the exact existing statement, promise and allocation rules. */
internal fun detailProjection(
    snapshot: BookScreenData, id: String, filter: String, directory: ClientDirectory,
    drafts: LedgerDrafts, zone: ZoneId
): DetailData? {
    val status = snapshot.statuses.firstOrNull { it.client.id == id } ?: return null
    val all = snapshot.snapshot.entries
    val statement = ClientStatement.build(all, id, zone)
    val amount = status.balance
    val archived = directory.archived(id, amount)
    val notices = mutableListOf<DetailNotice>()
    notices += if (status.overdue > 0) DetailNotice("Просрочено: " + rubles(status.overdue), red)
        else DetailNotice(if (amount == 0L) "Долга нет" else "Нет просрочки", dim)
    if (status.upcoming > 0) notices += DetailNotice(
        "Ближайший срок: " + status.nextDue + " · за 7 дней: " + rubles(status.upcoming), dim
    )
    val limit = directory.debtLimit(id)
    if (limit > 0) notices += DetailNotice("Лимит: " + rubles(limit) + " · " +
        if (amount > limit) "Превышение " + rubles(amount - limit)
        else "Доступно " + rubles(DebtLimits.remaining(limit, amount)),
        if (amount >= limit) amber else dim)
    val plan = snapshot.snapshot.currentFollowUps()[id]
    if (plan != null && plan.amount > 0) {
        val progress = PaymentPromises.calculate(all, id, plan, snapshot.today, zone)
        notices += DetailNotice("Обещано " + rubles(plan.amount) + " до " + dateFormat.format(plan.date), ink)
        if (!progress.valid) notices += DetailNotice("Нужно обновить обещание: исходная операция не найдена.", amber)
        else {
            val caption = if (progress.fulfilled()) {
                if (progress.onTime >= plan.amount) "Выполнено" else "Выполнено после срока"
            } else if (progress.missed) "Срок обещания прошёл" else "Ожидается оплата"
            notices += DetailNotice(caption + " · получено " + rubles(minOf(progress.paid, plan.amount)) +
                " из " + rubles(plan.amount), if (progress.fulfilled()) green else if (progress.missed) amber else dim)
            if (!progress.fulfilled()) notices += DetailNotice("Осталось по обещанию: " + rubles(plan.amount - progress.paid), dim)
        }
        if (plan.note.isNotEmpty()) notices += DetailNotice(plan.note, dim)
    } else if (amount > 0 && plan != null) {
        notices += DetailNotice("Связаться: " + dateFormat.format(plan.date) +
            if (plan.note.isEmpty()) "" else " · " + plan.note,
            if (plan.date.isAfter(snapshot.today)) dim else amber)
    }
    val pending = if (archived) emptyList() else listOf("debt", "payment").mapNotNull { kind ->
        val draft = drafts.get(id, kind) ?: return@mapNotNull null
        if (draft.id in statement.ids || (kind == "payment" && amount <= 0)) null
        else DetailDraft(kind, if (draft.amount.trim().isEmpty()) "Продолжить" else draft.amount + " ₽")
    }
    val rows = statement.select(filter).map { entry ->
        DetailEntry(entry, PeriodReport.dateOf(entry, zone), entry.id in statement.canceled, statement.remaining[entry.id])
    }
    val promiseStatuses = PromiseHistory.project(snapshot.snapshot, snapshot.today, zone)
        .filter { it.record.clientId == id }.map { it.status }
    val intelligence = ClientIntelligence.analyze(all.filter { it.clientId == id },
        statement.canceled, statement.remaining, promiseStatuses, snapshot.today, zone, status.overdue > 0L)
    return DetailData(status, archived, notices.toList(), pending, rows, statement.entries.size, intelligence)
}

object ClientDetailCompose {
    @JvmStatic
    @JvmOverloads
    fun create(owner: ComponentActivity, data: BookScreenData, id: String, filter: String,
        initialLimit: Int, largeText: Boolean, fromCollections: Boolean, onBack: Runnable,
        onMore: Consumer<Boolean>, onDebt: Runnable, onPayment: Runnable, onRestore: Runnable,
        onFilter: Runnable, onOpen: Consumer<String>, onPurchase: Consumer<LedgerStore.Entry>,
        onLimit: IntConsumer, fromBook: Boolean = false, onAnalytics: Runnable? = null): ComposeView {
        val app = owner.applicationContext
        val actions = DetailActions(onBack::run, onMore::accept, onDebt::run, onPayment::run,
            onRestore::run, onFilter::run, onOpen::accept, onPurchase::accept, onLimit::accept,
            onAnalytics?.let { run -> { run.run() } })
        return ComposeView(owner).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setContent {
                LedgerMaterialTheme {
                    var model by remember(data, id, filter) { mutableStateOf<DetailData?>(null) }
                    var missing by remember(data, id, filter) { mutableStateOf(false) }
                    var failed by remember(data, id, filter) { mutableStateOf(false) }
                    var attempt by remember { mutableIntStateOf(0) }
                    LaunchedEffect(data, id, filter, attempt) {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                detailProjection(data, id, filter, ClientDirectory.snapshot(app), LedgerDrafts(app), ZoneId.systemDefault())
                            }
                            coroutineContext.ensureActive()
                            if (result == null) missing = true else model = result
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            coroutineContext.ensureActive()
                            failed = true
                        }
                    }
                    val current = model
                    when {
                        current != null -> ClientDetailContent(current, filter, initialLimit, largeText, fromCollections, actions, fromBook)
                        missing || failed -> Column(Modifier.fillMaxSize().background(bg).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (missing) "Клиент не найден" else "Ошибка чтения клиента", color = ink)
                            if (failed) OutlinedButton(onClick = { failed = false; attempt++ }) { Text("Повторить") }
                            OutlinedButton(onClick = actions.back) { Text("К списку клиентов") }
                        }
                        else -> Box(Modifier.fillMaxSize().background(bg), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ClientDetailContent(model: DetailData, filter: String, initialLimit: Int,
    largeText: Boolean, fromCollections: Boolean, actions: DetailActions, fromBook: Boolean = false) {
    var visibleLimit by remember { mutableIntStateOf(initialLimit) }
    val client = model.status.client
    BoxWithConstraints(Modifier.fillMaxSize().background(bg), contentAlignment = Alignment.TopCenter) {
        val stacked = largeText || LocalDensity.current.fontScale > 1.2f || maxWidth < 340.dp
        LazyColumn(Modifier.widthIn(max = 800.dp).fillMaxSize().testTag("client-detail-list"),
            contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item("context") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(if (fromBook) "←  Книга" else if (fromCollections) "←  Возврат долгов" else "←  Все клиенты",
                        color = green, modifier = Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClick = actions.back).padding(vertical = 12.dp))
                    Text("Ещё действия", color = green, modifier = Modifier.heightIn(min = 48.dp)
                        .clickable { actions.more(model.archived) }.padding(12.dp))
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(48.dp).background(Color(LedgerTheme.ELEVATED), RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center) {
                        Text(client.name.trim().take(1).uppercase(Locale("ru", "RU")), color = green,
                            fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(client.name, color = ink, fontSize = if (largeText) 26.sp else 24.sp,
                            lineHeight = if (largeText) 32.sp else 30.sp, fontWeight = FontWeight.SemiBold)
                        Text(client.phone.ifEmpty { "Телефон не указан" }, color = dim, fontSize = 13.sp)
                    }
                }
            }
            item("balance") {
                Column(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(12.dp)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Остаток долга", color = dim, fontSize = 14.sp)
                    Text(rubles(model.status.balance), color = ink, fontSize = if (largeText) 36.sp else 32.sp, fontWeight = FontWeight.SemiBold,
                        style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum",
                            lineHeight = if (largeText) 44.sp else 40.sp))
                    if (model.notices.isNotEmpty()) HorizontalDivider(color = line.copy(alpha = .5f))
                    model.notices.forEach { Text(it.text, color = it.color, fontSize = if (largeText) 15.sp else 13.sp) }
                }
            }
            item("actions") {
                if (model.archived) {
                    Text("Клиент в архиве. История сохранена.", color = dim)
                    Button(onClick = actions.restore, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Вернуть из архива") }
                } else if (model.status.balance == 0L) {
                    Button(onClick = actions.debt, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("+ Долг") }
                } else if (stacked) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(onClick = actions.payment, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Оплата") }
                        OutlinedButton(onClick = actions.debt, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("+ Долг") }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = actions.debt, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("+ Долг") }
                        Button(onClick = actions.payment, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Оплата") }
                    }
                }
            }
            actions.analytics?.let { open ->
                item("analytics") { LedgerMetric("Статистика клиента", "Долги, оплаты и динамика по периодам", action = open) }
            }
            model.intelligence?.let { profile ->
                item("intelligence") { ClientIntelligencePanel(profile, client.id) }
            }
            items(model.drafts, key = { "draft-" + it.kind }) { draft ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = if (draft.kind == "debt") actions.debt else actions.payment)
                    .padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Черновик " + if (draft.kind == "debt") "долга" else "оплаты", color = ink)
                    Text(draft.caption, color = green)
                }
            }
            item("history-filter") {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = actions.filter)
                    .semantics { contentDescription = "История клиента" }.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("История клиента", color = ink, fontWeight = FontWeight.Bold)
                    Text(filter + " · " + model.rows.size, color = if (filter == ClientStatement.ALL) dim else green)
                }
                HorizontalDivider(color = line)
            }
            if (model.rows.isEmpty()) item("empty-history") {
                Text(if (model.historyCount == 0) "Пока нет операций." else "Нет операций по выбранному фильтру.", color = dim)
            }
            val shown = model.rows.take(visibleLimit)
            itemsIndexed(shown, key = { _, row -> "entry-" + row.entry.id }) { index, row ->
                if (index == 0 || shown[index - 1].date != row.date) {
                    Text(dateFormat.format(row.date), color = dim, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp))
                }
                DetailOperationRow(row, largeText, { actions.open(row.entry.id) }, { actions.purchase(row.entry) })
            }
            if (model.rows.size > visibleLimit) item("more-history") {
                OutlinedButton(onClick = { visibleLimit = minOf(100000, visibleLimit + 80); actions.limit(visibleLimit) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Показать ещё операции") }
            }
        }
    }
}

@Composable
private fun ClientIntelligencePanel(profile: ClientIntelligence.Profile, clientId: String) {
    var expanded by remember(clientId) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("client-intelligence-toggle")) {
            Text(if (expanded) "Скрыть профиль клиента" else "Платёжный профиль")
        }
        if (expanded) {
            Text("Записей долга за 30 дней: " + profile.debts30Days, color = ink)
            val average = profile.averageDays
            Text(if (average == null) "Средний срок погашения: нет данных"
                else "Средний срок погашения: " + average + " дн. · записей: " + profile.settledSample, color = ink)
            val percent = profile.timelyPercent
            Text(if (percent == null) "Обещания: нет оценённых"
                else "В срок: " + profile.timelyPromises + " из " + profile.evaluatedPromises + " · " + percent + "%",
                color = ink)
            HorizontalDivider(color = line)
            val reference = profile.suggestedLimit
            Text(when {
                profile.overdue -> "Ориентир лимита недоступен: есть просрочка"
                reference == null -> "Ориентир лимита: нужно не менее 3 погашенных записей"
                else -> "Исторический ориентир лимита: " + rubles(reference)
            }, color = if (profile.overdue) amber else ink, fontWeight = FontWeight.Medium)
            Text("По действующим записям и завершённым обещаниям. Ориентир — медиана погашенных долгов, не прогноз и не автоматический лимит. Некорректные даты исключены.", color = dim, fontSize = 12.sp)
        }
    }
}

@Composable
internal fun DetailOperationRow(row: DetailEntry, largeText: Boolean, open: () -> Unit, purchase: () -> Unit, clientName: String? = null) {
    val e = row.entry
    val color = if (row.canceled) dim else when (e.type) { "payment" -> green; "reversal" -> amber; else -> ink }
    val kind = when (e.type) { "debt" -> "Долг"; "payment" -> "Оплата"; else -> "Отмена" }
    val marker = when (e.type) { "debt" -> "+"; "payment" -> "−"; else -> "↶ " }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = open)
        .semantics { contentDescription = "Запись · " + rubles(e.amount) }.padding(vertical = 7.dp, horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(
            if (row.canceled) panel else Color(LedgerTheme.ELEVATED), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center) {
            Text(marker.trim(), color = color, fontSize = 20.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (clientName != null) Text(clientName, color = ink, fontWeight = FontWeight.Medium)
            Text(kind + if (row.canceled) " · отменено" else "", color = if (clientName == null) color else dim,
                fontSize = if (clientName == null) 15.sp else 12.sp, fontWeight = FontWeight.Medium)
            if (row.remaining != null && !row.canceled) Text(
                if (row.remaining == 0L) "Погашено" else "Осталось: " + rubles(row.remaining),
                color = if (row.remaining == 0L) dim else amber, fontSize = 12.sp)
            if (e.note.isNotEmpty()) Text(e.note, color = dim, fontSize = 12.sp)
            if (e.due.isNotEmpty()) Text("Вернуть до " + e.due, color = amber, fontSize = 12.sp)
            if (e.purchase != null) Text("Состав покупки · " + e.purchase.items.size + " поз.", color = green,
                modifier = Modifier.heightIn(min = 48.dp).clickable(onClick = purchase).padding(vertical = 10.dp))
        }
        Text(marker + rubles(e.amount), color = color, fontWeight = FontWeight.Medium,
            fontSize = if (largeText) 18.sp else 16.sp,
            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum", lineHeight = 22.sp),
            textDecoration = if (row.canceled) TextDecoration.LineThrough else null)
    }
    HorizontalDivider(color = line)
}
