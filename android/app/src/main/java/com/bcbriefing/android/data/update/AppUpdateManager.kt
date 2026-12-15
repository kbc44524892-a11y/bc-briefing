package com.bcbriefing.android.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.bcbriefing.android.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

@Serializable
data class GitHubAssetDto(
    val name: String = "",
    val browser_download_url: String = ""
)

@Serializable
data class GitHubReleaseDto(
    val tag_name: String = "",
    val name: String = "",
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAssetDto> = emptyList()
)

data class AvailableUpdate(
    val version: String,
    val tagName: String,
    val apkUrl: String,
    val apkName: String,
    val releaseNotes: String
)

/**
 * GitHub Releases 기반 Android 앱 자동 업데이트 관리자.
 * PC 릴리스(v2.x)와 겹치지 않도록 `android-v`로 시작하는 릴리스 태그만 조회한다.
 */
object AppUpdateManager {

    private const val RELEASES_API = "https://api.github.com/repos/kbc44524892-a11y/bc-briefing/releases"
    private const val ANDROID_TAG_PREFIX = "android-v"

    private val client = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun checkForUpdate(currentVersion: String = BuildConfig.VERSION_NAME): AvailableUpdate? =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(RELEASES_API)
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body?.string().orEmpty()
                val releases = json.decodeFromString<List<GitHubReleaseDto>>(body)

                val latestAndroid = releases
                    .filter { !it.draft && it.tag_name.startsWith(ANDROID_TAG_PREFIX) }
                    .mapNotNull { rel ->
                        val ver = rel.tag_name.removePrefix(ANDROID_TAG_PREFIX).trim()
                        val apk = rel.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
                            ?: return@mapNotNull null
                        AvailableUpdate(
                            version = ver,
                            tagName = rel.tag_name,
                            apkUrl = apk.browser_download_url,
                            apkName = apk.name,
                            releaseNotes = rel.body.orEmpty()
                        )
                    }
                    .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
                    ?: return@withContext null

                if (compareVersions(latestAndroid.version, currentVersion) > 0) {
                    latestAndroid
                } else {
                    null
                }
            }
        }

    suspend fun downloadApk(context: Context, apkUrl: String, fileName: String): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(dir, fileName.ifBlank { "bc-briefing-update.apk" })
            val req = Request.Builder().url(apkUrl).get().build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("APK 다운로드 실패 (${resp.code})")
                val bytes = resp.body?.byteStream() ?: throw IOException("빈 응답입니다.")
                outFile.outputStream().use { out -> bytes.copyTo(out) }
            }
            outFile
        }

    fun canInstallPackages(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun compareVersions(a: String, b: String): Int {
        val pa = a.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }
        val pb = b.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
