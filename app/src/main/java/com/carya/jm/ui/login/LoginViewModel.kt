package com.carya.jm.ui.login

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.auth.SecureAuthStore
import com.carya.jm.data.python.PythonService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Top-level UI state for the login flow. */
sealed interface LoginUiState {

    /** Initial / logged-out state — the login form is visible. */
    data object Idle : LoginUiState

    /** Network request in progress. */
    data object Loading : LoginUiState

    /** Login succeeded — show the logged-in view. */
    data class Success(val username: String) : LoginUiState

    /** Login failed — show the error and let the user retry. */
    data class Error(val message: String) : LoginUiState
}

/**
 * Manages login state and mediates between the Compose UI and [PythonService].
 * Only encrypted session cookies are stored (never plaintext passwords).
 */
class LoginViewModel(application: Application) : AndroidViewModel(application) {

    private val python = PythonService()
    private val authStore = SecureAuthStore(application)

    private val _uiState = MutableStateFlow<LoginUiState>(LoginUiState.Idle)
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    init {
        checkStatus()
    }

    /** Attempt to log in with the given credentials. */
    fun login(username: String, password: String) {
        if (username.isBlank() || password.isBlank()) {
            _uiState.value = LoginUiState.Error("用户名和密码不能为空")
            return
        }

        _uiState.value = LoginUiState.Loading
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    python.login(username, password)
                }
                if (result.optBoolean("ok", false)) {
                    authStore.saveSessionJson(result.toString())
                    _uiState.value = LoginUiState.Success(
                        result.optString("username", username)
                    )
                } else {
                    _uiState.value = LoginUiState.Error(
                        result.optString("error", "登录失败，请重试")
                    )
                }
            } catch (e: Exception) {
                _uiState.value = LoginUiState.Error(
                    e.message ?: "发生未知错误"
                )
            }
        }
    }

    /** Log out and return to the login form. */
    fun logout() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { python.logout() }
            } catch (_: Exception) {
            }
            authStore.clear()
            _uiState.value = LoginUiState.Idle
        }
    }

    /** Reset to the idle state after an error. */
    fun resetError() {
        _uiState.value = LoginUiState.Idle
    }

    private fun checkStatus() {
        viewModelScope.launch {
            try {
                val status = withContext(Dispatchers.IO) { python.getLoginStatus() }
                if (status.optBoolean("loggedIn", false)) {
                    _uiState.value = LoginUiState.Success(
                        status.optString("username", "")
                    )
                    return@launch
                }
            } catch (_: Exception) {
            }

            val savedSession = authStore.loadSessionJson()
            if (!savedSession.isNullOrBlank()) {
                try {
                    val result = withContext(Dispatchers.IO) {
                        python.restoreSession(JSONObject(savedSession))
                    }
                    if (result.optBoolean("ok", false)) {
                        _uiState.value = LoginUiState.Success(
                            result.optString("username", "")
                        )
                        return@launch
                    }
                    authStore.clear()
                } catch (_: Exception) {
                    authStore.clear()
                }
            }
        }
    }
}
