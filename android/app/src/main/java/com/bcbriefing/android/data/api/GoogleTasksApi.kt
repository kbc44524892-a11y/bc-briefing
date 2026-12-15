package com.bcbriefing.android.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder

@Serializable
data class GoogleTaskDto(
    val id: String = "",
    val title: String = "",
    val notes: String? = null,
    val status: String = "needsAction",
    val updated: String? = null
)

@Serializable
data class GoogleTasksListDto(
    val items: List<GoogleTaskDto> = emptyList()
)

class GoogleTasksApi(
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun listOpenTasks(
        accessToken: String,
        tasklistId: String = "@default"
    ): List<GoogleTaskDto> = withContext(Dispatchers.IO) {
        val encList = URLEncoder.encode(tasklistId, "UTF-8")
        val url = "https://tasks.googleapis.com/tasks/v1/lists/$encList/tasks"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("showCompleted", "false")
            .addQueryParameter("showHidden", "false")
            .addQueryParameter("maxResults", "100")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Tasks list 실패 (${resp.code}): $bodyStr")
            json.decodeFromString(GoogleTasksListDto.serializer(), bodyStr)
                .items
                .filter { it.status != "completed" }
        }
    }

    suspend fun insertTask(
        accessToken: String,
        title: String,
        notes: String? = null,
        tasklistId: String = "@default"
    ): GoogleTaskDto = withContext(Dispatchers.IO) {
        val encList = URLEncoder.encode(tasklistId, "UTF-8")
        val url = "https://tasks.googleapis.com/tasks/v1/lists/$encList/tasks"

        val bodyJson = buildJsonObject {
            put("title", title)
            if (!notes.isNullOrBlank()) put("notes", notes)
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(bodyJson.toString().toRequestBody(mediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Tasks insert 실패 (${resp.code}): $bodyStr")
            json.decodeFromString(GoogleTaskDto.serializer(), bodyStr)
        }
    }

    suspend fun patchTask(
        accessToken: String,
        taskId: String,
        title: String? = null,
        notes: String? = null,
        completed: Boolean? = null,
        tasklistId: String = "@default"
    ): GoogleTaskDto = withContext(Dispatchers.IO) {
        val encList = URLEncoder.encode(tasklistId, "UTF-8")
        val encTask = URLEncoder.encode(taskId, "UTF-8")
        val url = "https://tasks.googleapis.com/tasks/v1/lists/$encList/tasks/$encTask"

        val bodyJson = buildJsonObject {
            if (title != null) put("title", title)
            if (notes != null) put("notes", notes)
            if (completed == true) {
                put("status", "completed")
            } else if (completed == false) {
                put("status", "needsAction")
                put("completed", JsonNull)
            }
        }

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .patch(bodyJson.toString().toRequestBody(mediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Tasks patch 실패 (${resp.code}): $bodyStr")
            json.decodeFromString(GoogleTaskDto.serializer(), bodyStr)
        }
    }

    suspend fun deleteTask(
        accessToken: String,
        taskId: String,
        tasklistId: String = "@default"
    ) = withContext(Dispatchers.IO) {
        val encList = URLEncoder.encode(tasklistId, "UTF-8")
        val encTask = URLEncoder.encode(taskId, "UTF-8")
        val url = "https://tasks.googleapis.com/tasks/v1/lists/$encList/tasks/$encTask"

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .delete()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) {
                val bodyStr = resp.body?.string().orEmpty()
                throw IOException("Tasks delete 실패 (${resp.code}): $bodyStr")
            }
        }
    }
}
