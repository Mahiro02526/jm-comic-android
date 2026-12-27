package com.carya.jm.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 应用设置（SharedPreferences 存储，进程内单例）。
 *
 * 在 [MainActivity] 里调用 [init] 一次，之后任何地方通过属性读写；
 * 外观、阅读与隐私设置同时暴露 [StateFlow] 供 Compose 界面即时响应。
 */
object AppSettings {

    private const val PREFS_NAME = "app_settings"
    private const val KEY_STORE_ZIP_TO_DOWNLOADS = "store_zip_to_downloads"
    private const val KEY_SELECTED_DOMAIN = "selected_domain"
    private const val KEY_DOMAIN_MANUAL = "domain_manual"
    private const val KEY_DOMAIN_TEST_RESULTS = "domain_test_results"
    private const val KEY_IGNORED_UPDATE_VERSION = "ignored_update_version"
    private const val KEY_SEARCH_HISTORY = "search_history"
    private const val SEARCH_HISTORY_MAX = 20
    private const val KEY_LAST_HOME_PAGE = "last_home_page"
    private const val KEY_LAST_CATEGORY_PAGE = "last_category_page"

    // 外观与阅读器
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_GRID_COLUMNS = "grid_columns"
    private const val KEY_READER_MODE = "reader_mode"
    private const val KEY_READER_KEEP_SCREEN_ON = "reader_keep_screen_on"
    private const val KEY_READER_VOLUME_KEY_NAV = "reader_volume_key_nav"
    private const val KEY_READER_AUTO_SCROLL_SPEED = "reader_auto_scroll_speed"
    private const val KEY_READER_BRIGHTNESS = "reader_brightness"
    private const val KEY_READER_WARM_FILTER = "reader_warm_filter"
    private const val KEY_READER_CROP_MARGINS = "reader_crop_margins"

    // 内存与磁盘缓存
    private const val KEY_MEM_CACHE_ENABLED = "mem_cache_enabled"
    private const val KEY_MEM_CACHE_MAX_MB = "mem_cache_max_mb"
    private const val KEY_COVER_DISK_CACHE_ENABLED = "cover_disk_cache_enabled"
    private const val KEY_COVER_DISK_CACHE_MAX_MB = "cover_disk_cache_max_mb"
    private const val KEY_CACHE_MAX_SIZE_MB = "cache_max_size_mb"

    // 网络优化、分流与 DoH
    private const val KEY_PROXY_URL = "proxy_url"
    private const val KEY_ROUTING_MODE = "routing_mode"
    private const val KEY_HTTP2_ENABLED = "http2_enabled"
    private const val KEY_DOH_ENABLED = "doh_enabled"
    private const val KEY_DOH_URL = "doh_url"
    private const val KEY_SELECTED_IMAGE_CDN = "selected_image_cdn"
    private const val KEY_CUSTOM_API_DOMAIN = "custom_api_domain"
    private const val KEY_CUSTOM_IMAGE_CDN = "custom_image_cdn"
    private const val KEY_IMAGE_CDN_TEST_RESULTS = "image_cdn_test_results"
    private const val KEY_LAST_PROBE_TIMESTAMP_MS = "last_probe_timestamp_ms"

    // 省流与预加载策略
    private const val KEY_DATA_SAVER_MODE = "data_saver_mode"
    private const val KEY_DETAIL_PRELOAD_MODE = "detail_preload_mode"
    private const val KEY_READER_PREFETCH_PAGES = "reader_prefetch_pages"

    // 下载格式与队列偏好
    private const val KEY_DEFAULT_DL_IMAGE_FORMAT = "default_dl_image_format"
    private const val KEY_DL_IMAGE_QUALITY = "dl_image_quality"
    private const val KEY_DEFAULT_DL_EXPORT_FORMAT = "default_dl_export_format"
    private const val KEY_EXPORT_PER_CHAPTER = "export_per_chapter"
    private const val KEY_DL_WIFI_ONLY = "dl_wifi_only"
    private const val KEY_DL_MAX_CONCURRENT = "dl_max_concurrent"

    // 隐私与安全
    private const val KEY_INCOGNITO_MODE = "incognito_mode"
    private const val KEY_SECURE_SCREEN = "secure_screen"
    private const val KEY_APP_LOCK_ENABLED = "app_lock_enabled"

    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"
    const val THEME_AMOLED = "amoled"

    const val READER_VERTICAL = "vertical"
    const val READER_PAGED_LTR = "paged_ltr"
    const val READER_PAGED_RTL = "paged_rtl"

