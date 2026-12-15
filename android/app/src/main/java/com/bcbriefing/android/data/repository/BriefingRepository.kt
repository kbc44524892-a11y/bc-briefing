package com.bcbriefing.android.data.repository

import com.bcbriefing.android.data.api.GoogleCalendarApi
import com.bcbriefing.android.data.api.GoogleTasksApi
import com.bcbriefing.android.domain.compat.BriefingCompatCodec
import com.bcbriefing.android.domain.parser.KoreanDateParser
import com.bcbriefing.android.domain.parser.ParsedSchedule
import java.time.LocalDate

sealed interface QuickAddResult {
    data class AddedEvent(val summary: String, val date: LocalDate) : QuickAddResult
    data class AddedTask(val title: String) : QuickAddResult
}

class BriefingRepository(
    val calendarApi: GoogleCalendarApi = GoogleCalendarApi(),
    val tasksApi: GoogleTasksApi = GoogleTasksApi()
) {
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
}
