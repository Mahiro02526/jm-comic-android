package com.carya.jm.ui.auth

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.auth.SecureAuthStore
import com.carya.jm.data.model.UserInfo
import com.carya.jm.data.model.parseUserInfo
import com.carya.jm.data.python.PythonService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** UI state for authentication, observed by both LoginScreen and ProfileScreen. */
data class AuthUiState(
    val isLoggedIn: Boolean = false,
    val isLoading: Boolean = false,
    val userInfo: UserInfo? = null,
    val error: String? = null,
)

/**
 * Shared authentication ViewModel.
 *
 * Session persistence strategy:
 *
 * 1. **In-process check** — if the Python client is still alive (same process),
 *    `login_status` returns instantly with no network I/O.
 * 2. **Encrypted cookie restore** — if an encrypted session exists in
 *    [SecureAuthStore], inject the cookies into a fresh client without storing
 *    or replaying plaintext user passwords.
 *
 * If the session expires, the user signs in manually.
 */
class AuthViewModel(application: Application) : AndroidViewModel(application) {

    private val python = PythonService()
    private val authStore = SecureAuthStore(application)

    private val _state = MutableStateFlow(AuthUiState())
    val state: StateFlow<AuthUiState> = _state.asStateFlow()

    init {
        checkStatus()
    }

    /** Attempt to log in with the given credentials (manual login from UI). */
    fun login(username: String, password: String) {
        if (username.isBlank() || password.isBlank()) {
            _state.value = _state.value.copy(
                error = "用户名和密码不能为空",
                isLoading = false,
            )
            return
        }

        _state.value = _state.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    python.login(username, password)
                }
                if (result.optBoolean("ok", false)) {
                    val userInfo = parseUserInfo(result)
                    // 仅加密保存会话 cookies，绝不持久化明文密码
                    authStore.saveSessionJson(result.toString())
                    _state.value = AuthUiState(
                        isLoggedIn = true,
                        userInfo = userInfo,
                    )
                } else {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        error = result.optString("error", "登录失败，请重试"),
                    )
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = e.message ?: "发生未知错误",
                )
            }
        }
    }

    /** Log out and clear saved encrypted session. */
    fun logout() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { python.logout() }
            } catch (_: Exception) {
                // Even if the Python call fails, reset the UI state.
            }
            authStore.clear()
            _state.value = AuthUiState()
        }
    }

    /** Clear any error message (e.g. when user starts typing again). */
    fun resetError() {
        _state.value = _state.value.copy(error = null)
    }

    /**
     * Session restore flow:
     * 1. In-process Python session check (instant, no network).
     * 2. Encrypted session cookie restore from [SecureAuthStore].
     */
    private fun checkStatus() {
        viewModelScope.launch {
            // Step 1: Check if the Python session is still active in-process.
            try {
                val status = withContext(Dispatchers.IO) { python.getLoginStatus() }
                if (status.optBoolean("loggedIn", false)) {
                    val userInfo = parseUserInfo(status)
                    _state.value = AuthUiState(
                        isLoggedIn = true,
                        userInfo = userInfo,
                    )
                    return@launch
                }
            } catch (_: Exception) {
                // Python might not be started yet; fall through.
            }

            // Step 2: Restore saved encrypted session cookies.
            val savedSession = authStore.loadSessionJson()
            if (!savedSession.isNullOrBlank()) {
                try {
                    val sessionJson = JSONObject(savedSession)
                    val result = withContext(Dispatchers.IO) {
                        python.restoreSession(sessionJson)
                    }
                    if (result.optBoolean("ok", false)) {
                        val userInfo = parseUserInfo(result)
                        _state.value = AuthUiState(
                            isLoggedIn = true,
                            userInfo = userInfo,
                        )
                        return@launch
                    }
                    // Only wipe saved encrypted cookies when server explicitly confirms expiration
                    if (result.optBoolean("expired", false)) {
                        authStore.clear()
                    }
                } catch (_: Exception) {
                    // Keep saved encrypted session on transient network/startup errors
                }
            }
        }
    }
}
