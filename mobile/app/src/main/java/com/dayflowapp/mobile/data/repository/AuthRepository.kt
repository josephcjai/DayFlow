package com.dayflowapp.mobile.data.repository

import com.dayflowapp.mobile.data.model.LoginRequest
import com.dayflowapp.mobile.data.model.LogoutRequest
import com.dayflowapp.mobile.data.model.RegisterRequest
import com.dayflowapp.mobile.data.model.UserDto
import com.dayflowapp.mobile.data.remote.DayFlowApiService
import com.dayflowapp.mobile.data.remote.SessionRevokedEvent
import com.dayflowapp.mobile.data.remote.TokenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import com.dayflowapp.mobile.data.local.DayFlowDatabase
import com.dayflowapp.mobile.presentation.widget.WidgetRefresher

class RateLimitedException(
    message: String,
    val retryAfterSeconds: Int? = null
) : Exception(message)

interface AuthRepository {
    val sessionRevokedEvents: SharedFlow<SessionRevokedEvent>
    suspend fun login(email: String, password: String): Result<UserDto>
    suspend fun googleLogin(credential: String): Result<UserDto>
    suspend fun getGoogleClientId(): String
    suspend fun register(email: String, password: String, displayName: String): Result<UserDto>
    suspend fun getCurrentUser(): Result<UserDto>
    suspend fun forgotPassword(email: String): Result<String>
    suspend fun changePassword(currentPassword: String, newPassword: String): Result<String>
    suspend fun deleteAccount(password: String? = null, confirmation: String? = null): Result<String>
    fun hasPassword(): Boolean
    fun isLoggedIn(): Boolean
    fun isDemoMode(): Boolean
    fun enableDemoMode()
    suspend fun logout(allDevices: Boolean = false)
}

