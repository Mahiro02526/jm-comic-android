package com.carya.jm.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.carya.jm.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 更新功能的 UI 状态（由 [UpdateManager] 单一持有，UI 只读渲染）。 */
sealed interface UpdateUiState {

    /** 无事发生（弹窗全部关闭） */
    data object Idle : UpdateUiState

    /** 手动检查中 */
    data object Checking : UpdateUiState

    /** 当前已是最新版本 */
    data class UpToDate(val currentVersion: String) : UpdateUiState

    /** 检查失败 */
    data class CheckFailed(val message: String) : UpdateUiState

    /** 发现新版本 */
    data class UpdateAvailable(
        val release: ReleaseInfo,
        val currentVersion: String,
    ) : UpdateUiState
}

/**
 * 应用版本检查管理器（进程内单例）。
 *
 * 出于安全与最小权限原则：
 * - 仅响应用户手动触发的「检查更新」（不在启动时静默发起外部请求）
 * - 发现新版本时仅引导用户在系统浏览器中打开官方 GitHub Release 页面，
 *   不请求 REQUEST_INSTALL_PACKAGES，不在应用内通过第三方代理下载或安装 APK。
 */
object UpdateManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    private var appContext: Context? = null
    private var currentVersion: String = ""

    /** 进行中的检查请求（避免重复请求 GitHub）。 */
    @Volatile
    private var fetchInFlight: Deferred<ReleaseInfo>? = null

    /** 最近一次发现的新版本。 */
    private var currentRelease: ReleaseInfo? = null

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        currentVersion = try {
            context.packageManager
                .getPackageInfo(context.packageName, 0)
                .versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }

    /** 手动检查（设置页「检查更新」按钮）。 */
    fun checkForUpdate() {
        scope.launch {
            runCheck()
        }
    }

    /** 「暂不更新」：记录忽略的版本号并关闭弹窗。 */
    fun postponeUpdate() {
        currentRelease?.let { release ->
            AppSettings.ignoredUpdateVersion = release.version
        }
        _uiState.value = UpdateUiState.Idle
    }

    /** 「前往 GitHub 查看」：使用系统浏览器打开已校验的官方 Release 页面。 */
    fun openReleasePage() {
        val context = appContext ?: return
        val url = currentRelease?.releasePageUrl ?: ReleaseInfo.DEFAULT_RELEASES_URL
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
        }
        _uiState.value = UpdateUiState.Idle
    }

    /** 关闭当前弹窗。 */
    fun dismiss() {
        _uiState.value = UpdateUiState.Idle
    }

    private suspend fun runCheck() {
        _uiState.value = UpdateUiState.Checking

        try {
            val release = fetchLatest()
            if (VersionUtils.isNewer(release.version, currentVersion)) {
                currentRelease = release
                _uiState.value = UpdateUiState.UpdateAvailable(release, currentVersion)
            } else {
                _uiState.value = UpdateUiState.UpToDate(currentVersion)
            }
        } catch (_: Exception) {
            _uiState.value = UpdateUiState.CheckFailed("检查更新失败，请检查网络连接")
        } finally {
            if (_uiState.value is UpdateUiState.Checking) {
                _uiState.value = UpdateUiState.Idle
            }
        }
    }

    private suspend fun fetchLatest(): ReleaseInfo {
        fetchInFlight?.let { inFlight ->
            if (inFlight.isActive) return inFlight.await()
        }

        val deferred = scope.async(Dispatchers.IO) {
            UpdateChecker.fetchLatestRelease()
        }
        fetchInFlight = deferred
        deferred.invokeOnCompletion {
            if (fetchInFlight === deferred) {
                fetchInFlight = null
            }
        }
        return deferred.await()
    }
}
