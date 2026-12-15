package com.bcbriefing.android.data.api

import com.bcbriefing.android.domain.compat.CalendarCreatePayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.time.LocalDate

@Serializable
data class CalendarDateTimeDto(
    val date: String? = null,
    val dateTime: String? = null,
    val timeZone: String? = null
)

@Serializable
data class CalendarEventDto(
    val id: String = "",
    val recurringEventId: String? = null,
    val summary: String? = null,
    val description: String? = null,
    val start: CalendarDateTimeDto? = null,
    val end: CalendarDateTimeDto? = null
)

@Serializable
data class CalendarEventsListDto(
    val items: List<CalendarEventDto> = emptyList()
)

class GoogleCalendarApi(
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    /** Raw JSON 반환 (WebView PC UI 브릿지 100% 호환용) */
    suspend fun listEventsRawJson(
        accessToken: String,
        calendarId: String = "primary",
        timeMinIso: String,
        timeMaxIso: String,
        maxResults: Int = 250
    ): JsonArray = withContext(Dispatchers.IO) {
        val encCal = URLEncoder.encode(calendarId, "UTF-8")
        val url = "https://www.googleapis.com/calendar/v3/calendars/$encCal/events"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("singleEvents", "true")
            .addQueryParameter("orderBy", "startTime")
            .addQueryParameter("maxResults", maxResults.toString())
            .addQueryParameter("timeMin", timeMinIso)
            .addQueryParameter("timeMax", timeMaxIso)
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Calendar list 실패 (${resp.code}): $bodyStr")
            json.parseToJsonElement(bodyStr).jsonObject["items"]?.jsonArray ?: JsonArray(emptyList())
        }
    }

    suspend fun createEventFromBridgeInput(
        accessToken: String,
        calendarId: String,
        summary: String,
        description: String,
        startTime: String,
        endTime: String,
        allDay: Boolean,
        recurrence: List<String>,
        overrideReminders: JsonArray?
    ): JsonObject = withContext(Dispatchers.IO) {
        val encCal = URLEncoder.encode(calendarId, "UTF-8")
        val url = "https://www.googleapis.com/calendar/v3/calendars/$encCal/events"

        val bodyJson = buildJsonObject {
            put("summary", summary)
            put("description", description)
            if (allDay) {
                put("start", buildJsonObject { put("date", startTime.take(10)) })
                put("end", buildJsonObject { put("date", endTime.take(10)) })
            } else {
                val st = if ("+" in startTime || "Z" in startTime) startTime else "$startTime+09:00"
                val en = if ("+" in endTime || "Z" in endTime) endTime else "$endTime+09:00"
                put("start", buildJsonObject { put("dateTime", st); put("timeZone", "Asia/Seoul") })
                put("end", buildJsonObject { put("dateTime", en); put("timeZone", "Asia/Seoul") })
            }
            if (recurrence.isNotEmpty()) {
                put("recurrence", buildJsonArray { recurrence.forEach { add(JsonPrimitive(it)) } })
            }
            if (overrideReminders != null && overrideReminders.isNotEmpty()) {
                put("reminders", buildJsonObject {
                    put("useDefault", false)
                    put("overrides", overrideReminders)
                })
            }
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(bodyJson.toString().toRequestBody(mediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Calendar create 실패 (${resp.code}): $bodyStr")
            json.parseToJsonElement(bodyStr).jsonObject
        }
    }

    suspend fun patchEventFromBridgeInput(
        accessToken: String,
        calendarId: String,
        eventId: String,
        summary: String?,
        description: String?,
        startTime: String?,
        endTime: String?,
        allDay: Boolean
    ): JsonObject = withContext(Dispatchers.IO) {
        val encCal = URLEncoder.encode(calendarId, "UTF-8")
        val encId = URLEncoder.encode(eventId, "UTF-8")
        val url = "https://www.googleapis.com/calendar/v3/calendars/$encCal/events/$encId"

        val bodyJson = buildJsonObject {
            if (summary != null) put("summary", summary)
            if (description != null) put("description", description)
            if (startTime != null && endTime != null) {
                if (allDay) {
                    put("start", buildJsonObject { put("date", startTime.take(10)) })
                    put("end", buildJsonObject { put("date", endTime.take(10)) })
                } else {
                    val st = if ("+" in startTime || "Z" in startTime) startTime else "$startTime+09:00"
                    val en = if ("+" in endTime || "Z" in endTime) endTime else "$endTime+09:00"
                    put("start", buildJsonObject { put("dateTime", st); put("timeZone", "Asia/Seoul") })
                    put("end", buildJsonObject { put("dateTime", en); put("timeZone", "Asia/Seoul") })
                }
            }
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .patch(bodyJson.toString().toRequestBody(mediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Calendar patch 실패 (${resp.code}): $bodyStr")
            json.parseToJsonElement(bodyStr).jsonObject
        }
    }

    suspend fun createEvent(
        accessToken: String,
        payload: CalendarCreatePayload,
        calendarId: String = "primary"
    ): CalendarEventDto = withContext(Dispatchers.IO) {
        val encCal = URLEncoder.encode(calendarId, "UTF-8")
        val url = "https://www.googleapis.com/calendar/v3/calendars/$encCal/events"

        val bodyJson = buildJsonObject {
            put("summary", payload.summary)
            put("description", payload.description)

            if (payload.time == null) {
                put("start", buildJsonObject { put("date", payload.date.toString()) })
                put("end", buildJsonObject { put("date", payload.date.plusDays(1).toString()) })
                put("reminders", buildJsonObject {
                    put("useDefault", false)
                    put("overrides", buildJsonArray {
                        add(buildJsonObject { put("method", "popup"); put("minutes", 2340) })
                        add(buildJsonObject { put("method", "popup"); put("minutes", 900) })
                    })
                })
            } else {
                val (h, mi) = payload.time.split(":").map { it.toInt() }
                val endHm = if (h + 1 > 23) "23:59" else "%02d:%02d".format(h + 1, mi)
                put("start", buildJsonObject {
                    put("dateTime", "${payload.date}T${payload.time}:00+09:00")
                    put("timeZone", "Asia/Seoul")
                })
                put("end", buildJsonObject {
                    put("dateTime", "${payload.date}T$endHm:00+09:00")
                    put("timeZone", "Asia/Seoul")
                })
                put("reminders", buildJsonObject {
                    put("useDefault", false)
                    put("overrides", buildJsonArray {
                        add(buildJsonObject { put("method", "popup"); put("minutes", 30) })
                        add(buildJsonObject { put("method", "popup"); put("minutes", 10) })
                    })
                })
            }

            if (payload.recurrence.isNotEmpty()) {
                put("recurrence", buildJsonArray {
                    payload.recurrence.forEach { add(JsonPrimitive(it)) }
                })
            }
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(bodyJson.toString().toRequestBody(mediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Calendar create 실패 (${resp.code}): $bodyStr")
            json.decodeFromString(CalendarEventDto.serializer(), bodyStr)
        }
    }

    suspend fun deleteEvent(
        accessToken: String,
        eventId: String,
        calendarId: String = "primary"
    ) = withContext(Dispatchers.IO) {
        val encCal = URLEncoder.encode(calendarId, "UTF-8")
        val encId = URLEncoder.encode(eventId, "UTF-8")
        val url = "https://www.googleapis.com/calendar/v3/calendars/$encCal/events/$encId"

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .delete()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404 && resp.code != 410) {
                val bodyStr = resp.body?.string().orEmpty()
                throw IOException("Calendar delete 실패 (${resp.code}): $bodyStr")
            }
        }
    }
}
