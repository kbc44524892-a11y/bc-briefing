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

    /** 한글 자판처럼 글자를 조합해 넣는다. 한 글자가 완성될 때까지 조합 중인 글자를 계속 바꿔 보낸다. */
    private fun ActivityScenario<MainActivity>.typeHangul(): String {
        var info = ""
        lateinit var ic: android.view.inputmethod.InputConnection
        onActivity { a ->
            val e = android.view.inputmethod.EditorInfo()
            ic = a.shell.view!!.onCreateInputConnection(e)!!
            info = "inputType=0x${Integer.toHexString(e.inputType)} ime=0x${Integer.toHexString(e.imeOptions)}"
        }
        val handler = ic.handler
        val send = { f: () -> Unit ->
            if (handler != null) handler.post(f) else onActivity { f() }
            Thread.sleep(200)
        }
        for (step in listOf("ㅎ", "하", "한")) send { ic.setComposingText(step, 1) }
        send { ic.commitText("한", 1) }
        for (step in listOf("ㄱ", "그", "글")) send { ic.setComposingText(step, 1) }
        send { ic.finishComposingText() }
        return info
    }

    @Test
    fun hangulVariants() {
        val row = "document.getElementById('app').innerHTML=rowHtml({kind:'task',id:'x',title:'시험',desc:''},'<div class=dd>할 일</div>','',true,false);"
        val open = row + "document.querySelector('[data-act=memo]').click();"
        val ta = "document.querySelector('.memobox textarea')"
        fun plain(attr: String) = "document.getElementById('app').innerHTML='<div class=memobox><textarea $attr></textarea></div>';$ta.focus();"
        val cases = listOf(
            "앱 그대로" to open,
            "기다렸다 치기" to open,
            "부드러운 이동 없음" to "Element.prototype.scrollIntoView=()=>{};$open",
            "맨 글상자" to plain(""),
            "자동수정 끔" to plain("autocorrect=off"),
            "맞춤법 끔" to plain("spellcheck=false"),
            "대문자 끔" to plain("autocapitalize=off"),
            "셋 다 끔" to plain("autocorrect=off spellcheck=false autocapitalize=off autocomplete=off"),
        )
        for ((name, js) in cases) ActivityScenario.launch(MainActivity::class.java).use { s ->
            until("화면 준비") { s.js({ it.shell }, "document.documentElement.className") == "\"phone\"" }
            Thread.sleep(2500)
            s.onActivity { it.shell.view!!.requestFocus() }
            s.js({ it.shell }, js + "window.EV=[];for(const n of ['compositionstart','compositionend','blur','focus'])$ta.addEventListener(n,()=>EV.push(n));0")
            Thread.sleep(if (name == "기다렸다 치기") 6000 else 1500)
            val info = s.typeHangul()
            android.util.Log.i("HANGUL", "$name = ${s.js({ it.shell }, "$ta.value")} $info ${s.js({ it.shell }, "EV.join()")}")
        }
    }
}
