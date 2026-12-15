package com.bcbriefing.android.data.auth

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.tasks.await

sealed interface AuthTokenResult {
    data class Success(val accessToken: String) : AuthTokenResult
    data class NeedsConsent(val pendingIntent: PendingIntent) : AuthTokenResult
    data class Error(val message: String) : AuthTokenResult
}

/**
 * Google Play Services Identity AuthorizationClient 기반 OAuth 토큰 관리자.
 * Google Cloud(gemi37)의 Android OAuth 2.0 클라이언트 ID(패키지명 + SHA-1)만으로 동작하며
 * client_secret을 APK에 포함하지 않는다.
 */
object GoogleAuthManager {

    private const val PREF_NAME = "bc_briefing_auth"
    private const val KEY_TOKEN = "access_token"
    private const val KEY_EXPIRES_AT = "expires_at_ms"

    const val SCOPE_CALENDAR = "https://www.googleapis.com/auth/calendar"
    const val SCOPE_TASKS = "https://www.googleapis.com/auth/tasks"

    private fun buildRequest(): AuthorizationRequest =
        AuthorizationRequest.Builder()
            .setRequestedScopes(listOf(Scope(SCOPE_CALENDAR), Scope(SCOPE_TASKS)))
            .build()

    fun getCachedToken(context: Context): String? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_TOKEN, null) ?: return null
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        return if (System.currentTimeMillis() < expiresAt) token else null
    }

    fun saveToken(context: Context, token: String, ttlMinutes: Long = 50L) {
        val expiresAt = System.currentTimeMillis() + ttlMinutes * 60_000L
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TOKEN, token)
            .putLong(KEY_EXPIRES_AT, expiresAt)
            .apply()
    }

    fun clearToken(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    /** 무음(Silent)으로 액세스 토큰 요청. 최초 1회 동의가 필요하면 NeedsConsent 반환. */
    suspend fun requestAccessToken(context: Context, forceRefresh: Boolean = false): AuthTokenResult {
        if (!forceRefresh) {
            getCachedToken(context)?.let { return AuthTokenResult.Success(it) }
        }
        return try {
            val result = Identity.getAuthorizationClient(context)
                .authorize(buildRequest())
                .await()

            when {
                result.hasResolution() && result.pendingIntent != null ->
                    AuthTokenResult.NeedsConsent(result.pendingIntent!!)
                !result.accessToken.isNullOrBlank() -> {
                    saveToken(context, result.accessToken!!)
                    AuthTokenResult.Success(result.accessToken!!)
                }
                else -> AuthTokenResult.Error("Google 인증 토큰을 받지 못했습니다.")
            }
        } catch (e: Exception) {
            AuthTokenResult.Error(e.message ?: "Google 로그인 중 오류가 발생했습니다.")
        }
    }

    /** 동의 화면(ActivityResult) 복귀 시 토큰 추출 */
    fun extractTokenFromIntent(context: Context, data: Intent?): AuthTokenResult {
        if (data == null) return AuthTokenResult.Error("Google 인증이 취소되었습니다.")
        return try {
            val result = Identity.getAuthorizationClient(context)
                .getAuthorizationResultFromIntent(data)
            val token = result.accessToken
            if (!token.isNullOrBlank()) {
                saveToken(context, token)
                AuthTokenResult.Success(token)
            } else {
                AuthTokenResult.Error("토큰을 확인할 수 없습니다.")
            }
        } catch (e: Exception) {
            AuthTokenResult.Error(e.message ?: "인증 결과 처리에 실패했습니다.")
        }
    }
}
