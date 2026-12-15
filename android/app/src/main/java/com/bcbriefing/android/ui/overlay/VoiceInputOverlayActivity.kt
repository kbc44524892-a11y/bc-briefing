package com.bcbriefing.android.ui.overlay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.bcbriefing.android.data.auth.AuthTokenResult
import com.bcbriefing.android.data.auth.GoogleAuthManager
import com.bcbriefing.android.data.repository.BriefingRepository
import com.bcbriefing.android.data.repository.QuickAddResult
import com.bcbriefing.android.domain.parser.KoreanDateParser
import kotlinx.coroutines.launch

/**
 * [위젯 1] 원터치 음성 입력 미니 오버레이 (PC 디자인 통일 + 선명한 텍스트).
 */
class VoiceInputOverlayActivity : ComponentActivity() {

    private val repository = BriefingRepository()
    private var speechRecognizer: SpeechRecognizer? = null

    private var recognizedText by mutableStateOf("")
    private var isListening by mutableStateOf(false)
    private var isSaving by mutableStateOf(false)
    private var statusMessage by mutableStateOf("듣고 있습니다... 말씀해 주세요")

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startListening()
        else statusMessage = "마이크 권한이 필요합니다. 직접 입력하거나 권한을 허용해 주세요."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {
                val parsed = KoreanDateParser.parseWhen(recognizedText)
                val badgeText = when {
                    parsed.rlabel != null -> "${parsed.rlabel}" + (parsed.time?.let { " $it" } ?: "")
                    parsed.date != null -> "${parsed.date}" + (parsed.time?.let { " $it" } ?: "")
                    else -> "할 일 (Google Tasks)"
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .imePadding()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        border = BorderStroke(1.dp, Color(0xFFCFD7E3)),
                        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = if (isListening) "🎙 듣고 있어요..." else "🎙 음성으로 일정 등록",
                                color = Color(0xFF1B2028),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(statusMessage, color = Color(0xFF5C6675), fontSize = 12.5.sp)

                            OutlinedTextField(
                                value = recognizedText,
                                onValueChange = { recognizedText = it },
                                placeholder = {
                                    Text(
                                        "예: 내일 오후 3시 회의, 금주안으로 보고서",
                                        color = Color(0xFF8892A0),
                                        fontSize = 14.sp
                                    )
                                },
                                textStyle = TextStyle(color = Color(0xFF1B2028), fontSize = 16.sp),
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
                                modifier = Modifier.fillMaxWidth()
                            )

                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = Color(0xFFE7F1FA),
                                border = BorderStroke(1.dp, Color(0xFFC5DCF2))
                            ) {
                                Text(
                                    text = badgeText,
                                    color = Color(0xFF1F5A8A),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = { startListening() }, enabled = !isSaving) {
                                    Text("다시 말하기", color = Color(0xFF1F5A8A))
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = { finish() }, enabled = !isSaving) {
                                        Text("취소", color = Color(0xFF5C6675))
                                    }
                                    Button(
                                        onClick = { submitRecognizedText() },
                                        enabled = recognizedText.isNotBlank() && !isSaving,
                                        shape = RoundedCornerShape(8.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF1F5A8A),
                                            contentColor = Color.White
                                        )
                                    ) {
                                        Text(if (isSaving) "저장 중..." else "등록")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startListening()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusMessage = "이 기기에서 음성 인식을 사용할 수 없습니다."
            return
        }
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    statusMessage = "듣고 있습니다..."
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() { isListening = false }
                override fun onError(error: Int) {
                    isListening = false
                    statusMessage = "음성을 다시 말씀하시거나 텍스트로 수정해 주세요. (코드 $error)"
                }
                override fun onResults(results: Bundle?) {
                    isListening = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (text.isNotBlank()) {
                        recognizedText = text
                        statusMessage = "인식 완료 — 파싱 결과를 확인하고 등록을 누르세요."
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (partial.isNotBlank()) recognizedText = partial
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        speechRecognizer?.startListening(intent)
    }

    private fun submitRecognizedText() {
        lifecycleScope.launch {
            isSaving = true
            when (val auth = GoogleAuthManager.requestAccessToken(this@VoiceInputOverlayActivity)) {
                is AuthTokenResult.Success -> {
                    runCatching {
                        repository.quickAdd(
                            accessToken = auth.accessToken,
                            rawText = recognizedText,
                            sourceLabel = "안드로이드 음성 입력"
                        )
                    }.onSuccess { res ->
                        val msg = when (res) {
                            is QuickAddResult.AddedEvent -> "✓ 캘린더 등록: ${res.summary}"
                            is QuickAddResult.AddedTask -> "✓ 할 일 등록: ${res.title}"
                        }
                        Toast.makeText(this@VoiceInputOverlayActivity, msg, Toast.LENGTH_SHORT).show()
                        finish()
                    }.onFailure { e ->
                        isSaving = false
                        statusMessage = "등록 실패: ${e.message}"
                    }
                }
                is AuthTokenResult.NeedsConsent -> {
                    isSaving = false
                    statusMessage = "먼저 BC 브리핑 앱을 한 번 열어 Google 계정을 연결해 주세요."
                }
                is AuthTokenResult.Error -> {
                    isSaving = false
                    statusMessage = auth.message
                }
            }
        }
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        speechRecognizer = null
        super.onDestroy()
    }
}
