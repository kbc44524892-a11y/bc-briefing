package com.bcbriefing.android.widget

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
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
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.size
import com.bcbriefing.android.R
import com.bcbriefing.android.ui.overlay.VoiceInputOverlayActivity

/**
 * [위젯 1] 1x1 원터치 음성 입력 위젯.
 * PC BC 브리핑 메인 컬러(#1F5A8A) 라운드 사각형 + 선명한 흰색 마이크 아이콘.
 */
class VoiceInputWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            Box(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .cornerRadius(16.dp)
                    .background(Color(0xFF1F5A8A))
                    .clickable(actionStartActivity<VoiceInputOverlayActivity>()),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    provider = ImageProvider(R.drawable.ic_mic_white),
                    contentDescription = "음성으로 일정 등록",
                    modifier = GlanceModifier.size(26.dp)
                )
            }
        }
    }
}

class VoiceInputWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = VoiceInputWidget()
}
