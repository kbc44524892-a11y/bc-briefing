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

    private val memoRow = "document.getElementById('app').innerHTML=rowHtml({kind:'task',id:'x',title:'시험',desc:''},'<div class=dd>할 일</div>','',true,false);"
    private val ta = "document.querySelector('.memobox textarea')"
    private fun say(t: String) = android.util.Log.i("HANGUL", t)

    @Test
    fun hangulOrder() {
        val open = memoRow + "document.querySelector('[data-act=memo]').click();"
        val top = "document.getElementById('note-input')"
        val cases = listOf(
            Triple("위 칸 다음 메모칸", open, true),
            Triple("위 칸에서 나온 뒤 메모칸", "$top.blur();$open", true),
            Triple("위 칸 다음 메모칸, 자동기능 끔", "$open;for(const a of ['autocorrect','autocapitalize','autocomplete'])$ta.setAttribute(a,'off');$ta.spellcheck=false;$ta.blur();$ta.focus();", true),
            Triple("메모칸만", open, false),
        )
        for (round in 1..2) for ((name, js, first) in cases) ActivityScenario.launch(MainActivity::class.java).use { s ->
            until("화면 준비") { s.js({ it.shell }, "document.documentElement.className") == "\"phone\"" }
            Thread.sleep(2500)
            s.onActivity { it.shell.view!!.requestFocus() }
            var a: String? = ""
            if (first) {
                s.js({ it.shell }, "$top.focus()"); Thread.sleep(1200)
                s.typeHangul(); a = s.js({ it.shell }, "$top.value")
            }
            s.js({ it.shell }, "$js;window.EV=[];for(const n of ['compositionstart','compositionend','blur','focus'])$ta.addEventListener(n,()=>EV.push(n));0")
            Thread.sleep(1500)
            s.typeHangul()
            say("$round $name = 위 $a 메모 ${s.js({ it.shell }, "$ta.value")} ${s.js({ it.shell }, "EV.join()")}")
        }
    }

    /** 폰 언어를 한국어로 바꾼 뒤, 화면에 뜬 자판의 글쇠를 실제로 누른다. */
    @Test
    fun hangulRealKeyboard() {
        val ui = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        fun tap(x: Int, y: Int) { ui.executeShellCommand("input tap $x $y").close(); Thread.sleep(500) }
        fun shot(name: String) { ui.executeShellCommand("screencap -p /sdcard/Download/$name.png").close(); Thread.sleep(1500) }
        fun keys(): Map<String, android.graphics.Rect> {
            val out = linkedMapOf<String, android.graphics.Rect>()
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?) {
                n ?: return
                val d = (n.contentDescription ?: n.text)?.toString()
                if (!d.isNullOrBlank()) out[d] = android.graphics.Rect().also { n.getBoundsInScreen(it) }
                for (k in 0 until n.childCount) walk(n.getChild(k))
            }
            ui.windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }.forEach { walk(it.root) }
            return out
        }
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            until("화면 준비") { s.js({ it.shell }, "document.documentElement.className") == "\"phone\"" }
            Thread.sleep(4000)
            s.js({ it.shell }, "loadAll=async()=>{};$memoRow;0")
            fun tapOn(sel: String) {
                val r = s.js({ it.shell }, "(()=>{document.querySelector(\"$sel\").scrollIntoView({block:'center'});const b=document.querySelector(\"$sel\").getBoundingClientRect(),d=devicePixelRatio;return Math.round((b.x+b.width/2)*d)+' '+Math.round((b.y+b.height/2)*d)})()")!!.trim('"').split(" ").map { it.toInt() }
                val at = IntArray(2)
                s.onActivity { it.shell.view!!.getLocationOnScreen(at) }
                tap(at[0] + r[0], at[1] + r[1])
            }
            fun type(label: String, value: String) {
                Thread.sleep(3000)
                val k = keys()
                say("$label 글쇠 ${k.keys.joinToString("|").take(600)}")
                shot("a_$label")
                val names = mapOf("ㅎ" to "히읗", "ㅏ" to "아", "ㄴ" to "니은", "ㄱ" to "기역", "ㅡ" to "으", "ㄹ" to "리을")
                for (c in listOf("ㅎ", "ㅏ", "ㄴ", "ㄱ", "ㅡ", "ㄹ")) {
                    val r = k[c] ?: k[names[c]!!] ?: k.entries.firstOrNull { it.key.contains(c) }?.value
                    if (r == null) say("$label 글쇠 없음 $c") else tap(r.centerX(), r.centerY())
                }
                Thread.sleep(1000); shot("b_$label")
                say("$label 결과 ${s.js({ it.shell }, value)}")
            }
            tapOn("[data-act=memo]"); type("memo", "$ta.value")
            tapOn("#note-input"); type("top", "document.getElementById('note-input').value")
            s.js({ it.shell }, "$ta.value='';0")
            tapOn(".memobox textarea"); type("memo2", "$ta.value")
        }
    }
}
