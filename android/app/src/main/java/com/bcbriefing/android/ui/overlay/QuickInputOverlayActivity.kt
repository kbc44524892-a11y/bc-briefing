package com.bcbriefing.android.ui.overlay

import android.app.DatePickerDialog
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import com.bcbriefing.android.data.repository.BriefingRepository
import com.bcbriefing.android.data.repository.QuickAddResult
import com.bcbriefing.android.domain.parser.KoreanDateParser
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * [위젯 2] 빠른 텍스트 입력 투명 오버레이.
 * 탭 즉시 미니 입력창 + 키보드가 열리며, 실시간 날짜 파싱 배지를 탭해
 * 네이티브 달력으로 날짜를 수동 변경하거나 할 일(Tasks)로 전환할 수 있다.
 */
class QuickInputOverlayActivity : ComponentActivity() {

    private val repository = BriefingRepository()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
                        .padding(16.dp),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = text,
                                onValueChange = { text = it },
                                placeholder = { Text("예: 내일 오후 3시 회의, 매주 월수 운동") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { submit() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                            )

                            errorMsg?.let {
                                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AssistChip(
                                        onClick = {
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
                                        },
                                        label = { Text(badgeText) }
                                    )
                                    if (effectiveDate != null) {
                                        TextButton(onClick = {
                                            forceTask = true
                                            manualDate = null
                                        }) {
                                            Text("할 일로")
                                        }
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = { finish() }, enabled = !isSaving) { Text("취소") }
                                    Button(
                                        onClick = { submit() },
                                        enabled = text.isNotBlank() && !isSaving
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