    const val ROUTING_AUTO = "auto"
    const val ROUTING_DIRECT = "direct"
    const val ROUTING_PROXY_ALL = "proxy_all"
    const val ROUTING_SPLIT_API_PROXY = "split_api_proxy"
    const val ROUTING_SPLIT_IMG_PROXY = "split_img_proxy"
    const val ROUTING_MANUAL = "manual"

    const val DEFAULT_DOH_URL = "https://cloudflare-dns.com/dns-query"

    const val DATA_SAVER_AUTO = "auto"
    const val DATA_SAVER_OFF = "off"
    const val DATA_SAVER_ON = "on"

    const val DETAIL_PRELOAD_OFF = "off"
    const val DETAIL_PRELOAD_WIFI_META = "wifi_meta"
    const val DETAIL_PRELOAD_WIFI_IMAGES = "wifi_images"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _themeModeFlow = MutableStateFlow(THEME_SYSTEM)
    val themeModeFlow: StateFlow<String> = _themeModeFlow.asStateFlow()

    private val _gridColumnsFlow = MutableStateFlow(2)
    val gridColumnsFlow: StateFlow<Int> = _gridColumnsFlow.asStateFlow()

    private val _readerModeFlow = MutableStateFlow(READER_VERTICAL)
    val readerModeFlow: StateFlow<String> = _readerModeFlow.asStateFlow()

    private val _incognitoModeFlow = MutableStateFlow(false)
    val incognitoModeFlow: StateFlow<Boolean> = _incognitoModeFlow.asStateFlow()

