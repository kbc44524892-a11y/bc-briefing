package com.bcbriefing.android.ui.briefing

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import com.bcbriefing.android.data.repository.BriefingRepository
import com.bcbriefing.android.data.repository.QuickAddResult
import com.bcbriefing.android.domain.compat.BriefingCompatCodec
import com.bcbriefing.android.domain.compat.BriefingEvent
import com.bcbriefing.android.domain.compat.BriefingTask
import com.bcbriefing.android.domain.compat.EventCheckState
import com.bcbriefing.android.update.AppUpdateManager
import com.bcbriefing.android.update.UpdateReleaseInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BriefingUiState(
    val isLoading: Boolean = false,
    val isSignedIn: Boolean = false,
    val consentIntent: PendingIntent? = null,
    val searchQuery: String = "",
    val overdue: List<BriefingEvent> = emptyList(),
    val today: List<BriefingEvent> = emptyList(),
    val near7: List<BriefingEvent> = emptyList(),
    val soon30: List<BriefingEvent> = emptyList(),
    val tasks: List<BriefingTask> = emptyList(),
    val message: String? = null,
    val error: String? = null,
    val availableUpdate: UpdateReleaseInfo? = null,
    val isUpdating: Boolean = false,
    val updateProgress: Int? = null
)

class BriefingViewModel(
    private val repository: BriefingRepository = BriefingRepository()
) : ViewModel() {

    private val _uiState = MutableStateFlow(BriefingUiState())
    val uiState: StateFlow<BriefingUiState> = _uiState.asStateFlow()

    private var allEvents: List<BriefingEvent> = emptyList()
    private var allTasks: List<BriefingTask> = emptyList()
    private var currentToken: String? = null

    fun connectAndLoad(context: Context, forceRefreshToken: Boolean = false) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            when (val auth = GoogleAuthManager.requestAccessToken(context, forceRefreshToken)) {
                is AuthTokenResult.Success -> {
                    currentToken = auth.accessToken
                    _uiState.update { it.copy(isSignedIn = true, consentIntent = null) }
                    reloadData()
                }
                is AuthTokenResult.NeedsConsent -> {
                    _uiState.update { it.copy(isLoading = false, consentIntent = auth.pendingIntent) }
                }
                is AuthTokenResult.Error -> {
                    _uiState.update { it.copy(isLoading = false, error = auth.message) }
                }
            }
        }
    }

    fun onConsentResult(context: Context, data: Intent?) {
        viewModelScope.launch {
            when (val auth = GoogleAuthManager.extractTokenFromIntent(context, data)) {
                is AuthTokenResult.Success -> {
                    currentToken = auth.accessToken
                    _uiState.update { it.copy(isSignedIn = true, consentIntent = null, error = null) }
                    reloadData()
                }
                is AuthTokenResult.Error -> {
                    _uiState.update { it.copy(consentIntent = null, error = auth.message) }
                }
                is AuthTokenResult.NeedsConsent -> Unit
            }
        }
    }

    fun clearConsentIntent() {
        _uiState.update { it.copy(consentIntent = null) }
    }

    fun checkAppUpdate() {
        viewModelScope.launch {
            runCatching { AppUpdateManager.checkForUpdate() }
                .onSuccess { release ->
                    if (release != null) {
                        _uiState.update { it.copy(availableUpdate = release) }
                    }
                }
        }
    }

    fun startAppUpdate(context: Context) {
        val release = _uiState.value.availableUpdate ?: return
        if (_uiState.value.isUpdating) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdating = true, updateProgress = 0, error = null) }
            runCatching {
                val apkFile = AppUpdateManager.downloadApk(
                    context = context,
                    apkUrl = release.apkUrl,
                    fileName = release.assetName
                ) { pct ->
                    _uiState.update { it.copy(updateProgress = pct) }
                }
                val launched = AppUpdateManager.installApk(context, apkFile)
                if (!launched) {
                    _uiState.update {
                        it.copy(message = "알 수 없는 앱 설치 권한을 허용한 뒤 다시 업데이트 버튼을 눌러주세요.")
                    }
                }
            }.onFailure { e ->
                _uiState.update { it.copy(error = "업데이트 실패: ${e.message ?: "알 수 없는 오류"}") }
            }
            _uiState.update { it.copy(isUpdating = false, updateProgress = null) }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        publishFiltered()
    }

    fun quickAdd(rawText: String) {
        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.quickAdd(token, rawText) }
                .onSuccess { res ->
                    val msg = when (res) {
                        is QuickAddResult.AddedEvent -> "캘린더 등록: ${res.summary}"
                        is QuickAddResult.AddedTask -> "할 일 등록: ${res.title}"
                    }
                    _uiState.update { it.copy(message = msg, error = null) }
                    reloadData()
                }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun toggleEventDone(event: BriefingEvent) {
        val token = currentToken ?: return
        val willDone = event.state != EventCheckState.DONE
        viewModelScope.launch {
            runCatching { repository.toggleEventDone(token, event, willDone) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun toggleEventStar(event: BriefingEvent) {
        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.toggleEventStar(token, event, !event.starred) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun addEventMemo(event: BriefingEvent, memoText: String) {
        val token = currentToken ?: return
        if (memoText.isBlank()) return
        viewModelScope.launch {
            runCatching { repository.appendEventMemo(token, event, memoText) }
                .onSuccess {
                    _uiState.update { it.copy(message = "메모를 저장했습니다.") }
                    reloadData()
                }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun deleteEvent(event: BriefingEvent, deleteEntireSeries: Boolean) {
        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.deleteEvent(token, event, deleteEntireSeries) }
                .onSuccess {
                    val msg = if (deleteEntireSeries) "반복 일정 전체를 삭제했습니다." else "일정을 삭제했습니다."
                    _uiState.update { it.copy(message = msg) }
                    reloadData()
                }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun completeTask(task: BriefingTask) {
        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.completeTask(token, task) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun toggleTaskStar(task: BriefingTask) {
        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.toggleTaskStar(token, task, !task.starred) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun addTaskMemo(task: BriefingTask, memoText: String) {
        val token = currentToken ?: return
        if (memoText.isBlank()) return
        viewModelScope.launch {
            runCatching { repository.appendTaskMemo(token, task, memoText) }
                .onSuccess {
                    _uiState.update { it.copy(message = "메모를 저장했습니다.") }
                    reloadData()
                }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun deleteTask(task: BriefingTask) {
        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.deleteTask(token, task) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    private suspend fun reloadData() {
        val token = currentToken ?: return
        _uiState.update { it.copy(isLoading = true, error = null) }
        runCatching { repository.fetchBriefing(token) }
            .onSuccess { snap ->
                allEvents = snap.events
                allTasks = snap.tasks
                publishFiltered()
            }
            .onFailure { e ->
                _uiState.update { it.copy(isLoading = false, error = "동기화 실패: ${e.message}") }
            }
    }

    private fun publishFiltered() {
        val words = _uiState.value.searchQuery.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }

        val evs = if (words.isEmpty()) {
            allEvents
        } else {
            allEvents.filter { e ->
                val hay = "${e.title} ${e.date} ${e.timed.orEmpty()} ${e.description}".lowercase()
                words.all { it in hay }
            }
        }

        val tks = if (words.isEmpty()) {
            allTasks
        } else {
            allTasks.filter { t ->
                val hay = "${t.title} ${t.description} 할 일".lowercase()
                words.all { it in hay }
            }
        }

        _uiState.update {
            it.copy(
                isLoading = false,
                overdue = BriefingCompatCodec.sortDisplayEvents(evs.filter { e -> e.dd < 0 && e.state == EventCheckState.OPEN }),
                today = BriefingCompatCodec.sortDisplayEvents(evs.filter { e -> e.dd == 0L }),
                near7 = BriefingCompatCodec.sortDisplayEvents(evs.filter { e -> e.dd in 1L..7L }),
                soon30 = BriefingCompatCodec.sortDisplayEvents(evs.filter { e -> e.dd in 8L..30L }),
                tasks = BriefingCompatCodec.sortDisplayTasks(tks)
            )
        }
    }
}
