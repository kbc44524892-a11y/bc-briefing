package com.bcbriefing.android.web

import android.content.Context
import com.bcbriefing.android.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 인터넷에 올려 둔 화면을 받아 폰에 보관한다.
 * 인터넷이 안 되거나 받은 화면이 이상하면 보관본, 그것도 없으면 앱에 들어 있는 기본 화면을 쓴다.
 */
object PageStore {
    const val ORIGIN = "https://kbc44524892-a11y.github.io"
    const val URL = "$ORIGIN/bc-briefing/app/"

    /** 이 앱 틀이 화면에 제공하는 기능의 번호. WebShell에 명령을 더할 때 올린다. */
    const val SHELL_VERSION = 1

    private const val MAX_BYTES = 3 * 1024 * 1024
    private val mutex = Mutex()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 앱을 새로 설치하면 이전 앱이 받아 둔 화면은 쓰지 않도록 파일 이름에 앱 번호를 넣는다. */
    private fun file(context: Context) = File(context.filesDir, "page-${BuildConfig.VERSION_CODE}.html")

    fun bundled(context: Context): String =
        context.assets.open("page.html").bufferedReader().use { it.readText() }

    fun current(context: Context): String =
        runCatching { file(context).readText() }.getOrNull()?.takeIf(::isUsable) ?: bundled(context)

    fun discard(context: Context) {
        file(context).delete()
    }

    /** 새 화면을 받아 보관한다. 지금 쓰는 것과 달라졌으면 true. */
    suspend fun refresh(context: Context): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val request = Request.Builder().url(URL).header("Cache-Control", "no-cache").build()
                val html = client.newCall(request).execute().use { resp ->
                    val body = resp.body
                    if (!resp.isSuccessful || body == null || resp.request.url.toString() != URL) return@use null
                    if (body.contentLength() > MAX_BYTES) return@use null
                    body.string()
                }
                if (html == null || !isUsable(html) || html == current(context)) return@runCatching false
                val tmp = File(context.filesDir, "page.tmp")
                tmp.writeText(html)
                tmp.renameTo(file(context))
            }.getOrDefault(false)
        }
    }

    private val minShell = Regex("""<meta name="bc-min-shell" content="(\d+)">""")

    /** 와이파이 로그인 안내 같은 엉뚱한 페이지, 잘린 파일, 이 앱보다 새 틀이 필요한 화면을 거른다. */
    internal fun isUsable(html: String): Boolean {
        val need = minShell.find(html)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return need <= SHELL_VERSION &&
            html.length <= MAX_BYTES &&
            html.contains("""<meta name="bc-phone-page"""") &&
            html.trimEnd().endsWith("</html>")
    }
}
