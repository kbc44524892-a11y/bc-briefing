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
import com.bcbriefing.android.domain.parser.KoreanDateParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

data class BriefingUiState(
    val isLoading: Boolean = false,
    val isSignedIn: Boolean = false,
    val isDemoMode: Boolean = false,
    val consentIntent: PendingIntent? = null,
    val searchQuery: String = "",
    val overdue: List<BriefingEvent> = emptyList(),
    val today: List<BriefingEvent> = emptyList(),
    val near7: List<BriefingEvent> = emptyList(),
    val soon30: List<BriefingEvent> = emptyList(),
    val tasks: List<BriefingTask> = emptyList(),
    val message: String? = null,
    val error: String? = null
)

class BriefingViewModel(
    private val repository: BriefingRepository = BriefingRepository()
) : ViewModel() {

    private val _uiState = MutableStateFlow(BriefingUiState())
    val uiState: StateFlow<BriefingUiState> = _uiState.asStateFlow()

    private var allEvents: List<BriefingEvent> = emptyList()
    private var allTasks: List<BriefingTask> = emptyList()
    private var currentToken: String? = null
    private var demoNextId: Int = 1

    /**
     * 앱 최초 실행 시 기존 로그인 세션만 조용히 복원한다.
     * 미로그인 상태에서는 동의창이나 오류를 강제로 띄우지 않고 첫 화면(로그인 / 데모 모드 선택)을 유지한다.
     */
    fun trySilentSignIn(context: Context) {
        viewModelScope.launch {
            val cached = GoogleAuthManager.getCachedToken(context)
            if (!cached.isNullOrBlank()) {
                currentToken = cached
                _uiState.update {
                    it.copy(isSignedIn = true, isDemoMode = false, consentIntent = null, error = null)
                }
                reloadData()
                return@launch
            }
            when (val auth = GoogleAuthManager.requestAccessToken(context, forceRefresh = false)) {
                is AuthTokenResult.Success -> {
                    currentToken = auth.accessToken
                    _uiState.update {
                        it.copy(isSignedIn = true, isDemoMode = false, consentIntent = null, error = null)
                    }
                    reloadData()
                }
                is AuthTokenResult.NeedsConsent,
                is AuthTokenResult.Error -> {
                    _uiState.update { it.copy(isLoading = false, consentIntent = null) }
                }
            }
        }
    }

    fun connectGoogle(context: Context) {
        initAndLoad(context, forceRefreshToken = true)
    }

    fun refresh(context: Context) {
        if (_uiState.value.isDemoMode) {
            publishFiltered()
            return
        }
        initAndLoad(context, forceRefreshToken = !_uiState.value.isSignedIn)
    }

    fun enterDemoMode(today: LocalDate = LocalDate.now()) {
        currentToken = null
        demoNextId = 1
        allEvents = buildDemoEvents(today)
        allTasks = buildDemoTasks(today)
        _uiState.update {
            it.copy(
                isLoading = false,
                isSignedIn = false,
                isDemoMode = true,
                consentIntent = null,
                searchQuery = "",
                message = null,
                error = null
            )
        }
        publishFiltered()
    }

    fun initAndLoad(context: Context, forceRefreshToken: Boolean = false) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(isLoading = true, isDemoMode = false, error = null, message = null)
            }
            when (val auth = GoogleAuthManager.requestAccessToken(context, forceRefreshToken)) {
                is AuthTokenResult.Success -> {
                    currentToken = auth.accessToken
                    _uiState.update {
                        it.copy(isSignedIn = true, isDemoMode = false, consentIntent = null)
                    }
                    reloadData()
                }
                is AuthTokenResult.NeedsConsent -> {
                    _uiState.update {
                        it.copy(isLoading = false, isSignedIn = false, consentIntent = auth.pendingIntent)
                    }
                }
                is AuthTokenResult.Error -> {
                    _uiState.update {
                        it.copy(isLoading = false, isSignedIn = false, error = auth.message)
                    }
                }
            }
        }
    }

    fun onConsentResult(context: Context, data: Intent?) {
        viewModelScope.launch {
            when (val auth = GoogleAuthManager.extractTokenFromIntent(context, data)) {
                is AuthTokenResult.Success -> {
                    currentToken = auth.accessToken
                    _uiState.update {
                        it.copy(isSignedIn = true, isDemoMode = false, consentIntent = null, error = null)
                    }
                    reloadData()
                }
                is AuthTokenResult.Error -> {
                    _uiState.update {
                        it.copy(isLoading = false, isSignedIn = false, consentIntent = null, error = auth.message)
                    }
                }
                is AuthTokenResult.NeedsConsent -> Unit
            }
        }
    }

    fun clearConsentIntent() {
        _uiState.update { it.copy(consentIntent = null) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        publishFiltered()
    }

    fun quickAdd(rawText: String) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return

        if (_uiState.value.isDemoMode) {
            quickAddDemo(trimmed)
            return
        }

        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.quickAdd(token, trimmed, sourceLabel = "안드로이드 브리핑") }
                .onSuccess { res ->
                    val msg = when (res) {
                        is QuickAddResult.AddedEvent -> "✓ 캘린더 등록: ${res.summary}"
                        is QuickAddResult.AddedTask -> "✓ 할 일 등록: ${res.title}"
                    }
                    _uiState.update { it.copy(message = msg, error = null) }
                    reloadData()
                }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun toggleEventDone(event: BriefingEvent) {
        val willDone = event.state != EventCheckState.DONE
        if (_uiState.value.isDemoMode) {
            val nextSummary = BriefingCompatCodec.toggleEventDone(event.rawSummary, willDone)
            val decoded = BriefingCompatCodec.decodeEventTitle(nextSummary)
            allEvents = allEvents.map {
                if (it.id == event.id) {
                    it.copy(
                        rawSummary = nextSummary,
                        title = decoded.displayTitle,
                        state = decoded.state,
                        starred = decoded.starred
                    )
                } else it
            }
            publishFiltered()
            return
        }

        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.toggleEventDone(token, event, willDone) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun toggleEventStar(event: BriefingEvent) {
        if (_uiState.value.isDemoMode) {
            val nextSummary = BriefingCompatCodec.toggleEventStar(event.rawSummary, !event.starred)
            val decoded = BriefingCompatCodec.decodeEventTitle(nextSummary)
            allEvents = allEvents.map {
                if (it.id == event.id) {
                    it.copy(
                        rawSummary = nextSummary,
                        title = decoded.displayTitle,
                        state = decoded.state,
                        starred = decoded.starred
                    )
                } else it
            }
            publishFiltered()
            return
        }

        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.toggleEventStar(token, event, !event.starred) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun addEventMemo(event: BriefingEvent, memoText: String) {
        if (memoText.isBlank()) return
        if (_uiState.value.isDemoMode) {
            val nextDesc = BriefingCompatCodec.appendMemo(event.description, memoText, LocalDate.now())
            allEvents = allEvents.map {
                if (it.id == event.id) it.copy(description = nextDesc) else it
            }
            _uiState.update { it.copy(message = "메모를 저장했습니다.", error = null) }
            publishFiltered()
            return
        }

        val token = currentToken ?: return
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
        if (_uiState.value.isDemoMode) {
            allEvents = allEvents.filterNot { it.id == event.id }
            _uiState.update { it.copy(message = "일정을 삭제했습니다.", error = null) }
            publishFiltered()
            return
        }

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
        if (_uiState.value.isDemoMode) {
            allTasks = allTasks.filterNot { it.id == task.id }
            _uiState.update { it.copy(message = "할 일을 완료했습니다.", error = null) }
            publishFiltered()
            return
        }

        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.completeTask(token, task) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun toggleTaskStar(task: BriefingTask) {
        if (_uiState.value.isDemoMode) {
            val nextTitle = BriefingCompatCodec.toggleTaskStar(task.rawTitle, !task.starred)
            val clean = nextTitle.removePrefix("★").trimStart()
            allTasks = allTasks.map {
                if (it.id == task.id) {
                    it.copy(rawTitle = nextTitle, title = clean, starred = !task.starred)
                } else it
            }
            publishFiltered()
            return
        }

        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.toggleTaskStar(token, task, !task.starred) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    fun addTaskMemo(task: BriefingTask, memoText: String) {
        if (memoText.isBlank()) return
        if (_uiState.value.isDemoMode) {
            val nextNotes = BriefingCompatCodec.appendMemo(task.description, memoText, LocalDate.now())
            allTasks = allTasks.map {
                if (it.id == task.id) it.copy(description = nextNotes) else it
            }
            _uiState.update { it.copy(message = "메모를 저장했습니다.", error = null) }
            publishFiltered()
            return
        }

        val token = currentToken ?: return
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
        if (_uiState.value.isDemoMode) {
            allTasks = allTasks.filterNot { it.id == task.id }
            _uiState.update { it.copy(message = "할 일을 삭제했습니다.", error = null) }
            publishFiltered()
            return
        }

        val token = currentToken ?: return
        viewModelScope.launch {
            runCatching { repository.deleteTask(token, task) }
                .onSuccess { reloadData() }
                .onFailure { e -> _uiState.update { it.copy(error = e.message) } }
        }
    }

    private fun quickAddDemo(trimmed: String, today: LocalDate = LocalDate.now()) {
        val parsed = KoreanDateParser.parseWhen(trimmed, today)
        if (parsed.date != null) {
            val payload = BriefingCompatCodec.buildCalendarPayload(
                parsed = parsed,
                rawInput = trimmed,
                today = today,
                sourceLabel = "데모 빠른 입력"
            )
            val decoded = BriefingCompatCodec.decodeEventTitle(payload.summary)
            val newEvent = BriefingEvent(
                id = "demo_ev_${demoNextId++}",
                recurringEventId = null,
                date = payload.date,
                timed = payload.time,
                endTimed = null,
                title = decoded.displayTitle,
                rawSummary = payload.summary,
                description = payload.description,
                state = decoded.state,
                starred = decoded.starred,
                dd = BriefingCompatCodec.daysBetween(today, payload.date)
            )
            allEvents = allEvents + newEvent
            _uiState.update { it.copy(message = "✓ 일정 등록(데모): ${decoded.displayTitle}", error = null) }
        } else {
            val newTask = BriefingTask(
                id = "demo_tk_${demoNextId++}",
                title = trimmed,
                rawTitle = trimmed,
                description = "",
                starred = false,
                updatedAt = today.toString()
            )
            allTasks = listOf(newTask) + allTasks
            _uiState.update { it.copy(message = "✓ 할 일 등록(데모): $trimmed", error = null) }
        }
        publishFiltered()
    }

    private fun buildDemoEvents(today: LocalDate): List<BriefingEvent> = listOf(
        demoEvent(
            id = "demo_overdue_1",
            date = today.minusDays(2),
            today = today,
            timed = null,
            rawSummary = "[ ] 독서 모임 일정 확인",
            description = ""
        ),
        demoEvent(
            id = "demo_today_1",
            date = today,
            today = today,
            timed = "10:00",
            rawSummary = "[ ] ★ 주간 일정 점검 회의",
            description = ""
        ),
        demoEvent(
            id = "demo_today_2",
            date = today,
            today = today,
            timed = "15:00",
            rawSummary = "[ ] 자료 정리 및 제출",
            description = ""
        ),
        demoEvent(
            id = "demo_near7_1",
            date = today.plusDays(3),
            today = today,
            timed = "09:30",
            rawSummary = "[ ] 건강검진 예약 확인",
            description = ""
        ),
        demoEvent(
            id = "demo_soon30_1",
            date = today.plusDays(14),
            today = today,
            timed = null,
            rawSummary = "[ ] 연간 계획 초안 검토",
            description = ""
        )
    )

    private fun demoEvent(
        id: String,
        date: LocalDate,
        today: LocalDate,
        timed: String?,
        rawSummary: String,
        description: String
    ): BriefingEvent {
        val decoded = BriefingCompatCodec.decodeEventTitle(rawSummary)
        return BriefingEvent(
            id = id,
            recurringEventId = null,
            date = date,
            timed = timed,
            endTimed = null,
            title = decoded.displayTitle,
            rawSummary = rawSummary,
            description = description,
            state = decoded.state,
            starred = decoded.starred,
            dd = BriefingCompatCodec.daysBetween(today, date)
        )
    }

    private fun buildDemoTasks(today: LocalDate): List<BriefingTask> = listOf(
        BriefingTask(
            id = "demo_task_1",
            title = "장보기 목록 정리",
            rawTitle = "장보기 목록 정리",
            description = "",
            starred = false,
            updatedAt = today.toString()
        ),
        BriefingTask(
            id = "demo_task_2",
            title = "메모 백업 확인",
            rawTitle = "메모 백업 확인",
            description = "",
            starred = false,
            updatedAt = today.toString()
        )
    )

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

        val evs = if (words.isEmpty()) allEvents else allEvents.filter { e ->
            val hay = "${e.title} ${e.date} ${e.timed.orEmpty()} ${e.description}".lowercase()
            words.all { it in hay }
        }

        val tks = if (words.isEmpty()) allTasks else allTasks.filter { t ->
            val hay = "${t.title} ${t.description} 할 일".lowercase()
            words.all { it in hay }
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
