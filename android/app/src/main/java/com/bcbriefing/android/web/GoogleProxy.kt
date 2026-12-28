package com.bcbriefing.android.web

import android.content.Context
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 화면이 부탁한 요청에 로그인 정보를 붙여 구글 일정·할 일 주소로만 보낸다. */
object GoogleProxy {
    class Failure(val code: String, message: String) : Exception(message)
    class Reply(val status: Int, val body: String)

    private val json = "application/json; charset=utf-8".toMediaType()
    private val methods = setOf("GET", "POST", "PATCH", "DELETE")

    // 다른 주소로 넘겨 보내는 응답은 따라가지 않는다(로그인 정보 보호).
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    internal fun allowed(raw: String): HttpUrl? {
        val url = raw.toHttpUrlOrNull() ?: return null
        val ok = url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && when (url.host) {
            "www.googleapis.com" -> url.encodedPath.startsWith("/calendar/v3/calendars/")
            "tasks.googleapis.com" -> url.encodedPath.startsWith("/tasks/v1/")
            else -> false
        }
        return url.takeIf { ok }
    }

    suspend fun call(context: Context, method: String, rawUrl: String, body: String?): Reply {
        val url = allowed(rawUrl) ?: throw Failure("error", "허용되지 않은 주소입니다.")
        if (method !in methods) throw Failure("error", "허용되지 않은 요청입니다.")
        val first = send(method, url, body, token(context, false))
        if (first.status != 401) return first
        GoogleAuthManager.clearToken(context)
        return send(method, url, body, token(context, true))
    }

    private suspend fun token(context: Context, force: Boolean): String =
        when (val r = GoogleAuthManager.requestAccessToken(context, force)) {
            is AuthTokenResult.Success -> r.accessToken
            is AuthTokenResult.NeedsConsent ->
                throw Failure("auth", "구글 계정 연결이 필요합니다. 앱의 ⚙ 설정에서 [구글 계정 연결]을 눌러 주세요.")
            is AuthTokenResult.Error -> throw Failure("network", "구글 로그인을 확인하지 못했습니다. ${r.message}")
        }

    private suspend fun send(method: String, url: HttpUrl, body: String?, token: String): Reply =
        withContext(Dispatchers.IO) {
            val payload = when {
                method == "POST" || method == "PATCH" -> (body ?: "{}").toRequestBody(json)
                else -> null
            }
            val request = Request.Builder().url(url).header("Authorization", "Bearer $token").method(method, payload).build()
            try {
                client.newCall(request).execute().use { Reply(it.code, it.body?.string().orEmpty()) }
            } catch (e: IOException) {
                throw Failure("network", "구글에 연결하지 못했습니다. 인터넷 연결을 확인해 주세요.")
            }
        }
}
