package dev.ventry.raschet.sync

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ventry.raschet.SharedBookBackgroundCycle
import dev.ventry.raschet.SharedBookSession
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SharedBookControlScreenInstrumentedTest{
    @get:Rule val compose=createComposeRule()
    @Test fun explicitReviewAndConfirmationAndBusyGuard(){
        val state=mutableStateOf(SharedBookControlViewModel.State())
        val sync=mutableStateOf(SharedBookSession.SyncState(result=SharedBookBackgroundCycle.Result.CONFLICT))
        var syncRequests=0
        var approvals=0
        compose.setContent{
            MaterialTheme{
                SharedBookControlScreen(state.value,sync.value,
                    onSync={syncRequests++},onAccess={},
                    onReview={state.value=state.value.copy(preview=SharedBookControlViewModel.Preview(2,3))},
                    onConfirm={approvals++;state.value=SharedBookControlViewModel.State(notice=SharedBookControlViewModel.Notice.MERGED)},
                    onDismiss={state.value=SharedBookControlViewModel.State()})
            }
        }
        compose.onNodeWithText("Обнаружен конфликт").assertExists()
        compose.onNodeWithText("Проверить конфликт").performClick()
        compose.onNodeWithText("Объединить совместимые изменения?").assertExists()
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle{assertEquals(0,approvals)}
        compose.onNodeWithText("Проверить конфликт").performClick()
        compose.onNodeWithText("Объединить",substring=false).performClick()
        compose.onNodeWithText("Книга объединена локально. Для отправки нужна синхронизация.").assertExists()
        compose.runOnIdle{assertEquals(1,approvals);sync.value=SharedBookSession.SyncState(running=true)}
        compose.onNodeWithText("Синхронизировать").assertIsNotEnabled()
        compose.runOnIdle{sync.value=SharedBookSession.SyncState(result=SharedBookBackgroundCycle.Result.UNCHANGED)}
        compose.onNodeWithText("Синхронизировать").assertIsEnabled().performClick()
        compose.runOnIdle{assertEquals(1,syncRequests)}
    }
}
