package com.bcbriefing.android

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.bcbriefing.android.web.PageStore
import com.bcbriefing.android.web.WebShell
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 인터넷에 올려 둔 브리핑 화면을 띄운다. 화면을 고쳐 올리면 앱을 다시 설치하지 않아도 바뀐다. */
class MainActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    internal lateinit var shell: WebShell
    private var usingBundled = false
    private var checkedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        setContentView(root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        shell = WebShell(this, readyTimeoutMs = 12_000, onBroken = ::recover)
        onBackPressedDispatcher.addCallback(this) {
            shell.run("Boolean(window.bcBack && bcBack())") { handled -> if (handled != "true") finish() }
        }
        if (!attach()) return
        lifecycleScope.launch {
            // 새 화면을 잠깐 기다리고, 늦으면 보관해 둔 화면을 먼저 띄운다.
            val refresh = async { PageStore.refresh(applicationContext) }
            withTimeoutOrNull(2_500) { refresh.await() }
            checkedAt = System.currentTimeMillis()
            shell.load(PageStore.current(this@MainActivity))
        }
    }

    override fun onStart() {
        super.onStart()
        if (!shell.isReady) return
        shell.run("window.bcResume && bcResume()")
        if (System.currentTimeMillis() - checkedAt < 10 * 60_000) return
        checkedAt = System.currentTimeMillis()
        lifecycleScope.launch {
            if (!PageStore.refresh(applicationContext)) return@launch
            // 입력 중이면 바꾸지 않는다. 다음에 열 때 새 화면이 뜬다.
            shell.run("Boolean(window.bcIdle && bcIdle())") { idle ->
                if (idle == "true") shell.load(PageStore.current(this@MainActivity))
            }
        }
    }

    override fun onDestroy() {
        shell.destroy()
        super.onDestroy()
    }

    private fun attach(): Boolean {
        val web = shell.create() ?: run {
            message("화면을 띄우지 못했습니다.\n플레이스토어에서 'Android System WebView'와 'Chrome'을 업데이트한 뒤 다시 열어 주세요.")
            return false
        }
        root.removeAllViews()
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        return true
    }

    /** 받은 화면이 뜨지 않으면 앱에 들어 있는 기본 화면으로 한 번 더 시도한다. */
    private fun recover() {
        if (usingBundled) {
            message("화면을 띄우지 못했습니다. 앱을 완전히 닫았다가 다시 열어 주세요.")
            return
        }
        usingBundled = true
        PageStore.discard(this)
        root.removeAllViews()
        shell.destroy()
        if (attach()) shell.load(PageStore.bundled(this))
    }

    private fun message(text: String) {
        root.removeAllViews()
        root.addView(TextView(this).apply {
            this.text = text
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(0x1B, 0x20, 0x28))
            setPadding(64, 64, 64, 64)
        }, FrameLayout.LayoutParams(-1, -1))
    }
}
