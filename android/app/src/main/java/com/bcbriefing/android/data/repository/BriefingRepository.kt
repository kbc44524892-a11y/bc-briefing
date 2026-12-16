package com.bcbriefing.android.data.repository

import com.bcbriefing.android.data.api.CalendarEventDto
import com.bcbriefing.android.data.api.GoogleCalendarApi
import com.bcbriefing.android.data.api.GoogleTaskDto
import com.bcbriefing.android.data.api.GoogleTasksApi
import com.bcbriefing.android.domain.compat.BriefingCompatCodec
import com.bcbriefing.android.domain.compat.BriefingEvent
import com.bcbriefing.android.domain.compat.BriefingTask
import com.bcbriefing.android.domain.parser.KoreanDateParser
import com.bcbriefing.android.domain.parser.ParsedSchedule
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate

data class BriefingSnapshot(
    val events: List<BriefingEvent>,
    val tasks: List<BriefingTask>
)

sealed interface QuickAddResult {
    data class AddedEvent(val summary: String, val date: LocalDate) : QuickAddResult
    data class AddedTask(val title: String) : QuickAddResult
}

class BriefingRepository(
    private val calendarApi: GoogleCalendarApi = GoogleCalendarApi(),
    private val tasksApi: GoogleTasksApi = GoogleTasksApi()
) {

    suspend fun fetchBriefing(
        accessToken: String,
        today: LocalDate = LocalDate.now()
    ): BriefingSnapshot = coroutineScope {
        val timeMin = "${today.minusDays(30)}T00:00:00+09:00"
        val timeMax = "${today.plusDays(60)}T23:59:59+09:00"

        val evDeferred = async { calendarApi.listEvents(accessToken, timeMinIso = timeMin, timeMaxIso = timeMax) }
        val tkDeferred = async { tasksApi.listOpenTasks(accessToken) }

        val rawEvents = evDeferred.await()
        val rawTasks = tkDeferred.await()

        val mappedEvents = rawEvents.mapNotNull { mapEvent(it, today) }
        val filteredEvents = BriefingCompatCodec.filterFutureRecurring(mappedEvents)
        val mappedTasks = BriefingCompatCodec.sortDisplayTasks(rawTasks.map(::mapTask))

        BriefingSnapshot(events = filteredEvents, tasks = mappedTasks)
    }

    /**
     * 위젯(음성/빠른 텍스트) 및 앱 상단 입력창 공용 즉시 등록.
     * - 날짜가 있거나 수동 지정 날짜가 있으면 Google Calendar 등록
     * - 날짜가 없으면 Google Tasks 등록
     */
    suspend fun quickAdd(
        accessToken: String,
        rawText: String,
        manualDateOverride: LocalDate? = null,
        forceTask: Boolean = false,
        sourceLabel: String = "안드로이드 빠른 입력",
        today: LocalDate = LocalDate.now()
    ): QuickAddResult {
        val trimmed = rawText.trim()
        require(trimmed.isNotEmpty()) { "입력 내용이 비어 있습니다." }

        val parsed: ParsedSchedule = KoreanDateParser.parseWhen(trimmed, today)
        val effectiveDate = if (forceTask) null else (manualDateOverride ?: parsed.date)

        return if (effectiveDate != null) {
            val adjusted = if (manualDateOverride != null && manualDateOverride != parsed.date) {
                parsed.copy(date = manualDateOverride, title = trimmed)
            } else {
                parsed.copy(date = effectiveDate)
            }
            val payload = BriefingCompatCodec.buildCalendarPayload(
                parsed = adjusted,
                rawInput = trimmed,
                today = today,
                sourceLabel = sourceLabel
            )
            calendarApi.createEvent(accessToken, payload)
            QuickAddResult.AddedEvent(payload.summary, payload.date)
        } else {
            tasksApi.insertTask(accessToken, title = trimmed)
            QuickAddResult.AddedTask(trimmed)
        }
    }

    suspend fun toggleEventDone(accessToken: String, event: BriefingEvent, willDone: Boolean) {
        val nextSummary = BriefingCompatCodec.toggleEventDone(event.rawSummary, willDone)
        calendarApi.patchEvent(accessToken, eventId = event.id, summary = nextSummary)
    }

    suspend fun toggleEventStar(accessToken: String, event: BriefingEvent, willStar: Boolean) {
        val nextSummary = BriefingCompatCodec.toggleEventStar(event.rawSummary, willStar)
        calendarApi.patchEvent(accessToken, eventId = event.id, summary = nextSummary)
    }

    suspend fun appendEventMemo(accessToken: String, event: BriefingEvent, memoText: String, today: LocalDate = LocalDate.now()) {
        val nextDesc = BriefingCompatCodec.appendMemo(event.description, memoText, today)
        calendarApi.patchEvent(accessToken, eventId = event.id, description = nextDesc)
    }

    suspend fun deleteEvent(accessToken: String, event: BriefingEvent, deleteEntireSeries: Boolean) {
        val targetId = BriefingCompatCodec.resolveDeleteEventId(event, deleteEntireSeries)
        calendarApi.deleteEvent(accessToken, eventId = targetId)
    }

    suspend fun completeTask(accessToken: String, task: BriefingTask) {
        tasksApi.patchTask(accessToken, taskId = task.id, completed = true)
    }

    suspend fun toggleTaskStar(accessToken: String, task: BriefingTask, willStar: Boolean) {
        val nextTitle = BriefingCompatCodec.toggleTaskStar(task.rawTitle, willStar)
        tasksApi.patchTask(accessToken, taskId = task.id, title = nextTitle)
    }

    suspend fun appendTaskMemo(accessToken: String, task: BriefingTask, memoText: String, today: LocalDate = LocalDate.now()) {
        val nextNotes = BriefingCompatCodec.appendMemo(task.description, memoText, today)
        tasksApi.patchTask(accessToken, taskId = task.id, notes = nextNotes)
    }

    suspend fun deleteTask(accessToken: String, task: BriefingTask) {
        tasksApi.deleteTask(accessToken, taskId = task.id)
    }

    private fun mapEvent(dto: CalendarEventDto, today: LocalDate): BriefingEvent? {
        val startRaw = dto.start?.date ?: dto.start?.dateTime ?: return null
        if (startRaw.length < 10) return null
        val date = runCatching { LocalDate.parse(startRaw.substring(0, 10)) }.getOrNull() ?: return null
        val timed = dto.start?.dateTime?.takeIf { it.length >= 16 }?.substring(11, 16)
        val endTimed = dto.end?.dateTime?.takeIf { it.length >= 16 }?.substring(11, 16)
        val decoded = BriefingCompatCodec.decodeEventTitle(dto.summary)

        return BriefingEvent(
            id = dto.id,
            recurringEventId = dto.recurringEventId,
            date = date,
            timed = timed,
            endTimed = endTimed,
            title = decoded.displayTitle,
            rawSummary = dto.summary.orEmpty(),
            description = dto.description.orEmpty(),
            state = decoded.state,
            starred = decoded.starred,
            dd = BriefingCompatCodec.daysBetween(today, date)
        )
    }

    private fun mapTask(dto: GoogleTaskDto): BriefingTask {
        val raw = dto.title
        val starred = raw.startsWith("★")
        val clean = raw.removePrefix("★").trimStart()
        return BriefingTask(
            id = dto.id,
            title = clean,
            rawTitle = raw,
            description = dto.notes.orEmpty(),
            starred = starred,
            updatedAt = dto.updated.orEmpty()
        )
    }
}
