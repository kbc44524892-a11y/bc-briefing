package com.bcbriefing.android.widget

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.bcbriefing.android.R
import com.bcbriefing.android.ui.overlay.QuickInputOverlayActivity
import com.bcbriefing.android.ui.overlay.VoiceInputOverlayActivity

/**
 * [위젯 2] 4x1 빠른 텍스트 입력 위젯.
 * PC BC 브리핑 상단 바(.mode-bar .topbar) 디자인과 100% 동일한 색상/구성:
 * - 외곽: #FFFFFF 카드 (#CFD7E3 느낌의 연회색 테두리 효과), 라운드 14dp
 * - 입력칸: #F5F7FA 박스, 라운드 9dp, 힌트 #8892A0
 * - 버튼: 네이비 블루(#1F5A8A) '+' 등록 버튼 + 연파랑(#E7F1FA) 마이크 버튼
 */
class QuickTextWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            // Outer border container (#CFD7E3)
            Box(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .cornerRadius(14.dp)
                    .background(Color(0xFFCFD7E3))
                    .padding(1.dp)
            ) {
                Row(
                    modifier = GlanceModifier
                        .fillMaxSize()
                        .cornerRadius(13.dp)
                        .background(Color(0xFFFFFFFF))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // PC .quick-box (#F5F7FA)
                    Row(
                        modifier = GlanceModifier
                            .defaultWeight()
                            .height(36.dp)
                            .cornerRadius(9.dp)
                            .background(Color(0xFFF5F7FA))
                            .clickable(actionStartActivity<QuickInputOverlayActivity>())
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "내일 3시 회의, 매주 월 점검...",
                            style = TextStyle(
                                color = ColorProvider(Color(0xFF8892A0)),
                                fontSize = 13.sp
                            ),
                            maxLines = 1
                        )
                    }

                    Spacer(modifier = GlanceModifier.width(6.dp))

                    // Voice Shortcut Button (#E7F1FA)
                    Box(
                        modifier = GlanceModifier
                            .size(36.dp)
                            .cornerRadius(9.dp)
                            .background(Color(0xFFE7F1FA))
                            .clickable(actionStartActivity<VoiceInputOverlayActivity>()),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            provider = ImageProvider(R.drawable.ic_mic_navy),
                            contentDescription = "음성 입력",
                            modifier = GlanceModifier.size(18.dp)
                        )
                    }

                    Spacer(modifier = GlanceModifier.width(6.dp))

                    // Primary Add Button (#1F5A8A)
                    Box(
                        modifier = GlanceModifier
                            .size(36.dp)
                            .cornerRadius(9.dp)
                            .background(Color(0xFF1F5A8A))
                            .clickable(actionStartActivity<QuickInputOverlayActivity>()),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "+",
                            style = TextStyle(
                                color = ColorProvider(Color.White),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                        )
                    }
                }
            }
        }
    }
}

class QuickTextWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = QuickTextWidget()
}
