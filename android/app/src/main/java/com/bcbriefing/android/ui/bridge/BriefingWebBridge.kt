package com.bcbriefing.android.ui.bridge

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.bcbriefing.android.BuildConfig
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import com.bcbriefing.android.data.repository.BriefingRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * PC briefing_ui.html의 fetch("/api/...") 호출을 가로채 Android Google Calendar / Tasks
 * 및 로컬 SharedPreferences(notes, history, settings)로 연결하는 브릿지.
 */
class BriefingWebBridge(
    private val context: Context,
    private val webView: WebView,
    private val scope: CoroutineScope,
    private val repository: BriefingRepository = BriefingRepository(),
    private val onNeedConsent: () -> Unit
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val prefs = context.getSharedPreferences("bc_briefing_web_store", Context.MODE_PRIVATE)

    @JavascriptInterface
    fun request(callbackId: String, path: String, bodyJson: String) {
        scope.launch {
            val (ok, payload) = runCatching {
                handleApiRequest(path, bodyJson)
            }.fold(
                onSuccess = { true to it.toString() },
                onFailure = { e ->
                    false to buildJsonObject {
                        put("error", e.message ?: "요청 처리 실패")
                    }.toString()
                }
            )

            withContext(Dispatchers.Main) {
                val safePayload = JSONObjectQuote(payload)
                webView.evaluateJavascript(
                    "window.__bcResolveBridge && window.__bcResolveBridge('$callbackId', $ok, $safePayload);",
                    null
                )
            }
        }
    }

    private fun JSONObjectQuote(rawJsonString: String): String =
        org.json.JSONObject.quote(rawJsonString)

    private suspend fun requireToken(): String {
        return when (val auth = GoogleAuthManager.requestAccessToken(context)) {
            is AuthTokenResult.Success -> auth.accessToken
            is AuthTokenResult.NeedsConsent -> {
                withContext(Dispatchers.Main) { onNeedConsent() }
                throw IllegalStateException("Google 계정 연결이 필요합니다. 상단 'Google 연결' 버튼을 눌러주세요.")
            }
            is AuthTokenResult.Error -> throw IllegalStateException(auth.message)
        }
    }

    private suspend fun handleApiRequest(path: String, bodyJson: String): JsonObject {
        val body = if (bodyJson.isNotBlank()) {
            runCatching { json.parseToJsonElement(bodyJson).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        } else {
            JsonObject(emptyMap())
        }

        return when {
            path.startsWith("/api/meta") -> buildJsonObject {
                put("config", buildJsonObject {
                    put("calendar_id", prefs.getString("calendar_id", "primary") ?: "primary")
                    put("tasklist_id", prefs.getString("tasklist_id", "@default") ?: "@default")
                    put("gemini_api_key", "")
                    put("app_name", "BC 브리핑")
                    put("app_version", BuildConfig.VERSION_NAME)
                    put("onboarding_dismissed", prefs.getBoolean("onboarding_dismissed", false))
                })
                put("notes", loadJsonArray("notes"))
                put("history", loadJsonArray("history"))
            }

            path.startsWith("/api/tool") -> {
                val server = body["server"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val tool = body["tool"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val input = body["input"]?.jsonObject ?: JsonObject(emptyMap())
                val token = requireToken()
                handleToolCall(token, server, tool, input)
            }

            path == "/api/notes" -> {
                val list = loadJsonArray("notes").toMutableList()
                val newItem = buildJsonObject {
                    body.forEach { (k, v) -> put(k, v) }
                    if (!body.containsKey("id")) put("id", "n_${UUID.randomUUID().toString().take(8)}")
                }
                list.add(0, newItem)
                val arr = JsonArray(list)
                saveJsonArray("notes", arr)
                buildJsonObject {
                    put("ok", true)
                    put("item", newItem)
                    put("notes", arr)
                }
            }

            path == "/api/notes/update" -> {
                val nid = body["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val patch = body["patch"]?.jsonObject ?: JsonObject(emptyMap())
                val updated = loadJsonArray("notes").map { el ->
                    val obj = el.jsonObject
                    if (obj["id"]?.jsonPrimitive?.contentOrNull == nid) {
                        buildJsonObject {
                            obj.forEach { (k, v) -> put(k, v) }
                            patch.forEach { (k, v) -> put(k, v) }
                        }
                    } else obj
                }
                val arr = JsonArray(updated)
                saveJsonArray("notes", arr)
                buildJsonObject { put("ok", true); put("notes", arr) }
            }

            path == "/api/notes/remove" -> {
                val nid = body["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val filtered = loadJsonArray("notes").filter {
                    it.jsonObject["id"]?.jsonPrimitive?.contentOrNull != nid
                }
                val arr = JsonArray(filtered)
                saveJsonArray("notes", arr)
                buildJsonObject { put("ok", true); put("notes", arr) }
            }

            path == "/api/history" -> {
                val list = loadJsonArray("history").toMutableList()
                list.add(0, body)
                val arr = JsonArray(list.take(200))
                saveJsonArray("history", arr)
                buildJsonObject { put("ok", true); put("history", arr) }
            }

            path == "/api/settings" -> {
                prefs.edit().apply {
                    body["calendar_id"]?.jsonPrimitive?.contentOrNull?.let { putString("calendar_id", it) }
                    body["tasklist_id"]?.jsonPrimitive?.contentOrNull?.let { putString("tasklist_id", it) }
                    body["onboarding_dismissed"]?.jsonPrimitive?.booleanOrNull?.let { putBoolean("onboarding_dismissed", it) }
                }.apply()
                buildJsonObject { put("ok", true) }
            }

            path == "/api/auth/google" -> {
                withContext(Dispatchers.Main) { onNeedConsent() }
                buildJsonObject { put("ok", true) }
            }

            else -> buildJsonObject { put("ok", true) }
        }
    }

    private suspend fun handleToolCall(
        token: String,
        server: String,
        tool: String,
        input: JsonObject
    ): JsonObject {
        val calId = input["calendarId"]?.jsonPrimitive?.contentOrNull
            ?: prefs.getString("calendar_id", "primary")
            ?: "primary"
        val taskListId = prefs.getString("tasklist_id", "@default") ?: "@default"

        return when (server) {
            "Google Calendar" -> when (tool) {
                "list_events" -> {
                    val events = repository.calendarApi.listEventsRawJson(
                        accessToken = token,
                        calendarId = calId,
                        timeMinIso = input["timeMin"]?.jsonPrimitive?.contentOrNull
                            ?: input["startTime"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        timeMaxIso = input["timeMax"]?.jsonPrimitive?.contentOrNull
                            ?: input["endTime"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        maxResults = input["pageSize"]?.jsonPrimitive?.intOrNull ?: 250
                    )
                    buildJsonObject { put("events", events) }
                }
                "create_event" -> {
                    val rec = input["recurrence"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                    repository.calendarApi.createEventFromBridgeInput(
                        accessToken = token,
                        calendarId = calId,
                        summary = input["summary"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        description = input["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        startTime = input["startTime"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        endTime = input["endTime"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        allDay = input["allDay"]?.jsonPrimitive?.booleanOrNull == true,
                        recurrence = rec,
                        overrideReminders = input["overrideReminders"]?.jsonArray
                    )
                }
                "update_event" -> {
                    repository.calendarApi.patchEventFromBridgeInput(
                        accessToken = token,
                        calendarId = calId,
                        eventId = input["eventId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        summary = input["summary"]?.jsonPrimitive?.contentOrNull,
                        description = input["description"]?.jsonPrimitive?.contentOrNull,
                        startTime = input["startTime"]?.jsonPrimitive?.contentOrNull,
                        endTime = input["endTime"]?.jsonPrimitive?.contentOrNull,
                        allDay = input["allDay"]?.jsonPrimitive?.booleanOrNull == true
                    )
                }
                "delete_event" -> {
                    repository.calendarApi.deleteEvent(
                        accessToken = token,
                        eventId = input["eventId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        calendarId = calId
                    )
                    buildJsonObject { put("ok", true) }
                }
                else -> buildJsonObject { put("ok", true) }
            }

            "Google Tasks" -> when (tool) {
                "find-tasks" -> {
                    val items = repository.tasksApi.listOpenTasks(token, taskListId)
                    val arr = buildJsonArray {
                        items.forEach { t ->
                            add(buildJsonObject {
                                put("id", t.id)
                                put("content", t.title)
                                put("description", t.notes.orEmpty())
                                put("priority", "p4")
                                put("addedAt", t.updated.orEmpty())
                                put("checked", false)
                            })
                        }
                    }
                    buildJsonObject { put("tasks", arr) }
                }
                "add-tasks" -> {
                    val created = buildJsonArray {
                        input["tasks"]?.jsonArray?.forEach { el ->
                            val t = el.jsonObject
                            val res = repository.tasksApi.insertTask(
                                accessToken = token,
                                title = t["content"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                notes = t["description"]?.jsonPrimitive?.contentOrNull,
                                tasklistId = taskListId
                            )
                            add(buildJsonObject { put("id", res.id); put("title", res.title) })
                        }
                    }
                    buildJsonObject { put("tasks", created) }
                }
                "update-tasks" -> {
                    input["tasks"]?.jsonArray?.forEach { el ->
                        val t = el.jsonObject
                        repository.tasksApi.patchTask(
                            accessToken = token,
                            taskId = t["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            title = t["content"]?.jsonPrimitive?.contentOrNull,
                            notes = t["description"]?.jsonPrimitive?.contentOrNull,
                            tasklistId = taskListId
                        )
                    }
                    buildJsonObject { put("ok", true) }
                }
                "complete-tasks" -> {
                    input["ids"]?.jsonArray?.forEach { idEl ->
                        repository.tasksApi.patchTask(
                            accessToken = token,
                            taskId = idEl.jsonPrimitive.content,
                            completed = true,
                            tasklistId = taskListId
                        )
                    }
                    buildJsonObject { put("ok", true) }
                }
                "uncomplete-tasks" -> {
                    input["ids"]?.jsonArray?.forEach { idEl ->
                        repository.tasksApi.patchTask(
                            accessToken = token,
                            taskId = idEl.jsonPrimitive.content,
                            completed = false,
                            tasklistId = taskListId
                        )
                    }
                    buildJsonObject { put("ok", true) }
                }
                "delete-tasks" -> {
                    input["ids"]?.jsonArray?.forEach { idEl ->
                        repository.tasksApi.deleteTask(
                            accessToken = token,
                            taskId = idEl.jsonPrimitive.content,
                            tasklistId = taskListId
                        )
                    }
                    buildJsonObject { put("ok", true) }
                }
                else -> buildJsonObject { put("ok", true) }
            }

            else -> buildJsonObject { put("ok", true) }
        }
    }

    private fun loadJsonArray(key: String): JsonArray {
        val raw = prefs.getString(key, null) ?: return JsonArray(emptyList())
        return runCatching { json.parseToJsonElement(raw).jsonArray }.getOrElse { JsonArray(emptyList()) }
    }

    private fun saveJsonArray(key: String, arr: JsonArray) {
        prefs.edit().putString(key, arr.toString()).apply()
    }
}
