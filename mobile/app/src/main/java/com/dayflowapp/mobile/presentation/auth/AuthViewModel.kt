package com.dayflowapp.mobile.presentation.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayflowapp.mobile.data.repository.AuthRepository
import com.dayflowapp.mobile.data.repository.HabitRepository
import com.dayflowapp.mobile.data.repository.RateLimitedException
import com.dayflowapp.mobile.data.repository.ScheduleRepository
import com.dayflowapp.mobile.data.repository.TodoRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AuthUiState(
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val isAuthenticated: Boolean = false,
    val isDemoMode: Boolean = false,
    val userEmail: String? = null,
    val displayName: String? = null,
    val forgotPasswordCooldownSec: Int = 0
)

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val scheduleRepository: ScheduleRepository,
    private val habitRepository: HabitRepository,
    private val todoRepository: TodoRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    private var forgotPasswordCooldownJob: Job? = null

    init {
        checkSession()
        observeSessionRevocation()
    }

    private fun observeSessionRevocation() {
        viewModelScope.launch {
            authRepository.sessionRevokedEvents.collect { event ->
                // Clear authenticated UI state & show reason; Room offline mutation queue stays intact
                _uiState.update {
                    AuthUiState(
                        isAuthenticated = false,
                        isDemoMode = false,
                        errorMessage = event.message,
                        forgotPasswordCooldownSec = it.forgotPasswordCooldownSec
                    )
                }
            }
        }
    }

    fun checkSession() {
        if (authRepository.isLoggedIn()) {
            _uiState.update {
                it.copy(
                    isAuthenticated = true,
                    isDemoMode = authRepository.isDemoMode()
                )
            }
        }
    }

    fun loginWithGoogle(credential: String) {
        if (credential.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Google credential token was not received") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val result = authRepository.googleLogin(credential)
            result.fold(
                onSuccess = { user ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isAuthenticated = true,
                            isDemoMode = false,
                            userEmail = user.email,
                            displayName = user.displayName
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.localizedMessage ?: "Google login failed"
                        )
                    }
                }
            )
        }
    }

    suspend fun getGoogleClientId(): String {
        return authRepository.getGoogleClientId()
    }

    fun login(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Email and password are required") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val result = authRepository.login(email, password)
            result.fold(
                onSuccess = { user ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isAuthenticated = true,
                            isDemoMode = false,
                            userEmail = user.email,
                            displayName = user.displayName
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.localizedMessage ?: "Login failed"
                        )
                    }
                }
            )
        }
    }

    fun register(email: String, password: String, displayName: String) {
        if (email.isBlank() || password.isBlank() || displayName.isBlank()) {
            _uiState.update { it.copy(errorMessage = "All fields are required") }
            return
        }

        if (password.length < 6) {
            _uiState.update { it.copy(errorMessage = "Password must be at least 6 characters") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val result = authRepository.register(email, password, displayName)
            result.fold(
                onSuccess = { user ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isAuthenticated = true,
                            isDemoMode = false,
                            userEmail = user.email,
                            displayName = user.displayName
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.localizedMessage ?: "Registration failed"
                        )
                    }
                }
            )
        }
    }

    fun enterDemoMode(weekStart: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            authRepository.enableDemoMode()
            // Seed local mock data for zero-friction exploration
            scheduleRepository.seedDemoSchedule(weekStart)
            habitRepository.seedDemoHabits(weekStart)
            todoRepository.seedDemoTodos(weekStart)

            _uiState.update {
                it.copy(
                    isLoading = false,
                    isAuthenticated = true,
                    isDemoMode = true,
                    displayName = "Demo Explorer",
                    userEmail = "demo@dayflowlive.com"
                )
            }
        }
    }

    fun forgotPassword(email: String) {
        if (_uiState.value.forgotPasswordCooldownSec > 0) {
            return
        }
        if (email.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Please enter your email address") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null, successMessage = null) }
            val result = authRepository.forgotPassword(email)
            result.fold(
                onSuccess = { msg ->
                    _uiState.update { it.copy(isLoading = false, successMessage = msg) }
                    startForgotPasswordCooldown(FORGOT_PASSWORD_COOLDOWN_SECONDS)
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = error.localizedMessage ?: "Request failed"
                        )
                    }
                    if (error is RateLimitedException && (error.retryAfterSeconds ?: 0) > 0) {
                        startForgotPasswordCooldown(error.retryAfterSeconds!!.coerceIn(1, 900))
                    }
                }
            )
        }
    }

    private fun startForgotPasswordCooldown(seconds: Int) {
        forgotPasswordCooldownJob?.cancel()
        if (seconds <= 0) {
            _uiState.update { it.copy(forgotPasswordCooldownSec = 0) }
            return
        }
        forgotPasswordCooldownJob = viewModelScope.launch {
            for (remaining in seconds downTo 1) {
                _uiState.update { it.copy(forgotPasswordCooldownSec = remaining) }
                delay(1000L)
            }
            _uiState.update { it.copy(forgotPasswordCooldownSec = 0) }
        }
    }

    fun setErrorMessage(message: String) {
        _uiState.update { it.copy(errorMessage = message, isLoading = false) }
    }

    fun clearMessages() {
        _uiState.update { it.copy(errorMessage = null, successMessage = null) }
    }

    fun logout(allDevices: Boolean = false) {
        viewModelScope.launch {
            authRepository.logout(allDevices = allDevices)
        }
        _uiState.update {
            AuthUiState(
                isAuthenticated = false,
                isDemoMode = false
            )
        }
    }

    fun markSignedOut(message: String? = null) {
        _uiState.update {
            AuthUiState(
                isAuthenticated = false,
                isDemoMode = false,
                successMessage = message
            )
        }
    }

    companion object {
        const val FORGOT_PASSWORD_COOLDOWN_SECONDS = 60
    }
}
