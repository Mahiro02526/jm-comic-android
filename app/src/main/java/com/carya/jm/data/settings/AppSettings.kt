package com.carya.jm.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

/**
 * 应用设置（SharedPreferences 存储，进程内单例）。
 *
 * 在 [MainActivity] 里调用 [init] 一次，之后任何地方通过属性读写；
 * 外观与阅读相关设置同时暴露 [StateFlow] 供 Compose 界面即时响应。
 */
object AppSettings {

    private const val PREFS_NAME = "app_settings"
    private const val KEY_STORE_ZIP_TO_DOWNLOADS = "store_zip_to_downloads"
    private const val KEY_SELECTED_DOMAIN = "selected_domain"
    private const val KEY_DOMAIN_MANUAL = "domain_manual"
    private const val KEY_DOMAIN_TEST_RESULTS = "domain_test_results"
    private const val KEY_IGNORED_UPDATE_VERSION = "ignored_update_version"
    private const val KEY_SEARCH_HISTORY = "search_history"
    private const val SEARCH_HISTORY_MAX = 15

    // 外观、阅读器、缓存与代理
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_GRID_COLUMNS = "grid_columns"
    private const val KEY_READER_MODE = "reader_mode"
    private const val KEY_READER_KEEP_SCREEN_ON = "reader_keep_screen_on"
    private const val KEY_READER_VOLUME_KEY_NAV = "reader_volume_key_nav"
    private const val KEY_CACHE_MAX_SIZE_MB = "cache_max_size_mb"
    private const val KEY_PROXY_URL = "proxy_url"

    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"
    const val THEME_AMOLED = "amoled"

    const val READER_VERTICAL = "vertical"
    const val READER_PAGED_LTR = "paged_ltr"
    const val READER_PAGED_RTL = "paged_rtl"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _themeModeFlow = MutableStateFlow(THEME_SYSTEM)
    val themeModeFlow: StateFlow<String> = _themeModeFlow.asStateFlow()

    private val _gridColumnsFlow = MutableStateFlow(2)
    val gridColumnsFlow: StateFlow<Int> = _gridColumnsFlow.asStateFlow()

