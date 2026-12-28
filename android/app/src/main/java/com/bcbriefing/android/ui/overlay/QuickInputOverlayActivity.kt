package com.bcbriefing.android.ui.overlay

import android.app.DatePickerDialog
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import com.bcbriefing.android.data.repository.BriefingRepository
import com.bcbriefing.android.data.repository.QuickAddResult
import com.bcbriefing.android.domain.parser.KoreanDateParser
import com.bcbriefing.android.web.PageStore
import com.bcbriefing.android.web.WebShell
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * [위젯 2] 빠른 텍스트 입력 미니 오버레이.
 * - 다크모드에서도 입력 글자가 선명히 보이도록 #1B2028 텍스트 / #F5F7FA 박스 명시.
 * - imePadding()으로 키보드 위쪽에 정확히 떠서 입력란과 버튼이 절대 가리지 않음.
 * - PC .parse-pill 스타일 파란 날짜 알약(#E7F1FA) 탭으로 날짜 수동 변경 및 할 일 전환.
 */
class QuickInputOverlayActivity : ComponentActivity() {

    private val repository = BriefingRepository()
    internal lateinit var shell: WebShell

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shell = WebShell(this, "#quick", readyTimeoutMs = 4_000, onSize = ::resize, onBroken = ::showBuiltIn)
        val web = shell.create() ?: return showBuiltIn()

        val gap = dp(12)
        val root = FrameLayout(this)
        root.setOnClickListener { finish() }
        root.addView(web, FrameLayout.LayoutParams(-1, dp(120), Gravity.BOTTOM).apply { setMargins(gap, gap, gap, gap) })
        setContentView(root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        web.requestFocus()
        // 바로 입력할 수 있게 보관해 둔 화면을 띄우고, 새 화면은 뒤에서 받아 다음번에 쓴다.
        shell.load(PageStore.current(this))
        lifecycleScope.launch { PageStore.refresh(applicationContext) }
    }

    override fun onDestroy() {
        shell.destroy()
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun resize(cssHeight: Int) {
        val web = shell.view ?: return
        web.layoutParams = web.layoutParams.apply { height = dp(cssHeight.coerceIn(80, 360)) }
        if (!keyboardShown) {
            keyboardShown = true
            WindowCompat.getInsetsController(window, web).show(WindowInsetsCompat.Type.ime())
        }
    }

    private var keyboardShown = false

    /** 인터넷 화면이 뜨지 않을 때 쓰는, 앱에 들어 있는 입력창. */
    private fun showBuiltIn() {
        shell.destroy()
        setContent {
            MaterialTheme {
                var text by remember { mutableStateOf("") }
                var manualDate by remember { mutableStateOf<LocalDate?>(null) }
                var forceTask by remember { mutableStateOf(false) }
                var isSaving by remember { mutableStateOf(false) }
                var errorMsg by remember { mutableStateOf<String?>(null) }
                val focusRequester = remember { FocusRequester() }

                LaunchedEffect(Unit) {
                    focusRequester.requestFocus()
                }

                val parsed = remember(text) { KoreanDateParser.parseWhen(text) }
                val effectiveDate = if (forceTask) null else (manualDate ?: parsed.date)

                val badgeText = when {
                    forceTask -> "할 일 (Google Tasks) ▾"
                    manualDate != null -> "$manualDate (직접 선택) ▾"
                    parsed.rlabel != null -> "${parsed.rlabel}" + (parsed.time?.let { " $it" } ?: "") + " ▾"
                    parsed.date != null -> "${parsed.date}" + (parsed.time?.let { " $it" } ?: "") + " ▾"
                    else -> "할 일 (날짜 지정 ▾)"
                }

                fun submit() {
                    if (text.isBlank() || isSaving) return
                    lifecycleScope.launch {
                        isSaving = true
                        errorMsg = null
                        when (val auth = GoogleAuthManager.requestAccessToken(this@QuickInputOverlayActivity)) {
                            is AuthTokenResult.Success -> {
                                runCatching {
                                    repository.quickAdd(
                                        accessToken = auth.accessToken,
                                        rawText = text,
                                        manualDateOverride = manualDate,
                                        forceTask = forceTask,
                                        sourceLabel = "안드로이드 빠른 입력"
                                    )
                                }.onSuccess { res ->
                                    val msg = when (res) {
                                        is QuickAddResult.AddedEvent -> "✓ 캘린더 등록: ${res.summary}"
                                        is QuickAddResult.AddedTask -> "✓ 할 일 등록: ${res.title}"
                                    }
                                    Toast.makeText(this@QuickInputOverlayActivity, msg, Toast.LENGTH_SHORT).show()
                                    finish()
                                }.onFailure { e ->
                                    isSaving = false
                                    errorMsg = "등록 실패: ${e.message}"
                                }
                            }
                            is AuthTokenResult.NeedsConsent -> {
                                isSaving = false
                                errorMsg = "먼저 BC 브리핑 앱을 한 번 열어 Google 계정을 연결해 주세요."
                            }
                            is AuthTokenResult.Error -> {
                                isSaving = false
                                errorMsg = auth.message
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .imePadding()
                        .padding(horizontal = 14.dp, vertical = 20.dp),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        border = BorderStroke(1.dp, Color(0xFFCFD7E3)),
                        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = text,
                                onValueChange = { text = it },
                                placeholder = {
                                    Text(
                                        "예: 내일 오후 3시 회의, 매주 월수 운동",
                                        color = Color(0xFF8892A0),
                                        fontSize = 14.sp
                                    )
                                },
                                textStyle = TextStyle(color = Color(0xFF1B2028), fontSize = 16.sp),
                                singleLine = true,
                                shape = RoundedCornerShape(9.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color(0xFF1B2028),
                                    unfocusedTextColor = Color(0xFF1B2028),
                                    cursorColor = Color(0xFF1F5A8A),
                                    focusedContainerColor = Color.White,
                                    unfocusedContainerColor = Color(0xFFF5F7FA),
                                    focusedBorderColor = Color(0xFF1F5A8A),
                                    unfocusedBorderColor = Color(0xFFE2E7EF)
                                ),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { submit() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                            )

                            errorMsg?.let {
                                Text(it, color = Color(0xFFB3342B), fontSize = 12.sp)
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // PC .parse-pill 동일 스타일
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = Color(0xFFE7F1FA),
                                        border = BorderStroke(1.dp, Color(0xFFC5DCF2)),
                                        modifier = Modifier.clickable {
                                            val init = effectiveDate ?: LocalDate.now()
                                            DatePickerDialog(
                                                this@QuickInputOverlayActivity,
                                                { _, y, m, d ->
                                                    manualDate = LocalDate.of(y, m + 1, d)
                                                    forceTask = false
                                                },
                                                init.year,
                                                init.monthValue - 1,
                                                init.dayOfMonth
                                            ).show()
                                        }
                                    ) {
                                        Text(
                                            text = badgeText,
                                            color = Color(0xFF1F5A8A),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                        )
                                    }

                                    if (effectiveDate != null) {
                                        TextButton(onClick = {
                                            forceTask = true
                                            manualDate = null
                                        }) {
                                            Text("할 일로", color = Color(0xFF5C6675), fontSize = 12.sp)
                                        }
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { finish() }, enabled = !isSaving) {
                                        Text("취소", color = Color(0xFF5C6675))
                                    }
                                    Button(
                                        onClick = { submit() },
                                        enabled = text.isNotBlank() && !isSaving,
                                        shape = RoundedCornerShape(8.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF1F5A8A),
                                            contentColor = Color.White
                                        )
                                    ) {
                                        Text(if (isSaving) "저장..." else "등록")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
