package com.carya.jm

import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.download.DownloadManager
import com.carya.jm.data.network.DomainProbeResult
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.data.update.UpdateManager
import com.carya.jm.ui.navigation.AppNavigation
import com.carya.jm.ui.reader.ReaderVolumeKeyRegistry
import com.carya.jm.ui.theme.JMTheme
import com.carya.jm.ui.update.UpdateDialogHost
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setHighestRefreshRate()

        PythonService.initialize(AndroidPlatform(this))
        CacheManager.init(this)
        DownloadManager.init(this)
        AppSettings.init(this)
        NetworkManager.init(this)
        UpdateManager.init(this)

        // 后台修剪阅读 LRU 缓存，自愈校验离线下载列表，同步网络配置到 Python，并预热图片 CDN 长连接池
        lifecycleScope.launch(Dispatchers.IO) {
            DownloadManager.get().getDownloads()
            CacheManager.get().trimReadingCacheIfNeeded(AppSettings.cacheMaxSizeMb)
            NetworkManager.syncToPython()
            if (!NetworkManager.isDataSaverActive(applicationContext)) {
                NetworkManager.warmUpActiveConnections()
            }
        }

        // 启动后智能轻量测速（6 小时 TTL 缓存 + 省流/手动/全局代理下跳过 + 仅当优选线路变化时才重建连接池）
        lifecycleScope.launch(Dispatchers.IO) {
            delay(1500)
            try {
                if (AppSettings.domainManual || AppSettings.routingMode != AppSettings.ROUTING_AUTO) {
                    return@launch
                }
                if (NetworkManager.isDataSaverActive(applicationContext)) {
                    return@launch
                }
                val now = System.currentTimeMillis()
                val probeTtlMs = 6L * 60L * 60L * 1000L // 6 hours
                val hasExistingSelection = !AppSettings.selectedDomain.isNullOrBlank() &&
                    !AppSettings.selectedImageCdn.isNullOrBlank()
                if (hasExistingSelection && (now - AppSettings.lastProbeTimestampMs) < probeTtlMs) {
                    return@launch
                }

                val prevApi = AppSettings.selectedDomain
                val prevCdn = AppSettings.selectedImageCdn

                val apiCandidates = buildList {
                    addAll(NetworkManager.API_DOMAIN_CANDIDATES)
                    if (AppSettings.customApiDomain.isNotBlank()) add(AppSettings.customApiDomain)
                }
                val cdnCandidates = buildList {
                    addAll(NetworkManager.IMAGE_CDN_CANDIDATES)
                    if (AppSettings.customImageCdn.isNotBlank()) add(AppSettings.customImageCdn)
                }

                val apiResults = NetworkManager.probeHosts(apiCandidates, probesPerHost = 2, isImageCdn = false)
                if (apiResults.isNotEmpty()) {
                    AppSettings.domainTestResults = DomainProbeResult.toJsonString(apiResults)
                    apiResults.firstOrNull { it.success }?.let { best ->
                        AppSettings.selectedDomain = best.domain
                    }
                }

                val cdnResults = NetworkManager.probeHosts(cdnCandidates, probesPerHost = 2, isImageCdn = true)
                if (cdnResults.isNotEmpty()) {
                    AppSettings.imageCdnTestResults = DomainProbeResult.toJsonString(cdnResults)
                    cdnResults.firstOrNull { it.success }?.let { best ->
                        AppSettings.selectedImageCdn = best.domain
                    }
                }

                AppSettings.lastProbeTimestampMs = System.currentTimeMillis()

                // 仅当优选结果发生实际变化时才重建连接池与 Python 会话，避免无谓驱逐热 HTTP/2 连接与内存缓存
                val apiChanged = AppSettings.selectedDomain != prevApi
                val cdnChanged = AppSettings.selectedImageCdn != prevCdn
                if (apiChanged || cdnChanged) {
                    if (cdnChanged) {
                        NetworkManager.rebuild()
                    }
                    NetworkManager.syncToPython()
                }
            } catch (_: Exception) {
            }
        }

        enableEdgeToEdge()

        setContent {
            val themeMode by AppSettings.themeModeFlow.collectAsState()
            val secureScreen by AppSettings.secureScreenFlow.collectAsState()

            LaunchedEffect(secureScreen) {
                if (secureScreen) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            var isUnlocked by remember { mutableStateOf(!AppSettings.appLockEnabled) }
            var lockError by remember { mutableStateOf<String?>(null) }

            LaunchedEffect(Unit) {
                if (!isUnlocked) {
                    triggerBiometricUnlock(
                        onSuccess = {
                            isUnlocked = true
                            lockError = null
                        },
                        onFailure = { msg -> lockError = msg },
                    )
                }
            }

            JMTheme(themeMode = themeMode) {
                if (isUnlocked) {
                    AppNavigation()

                    val updateState by UpdateManager.uiState.collectAsState()
                    UpdateDialogHost(updateState)
                } else {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = "已锁定",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(56.dp),
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = "YOMII 已锁定",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = lockError ?: "请使用指纹、面容或设备锁屏密码解锁",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(24.dp))
                            Button(
                                onClick = {
                                    lockError = null
                                    triggerBiometricUnlock(
                                        onSuccess = {
                                            isUnlocked = true
                                            lockError = null
                                        },
                                        onFailure = { msg -> lockError = msg },
                                    )
                                },
                            ) {
                                Text("验证解锁")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun triggerBiometricUnlock(
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        }

        val bm = BiometricManager.from(this)
        if (bm.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            // Device has no lock screen / biometric enrolled — never lock user out
            onSuccess()
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFailure(errString.toString())
                }

                override fun onAuthenticationFailed() {
                    onFailure("验证未通过，请重试")
                }
            },
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("解锁 YOMII")
            .setSubtitle("验证身份以继续阅读")
            .setAllowedAuthenticators(authenticators)
            .build()

        prompt.authenticate(info)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handler = ReaderVolumeKeyRegistry.onVolumeStep
        if (handler != null && AppSettings.readerVolumeKeyNav) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) handler(1)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN) handler(-1)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun setHighestRefreshRate() {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }

        val highestMode = display
            ?.supportedModes
            ?.maxByOrNull { it.refreshRate }
            ?: return

        window.attributes = window.attributes.apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                preferredDisplayModeId = highestMode.modeId
            }
            preferredRefreshRate = highestMode.refreshRate
        }
    }
}
