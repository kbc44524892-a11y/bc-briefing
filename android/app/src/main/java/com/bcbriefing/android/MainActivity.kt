package com.bcbriefing.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bcbriefing.android.ui.briefing.BriefingScreen
import com.bcbriefing.android.ui.briefing.BriefingViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                val context = LocalContext.current
                val vm: BriefingViewModel = viewModel()
                val state by vm.uiState.collectAsState()

                val consentLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    vm.onConsentResult(context, result.data)
                }

                LaunchedEffect(Unit) {
                    vm.connectAndLoad(context)
                    vm.checkAppUpdate()
                }

                LaunchedEffect(state.consentIntent) {
                    state.consentIntent?.let { pending ->
                        consentLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                        vm.clearConsentIntent()
                    }
                }

                BriefingScreen(
                    state = state,
                    onConnectGoogle = { vm.connectAndLoad(context, forceRefreshToken = true) },
                    onSearchChange = vm::updateSearchQuery,
                    onQuickAdd = vm::quickAdd,
                    onToggleEventDone = vm::toggleEventDone,
                    onToggleEventStar = vm::toggleEventStar,
                    onAddEventMemo = vm::addEventMemo,
                    onDeleteEvent = vm::deleteEvent,
                    onCompleteTask = vm::completeTask,
                    onToggleTaskStar = vm::toggleTaskStar,
                    onAddTaskMemo = vm::addTaskMemo,
                    onDeleteTask = vm::deleteTask,
                    onStartUpdate = { vm.startAppUpdate(context) }
                )
            }
        }
    }
}