    private val _readerModeFlow = MutableStateFlow(READER_VERTICAL)
    val readerModeFlow: StateFlow<String> = _readerModeFlow.asStateFlow()

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    val p = context.applicationContext
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    prefs = p
                    _themeModeFlow.value = p.getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM
                    _gridColumnsFlow.value = p.getInt(KEY_GRID_COLUMNS, 2).coerceIn(2, 3)
                    _readerModeFlow.value = p.getString(KEY_READER_MODE, READER_VERTICAL) ?: READER_VERTICAL
                }
            }
        }
    }

    private fun prefs(): SharedPreferences =
        prefs ?: throw IllegalStateException("AppSettings 未初始化，请先在 Application/MainActivity 调用 init()")

    // ---- 外观 ----

    /** 主题模式：system / light / dark / amoled */
    var themeMode: String
        get() = prefs().getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM
        set(value) {
            prefs().edit().putString(KEY_THEME_MODE, value).apply()
            _themeModeFlow.value = value
        }

    /** 漫画封面网格列数：2 或 3 */
    var gridColumns: Int
        get() = prefs().getInt(KEY_GRID_COLUMNS, 2).coerceIn(2, 3)
        set(value) {
            val clamped = value.coerceIn(2, 3)
            prefs().edit().putInt(KEY_GRID_COLUMNS, clamped).apply()
            _gridColumnsFlow.value = clamped
        }

    // ---- 阅读器 ----

    /** 阅读模式：vertical（竖向条漫）/ paged_ltr（左→右翻页）/ paged_rtl（右→左日漫） */
    var readerMode: String
        get() = prefs().getString(KEY_READER_MODE, READER_VERTICAL) ?: READER_VERTICAL
        set(value) {
            prefs().edit().putString(KEY_READER_MODE, value).apply()
            _readerModeFlow.value = value
        }

    /** 阅读时保持屏幕常亮 */
    var readerKeepScreenOn: Boolean
        get() = prefs().getBoolean(KEY_READER_KEEP_SCREEN_ON, true)
        set(value) {
            prefs().edit().putBoolean(KEY_READER_KEEP_SCREEN_ON, value).apply()
        }

    /** 阅读时允许音量键翻页/滚动 */
    var readerVolumeKeyNav: Boolean
        get() = prefs().getBoolean(KEY_READER_VOLUME_KEY_NAV, true)
        set(value) {
            prefs().edit().putBoolean(KEY_READER_VOLUME_KEY_NAV, value).apply()
        }

    // ---- 缓存与代理 ----

    /** 阅读图片 LRU 缓存上限（MB），0 表示每次启动清理，默认 300 MB */
    var cacheMaxSizeMb: Int
        get() = prefs().getInt(KEY_CACHE_MAX_SIZE_MB, 300)
        set(value) {
            prefs().edit().putInt(KEY_CACHE_MAX_SIZE_MB, value.coerceAtLeast(0)).apply()
        }

    /** 可选的自定义 HTTP/SOCKS5 代理地址，空字符串表示直连 */
    var proxyUrl: String
        get() = prefs().getString(KEY_PROXY_URL, "") ?: ""
        set(value) {
            prefs().edit().putString(KEY_PROXY_URL, value.trim()).apply()
        }

    // ---- 下载 ----

    /** 是否在设备的默认下载目录（Downloads/JM）额外存一份 zip。默认关闭（不存储）。 */
    var storeZipToDownloads: Boolean
        get() = prefs().getBoolean(KEY_STORE_ZIP_TO_DOWNLOADS, false)
        set(value) {
            prefs().edit().putBoolean(KEY_STORE_ZIP_TO_DOWNLOADS, value).apply()
        }

    // ---- 域名 ----

    /** 当前正在使用的 API 域名；null 表示还没测速/选择（用 jmcomic 默认）。 */
    var selectedDomain: String?
        get() = prefs().getString(KEY_SELECTED_DOMAIN, null)
        set(value) {
            prefs().edit().putString(KEY_SELECTED_DOMAIN, value).apply()
        }

    /** 是否手动指定了域名（手动选择后，启动自动测速不再覆盖）。 */
    var domainManual: Boolean
        get() = prefs().getBoolean(KEY_DOMAIN_MANUAL, false)
        set(value) {
            prefs().edit().putBoolean(KEY_DOMAIN_MANUAL, value).apply()
        }

    /** 最近一次测速结果（test_domains 返回的 results 数组 JSON 字符串）。 */
    var domainTestResults: String?
        get() = prefs().getString(KEY_DOMAIN_TEST_RESULTS, null)
        set(value) {
            prefs().edit().putString(KEY_DOMAIN_TEST_RESULTS, value).apply()
        }

    // ---- 版本更新 ----

    var ignoredUpdateVersion: String?
        get() = prefs().getString(KEY_IGNORED_UPDATE_VERSION, null)
        set(value) {
            prefs().edit().putString(KEY_IGNORED_UPDATE_VERSION, value).apply()
        }

    // ---- 搜索历史 ----

    /** 获取搜索历史列表（最新在前）。 */
    fun getSearchHistory(): List<String> {
        val raw = prefs().getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 添加一条搜索历史：去重后插入最前，超过上限则删除最旧的。 */
    fun addSearchHistory(keyword: String) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return
        val current = getSearchHistory().toMutableList()
        current.remove(trimmed)
        current.add(0, trimmed)
        if (current.size > SEARCH_HISTORY_MAX) {
            current.subList(SEARCH_HISTORY_MAX, current.size).clear()
        }
        val arr = JSONArray()
        current.forEach { arr.put(it) }
        prefs().edit().putString(KEY_SEARCH_HISTORY, arr.toString()).apply()
    }

    /** 清空搜索历史。 */
    fun clearSearchHistory() {
        prefs().edit().remove(KEY_SEARCH_HISTORY).apply()
    }
}
