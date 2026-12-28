package com.bcbriefing.android.web

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import com.bcbriefing.android.notify.Reminders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 인터넷에서 받은 화면을 띄우고, 화면이 부탁하는 일(구글 요청·로그인·알림 등)을 대신 한다.
 * 화면은 우리 주소([PageStore.URL]) 하나만 열리고, 그 밖의 주소는 앱 안에서 열리지 않는다.
 *
 * 액티비티의 onCreate에서 만들어야 한다(로그인 창 결과를 받기 위해).
 */
class WebShell(
    private val activity: ComponentActivity,
    private val fragment: String = "",
    private val readyTimeoutMs: Long,
    private val onSize: (cssHeight: Int) -> Unit = {},
    /** 화면이 뜨지 않을 때. */
    private val onBroken: () -> Unit
) {
    var view: WebView? = null
        private set
    var isReady = false
        private set

    private var html = ""
    private var loadId = 0
    private var consent: CompletableDeferred<AuthTokenResult>? = null
    private var pickCallback: ValueCallback<Array<Uri>>? = null

    private val consentLauncher =
        activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            consent?.complete(GoogleAuthManager.extractTokenFromIntent(activity, result.data))
        }
    private val pickLauncher =
        activity.registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            pickCallback?.onReceiveValue(uri?.let { arrayOf(it) })
            pickCallback = null
        }
    private val notifyPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** 이 폰의 웹 화면 부품이 너무 오래됐으면 null. */
    @SuppressLint("SetJavaScriptEnabled")
    fun create(): WebView? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return null
        val web = runCatching { WebView(activity) }.getOrNull() ?: return null
        web.setBackgroundColor(Color.TRANSPARENT)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            textZoom = 100
        }
        web.webViewClient = Client()
        web.webChromeClient = Chrome()
        WebViewCompat.addWebMessageListener(web, "BCNative", setOf(PageStore.ORIGIN)) { _, message, _, isMainFrame, reply ->
            val request = message.data?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (isMainFrame && request != null) activity.lifecycleScope.launch { answer(request, reply) }
        }
        view = web
        return web
    }

    fun load(page: String) {
        html = page
        isReady = false
        val id = ++loadId
        view?.loadUrl(PageStore.URL + fragment)
        activity.lifecycleScope.launch {
            delay(readyTimeoutMs)
            if (id == loadId && !isReady) onBroken()
        }
    }

    fun run(js: String, done: (String?) -> Unit = {}) {
        val web = view
        if (web == null || !isReady) done(null) else web.evaluateJavascript(js) { done(it) }
    }

    fun destroy() {
        loadId++
        view?.destroy()
        view = null
    }

    private suspend fun answer(request: JSONObject, reply: JavaScriptReplyProxy) {
        val out = JSONObject().put("id", request.optInt("id")).put("ok", true)
        try {
            handle(request, out)
        } catch (e: GoogleProxy.Failure) {
            out.put("ok", false).put("code", e.code).put("error", e.message)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            out.put("ok", false).put("code", "error").put("error", e.message ?: "앱에서 처리하지 못했습니다.")
        }
        runCatching { reply.postMessage(out.toString()) }
    }

    private suspend fun handle(q: JSONObject, out: JSONObject) {
        when (val op = q.optString("op")) {
            "ready" -> isReady = true
            "http" -> {
                val r = GoogleProxy.call(
                    activity.applicationContext, q.getString("method"), q.getString("url"),
                    if (q.isNull("body")) null else q.getString("body")
                )
                out.put("status", r.status).put("body", r.body)
            }
            "auth" -> when (val r = GoogleAuthManager.requestAccessToken(activity)) {
                is AuthTokenResult.Success -> out.put("authorized", true)
                is AuthTokenResult.NeedsConsent -> out.put("authorized", false)
                is AuthTokenResult.Error ->
                    throw GoogleProxy.Failure("network", "구글 로그인을 확인하지 못했습니다. ${r.message}")
            }
            "login" -> login()
            "size" -> onSize(q.optInt("height"))
            "close" -> activity.finish()
            "toast" -> Toast.makeText(activity, q.optString("text"), Toast.LENGTH_SHORT).show()
            "clip" -> out.put("text", clipboard().primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty())
            "copy" -> clipboard().setPrimaryClip(ClipData.newPlainText("BC 브리핑", q.optString("text")))
            "open" -> openOutside(q.optString("url"))
            "notify" -> {
                Reminders.askPermission(activity, notifyPermission)
                Reminders.show(activity, q.optString("key"), q.optString("title"), q.optString("text"))
            }
            "remind" -> {
                Reminders.askPermission(activity, notifyPermission)
                Reminders.schedule(activity, q.getString("key"), q.getLong("at"), q.optString("title"), q.optString("text"))
            }
            "unremind" -> Reminders.cancel(activity, q.getString("key"))
            else -> throw GoogleProxy.Failure("error", "이 앱에 없는 기능입니다: $op")
        }
    }

    private suspend fun login() {
        when (val r = GoogleAuthManager.requestAccessToken(activity, forceRefresh = true)) {
            is AuthTokenResult.Success -> return
            is AuthTokenResult.Error -> throw GoogleProxy.Failure("auth", r.message)
            is AuthTokenResult.NeedsConsent -> {
                val after = askConsent(r.pendingIntent)
                if (after is AuthTokenResult.Error) throw GoogleProxy.Failure("auth", after.message)
            }
        }
    }

    private suspend fun askConsent(intent: PendingIntent): AuthTokenResult {
        consent?.cancel()
        val wait = CompletableDeferred<AuthTokenResult>().also { consent = it }
        consentLauncher.launch(IntentSenderRequest.Builder(intent.intentSender).build())
        return wait.await()
    }

    private fun clipboard() = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun openOutside(url: String) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https" && uri.scheme != "http") return
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
    }

    private inner class Client : WebViewClient() {
        /** 화면은 보관해 둔 것을 주고, 그 밖의 요청은 모두 막는다. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val isPage = request.isForMainFrame && request.url.toString().substringBefore('#') == PageStore.URL
            return if (isPage) {
                WebResourceResponse("text/html", "utf-8", html.byteInputStream())
            } else {
                WebResourceResponse("text/plain", "utf-8", 404, "Blocked", emptyMap(), "".byteInputStream())
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.hasGesture()) openOutside(request.url.toString())
            return true
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === this@WebShell.view) onBroken()
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
        ): Boolean {
            pickCallback?.onReceiveValue(null)
            pickCallback = callback
            return runCatching { pickLauncher.launch("*/*") }.onFailure {
                pickCallback = null
                callback.onReceiveValue(null)
            }.isSuccess
        }
    }
}
