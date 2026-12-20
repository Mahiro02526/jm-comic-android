package com.carya.jm

import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.android.AndroidPlatform
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.download.DownloadManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.data.update.UpdateManager
import com.carya.jm.ui.navigation.AppNavigation
import com.carya.jm.ui.reader.ReaderVolumeKeyRegistry
import com.carya.jm.ui.theme.JMTheme
import com.carya.jm.ui.update.UpdateDialogHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setHighestRefreshRate()

        PythonService.initialize(AndroidPlatform(this))
        CacheManager.init(this)
        DownloadManager.init(this)
        AppSettings.init(this)
        UpdateManager.init(this)

        // 按配置的 LRU 缓存上限后台修剪阅读图片缓存（保留最近阅读，加快二次打开）
        lifecycleScope.launch(Dispatchers.IO) {
            CacheManager.get().trimReadingCacheIfNeeded(AppSettings.cacheMaxSizeMb)
        }

        // 应用用户已配置的自定义代理（如有）
        val savedProxy = AppSettings.proxyUrl
        if (savedProxy.isNotBlank()) {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    PythonService().setProxy(savedProxy)
                } catch (_: Exception) {
                }
            }
        }

        // 后台测速
        lifecycleScope.launch(Dispatchers.IO) {
            delay(1500)

            try {
                val result = PythonService()
                    .testDomains(PythonService.DOMAIN_CANDIDATES)

                if (result.optBoolean("ok", false)) {
                    AppSettings.domainTestResults =
                        result.optJSONArray("results")?.toString()

                    if (!AppSettings.domainManual) {
                        val best = result.optJSONObject("best")
                        if (best != null) {
                            AppSettings.selectedDomain =
                                best.optString("domain")
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        enableEdgeToEdge()

        setContent {
            val themeMode by AppSettings.themeModeFlow.collectAsState()
            JMTheme(themeMode = themeMode) {
                AppNavigation()

                val updateState by UpdateManager.uiState.collectAsState()
                UpdateDialogHost(updateState)
            }
        }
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
