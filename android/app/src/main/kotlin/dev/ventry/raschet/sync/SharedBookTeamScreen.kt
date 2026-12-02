package dev.ventry.raschet.sync

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.UUID
import dev.ventry.raschet.sync.SharedBookTeamHttp.Role

/** Stateless Material3 content; no connection or enrollment initiated by composition. */
@Composable
internal fun SharedBookTeamScreen(state:SharedBookTeamViewModel.State,
    onRefresh:()->Unit,onRole:(UUID)->Unit,onCancelInvite:(UUID)->Unit,
    onConfirm:()->Unit,onDismiss:()->Unit,onRetry:()->Unit,modifier:Modifier=Modifier){
    Column(modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
        Text("Команда",style=MaterialTheme.typography.headlineSmall)
        if(state.busy){LinearProgressIndicator(Modifier.fillMaxWidth());Text("Проверяем доступ…")}
        state.error?.let{
            Text(when(it){
                SharedBookTeamHttp.Error.DENIED->"Доступ недоступен. Проверьте подключение устройства."
                SharedBookTeamHttp.Error.CONFLICT->"Данные изменились. Обновите список."
                SharedBookTeamHttp.Error.RETRY->"Ответ не получен. Проверьте сеть."
                SharedBookTeamHttp.Error.TLS->"Не удалось подтвердить защищённое соединение."
                SharedBookTeamHttp.Error.INVALID->"Не удалось проверить ответ сервера."
            },color=MaterialTheme.colorScheme.error)
        }
        if(state.retry!=null){
            Text("Повтор использует ту же операцию. Обновление списка не меняет права.")
            Button(onClick=onRetry,enabled=!state.busy){Text("Повторить запрос")}
        }
        OutlinedButton(onClick=onRefresh,enabled=!state.busy){Text("Обновить")}
        state.overview?.let{data->
            Text("Ваш доступ: ${data.self.role.label}",style=MaterialTheme.typography.titleMedium)
            if(data.self.role!=Role.OWNER){
                Text(if(data.self.role==Role.READER)"Только просмотр общей книги." else "Роль разрешает изменение книги; для записи требуется актуальная проверка доступа.")
                Text("Управление командой доступно владельцу.")
            }
            data.roster?.let{roster->
                LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)){
                    item{Text("Устройства · ${roster.devices.count{!it.revoked}}",style=MaterialTheme.typography.titleMedium)}
                    items(roster.devices,key={it.id.toString()}){device->
                        Card(Modifier.fillMaxWidth()){
                            Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
                                Text(if(device.id==data.self.device)"Это устройство" else "Устройство ${device.id.toString().takeLast(8)}")
                                Text(if(device.revoked)"Доступ отозван" else device.role?.label.orEmpty())
                                if(!device.revoked&&device.role!=null&&device.role!=Role.OWNER){
                                    OutlinedButton(onClick={onRole(device.id)},enabled=!state.busy){
                                        Text(if(device.role==Role.EDITOR)"Сделать наблюдателем" else "Сделать редактором")
                                    }
                                }
                            }
                        }
                    }
                    item{Text("Приглашения",style=MaterialTheme.typography.titleMedium)
                        if(roster.invites.isEmpty())Text("Нет приглашений")}
                    items(roster.invites,key={"invite-"+it.transfer}){invite->
                        Card(Modifier.fillMaxWidth()){
                            Column(Modifier.padding(12.dp)){
                                Text("${invite.role.label} · ${invite.status.label}")
                                Text("Устройство ${invite.device.toString().takeLast(8)}")
                                if(invite.status==SharedBookTeamHttp.InviteStatus.PENDING){
                                    Text("До ${invite.expires.toLocalDateTime().toString().replace('T',' ')} ${invite.expires.offset}")
                                    OutlinedButton(onClick={onCancelInvite(invite.transfer)},enabled=!state.busy){Text("Отменить приглашение")}
                                }
                            }
                        }
                    }
                    item{Text("История прав",style=MaterialTheme.typography.titleMedium)
                        if(data.events.isEmpty())Text("Изменений прав пока нет")}
                    items(data.events,key={"event-"+it.operation}){event->
                        Text("${event.changedAt.toLocalDate()} · ${event.device.toString().takeLast(8)}: ${event.before.label} → ${event.after.label}")
                    }
                }
            }
        }
        state.confirm?.let { action -> AlertDialog(
            onDismissRequest=onDismiss,
            title={Text("Подтвердите действие")},
            text={Text(when(val a=action){
                is SharedBookTeamViewModel.Action.Change->"Устройство ${a.value.device.toString().takeLast(8)}: ${a.value.expected.label} → ${a.value.target.label}. Сервер проверит актуальные права."
                is SharedBookTeamViewModel.Action.Cancel->"Отменить ещё не принятое приглашение?"
            })},
            confirmButton={TextButton(onClick=onConfirm,enabled=!state.busy){Text("Подтвердить")}},
            dismissButton={TextButton(onClick=onDismiss){Text("Назад")}}) }
    }
}
