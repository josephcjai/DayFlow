package com.dayflowapp.mobile.data.remote

import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthInterceptor @Inject constructor(
    private val tokenManager: TokenManager
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()

        // Inject Authorization Bearer header if token exists and not in Demo Mode
        val token = tokenManager.getToken()
        val isDemo = tokenManager.isDemoMode()

        val requestBuilder = originalRequest.newBuilder()
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")

        if (!token.isNullOrBlank() && !isDemo) {
            requestBuilder.header("Authorization", "Bearer $token")
        }

        val response = chain.proceed(requestBuilder.build())

        val path = originalRequest.url.encodedPath
        val isPublicAuthEndpoint = PUBLIC_AUTH_PATHS.any { path.endsWith(it) }

        // On authenticated endpoints, clear stored token and notify UI on 401 (expired/revoked)
        // or 403 (account suspended). Local offline mutations in Room are intentionally preserved.
        if (!isPublicAuthEndpoint && !token.isNullOrBlank() && !isDemo &&
            (response.code == 401 || response.code == 403)
        ) {
            tokenManager.clearToken()
            val fallbackMsg = if (response.code == 403) {
                "This account has been suspended. Please contact support."
            } else {
                "Your session has expired. Please sign in again."
            }
            val parsedMsg = extractErrorMessage(response) ?: fallbackMsg
            tokenManager.emitSessionRevoked(response.code, parsedMsg)
        }

        return response
    }

    private fun extractErrorMessage(response: Response): String? {
        return try {
            val raw = response.peekBody(2048L).string().trim()
            if (raw.startsWith("{") && raw.endsWith("}")) {
                val obj = JSONObject(raw)
                when {
                    obj.has("error") -> obj.optString("error").takeIf { it.isNotBlank() }
                    obj.has("message") -> obj.optString("message").takeIf { it.isNotBlank() }
                    else -> null
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val PUBLIC_AUTH_PATHS = listOf(
            "auth/login",
            "auth/register",
            "auth/google",
            "auth/forgot-password",
            "auth/reset-password",
            "auth/config"
        )
    }
}