    private val _secureScreenFlow = MutableStateFlow(false)
    val secureScreenFlow: StateFlow<Boolean> = _secureScreenFlow.asStateFlow()

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    val p = context.applicationContext
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    prefs = p
                    syncFlowsFromPrefs(p)
                }
            }
        }
    }

    private fun syncFlowsFromPrefs(p: SharedPreferences) {
        _themeModeFlow.value = p.getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM
        _gridColumnsFlow.value = p.getInt(KEY_GRID_COLUMNS, 2).coerceIn(2, 3)
        _readerModeFlow.value = p.getString(KEY_READER_MODE, READER_VERTICAL) ?: READER_VERTICAL
        _incognitoModeFlow.value = p.getBoolean(KEY_INCOGNITO_MODE, false)
        _secureScreenFlow.value = p.getBoolean(KEY_SECURE_SCREEN, false)
    }

    private fun prefs(): SharedPreferences =
        prefs ?: throw IllegalStateException("AppSettings 未初始化，请先在 Application/MainActivity 调用 init()")

    // ---- 外观 ----

    var themeMode: String
        get() = prefs().getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM
        set(value) {
            prefs().edit().putString(KEY_THEME_MODE, value).apply()
            _themeModeFlow.value = value
        }

    var gridColumns: Int
        get() = prefs().getInt(KEY_GRID_COLUMNS, 2).coerceIn(2, 3)
        set(value) {
            val clamped = value.coerceIn(2, 3)
            prefs().edit().putInt(KEY_GRID_COLUMNS, clamped).apply()
            _gridColumnsFlow.value = clamped
        }

    // ---- 阅读器 ----

    var readerMode: String
        get() = prefs().getString(KEY_READER_MODE, READER_VERTICAL) ?: READER_VERTICAL
        set(value) {
            prefs().edit().putString(KEY_READER_MODE, value).apply()
            _readerModeFlow.value = value
        }

    var readerKeepScreenOn: Boolean
        get() = prefs().getBoolean(KEY_READER_KEEP_SCREEN_ON, true)
        set(value) {
            prefs().edit().putBoolean(KEY_READER_KEEP_SCREEN_ON, value).apply()
        }

    var readerVolumeKeyNav: Boolean
        get() = prefs().getBoolean(KEY_READER_VOLUME_KEY_NAV, true)
        set(value) {
            prefs().edit().putBoolean(KEY_READER_VOLUME_KEY_NAV, value).apply()
        }

    /** 条漫自动滚动速度倍率（0.3f ~ 4.0f，默认 1.0f） */
    var readerAutoScrollSpeed: Float
        get() = prefs().getFloat(KEY_READER_AUTO_SCROLL_SPEED, 1.0f).coerceIn(0.3f, 4.0f)
        set(value) {
            prefs().edit().putFloat(KEY_READER_AUTO_SCROLL_SPEED, value.coerceIn(0.3f, 4.0f)).apply()
        }

    /** 阅读器自定义亮度：-1f 表示跟随系统，否则 0.05f ~ 1.0f */
    var readerBrightness: Float
        get() = prefs().getFloat(KEY_READER_BRIGHTNESS, -1f)
        set(value) {
            val clamped = if (value < 0f) -1f else value.coerceIn(0.05f, 1.0f)
            prefs().edit().putFloat(KEY_READER_BRIGHTNESS, clamped).apply()
        }

    /** 护眼暖色滤镜强度（0f = 关闭，最大 0.45f） */
    var readerWarmFilter: Float
        get() = prefs().getFloat(KEY_READER_WARM_FILTER, 0f).coerceIn(0f, 0.45f)
        set(value) {
            prefs().edit().putFloat(KEY_READER_WARM_FILTER, value.coerceIn(0f, 0.45f)).apply()
        }

    /** 自动裁切漫画页面白边 */
    var readerCropMargins: Boolean
        get() = prefs().getBoolean(KEY_READER_CROP_MARGINS, false)
        set(value) {
            prefs().edit().putBoolean(KEY_READER_CROP_MARGINS, value).apply()
        }

    // ---- 内存与磁盘缓存 ----

    /** 是否开启图片内存缓存（Coil RAM Cache） */
    var memCacheEnabled: Boolean
        get() = prefs().getBoolean(KEY_MEM_CACHE_ENABLED, true)
        set(value) {
            prefs().edit().putBoolean(KEY_MEM_CACHE_ENABLED, value).apply()
        }

    /** 内存缓存上限（MB，默认 128 MB，运行时自动按设备内存安全截断） */
    var memCacheMaxMb: Int
        get() = prefs().getInt(KEY_MEM_CACHE_MAX_MB, 128).coerceIn(16, 1024)
        set(value) {
            prefs().edit().putInt(KEY_MEM_CACHE_MAX_MB, value.coerceIn(16, 1024)).apply()
        }

    /** 是否开启封面磁盘缓存（Coil Disk Cache） */
    var coverDiskCacheEnabled: Boolean
        get() = prefs().getBoolean(KEY_COVER_DISK_CACHE_ENABLED, true)
        set(value) {
            prefs().edit().putBoolean(KEY_COVER_DISK_CACHE_ENABLED, value).apply()
        }

    /** 封面磁盘缓存上限（MB，默认 250 MB） */
    var coverDiskCacheMaxMb: Int
        get() = prefs().getInt(KEY_COVER_DISK_CACHE_MAX_MB, 250).coerceIn(50, 2048)
        set(value) {
            prefs().edit().putInt(KEY_COVER_DISK_CACHE_MAX_MB, value.coerceIn(50, 2048)).apply()
        }

    /** 阅读图片 LRU 磁盘缓存上限（MB），0 表示每次启动清理，默认 300 MB */
    var cacheMaxSizeMb: Int
        get() = prefs().getInt(KEY_CACHE_MAX_SIZE_MB, 300).coerceAtLeast(0)
        set(value) {
            prefs().edit().putInt(KEY_CACHE_MAX_SIZE_MB, value.coerceAtLeast(0)).apply()
        }

    // ---- 网络优化、分流与 DoH ----

    var proxyUrl: String
        get() = prefs().getString(KEY_PROXY_URL, "") ?: ""
        set(value) {
            prefs().edit().putString(KEY_PROXY_URL, value.trim()).apply()
        }

    /** 分流模式：auto / direct / proxy_all / split_api_proxy / split_img_proxy / manual */
    var routingMode: String
        get() = prefs().getString(KEY_ROUTING_MODE, ROUTING_AUTO) ?: ROUTING_AUTO
        set(value) {
            prefs().edit().putString(KEY_ROUTING_MODE, value).apply()
        }

    /** 启用 HTTP/2 连接复用 */
    var http2Enabled: Boolean
        get() = prefs().getBoolean(KEY_HTTP2_ENABLED, true)
        set(value) {
            prefs().edit().putBoolean(KEY_HTTP2_ENABLED, value).apply()
        }

    /** 启用 DNS-over-HTTPS (DoH) 查询 */
    var dohEnabled: Boolean
        get() = prefs().getBoolean(KEY_DOH_ENABLED, false)
        set(value) {
            prefs().edit().putBoolean(KEY_DOH_ENABLED, value).apply()
        }

    /** DoH 服务器 HTTPS 地址 */
    var dohUrl: String
        get() = prefs().getString(KEY_DOH_URL, DEFAULT_DOH_URL) ?: DEFAULT_DOH_URL
        set(value) {
            val cleaned = value.trim().ifEmpty { DEFAULT_DOH_URL }
            prefs().edit().putString(KEY_DOH_URL, cleaned).apply()
        }

    /** 当前使用的图片 CDN 域名；null 表示使用源站默认 */
    var selectedImageCdn: String?
        get() = prefs().getString(KEY_SELECTED_IMAGE_CDN, null)
        set(value) {
            prefs().edit().putString(KEY_SELECTED_IMAGE_CDN, value?.trim()?.ifEmpty { null }).apply()
        }

    /** 用户手动添加的自定义 API 域名（可为空） */
    var customApiDomain: String
        get() = prefs().getString(KEY_CUSTOM_API_DOMAIN, "") ?: ""
        set(value) {
            prefs().edit().putString(KEY_CUSTOM_API_DOMAIN, value.trim()).apply()
        }

    /** 用户手动添加的自定义图片 CDN 域名（可为空） */
    var customImageCdn: String
        get() = prefs().getString(KEY_CUSTOM_IMAGE_CDN, "") ?: ""
        set(value) {
            prefs().edit().putString(KEY_CUSTOM_IMAGE_CDN, value.trim()).apply()
        }

    /** 最近一次图片 CDN 测速结果 JSON 数组 */
    var imageCdnTestResults: String?
        get() = prefs().getString(KEY_IMAGE_CDN_TEST_RESULTS, null)
        set(value) {
            prefs().edit().putString(KEY_IMAGE_CDN_TEST_RESULTS, value).apply()
        }

    /** 最近一次自动/手动测速时间戳（毫秒），用于启动 6 小时 TTL 免重复探测 */
    var lastProbeTimestampMs: Long
        get() = prefs().getLong(KEY_LAST_PROBE_TIMESTAMP_MS, 0L)
        set(value) {
            prefs().edit().putLong(KEY_LAST_PROBE_TIMESTAMP_MS, value).apply()
        }

    // ---- 省流与预加载策略 ----

    /** 省流模式：auto（移动流量自动省流）/ off（关闭）/ on（始终省流） */
    var dataSaverMode: String
        get() = prefs().getString(KEY_DATA_SAVER_MODE, DATA_SAVER_AUTO) ?: DATA_SAVER_AUTO
        set(value) {
            prefs().edit().putString(KEY_DATA_SAVER_MODE, value).apply()
        }

    /** 详情页预加载策略：off（关闭）/ wifi_meta（仅 Wi-Fi 预加载目录，默认）/ wifi_images（仅 Wi-Fi 预加载前 3 页） */
    var detailPreloadMode: String
        get() = prefs().getString(KEY_DETAIL_PRELOAD_MODE, DETAIL_PRELOAD_WIFI_META) ?: DETAIL_PRELOAD_WIFI_META
        set(value) {
            prefs().edit().putString(KEY_DETAIL_PRELOAD_MODE, value).apply()
        }

    /** 阅读器滑动预加载提前页数（2 / 4 / 6 / 10，默认 6；省流模式下自动限制为 2 页） */
    var readerPrefetchPages: Int
        get() = prefs().getInt(KEY_READER_PREFETCH_PAGES, 6).coerceIn(2, 12)
        set(value) {
            prefs().edit().putInt(KEY_READER_PREFETCH_PAGES, value.coerceIn(2, 12)).apply()
        }

    /** 首页最近浏览页码（供「快速跳转」弹窗一键回到上次看到的位置） */
    var lastHomePage: Int
        get() = prefs().getInt(KEY_LAST_HOME_PAGE, 1).coerceAtLeast(1)
        set(value) {
            prefs().edit().putInt(KEY_LAST_HOME_PAGE, value.coerceAtLeast(1)).apply()
        }

    /** 分类页最近浏览页码（供「快速跳转」弹窗一键回到上次看到的位置） */
    var lastCategoryPage: Int
        get() = prefs().getInt(KEY_LAST_CATEGORY_PAGE, 1).coerceAtLeast(1)
        set(value) {
            prefs().edit().putInt(KEY_LAST_CATEGORY_PAGE, value.coerceAtLeast(1)).apply()
        }

    /** 当前生效的 API 域名（优先手动/自定义/优选） */
    fun activeApiDomain(): String? =
        selectedDomain?.trim()?.takeIf { it.isNotEmpty() }
            ?: customApiDomain.trim().takeIf { it.isNotEmpty() }

    /** 当前生效的图片 CDN 域名 */
    fun activeImageCdn(): String? =
        selectedImageCdn?.trim()?.takeIf { it.isNotEmpty() }
            ?: customImageCdn.trim().takeIf { it.isNotEmpty() }

    // ---- 下载与格式转换偏好 ----

    var storeZipToDownloads: Boolean
        get() = prefs().getBoolean(KEY_STORE_ZIP_TO_DOWNLOADS, false)
        set(value) {
            prefs().edit().putBoolean(KEY_STORE_ZIP_TO_DOWNLOADS, value).apply()
        }

    /** 默认下载图片转换格式：original / webp / jpg / png */
    var defaultDownloadImageFormat: String
        get() = prefs().getString(KEY_DEFAULT_DL_IMAGE_FORMAT, "original") ?: "original"
        set(value) {
            prefs().edit().putString(KEY_DEFAULT_DL_IMAGE_FORMAT, value).apply()
        }

    /** 图片转换压缩质量（60 ~ 100，默认 92） */
    var downloadImageQuality: Int
        get() = prefs().getInt(KEY_DL_IMAGE_QUALITY, 92).coerceIn(60, 100)
        set(value) {
            prefs().edit().putInt(KEY_DL_IMAGE_QUALITY, value.coerceIn(60, 100)).apply()
        }

    /** 默认下载导出格式：none / cbz / zip / pdf / epub */
    var defaultDownloadExportFormat: String
        get() {
            val saved = prefs().getString(KEY_DEFAULT_DL_EXPORT_FORMAT, null)
            if (!saved.isNullOrBlank()) return saved
            return if (storeZipToDownloads) "zip" else "none"
        }
        set(value) {
            prefs().edit().putString(KEY_DEFAULT_DL_EXPORT_FORMAT, value).apply()
        }

    /** 导出时按章节分别生成独立文件（默认开启，遵循 Mihon 分章结构避免多章节合并成巨型文件卡死） */
    var exportPerChapter: Boolean
        get() = prefs().getBoolean(KEY_EXPORT_PER_CHAPTER, true)
        set(value) {
            prefs().edit().putBoolean(KEY_EXPORT_PER_CHAPTER, value).apply()
        }

    /** 仅在 Wi-Fi 下允许后台下载 */
    var downloadWifiOnly: Boolean
        get() = prefs().getBoolean(KEY_DL_WIFI_ONLY, false)
        set(value) {
            prefs().edit().putBoolean(KEY_DL_WIFI_ONLY, value).apply()
        }

    /** 同时下载漫画并发上限（1 ~ 3） */
    var downloadMaxConcurrent: Int
        get() = prefs().getInt(KEY_DL_MAX_CONCURRENT, 2).coerceIn(1, 3)
        set(value) {
            prefs().edit().putInt(KEY_DL_MAX_CONCURRENT, value.coerceIn(1, 3)).apply()
        }

    // ---- 隐私与安全 ----

    /** 无痕阅读模式：开启后不记录观看历史与阅读进度 */
    var incognitoMode: Boolean
        get() = prefs().getBoolean(KEY_INCOGNITO_MODE, false)
        set(value) {
            prefs().edit().putBoolean(KEY_INCOGNITO_MODE, value).apply()
            _incognitoModeFlow.value = value
        }

    /** 屏幕隐私保护（FLAG_SECURE）：隐藏多任务预览图并阻止截屏 */
    var secureScreen: Boolean
        get() = prefs().getBoolean(KEY_SECURE_SCREEN, false)
        set(value) {
            prefs().edit().putBoolean(KEY_SECURE_SCREEN, value).apply()
            _secureScreenFlow.value = value
        }

    /** 生物识别 / 设备锁屏应用锁 */
    var appLockEnabled: Boolean
        get() = prefs().getBoolean(KEY_APP_LOCK_ENABLED, false)
        set(value) {
            prefs().edit().putBoolean(KEY_APP_LOCK_ENABLED, value).apply()
        }

    // ---- 域名 ----

    var selectedDomain: String?
        get() = prefs().getString(KEY_SELECTED_DOMAIN, null)
        set(value) {
            prefs().edit().putString(KEY_SELECTED_DOMAIN, value).apply()
        }

    var domainManual: Boolean
        get() = prefs().getBoolean(KEY_DOMAIN_MANUAL, false)
        set(value) {
            prefs().edit().putBoolean(KEY_DOMAIN_MANUAL, value).apply()
        }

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

    fun getSearchHistory(): List<String> {
        val raw = prefs().getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addSearchHistory(keyword: String) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return
        val current = getSearchHistory().toMutableList()
        current.remove(trimmed)
        current.add(0, trimmed)
        if (current.size > SEARCH_HISTORY_MAX) {
            current.subList(SEARCH_HISTORY_MAX, current.size).clear()
        }
        saveSearchHistory(current)
    }

    /** 删除单条搜索历史。 */
    fun removeSearchHistoryItem(keyword: String) {
        val current = getSearchHistory().toMutableList()
        if (current.remove(keyword)) {
            saveSearchHistory(current)
        }
    }

    fun clearSearchHistory() {
        prefs().edit().remove(KEY_SEARCH_HISTORY).apply()
    }

    fun saveSearchHistory(items: List<String>) {
        val arr = JSONArray()
        items.take(SEARCH_HISTORY_MAX).forEach { arr.put(it) }
        prefs().edit().putString(KEY_SEARCH_HISTORY, arr.toString()).apply()
    }

    // ---- 本地备份与恢复（严格排除任何登录凭证） ----

    fun exportSettingsJson(): JSONObject = JSONObject().apply {
        put(KEY_THEME_MODE, themeMode)
        put(KEY_GRID_COLUMNS, gridColumns)
        put(KEY_READER_MODE, readerMode)
        put(KEY_READER_KEEP_SCREEN_ON, readerKeepScreenOn)
        put(KEY_READER_VOLUME_KEY_NAV, readerVolumeKeyNav)
        put(KEY_READER_AUTO_SCROLL_SPEED, readerAutoScrollSpeed.toDouble())
        put(KEY_READER_BRIGHTNESS, readerBrightness.toDouble())
        put(KEY_READER_WARM_FILTER, readerWarmFilter.toDouble())
        put(KEY_READER_CROP_MARGINS, readerCropMargins)
        put(KEY_MEM_CACHE_ENABLED, memCacheEnabled)
        put(KEY_MEM_CACHE_MAX_MB, memCacheMaxMb)
        put(KEY_COVER_DISK_CACHE_ENABLED, coverDiskCacheEnabled)
        put(KEY_COVER_DISK_CACHE_MAX_MB, coverDiskCacheMaxMb)
        put(KEY_CACHE_MAX_SIZE_MB, cacheMaxSizeMb)
        put(KEY_PROXY_URL, proxyUrl)
        put(KEY_ROUTING_MODE, routingMode)
        put(KEY_HTTP2_ENABLED, http2Enabled)
        put(KEY_DOH_ENABLED, dohEnabled)
        put(KEY_DOH_URL, dohUrl)
        put(KEY_SELECTED_DOMAIN, selectedDomain ?: "")
        put(KEY_DOMAIN_MANUAL, domainManual)
        put(KEY_SELECTED_IMAGE_CDN, selectedImageCdn ?: "")
        put(KEY_CUSTOM_API_DOMAIN, customApiDomain)
        put(KEY_CUSTOM_IMAGE_CDN, customImageCdn)
        put(KEY_DATA_SAVER_MODE, dataSaverMode)
        put(KEY_DETAIL_PRELOAD_MODE, detailPreloadMode)
        put(KEY_READER_PREFETCH_PAGES, readerPrefetchPages)
        put(KEY_STORE_ZIP_TO_DOWNLOADS, storeZipToDownloads)
        put(KEY_DEFAULT_DL_IMAGE_FORMAT, defaultDownloadImageFormat)
        put(KEY_DL_IMAGE_QUALITY, downloadImageQuality)
        put(KEY_DEFAULT_DL_EXPORT_FORMAT, defaultDownloadExportFormat)
        put(KEY_EXPORT_PER_CHAPTER, exportPerChapter)
        put(KEY_DL_WIFI_ONLY, downloadWifiOnly)
        put(KEY_DL_MAX_CONCURRENT, downloadMaxConcurrent)
        put(KEY_INCOGNITO_MODE, incognitoMode)
        put(KEY_SECURE_SCREEN, secureScreen)
        put(KEY_APP_LOCK_ENABLED, appLockEnabled)
        put(KEY_SEARCH_HISTORY, JSONArray(getSearchHistory()))
    }

    fun importSettingsJson(obj: JSONObject) {
        val editor = prefs().edit()
        if (obj.has(KEY_THEME_MODE)) editor.putString(KEY_THEME_MODE, obj.optString(KEY_THEME_MODE, THEME_SYSTEM))
        if (obj.has(KEY_GRID_COLUMNS)) editor.putInt(KEY_GRID_COLUMNS, obj.optInt(KEY_GRID_COLUMNS, 2).coerceIn(2, 3))
        if (obj.has(KEY_READER_MODE)) editor.putString(KEY_READER_MODE, obj.optString(KEY_READER_MODE, READER_VERTICAL))
        if (obj.has(KEY_READER_KEEP_SCREEN_ON)) editor.putBoolean(KEY_READER_KEEP_SCREEN_ON, obj.optBoolean(KEY_READER_KEEP_SCREEN_ON, true))
        if (obj.has(KEY_READER_VOLUME_KEY_NAV)) editor.putBoolean(KEY_READER_VOLUME_KEY_NAV, obj.optBoolean(KEY_READER_VOLUME_KEY_NAV, true))
        if (obj.has(KEY_READER_AUTO_SCROLL_SPEED)) editor.putFloat(KEY_READER_AUTO_SCROLL_SPEED, obj.optDouble(KEY_READER_AUTO_SCROLL_SPEED, 1.0).toFloat().coerceIn(0.3f, 4.0f))
        if (obj.has(KEY_READER_BRIGHTNESS)) editor.putFloat(KEY_READER_BRIGHTNESS, obj.optDouble(KEY_READER_BRIGHTNESS, -1.0).toFloat())
        if (obj.has(KEY_READER_WARM_FILTER)) editor.putFloat(KEY_READER_WARM_FILTER, obj.optDouble(KEY_READER_WARM_FILTER, 0.0).toFloat().coerceIn(0f, 0.45f))
        if (obj.has(KEY_READER_CROP_MARGINS)) editor.putBoolean(KEY_READER_CROP_MARGINS, obj.optBoolean(KEY_READER_CROP_MARGINS, false))
        if (obj.has(KEY_MEM_CACHE_ENABLED)) editor.putBoolean(KEY_MEM_CACHE_ENABLED, obj.optBoolean(KEY_MEM_CACHE_ENABLED, true))
        if (obj.has(KEY_MEM_CACHE_MAX_MB)) editor.putInt(KEY_MEM_CACHE_MAX_MB, obj.optInt(KEY_MEM_CACHE_MAX_MB, 128).coerceIn(16, 1024))
        if (obj.has(KEY_COVER_DISK_CACHE_ENABLED)) editor.putBoolean(KEY_COVER_DISK_CACHE_ENABLED, obj.optBoolean(KEY_COVER_DISK_CACHE_ENABLED, true))
        if (obj.has(KEY_COVER_DISK_CACHE_MAX_MB)) editor.putInt(KEY_COVER_DISK_CACHE_MAX_MB, obj.optInt(KEY_COVER_DISK_CACHE_MAX_MB, 250).coerceIn(50, 2048))
        if (obj.has(KEY_CACHE_MAX_SIZE_MB)) editor.putInt(KEY_CACHE_MAX_SIZE_MB, obj.optInt(KEY_CACHE_MAX_SIZE_MB, 300).coerceAtLeast(0))
        if (obj.has(KEY_PROXY_URL)) editor.putString(KEY_PROXY_URL, obj.optString(KEY_PROXY_URL, "").trim())
        if (obj.has(KEY_ROUTING_MODE)) editor.putString(KEY_ROUTING_MODE, obj.optString(KEY_ROUTING_MODE, ROUTING_AUTO))
        if (obj.has(KEY_HTTP2_ENABLED)) editor.putBoolean(KEY_HTTP2_ENABLED, obj.optBoolean(KEY_HTTP2_ENABLED, true))
        if (obj.has(KEY_DOH_ENABLED)) editor.putBoolean(KEY_DOH_ENABLED, obj.optBoolean(KEY_DOH_ENABLED, false))
        if (obj.has(KEY_DOH_URL)) editor.putString(KEY_DOH_URL, obj.optString(KEY_DOH_URL, DEFAULT_DOH_URL).trim().ifEmpty { DEFAULT_DOH_URL })
        if (obj.has(KEY_SELECTED_DOMAIN)) {
            val d = obj.optString(KEY_SELECTED_DOMAIN, "").trim()
            editor.putString(KEY_SELECTED_DOMAIN, d.ifEmpty { null })
        }
        if (obj.has(KEY_DOMAIN_MANUAL)) editor.putBoolean(KEY_DOMAIN_MANUAL, obj.optBoolean(KEY_DOMAIN_MANUAL, false))
        if (obj.has(KEY_SELECTED_IMAGE_CDN)) {
            val c = obj.optString(KEY_SELECTED_IMAGE_CDN, "").trim()
            editor.putString(KEY_SELECTED_IMAGE_CDN, c.ifEmpty { null })
        }
        if (obj.has(KEY_CUSTOM_API_DOMAIN)) editor.putString(KEY_CUSTOM_API_DOMAIN, obj.optString(KEY_CUSTOM_API_DOMAIN, "").trim())
        if (obj.has(KEY_CUSTOM_IMAGE_CDN)) editor.putString(KEY_CUSTOM_IMAGE_CDN, obj.optString(KEY_CUSTOM_IMAGE_CDN, "").trim())
        if (obj.has(KEY_DATA_SAVER_MODE)) editor.putString(KEY_DATA_SAVER_MODE, obj.optString(KEY_DATA_SAVER_MODE, DATA_SAVER_AUTO))
        if (obj.has(KEY_DETAIL_PRELOAD_MODE)) editor.putString(KEY_DETAIL_PRELOAD_MODE, obj.optString(KEY_DETAIL_PRELOAD_MODE, DETAIL_PRELOAD_WIFI_META))
        if (obj.has(KEY_READER_PREFETCH_PAGES)) editor.putInt(KEY_READER_PREFETCH_PAGES, obj.optInt(KEY_READER_PREFETCH_PAGES, 6).coerceIn(2, 12))
        if (obj.has(KEY_STORE_ZIP_TO_DOWNLOADS)) editor.putBoolean(KEY_STORE_ZIP_TO_DOWNLOADS, obj.optBoolean(KEY_STORE_ZIP_TO_DOWNLOADS, false))
        if (obj.has(KEY_DEFAULT_DL_IMAGE_FORMAT)) editor.putString(KEY_DEFAULT_DL_IMAGE_FORMAT, obj.optString(KEY_DEFAULT_DL_IMAGE_FORMAT, "original"))
        if (obj.has(KEY_DL_IMAGE_QUALITY)) editor.putInt(KEY_DL_IMAGE_QUALITY, obj.optInt(KEY_DL_IMAGE_QUALITY, 92).coerceIn(60, 100))
        if (obj.has(KEY_DEFAULT_DL_EXPORT_FORMAT)) editor.putString(KEY_DEFAULT_DL_EXPORT_FORMAT, obj.optString(KEY_DEFAULT_DL_EXPORT_FORMAT, "none"))
        if (obj.has(KEY_EXPORT_PER_CHAPTER)) editor.putBoolean(KEY_EXPORT_PER_CHAPTER, obj.optBoolean(KEY_EXPORT_PER_CHAPTER, true))
        if (obj.has(KEY_DL_WIFI_ONLY)) editor.putBoolean(KEY_DL_WIFI_ONLY, obj.optBoolean(KEY_DL_WIFI_ONLY, false))
        if (obj.has(KEY_DL_MAX_CONCURRENT)) editor.putInt(KEY_DL_MAX_CONCURRENT, obj.optInt(KEY_DL_MAX_CONCURRENT, 2).coerceIn(1, 3))
        if (obj.has(KEY_INCOGNITO_MODE)) editor.putBoolean(KEY_INCOGNITO_MODE, obj.optBoolean(KEY_INCOGNITO_MODE, false))
        if (obj.has(KEY_SECURE_SCREEN)) editor.putBoolean(KEY_SECURE_SCREEN, obj.optBoolean(KEY_SECURE_SCREEN, false))
        if (obj.has(KEY_APP_LOCK_ENABLED)) editor.putBoolean(KEY_APP_LOCK_ENABLED, obj.optBoolean(KEY_APP_LOCK_ENABLED, false))
        val histArr = obj.optJSONArray(KEY_SEARCH_HISTORY)
        if (histArr != null) {
            val list = (0 until histArr.length()).mapNotNull { histArr.optString(it).takeIf { s -> s.isNotBlank() } }
            editor.putString(KEY_SEARCH_HISTORY, JSONArray(list.take(SEARCH_HISTORY_MAX)).toString())
        }
        editor.commit()
        syncFlowsFromPrefs(prefs())
    }
}