@Singleton
class AuthRepositoryImpl @Inject constructor(
    private val apiService: DayFlowApiService,
    private val tokenManager: TokenManager,
    private val database: DayFlowDatabase?,
    private val widgetRefresher: WidgetRefresher
) : AuthRepository {
    override val sessionRevokedEvents: SharedFlow<SessionRevokedEvent>
        get() = tokenManager.sessionRevokedEvents

    private fun parseRetryAfterSeconds(rawError: String?, retryAfterHeader: String?): Int? {
        retryAfterHeader?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        if (rawError.isNullOrBlank()) return null
        return try {
            val trimmed = rawError.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val obj = org.json.JSONObject(trimmed)
                if (obj.has("retryAfterSeconds")) {
                    obj.optInt("retryAfterSeconds", 0).takeIf { it > 0 }
                } else null
            } else null
        } catch (_: Exception) {
            null
        }
    }
    private fun parseErrorMessage(rawError: String?, fallback: String): String {
        if (rawError.isNullOrBlank()) return fallback
        return try {
            val trimmed = rawError.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val json = org.json.JSONObject(trimmed)
                when {
                    json.has("error") -> json.getString("error")
                    json.has("message") -> json.getString("message")
                    else -> trimmed
                }
            } else {
                trimmed
            }
        } catch (e: Exception) {
            rawError
        }
    }


    override suspend fun googleLogin(credential: String): Result<UserDto> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.googleLogin(com.dayflowapp.mobile.data.model.GoogleLoginRequest(credential = credential))
            if (response.isSuccessful && response.body() != null) {
                val authBody = response.body()!!
                tokenManager.saveToken(authBody.token)
                tokenManager.saveUserEmail(authBody.user.email)
                tokenManager.saveDisplayName(authBody.user.displayName)
                tokenManager.saveHasPassword(authBody.user.hasPassword)
                tokenManager.setDemoMode(false)
                Result.success(authBody.user)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string(), "Google login failed (${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getGoogleClientId(): String = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getAuthConfig()
            if (response.isSuccessful && !response.body()?.googleClientId.isNullOrBlank()) {
                response.body()!!.googleClientId!!
            } else {
                DayFlowApiService.GOOGLE_SERVER_CLIENT_ID
            }
        } catch (e: Exception) {
            DayFlowApiService.GOOGLE_SERVER_CLIENT_ID
        }
    }

    override suspend fun login(email: String, password: String): Result<UserDto> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.login(LoginRequest(email = email.trim(), password = password))
            if (response.isSuccessful && response.body() != null) {
                val authBody = response.body()!!
                tokenManager.saveToken(authBody.token)
                tokenManager.saveUserEmail(authBody.user.email)
                tokenManager.saveDisplayName(authBody.user.displayName)
                tokenManager.saveHasPassword(authBody.user.hasPassword)
                tokenManager.setDemoMode(false)
                Result.success(authBody.user)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string(), "Login failed (${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun register(
        email: String,
        password: String,
        displayName: String
    ): Result<UserDto> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.register(
                RegisterRequest(
                    email = email.trim(),
                    password = password,
                    displayName = displayName.trim()
                )
            )
            if (response.isSuccessful && response.body() != null) {
                val authBody = response.body()!!
                tokenManager.saveToken(authBody.token)
                tokenManager.saveUserEmail(authBody.user.email)
                tokenManager.saveDisplayName(authBody.user.displayName)
                tokenManager.saveHasPassword(authBody.user.hasPassword)
                tokenManager.setDemoMode(false)
                Result.success(authBody.user)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string(), "Registration failed (${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getCurrentUser(): Result<UserDto> = withContext(Dispatchers.IO) {
        if (tokenManager.isDemoMode()) {
            return@withContext Result.success(
                UserDto(
                    id = "demo-user-id",
                    email = "demo@dayflowlive.com",
                    displayName = "Demo Explorer"
                )
            )
        }

        try {
            val response = apiService.getCurrentUser()
            if (response.isSuccessful && response.body() != null) {
                val u = response.body()!!.user
                tokenManager.saveHasPassword(u.hasPassword)
                Result.success(u)
            } else {
                Result.failure(Exception("Failed to fetch user profile"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun changePassword(
        currentPassword: String,
        newPassword: String
    ): Result<String> = withContext(Dispatchers.IO) {
        if (tokenManager.isDemoMode()) {
            return@withContext Result.success("Password updated successfully (Demo Mode)")
        }
        try {
            val response = apiService.changePassword(
                com.dayflowapp.mobile.data.model.ChangePasswordRequest(
                    currentPassword = currentPassword,
                    newPassword = newPassword
                )
            )
            if (response.isSuccessful) {
                val body = response.body()
                body?.token?.takeIf { it.isNotBlank() }?.let { freshToken ->
                    tokenManager.saveToken(freshToken)
                }
                Result.success(body?.message?.ifBlank { null } ?: "Password updated successfully!")
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string(), "Failed to change password (${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun forgotPassword(email: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.forgotPassword(com.dayflowapp.mobile.data.model.ForgotPasswordRequest(email.trim()))
            if (response.isSuccessful && response.body() != null) {
                Result.success(response.body()!!.message)
            } else {
                val rawErr = response.errorBody()?.string()
                val errorMsg = parseErrorMessage(rawErr, "Password reset request failed")
                if (response.code() == 429) {
                    val retryAfter = parseRetryAfterSeconds(rawErr, response.headers()["Retry-After"])
                    Result.failure(RateLimitedException(errorMsg, retryAfter))
                } else {
                    Result.failure(Exception(errorMsg))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun isLoggedIn(): Boolean {
        return tokenManager.isDemoMode() || !tokenManager.getToken().isNullOrBlank()
    }

    override fun isDemoMode(): Boolean {
        return tokenManager.isDemoMode()
    }

    override fun enableDemoMode() {
        tokenManager.setDemoMode(true)
        tokenManager.saveUserEmail("demo@dayflowlive.com")
        tokenManager.saveDisplayName("Demo Explorer")
    }

    override fun hasPassword(): Boolean {
        return tokenManager.hasPassword()
    }

    override suspend fun deleteAccount(
        password: String?,
        confirmation: String?
    ): Result<String> = withContext(Dispatchers.IO) {
        if (tokenManager.isDemoMode()) {
            clearLocalSession()
            return@withContext Result.success("Demo account session cleared.")
        }
        try {
            val response = apiService.deleteAccount(
                com.dayflowapp.mobile.data.model.DeleteAccountRequest(
                    password = password?.trim()?.ifBlank { null },
                    confirmation = confirmation?.trim()?.ifBlank { null }
                )
            )
            if (response.isSuccessful) {
                val msg = response.body()?.message ?: "Account permanently deleted."
                clearLocalSession()
                Result.success(msg)
            } else {
                val errorMsg = parseErrorMessage(response.errorBody()?.string(), "Failed to delete account (${response.code()})")
                Result.failure(Exception(errorMsg))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun logout(allDevices: Boolean) = withContext(Dispatchers.IO) {
        val hasActiveSession = !tokenManager.getToken().isNullOrBlank() && !tokenManager.isDemoMode()
        if (hasActiveSession) {
            try {
                // Best-effort server-side JWT revocation with short timeout before clearing local token
                withTimeoutOrNull(2500L) {
                    apiService.logout(LogoutRequest(allDevices = allDevices))
                }
            } catch (_: Exception) {
                // Never block local logout when offline or unreachable
            }
        }
        clearLocalSession()
    }

    private fun clearLocalSession() {
        tokenManager.clearToken()
        tokenManager.setDemoMode(false)
        try {
            database?.clearAllTables()
        } catch (_: Exception) {
            // Safe guard for unit tests or closed DB states
        }
        widgetRefresher.refreshAsync()
    }
}
