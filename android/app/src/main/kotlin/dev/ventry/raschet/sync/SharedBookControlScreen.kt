package dev.ventry.raschet.sync

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ventry.raschet.SharedBookSession
import dev.ventry.raschet.SharedBookBackgroundCycle

/** Host must own both ViewModels using the same enrolled session. */
@Composable
internal fun SharedBookControlRoute(control:SharedBookControlViewModel,team:SharedBookTeamViewModel,
    modifier:Modifier=Modifier){
    val state by control.state.collectAsState()
    val sync by control.syncState.collectAsState()
    val teamState by team.state.collectAsState()
    var showTeam by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize()){
        Row(Modifier.padding(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            TextButton(onClick={showTeam=false},enabled=showTeam&&!teamState.busy){Text("Общая книга")}
            TextButton(onClick={showTeam=true;team.refresh()},enabled=!showTeam&&!state.busy&&!sync.running){Text("Команда")}
        }
        if(showTeam)SharedBookTeamScreen(teamState,team::refresh,team::request,team::requestCancel,
            team::confirm,team::dismiss,team::retry,Modifier.weight(1f).fillMaxWidth())
        else SharedBookControlScreen(state,sync,control::sync,control::refreshAccess,control::reviewConflict,
            control::confirmConflict,control::dismissConflict,Modifier.weight(1f).fillMaxWidth())
    }
}
@Composable
internal fun SharedBookControlScreen(state:SharedBookControlViewModel.State,sync:SharedBookSession.SyncState,
    onSync:()->Unit,onAccess:()->Unit,onReview:()->Unit,onConfirm:()->Unit,onDismiss:()->Unit,
    modifier:Modifier=Modifier){
    val busy=state.busy||sync.running
    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)){
        Text("Общая книга",style=MaterialTheme.typography.headlineSmall)
        Text("Изменения хранятся на устройстве до подтверждения сервера.")
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(if(sync.running)"Синхронизация…" else when(sync.result){
            null->"Синхронизация ещё не выполнялась в этой сессии"
            SharedBookBackgroundCycle.Result.UNCHANGED->"Книга без новых изменений"
            SharedBookBackgroundCycle.Result.UPLOADED->"Изменения отправлены"
            SharedBookBackgroundCycle.Result.DOWNLOADED->"Изменения получены"
            SharedBookBackgroundCycle.Result.RETRY->"Нет ответа сервера. Повторите позже."
            SharedBookBackgroundCycle.Result.CONFLICT->"Обнаружен конфликт"
            SharedBookBackgroundCycle.Result.ACCESS_DENIED->"Доступ недоступен"
            SharedBookBackgroundCycle.Result.KEY_UNAVAILABLE->"Ключ недоступен"
            SharedBookBackgroundCycle.Result.EPOCH_CHANGED->"Требуется обновление ключа"
            SharedBookBackgroundCycle.Result.INVALID_RESPONSE->"Ответ не прошёл проверку"
            SharedBookBackgroundCycle.Result.NEEDS_REVIEW->"Требуется проверка. Локальные данные сохранены."
            SharedBookBackgroundCycle.Result.NOT_ENROLLED->"Устройство не подключено"
            SharedBookBackgroundCycle.Result.DISABLED->"Синхронизация отключена"
            SharedBookBackgroundCycle.Result.STOPPED->"Синхронизация остановлена"
            SharedBookBackgroundCycle.Result.LICENSE_PAUSED->"Проверьте лицензию. Отправка приостановлена; локальные изменения сохранены."
        },style=MaterialTheme.typography.titleMedium)
        Button(onClick=onSync,enabled=!busy&&state.preview==null,modifier=Modifier.fillMaxWidth()){Text("Синхронизировать")}
        OutlinedButton(onClick=onAccess,enabled=!busy&&state.preview==null,modifier=Modifier.fillMaxWidth()){Text("Проверить права доступа")}
        state.role?.let{Text("Последняя проверенная роль: ${it.label}. Право записи временное.")}
        state.notice?.let{Text(when(it){
            SharedBookControlViewModel.Notice.ACCESS_CHECKED->"Права проверены сервером."
            SharedBookControlViewModel.Notice.ACCESS_DENIED->"Доступ не подтверждён."
            SharedBookControlViewModel.Notice.RETRY->"Повторите при доступной сети."
            SharedBookControlViewModel.Notice.INVALID->"Не удалось проверить результат."
            SharedBookControlViewModel.Notice.CONFLICT_MANUAL->"Изменения несовместимы. Нужен ручной разбор."
            SharedBookControlViewModel.Notice.CONFLICT_UNAVAILABLE->"Данные изменились или конфликт недоступен. Проверьте заново."
            SharedBookControlViewModel.Notice.MERGED->"Книга объединена локально. Для отправки нужна синхронизация."
        })}
        OutlinedButton(onClick=onReview,enabled=!busy&&state.preview==null,modifier=Modifier.fillMaxWidth()){
            Text("Проверить конфликт")
        }
        state.preview?.let{preview->
            AlertDialog(onDismissRequest=onDismiss,title={Text("Объединить совместимые изменения?")},
                text={Text("Клиентов: ${preview.clients}. Операций: ${preview.operations}. Перед изменением создаётся защищённая копия. Результат ещё нужно отправить на сервер.")},
                confirmButton={TextButton(onClick=onConfirm,enabled=!busy){Text("Объединить")}},
                dismissButton={TextButton(onClick=onDismiss){Text("Отмена")}})
        }
    }
}
