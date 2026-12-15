package com.bcbriefing.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    @Test
    fun `버전 비교 - 상위 버전만 업데이트로 인식`() {
        assertTrue(AppUpdateManager.isNewerVersion("0.2.0", "0.1.0"))
        assertTrue(AppUpdateManager.isNewerVersion("0.1.1", "0.1.0"))
        assertTrue(AppUpdateManager.isNewerVersion("1.0.0", "0.9.9"))
        assertFalse(AppUpdateManager.isNewerVersion("0.1.0", "0.1.0"))
        assertFalse(AppUpdateManager.isNewerVersion("0.0.9", "0.1.0"))
    }

    @Test
    fun `GitHub 릴리스 목록에서 android-v 태그 최신 APK만 필터링`() {
        val sampleJson = """
            [
              {
                "tag_name": "v2.5.3",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {"name": "BC_Briefing_Setup_2.5.3.exe", "browser_download_url": "https://example.com/pc.exe"}
                ]
              },
              {
                "tag_name": "android-v0.2.0",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {"name": "bc-briefing-android-v0.2.0.apk", "browser_download_url": "https://example.com/app-0.2.0.apk"}
                ]
              },
              {
                "tag_name": "android-v0.3.0",
                "draft": true,
                "prerelease": false,
                "assets": [
                  {"name": "bc-briefing-android-v0.3.0.apk", "browser_download_url": "https://example.com/app-0.3.0.apk"}
                ]
              }
            ]
        """.trimIndent()

        val found = AppUpdateManager.parseLatestAndroidRelease(sampleJson, "0.1.0")
        assertNotNull(found)
        assertEquals("0.2.0", found?.version)
        assertEquals("android-v0.2.0", found?.tagName)
        assertEquals("https://example.com/app-0.2.0.apk", found?.apkUrl)

        val same = AppUpdateManager.parseLatestAndroidRelease(sampleJson, "0.2.0")
        assertNull(same)
    }
}
