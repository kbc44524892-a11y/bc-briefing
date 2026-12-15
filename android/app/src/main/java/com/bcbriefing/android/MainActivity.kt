package com.bcbriefing.android

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import com.bcbriefing.android.data.update.AppUpdateManager
import com.bcbriefing.android.data.update.AvailableUpdate
import com.bcbriefing.android.ui.bridge.BriefingWebBridge
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var webViewRef: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()

                var isSignedIn by remember { mutableStateOf(GoogleAuthManager.getCachedToken(context) != null) }
                var availableUpdate by remember { mutableStateOf<AvailableUpdate?>(null) }
                var isUpdating by remember { mutableStateOf(false) }

                val consentLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    when (val auth = GoogleAuthManager.extractTokenFromIntent(context, result.data)) {
                        is AuthTokenResult.Success -> {
                            isSignedIn = true
                            webViewRef?.evaluateJavascript("if(typeof refreshAll==='function') refreshAll();", null)
                        }
                        is AuthTokenResult.Error -> {
                            Toast.makeText(context, auth.message, Toast.LENGTH_SHORT).show()
                        }
                        is AuthTokenResult.NeedsConsent -> Unit
                    }
                }

                fun requestGoogleSignIn(forceRefresh: Boolean = false) {
                    scope.launch {
                        when (val auth = GoogleAuthManager.requestAccessToken(context, forceRefresh)) {
                            is AuthTokenResult.Success -> {
                                isSignedIn = true
                                webViewRef?.evaluateJavascript("if(typeof refreshAll==='function') refreshAll();", null)
                            }
                            is AuthTokenResult.NeedsConsent -> {
                                consentLauncher.launch(IntentSenderRequest.Builder(auth.pendingIntent.intentSender).build())
                            }
                            is AuthTokenResult.Error -> {
                                Toast.makeText(context, auth.message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    requestGoogleSignIn(false)
                    availableUpdate = runCatching { AppUpdateManager.checkForUpdate() }.getOrNull()
                }

                Scaffold { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .background(Color(0xFFF5F7FA))
                    ) {
                        // 상단 상태/업데이트 바 (PC 테마와 통일된 화이트 + 네이비 블루)
                        if (!isSignedIn || availableUpdate != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color.White)
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (!isSignedIn) {
                                    Button(
                                        onClick = { requestGoogleSignIn(true) },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F5A8A))
                                    ) {
                                        Text("Google 계정 연결", fontSize = 12.sp)
                                    }
                                } else {
                                    Text("v${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = Color(0xFF5C6675))
                                }

                                availableUpdate?.let { upd ->
                                    TextButton(
                                        enabled = !isUpdating,
                                        onClick = {
                                            if (!AppUpdateManager.canInstallPackages(context)) {
                                                Toast.makeText(context, "앱 설치 권한을 허용한 뒤 다시 눌러주세요.", Toast.LENGTH_LONG).show()
                                                AppUpdateManager.openInstallPermissionSettings(context)
                                                return@TextButton
                                            }
                                            scope.launch {
                                                isUpdating = true
                                                runCatching {
                                                    val apk = AppUpdateManager.downloadApk(context, upd.apkUrl, upd.apkName)
                                                    AppUpdateManager.launchApkInstaller(context, apk)
                                                }.onFailure { e ->
                                                    Toast.makeText(context, "업데이트 실패: ${e.message}", Toast.LENGTH_LONG).show()
                                                }
                                                isUpdating = false
                                            }
                                        }
                                    ) {
                                        Text(
                                            text = if (isUpdating) "다운로드 중..." else "⬆ 새 버전 업데이트 (v${upd.version})",
                                            color = Color(0xFF1F5A8A),
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        }

                        // PC용 briefing_ui.html을 그대로 띄우는 WebView
                        AndroidView(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    webViewRef = this
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true

                                    val bridge = BriefingWebBridge(
                                        context = ctx,
                                        webView = this,
                                        scope = scope,
                                        onNeedConsent = { requestGoogleSignIn(true) }
                                    )
                                    addJavascriptInterface(bridge, "AndroidBridge")

                                    webViewClient = object : WebViewClient() {
                                        override fun onPageFinished(view: WebView?, url: String?) {
                                            super.onPageFinished(view, url)
                                            // 1) fetch("/api/...") 가로채기 + 2) 모바일 레이아웃 CSS 주입 + 3) full 모드 강제 전환
                                            view?.evaluateJavascript(MOBILE_INJECTION_JS, null)
                                        }
                                    }
                                    loadUrl("file:///android_asset/briefing_ui.html")
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    companion object {
        private val MOBILE_INJECTION_JS = """
            (function(){
              if (window.__bcMobileHooked) return;
              window.__bcMobileHooked = true;

              const pending = {};
              let seq = 0;
              window.__bcResolveBridge = function(id, ok, jsonStr){
                const cb = pending[id];
                if (!cb) return;
                delete pending[id];
                try { cb.resolve(JSON.parse(jsonStr)); }
                catch(e) { cb.reject(e); }
              };

              const origFetch = window.fetch;
              window.fetch = function(input, init){
                const url = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                if (url.startsWith('/api/')) {
                  return new Promise(function(resolve, reject){
                    const id = 'cb_' + (++seq);
                    pending[id] = {
                      resolve: function(data){
                        resolve({
                          ok: !data.error,
                          status: data.error ? 500 : 200,
                          json: async function(){ return data; }
                        });
                      },
                      reject: reject
                    };
                    const body = (init && init.body) ? String(init.body) : '';
                    window.AndroidBridge.request(id, url, body);
                  });
                }
                return origFetch.apply(this, arguments);
              };

              // 모바일 화면 맞춤 CSS (PC 창 그립, 투명도, 리사이즈 핸들만 숨김)
              const style = document.createElement('style');
              style.textContent = `
                html, body { width: 100vw !important; height: 100% !important; overflow: hidden !important; }
                .shell { border-radius: 0 !important; border: none !important; box-shadow: none !important; }
                .grip, #collapse-btn, #opacity-btn, #resize-grip, .resize-edge, #btn-smart-pop { display: none !important; }
                .topbar { padding: 8px 10px !important; }
                .quick-box input { font-size: 14px !important; }
                .row { padding: 10px !important; }
              `;
              document.head.appendChild(style);

              if (typeof setMode === 'function') { setMode('full'); }
              if (typeof loadMeta === 'function') { loadMeta(); }
            })();
        """.trimIndent()
    }
}
