package com.bcbriefing.android

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.bcbriefing.android.ui.overlay.QuickInputOverlayActivity
import com.bcbriefing.android.web.PageStore
import com.bcbriefing.android.web.WebShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 가상 폰에서 실제로 앱을 켜 보는 시험. 구글 로그인이 없는 상태로 돈다. */
class ShellTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val saved get() = File(context.filesDir, "page-${BuildConfig.VERSION_CODE}.html")

    @Before
    fun clean() {
        saved.delete()
    }

    private fun <A : Activity> ActivityScenario<A>.js(shell: (A) -> WebShell, code: String): String? {
        val latch = CountDownLatch(1)
        var value: String? = null
        onActivity { a -> shell(a).run(code) { value = it; latch.countDown() } }
        latch.await(5, TimeUnit.SECONDS)
        return value
    }

    private fun until(what: String, seconds: Int = 40, check: () -> Boolean) {
        repeat(seconds * 4) {
            if (check()) return
            Thread.sleep(250)
        }
        throw AssertionError("시간 안에 되지 않음: $what")
    }

    @Test
    fun mainScreenOpensAndTalksToApp() {
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            until("화면 준비") { s.js({ it.shell }, "document.documentElement.className") == "\"phone\"" }
            // 로그인하지 않은 폰이므로 앱이 답을 주면 안내 문구가 나온다.
            until("앱의 답") { (s.js({ it.shell }, "document.getElementById('errbox').innerText") ?: "\"\"").length > 5 }
            assertEquals("\"undefined\"", s.js({ it.shell }, "typeof window.qt"))
        }
    }

    @Test
    fun changedPageShowsWithoutReinstall() {
        saved.writeText(PageStore.bundled(context).replace("<title>BC 브리핑</title>", "<title>바뀐 화면</title>"))
        ActivityScenario.launch(QuickInputOverlayActivity::class.java).use { s ->
            until("바뀐 화면") { s.js({ it.shell }, "document.title") == "\"바뀐 화면\"" }
        }
    }

    @Test
    fun quickInputKeepsTextWhenNotSignedIn() {
        val text = "시험 입력 ${System.currentTimeMillis()}"
        ActivityScenario.launch(QuickInputOverlayActivity::class.java).use { s ->
            until("입력창 준비") { s.js({ it.shell }, "document.documentElement.className") == "\"phone quick\"" }
            until("입력창 크기") {
                var h = 0
                s.onActivity { h = it.shell.view!!.height }
                h > 0
            }
            s.js({ it.shell }, "document.getElementById('note-input').value='$text';document.getElementById('note-add').click()")
            until("안내 문구") { s.js({ it.shell }, "document.getElementById('ph-msg').textContent")?.contains("즉석 메모") == true }
        }
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            until("앱에 남은 메모") { s.js({ it.shell }, "document.getElementById('notes-area').innerText")?.contains(text) == true }
        }
    }

    @Test
    fun brokenPageFallsBackToBundled() {
        saved.writeText(
            """<html><meta name="bc-phone-page" content="x"><meta name="bc-min-shell" content="1"><body>고장</body></html>"""
        )
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            until("기본 화면으로 복구") { s.js({ it.shell }, "document.documentElement.className") == "\"phone\"" }
        }
        assertTrue(!saved.exists() || PageStore.current(context).length > 1000)
    }

    @Test
    fun pageCannotLeaveOrReachOtherAddresses() {
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            until("화면 준비") { s.js({ it.shell }, "document.documentElement.className") == "\"phone\"" }
            s.js({ it.shell }, "location.href='https://example.com/'")
            Thread.sleep(2000)
            assertEquals("\"${PageStore.URL}\"", s.js({ it.shell }, "location.href"))
            s.js(
                { it.shell },
                "window.R='';var x=new XMLHttpRequest();x.onerror=()=>R='막힘';x.onload=()=>R='열림';try{x.open('GET','https://example.com/');x.send()}catch(e){R='막힘'}"
            )
            until("다른 주소 차단") { s.js({ it.shell }, "R") == "\"막힘\"" }
        }
    }
}
