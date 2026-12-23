package com.carya.jm.ui.settings

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.carya.jm.data.backup.BackupManager
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.download.ComicExporter
import com.carya.jm.data.network.DohTestResult
import com.carya.jm.data.network.DomainProbeResult
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.data.update.UpdateManager
import com.carya.jm.ui.reader.ImageDescrambler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatCacheSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024f * 1024f * 1024f))
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
    else -> "$bytes B"
}

private fun routingModeDescription(mode: String): String = when (mode) {
    AppSettings.ROUTING_AUTO -> "自动测速优选最快 API 与图片 CDN，失败时自动故障切换"
    AppSettings.ROUTING_DIRECT -> "API 与图片全部直连（可叠加 DoH 防 DNS 污染）"
    AppSettings.ROUTING_PROXY_ALL -> "API 与图片全部通过下方配置的 HTTP/SOCKS5 代理转发"
    AppSettings.ROUTING_SPLIT_API_PROXY -> "分流：API 元数据走代理，漫画图片直连最快 CDN（省流量更快）"
    AppSettings.ROUTING_SPLIT_IMG_PROXY -> "分流：API 元数据直连，漫画图片走代理（适合仅图床受限网络）"
    AppSettings.ROUTING_MANUAL -> "完全使用下方手动指定的 API 域名与图片 CDN"
    else -> ""
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
) {
    val themeMode by AppSettings.themeModeFlow.collectAsState()
    val gridColumns by AppSettings.gridColumnsFlow.collectAsState()
    val readerMode by AppSettings.readerModeFlow.collectAsState()
    val incognitoMode by AppSettings.incognitoModeFlow.collectAsState()
    val secureScreen by AppSettings.secureScreenFlow.collectAsState()

    // Reader toggles
    var keepScreenOn by remember { mutableStateOf(AppSettings.readerKeepScreenOn) }
    var volumeKeyNav by remember { mutableStateOf(AppSettings.readerVolumeKeyNav) }
    var cropMargins by remember { mutableStateOf(AppSettings.readerCropMargins) }

    // Cache states
    var memCacheEnabled by remember { mutableStateOf(AppSettings.memCacheEnabled) }
    var memCacheMaxMb by remember { mutableIntStateOf(AppSettings.memCacheMaxMb) }
    var coverDiskEnabled by remember { mutableStateOf(AppSettings.coverDiskCacheEnabled) }
    var coverDiskMaxMb by remember { mutableIntStateOf(AppSettings.coverDiskCacheMaxMb) }
    var readerCacheLimitMb by remember { mutableIntStateOf(AppSettings.cacheMaxSizeMb) }
    var memCacheUsedBytes by remember { mutableLongStateOf(0L) }
    var coverDiskUsedBytes by remember { mutableLongStateOf(0L) }
    var readerDiskUsedBytes by remember { mutableLongStateOf(0L) }
    var clearingCache by remember { mutableStateOf(false) }

    // Network, Routing, HTTP/2 & DoH states
    var routingMode by remember { mutableStateOf(AppSettings.routingMode) }
    var http2Enabled by remember { mutableStateOf(AppSettings.http2Enabled) }
    var dohEnabled by remember { mutableStateOf(AppSettings.dohEnabled) }
    var dohUrl by remember { mutableStateOf(AppSettings.dohUrl) }
    var dohTestResult by remember { mutableStateOf<DohTestResult?>(null) }
    var testingDoh by remember { mutableStateOf(false) }
    var proxyUrl by remember { mutableStateOf(AppSettings.proxyUrl) }
    var customApiDomain by remember { mutableStateOf(AppSettings.customApiDomain) }
    var customImageCdn by remember { mutableStateOf(AppSettings.customImageCdn) }

    var selectedDomain by remember { mutableStateOf(AppSettings.selectedDomain) }
    var selectedImageCdn by remember { mutableStateOf(AppSettings.selectedImageCdn) }
    var apiResults by remember { mutableStateOf(DomainProbeResult.parseList(AppSettings.domainTestResults)) }
    var cdnResults by remember { mutableStateOf(DomainProbeResult.parseList(AppSettings.imageCdnTestResults)) }
    var latencyTab by remember { mutableIntStateOf(0) } // 0 = API, 1 = Image CDN
    var testingLatency by remember { mutableStateOf(false) }

    // Data Saver & Prefetch policy
    var dataSaverMode by remember { mutableStateOf(AppSettings.dataSaverMode) }
    var detailPreloadMode by remember { mutableStateOf(AppSettings.detailPreloadMode) }
    var readerPrefetchPages by remember { mutableIntStateOf(AppSettings.readerPrefetchPages) }

    // Download defaults
    var defaultImgFmt by remember { mutableStateOf(AppSettings.defaultDownloadImageFormat) }
    var defaultExportFmt by remember { mutableStateOf(AppSettings.defaultDownloadExportFormat) }
    var exportPerChapter by remember { mutableStateOf(AppSettings.exportPerChapter) }
    var downloadWifiOnly by remember { mutableStateOf(AppSettings.downloadWifiOnly) }

    // Privacy
    var appLockEnabled by remember { mutableStateOf(AppSettings.appLockEnabled) }

    // Dialogs
    var showProxyDialog by remember { mutableStateOf(false) }
    var showCustomDohDialog by remember { mutableStateOf(false) }
    var showCustomDomainsDialog by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun refreshCacheStats() {
        scope.launch {
            val (mem, cover, reader) = withContext(Dispatchers.IO) {
                Triple(
                    NetworkManager.getMemoryCacheBytes(),
                    NetworkManager.getCoverDiskCacheBytes(context),
                    CacheManager.get().getReadingCacheSizeBytes(),
                )
            }
            memCacheUsedBytes = mem
            coverDiskUsedBytes = cover
            readerDiskUsedBytes = reader
        }
    }

    fun applyNetworkSettingsAsync(toastMsg: String? = null) {
        scope.launch {
            withContext(Dispatchers.IO) {
                NetworkManager.rebuild()
                NetworkManager.syncToPython()
            }
            if (!toastMsg.isNullOrBlank()) {
                Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun runLatencyProbe(autoPickBest: Boolean) {
        if (testingLatency) return
        testingLatency = true
        scope.launch {
            try {
                val apiHosts = buildList {
                    addAll(NetworkManager.API_DOMAIN_CANDIDATES)
                    if (customApiDomain.isNotBlank()) add(customApiDomain)
                }
                val cdnHosts = buildList {
                    addAll(NetworkManager.IMAGE_CDN_CANDIDATES)
                    if (customImageCdn.isNotBlank()) add(customImageCdn)
                }

                val newApi = NetworkManager.probeHosts(apiHosts, probesPerHost = 3, isImageCdn = false)
                val newCdn = NetworkManager.probeHosts(cdnHosts, probesPerHost = 3, isImageCdn = true)

                AppSettings.domainTestResults = DomainProbeResult.toJsonString(newApi)
                AppSettings.imageCdnTestResults = DomainProbeResult.toJsonString(newCdn)
                AppSettings.lastProbeTimestampMs = System.currentTimeMillis()
                apiResults = newApi
                cdnResults = newCdn

                if (autoPickBest) {
                    newApi.firstOrNull { it.success }?.let { best ->
                        AppSettings.selectedDomain = best.domain
                        selectedDomain = best.domain
                    }
                    newCdn.firstOrNull { it.success }?.let { best ->
                        AppSettings.selectedImageCdn = best.domain
                        selectedImageCdn = best.domain
                    }
                    AppSettings.domainManual = false
                    withContext(Dispatchers.IO) {
                        NetworkManager.rebuild()
                        NetworkManager.syncToPython()
                    }
                    Toast.makeText(context, "测速完成，已自动优选最快线路", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "线路延迟测速完成", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(context, "测速失败：${e.message ?: "网络异常"}", Toast.LENGTH_SHORT).show()
            } finally {
                testingLatency = false
            }
        }
    }

    // SAF launchers for Backup & Restore
    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) { BackupManager.exportToUri(context, uri) }
            Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) { BackupManager.importFromUri(context, uri) }
            if (res.ok) {
                // Reload local UI state from restored settings
                keepScreenOn = AppSettings.readerKeepScreenOn
                volumeKeyNav = AppSettings.readerVolumeKeyNav
                cropMargins = AppSettings.readerCropMargins
                memCacheEnabled = AppSettings.memCacheEnabled
                memCacheMaxMb = AppSettings.memCacheMaxMb
                coverDiskEnabled = AppSettings.coverDiskCacheEnabled
                coverDiskMaxMb = AppSettings.coverDiskCacheMaxMb
                readerCacheLimitMb = AppSettings.cacheMaxSizeMb
                routingMode = AppSettings.routingMode
                http2Enabled = AppSettings.http2Enabled
                dohEnabled = AppSettings.dohEnabled
                dohUrl = AppSettings.dohUrl
                proxyUrl = AppSettings.proxyUrl
                customApiDomain = AppSettings.customApiDomain
                customImageCdn = AppSettings.customImageCdn
                selectedDomain = AppSettings.selectedDomain
                selectedImageCdn = AppSettings.selectedImageCdn
                dataSaverMode = AppSettings.dataSaverMode
                detailPreloadMode = AppSettings.detailPreloadMode
                readerPrefetchPages = AppSettings.readerPrefetchPages
                defaultImgFmt = AppSettings.defaultDownloadImageFormat
                defaultExportFmt = AppSettings.defaultDownloadExportFormat
                exportPerChapter = AppSettings.exportPerChapter
                downloadWifiOnly = AppSettings.downloadWifiOnly
                appLockEnabled = AppSettings.appLockEnabled
                refreshCacheStats()
            }
            Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(Unit) {
        refreshCacheStats()
    }

    // ---- Dialogs -----------------------------------------------------------

    if (showProxyDialog) {
        var inputText by remember(proxyUrl) { mutableStateOf(proxyUrl) }
        var errorText by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showProxyDialog = false },
            title = { Text("自定义网络代理") },
            text = {
                Column {
                    Text(
                        text = "支持 HTTP / HTTPS / SOCKS5 代理（如 http://127.0.0.1:7890 或 socks5://127.0.0.1:1080）。留空表示直连。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = inputText,
                        onValueChange = {
                            inputText = it
                            errorText = null
                        },
                        singleLine = true,
                        placeholder = { Text("socks5://127.0.0.1:1080") },
                        isError = errorText != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (errorText != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showProxyDialog = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = inputText.trim()
                    if (trimmed.isNotEmpty() && !Regex("""^(https?|socks5h?)://\S+$""", RegexOption.IGNORE_CASE).matches(trimmed)) {
                        errorText = "代理格式无效，请以 http://、https:// 或 socks5:// 开头"
                        return@TextButton
                    }
                    AppSettings.proxyUrl = trimmed
                    proxyUrl = trimmed
                    // If user configured a proxy while in auto/direct mode, automatically switch to proxy_all unless already in a split mode
                    if (trimmed.isNotEmpty() && routingMode in listOf(AppSettings.ROUTING_AUTO, AppSettings.ROUTING_DIRECT)) {
                        AppSettings.routingMode = AppSettings.ROUTING_PROXY_ALL
                        routingMode = AppSettings.ROUTING_PROXY_ALL
                    }
                    showProxyDialog = false
                    applyNetworkSettingsAsync(if (trimmed.isEmpty()) "已清除代理" else "代理配置已保存并生效")
                }) { Text("保存") }
            },
        )
    }

    if (showCustomDohDialog) {
        var inputText by remember(dohUrl) { mutableStateOf(dohUrl) }
        var errorText by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showCustomDohDialog = false },
            title = { Text("自定义 DoH 服务器") },
            text = {
                Column {
                    Text(
                        text = "请输入支持 RFC 8484 或 DNS-JSON 的 HTTPS DoH 地址：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = inputText,
                        onValueChange = {
                            inputText = it
                            errorText = null
                        },
                        singleLine = true,
                        placeholder = { Text("https://cloudflare-dns.com/dns-query") },
                        isError = errorText != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (errorText != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDohDialog = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = inputText.trim()
                    if (!trimmed.startsWith("https://")) {
                        errorText = "DoH 地址必须使用 https:// 协议"
                        return@TextButton
                    }
                    AppSettings.dohUrl = trimmed
                    dohUrl = trimmed
                    dohTestResult = null
                    showCustomDohDialog = false
                    applyNetworkSettingsAsync("DoH 地址已更新")
                }) { Text("保存") }
            },
        )
    }

    if (showCustomDomainsDialog) {
        var apiInput by remember(customApiDomain) { mutableStateOf(customApiDomain) }
        var cdnInput by remember(customImageCdn) { mutableStateOf(customImageCdn) }
        var errorText by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showCustomDomainsDialog = false },
            title = { Text("自定义 API / 图片 CDN 域名") },
            text = {
                Column {
                    Text(
                        text = "留空则仅使用内置候选线路；填写后将自动加入测速列表。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = apiInput,
                        onValueChange = { apiInput = it; errorText = null },
                        label = { Text("自定义 API 域名") },
                        placeholder = { Text("www.cdngwc.net") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = cdnInput,
                        onValueChange = { cdnInput = it; errorText = null },
                        label = { Text("自定义图片 CDN 域名") },
                        placeholder = { Text("cdn-msp.jmapiproxy3.cc") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (errorText != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(errorText!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomDomainsDialog = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    val cleanApi = apiInput.trim().removePrefix("https://").removePrefix("http://").substringBefore("/")
                    val cleanCdn = cdnInput.trim().removePrefix("https://").removePrefix("http://").substringBefore("/")
                    if (cleanApi.isNotEmpty() && !NetworkManager.isValidPublicDomain(cleanApi)) {
                        errorText = "API 域名格式不合法"
                        return@TextButton
                    }
                    if (cleanCdn.isNotEmpty() && !NetworkManager.isValidPublicDomain(cleanCdn)) {
                        errorText = "图片 CDN 域名格式不合法"
                        return@TextButton
                    }
                    AppSettings.customApiDomain = cleanApi
                    AppSettings.customImageCdn = cleanCdn
                    customApiDomain = cleanApi
                    customImageCdn = cleanCdn
                    if (cleanApi.isNotEmpty()) {
                        AppSettings.selectedDomain = cleanApi
                        selectedDomain = cleanApi
                    }
                    if (cleanCdn.isNotEmpty()) {
                        AppSettings.selectedImageCdn = cleanCdn
                        selectedImageCdn = cleanCdn
                    }
                    showCustomDomainsDialog = false
                    applyNetworkSettingsAsync("自定义域名已保存")
                }) { Text("保存") }
            },
        )
    }

    // ---- Main Settings List ------------------------------------------------

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // ---- 外观 ----
            item { SectionHeader("外观") }
            item {
                ChipGroupSettingItem(
                    title = "主题模式",
                    options = listOf(
                        AppSettings.THEME_SYSTEM to "跟随系统",
                        AppSettings.THEME_LIGHT to "浅色",
                        AppSettings.THEME_DARK to "深色",
                        AppSettings.THEME_AMOLED to "纯黑 AMOLED",
                    ),
                    selectedKey = themeMode,
                    onSelect = { AppSettings.themeMode = it },
                )
            }
            item {
                ChipGroupSettingItem(
                    title = "漫画封面网格列数",
                    options = listOf(
                        "2" to "2 列（大封面）",
                        "3" to "3 列（紧凑）",
                    ),
                    selectedKey = gridColumns.toString(),
                    onSelect = { AppSettings.gridColumns = it.toIntOrNull() ?: 2 },
                )
            }

            // ---- 阅读器 ----
            item { SectionHeader("阅读器") }
            item {
                ChipGroupSettingItem(
                    title = "默认阅读方向",
                    options = listOf(
                        AppSettings.READER_VERTICAL to "竖向条漫",
                        AppSettings.READER_PAGED_LTR to "左→右翻页",
                        AppSettings.READER_PAGED_RTL to "右→左日漫",
                    ),
                    selectedKey = readerMode,
                    onSelect = { AppSettings.readerMode = it },
                )
            }
            item {
                SwitchSettingItem(
                    title = "阅读时保持屏幕常亮",
                    subtitle = "防止阅读期间自动息屏",
                    checked = keepScreenOn,
                    onCheckedChange = {
                        keepScreenOn = it
                        AppSettings.readerKeepScreenOn = it
                    },
                )
            }
            item {
                SwitchSettingItem(
                    title = "音量键翻页 / 滚动",
                    subtitle = "阅读时按音量减向下翻页，音量加向上翻页",
                    checked = volumeKeyNav,
                    onCheckedChange = {
                        volumeKeyNav = it
                        AppSettings.readerVolumeKeyNav = it
                    },
                )
            }
            item {
                SwitchSettingItem(
                    title = "自动裁切漫画页面白边",
                    subtitle = "智能裁切左右纯白边距，画面更大更清晰",
                    checked = cropMargins,
                    onCheckedChange = {
                        cropMargins = it
                        AppSettings.readerCropMargins = it
                    },
                )
            }

            // ---- 网络优化、分流与 DoH ----
            item { SectionHeader("网络优化、分流与 DoH") }
            item {
                ChipGroupSettingItem(
                    title = "流量分流方式",
                    subtitle = routingModeDescription(routingMode),
                    options = listOf(
                        AppSettings.ROUTING_AUTO to "智能自动",
                        AppSettings.ROUTING_DIRECT to "纯直连",
                        AppSettings.ROUTING_PROXY_ALL to "全局代理",
                        AppSettings.ROUTING_SPLIT_API_PROXY to "API代理 / 图直连",
                        AppSettings.ROUTING_SPLIT_IMG_PROXY to "API直连 / 图代理",
                        AppSettings.ROUTING_MANUAL to "手动指定",
                    ),
                    selectedKey = routingMode,
                    onSelect = { mode ->
                        routingMode = mode
                        AppSettings.routingMode = mode
                        AppSettings.domainManual = (mode == AppSettings.ROUTING_MANUAL)
                        applyNetworkSettingsAsync("已切换分流策略")
                    },
                )
            }
            item {
                SwitchSettingItem(
                    title = "HTTP/2 多路连接复用",
                    subtitle = "共享长连接池，显著降低封面与漫画分页加载握手延迟",
                    checked = http2Enabled,
                    onCheckedChange = { enabled ->
                        http2Enabled = enabled
                        AppSettings.http2Enabled = enabled
                        applyNetworkSettingsAsync(if (enabled) "已开启 HTTP/2 连接复用" else "已回退 HTTP/1.1")
                    },
                )
            }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.Public,
                    title = "自定义代理 (HTTP / SOCKS5)",
                    subtitle = if (proxyUrl.isBlank()) "未配置代理（点击设置）" else "当前代理：$proxyUrl",
                    onClick = { showProxyDialog = true },
                )
            }
            item {
                SwitchSettingItem(
                    title = "启用 DNS-over-HTTPS (DoH)",
                    subtitle = "通过加密 HTTPS 查询 DNS 防污染（亚太/国内建议选阿里 AliDNS 或腾讯 DNSPod 以就近分配低延迟 CDN）",
                    checked = dohEnabled,
                    onCheckedChange = { enabled ->
                        dohEnabled = enabled
                        AppSettings.dohEnabled = enabled
                        dohTestResult = null
                        applyNetworkSettingsAsync(if (enabled) "已开启 DoH 解析" else "已关闭 DoH（使用系统 DNS）")
                    },
                )
            }
            if (dohEnabled) {
                item {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(
                                text = "DoH 解析节点",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                NetworkManager.DOH_PRESETS.forEach { preset ->
                                    FilterChip(
                                        selected = dohUrl == preset.url,
                                        onClick = {
                                            dohUrl = preset.url
                                            AppSettings.dohUrl = preset.url
                                            dohTestResult = null
                                            applyNetworkSettingsAsync("已切换 DoH：${preset.label}")
                                        },
                                        label = { Text(preset.label) },
                                        shape = RoundedCornerShape(16.dp),
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                        ),
                                    )
                                }
                                val isCustom = NetworkManager.DOH_PRESETS.none { it.url == dohUrl }
                                FilterChip(
                                    selected = isCustom,
                                    onClick = { showCustomDohDialog = true },
                                    label = { Text(if (isCustom) "自定义 (已填)" else "自定义…") },
                                    shape = RoundedCornerShape(16.dp),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                    ),
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = dohUrl,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        if (testingDoh) return@OutlinedButton
                                        testingDoh = true
                                        scope.launch {
                                            dohTestResult = NetworkManager.testDohEndpoint(dohUrl)
                                            testingDoh = false
                                        }
                                    },
                                    enabled = !testingDoh,
                                ) {
                                    if (testingDoh) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("测试中…")
                                    } else {
                                        Text("测试 DoH 连接")
                                    }
                                }
                                dohTestResult?.let { res ->
                                    Text(
                                        text = if (res.ok) "可用 · ${res.latencyMs} ms (${res.resolvedIp})" else res.error,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (res.ok) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.Dns,
                    title = "自定义 API / 图片 CDN 域名",
                    subtitle = buildString {
                        append("API: ${customApiDomain.ifBlank { "内置" }}")
                        append(" · CDN: ${customImageCdn.ifBlank { "内置" }}")
                    },
                    onClick = { showCustomDomainsDialog = true },
                )
            }

            // ---- 延迟可视化统计面板 ----
            item {
                VisualLatencyPanel(
                    selectedTab = latencyTab,
                    onSelectTab = { latencyTab = it },
                    apiResults = apiResults,
                    cdnResults = cdnResults,
                    selectedApi = selectedDomain,
                    selectedCdn = selectedImageCdn,
                    dohEnabled = dohEnabled,
                    http2Enabled = http2Enabled,
                    testing = testingLatency,
                    onSelectApi = { domain ->
                        selectedDomain = domain
                        AppSettings.selectedDomain = domain
                        AppSettings.domainManual = true
                        applyNetworkSettingsAsync("已切换 API 线路：$domain")
                    },
                    onSelectCdn = { cdn ->
                        selectedImageCdn = cdn
                        AppSettings.selectedImageCdn = cdn
                        AppSettings.domainManual = true
                        applyNetworkSettingsAsync("已切换图片 CDN：$cdn")
                    },
                    onRunTestAndAutoPick = { runLatencyProbe(autoPickBest = true) },
                    onRunTestOnly = { runLatencyProbe(autoPickBest = false) },
                )
            }

            // ---- 省流与预加载策略 ----
            item { SectionHeader("省流与预加载策略") }
            item {
                val isMeteredNow = remember(dataSaverMode) { NetworkManager.isMetered(context) }
                val isSaverActiveNow = remember(dataSaverMode) { NetworkManager.isDataSaverActive(context) }
                val netStatusText = buildString {
                    append(if (isMeteredNow) "当前为移动/计费网络" else "当前为 Wi-Fi/不计费网络")
                    append(" · ")
                    append(if (isSaverActiveNow) "省流策略已生效" else "标准高速模式")
                }
                ChipGroupSettingItem(
                    title = "智能省流模式",
                    subtitle = "$netStatusText。开启后自动跳过启动全量测速、关闭详情与下一章预加载，并收窄阅读器预加载窗口",
                    options = listOf(
                        AppSettings.DATA_SAVER_AUTO to "自动（移动网络省流）",
                        AppSettings.DATA_SAVER_OFF to "关闭",
                        AppSettings.DATA_SAVER_ON to "始终开启",
                    ),
                    selectedKey = dataSaverMode,
                    onSelect = {
                        dataSaverMode = it
                        AppSettings.dataSaverMode = it
                    },
                )
            }
            item {
                ChipGroupSettingItem(
                    title = "详情页自动预加载",
                    subtitle = "仅在 Wi-Fi 且未省流时延迟触发，快速浏览退出自动取消，避免偷跑流量",
                    options = listOf(
                        AppSettings.DETAIL_PRELOAD_OFF to "关闭（最省流量）",
                        AppSettings.DETAIL_PRELOAD_WIFI_META to "仅预加载目录（推荐）",
                        AppSettings.DETAIL_PRELOAD_WIFI_IMAGES to "预加载前 3 页图片",
                    ),
                    selectedKey = detailPreloadMode,
                    onSelect = {
                        detailPreloadMode = it
                        AppSettings.detailPreloadMode = it
                    },
                )
            }
            item {
                ChipGroupSettingItem(
                    title = "阅读器滑动预加载窗口",
                    subtitle = "仅提前加载当前页后 N 页，不再拉取整章未读页面（省流生效时自动限 ≤ 2 页）",
                    options = listOf(
                        "2" to "2 页（极省）",
                        "4" to "4 页",
                        "6" to "6 页（推荐）",
                        "10" to "10 页（流畅）",
                    ),
                    selectedKey = readerPrefetchPages.toString(),
                    onSelect = {
                        val v = it.toIntOrNull() ?: 6
                        readerPrefetchPages = v
                        AppSettings.readerPrefetchPages = v
                    },
                )
            }

            // ---- 内存与磁盘缓存 ----
            item { SectionHeader("内存与磁盘缓存") }
            item {
                SwitchSettingItem(
                    title = "启用图片内存缓存 (RAM)",
                    subtitle = "当前已用 ${formatCacheSize(memCacheUsedBytes)}，加速封面与翻页流畅度",
                    checked = memCacheEnabled,
                    onCheckedChange = { enabled ->
                        memCacheEnabled = enabled
                        AppSettings.memCacheEnabled = enabled
                        NetworkManager.rebuild()
                        refreshCacheStats()
                    },
                )
            }
            if (memCacheEnabled) {
                item {
                    ChipGroupSettingItem(
                        title = "内存缓存上限（自动按设备可用内存安全截断）",
                        options = listOf(
                            "64" to "64 MB",
                            "128" to "128 MB",
                            "256" to "256 MB",
                            "512" to "512 MB",
                        ),
                        selectedKey = memCacheMaxMb.toString(),
                        onSelect = {
                            val v = it.toIntOrNull() ?: 128
                            memCacheMaxMb = v
                            AppSettings.memCacheMaxMb = v
                            NetworkManager.rebuild()
                            refreshCacheStats()
                        },
                    )
                }
            }
            item {
                SwitchSettingItem(
                    title = "启用封面磁盘缓存",
                    subtitle = "当前已用 ${formatCacheSize(coverDiskUsedBytes)}，离线秒开列表封面",
                    checked = coverDiskEnabled,
                    onCheckedChange = { enabled ->
                        coverDiskEnabled = enabled
                        AppSettings.coverDiskCacheEnabled = enabled
                        NetworkManager.rebuild()
                        refreshCacheStats()
                    },
                )
            }
            if (coverDiskEnabled) {
                item {
                    ChipGroupSettingItem(
                        title = "封面磁盘缓存上限",
                        options = listOf(
                            "100" to "100 MB",
                            "250" to "250 MB",
                            "500" to "500 MB",
                            "1024" to "1 GB",
                        ),
                        selectedKey = coverDiskMaxMb.toString(),
                        onSelect = {
                            val v = it.toIntOrNull() ?: 250
                            coverDiskMaxMb = v
                            AppSettings.coverDiskCacheMaxMb = v
                            NetworkManager.rebuild()
                            refreshCacheStats()
                        },
                    )
                }
            }
            item {
                ChipGroupSettingItem(
                    title = "阅读页 LRU 磁盘缓存上限（已用 ${formatCacheSize(readerDiskUsedBytes)}）",
                    options = listOf(
                        "100" to "100 MB",
                        "300" to "300 MB",
                        "500" to "500 MB",
                        "1000" to "1 GB",
                        "0" to "每次启动清空",
                    ),
                    selectedKey = readerCacheLimitMb.toString(),
                    onSelect = {
                        val v = it.toIntOrNull() ?: 300
                        readerCacheLimitMb = v
                        AppSettings.cacheMaxSizeMb = v
                    },
                )
            }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.Memory,
                    title = "仅清理内存缓存",
                    subtitle = "立即释放已占用的 ${formatCacheSize(memCacheUsedBytes)} 图片内存",
                    onClick = {
                        NetworkManager.clearMemoryCache()
                        refreshCacheStats()
                        Toast.makeText(context, "已清理图片内存缓存", Toast.LENGTH_SHORT).show()
                    },
                )
            }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.CleaningServices,
                    title = "一键清理全部缓存",
                    subtitle = if (clearingCache) "正在清理…" else {
                        "共占用 ${formatCacheSize(memCacheUsedBytes + coverDiskUsedBytes + readerDiskUsedBytes)}（内存 + 封面 + 阅读页）"
                    },
                    onClick = {
                        if (clearingCache) return@ActionSettingItem
                        clearingCache = true
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                NetworkManager.clearMemoryCache()
                                NetworkManager.clearCoverDiskCache(context)
                                CacheManager.get().clearReadingCache()
                            }
                            refreshCacheStats()
                            clearingCache = false
                            Toast.makeText(context, "全部缓存已清理", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }

            // ---- 下载与导出默认偏好 ----
            item { SectionHeader("下载与格式转换默认配置") }
            item {
                ChipGroupSettingItem(
                    title = "默认图片转换格式（下载界面也可随时调整）",
                    options = listOf(
                        ImageDescrambler.TARGET_ORIGINAL to "保持原格式",
                        ImageDescrambler.TARGET_WEBP to "WebP",
                        ImageDescrambler.TARGET_JPG to "JPG",
                        ImageDescrambler.TARGET_PNG to "PNG",
                    ),
                    selectedKey = defaultImgFmt,
                    onSelect = {
                        defaultImgFmt = it
                        AppSettings.defaultDownloadImageFormat = it
                    },
                )
            }
            item {
                ChipGroupSettingItem(
                    title = "默认导出文件格式（保存副本至 Downloads/JM）",
                    options = listOf(
                        ComicExporter.EXPORT_NONE to "仅应用内离线",
                        ComicExporter.EXPORT_CBZ to "CBZ",
                        ComicExporter.EXPORT_ZIP to "ZIP",
                        ComicExporter.EXPORT_PDF to "PDF",
                        ComicExporter.EXPORT_EPUB to "EPUB",
                    ),
                    selectedKey = defaultExportFmt,
                    onSelect = {
                        defaultExportFmt = it
                        AppSettings.defaultDownloadExportFormat = it
                        AppSettings.storeZipToDownloads = (it == ComicExporter.EXPORT_ZIP)
                    },
                )
            }
            item {
                SwitchSettingItem(
                    title = "按章节分别导出独立文件",
                    subtitle = "关闭时整本合并为一个 CBZ / ZIP / PDF / EPUB",
                    checked = exportPerChapter,
                    onCheckedChange = {
                        exportPerChapter = it
                        AppSettings.exportPerChapter = it
                    },
                )
            }
            item {
                SwitchSettingItem(
                    title = "仅在 Wi-Fi 下允许后台下载",
                    subtitle = "防止移动网络下消耗过多流量",
                    checked = downloadWifiOnly,
                    onCheckedChange = {
                        downloadWifiOnly = it
                        AppSettings.downloadWifiOnly = it
                    },
                )
            }

            // ---- 隐私与安全 ----
            item { SectionHeader("隐私与安全") }
            item {
                SwitchSettingItem(
                    title = "无痕阅读模式",
                    subtitle = "开启后阅读不记录观看历史与阅读页码进度",
                    checked = incognitoMode,
                    onCheckedChange = { AppSettings.incognitoMode = it },
                )
            }
            item {
                SwitchSettingItem(
                    title = "屏幕隐私保护 (FLAG_SECURE)",
                    subtitle = "在多任务切换器隐藏应用画面并禁止系统截屏",
                    checked = secureScreen,
                    onCheckedChange = { AppSettings.secureScreen = it },
                )
            }
            item {
                SwitchSettingItem(
                    title = "生物识别 / 锁屏密码应用锁",
                    subtitle = "启动应用时验证指纹、面容或设备锁屏密码",
                    checked = appLockEnabled,
                    onCheckedChange = { target ->
                        if (target) {
                            val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
                            } else {
                                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
                            }
                            val canAuth = BiometricManager.from(context).canAuthenticate(authenticators)
                            if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
                                Toast.makeText(context, "请先在系统设置中开启指纹或锁屏密码", Toast.LENGTH_LONG).show()
                                return@SwitchSettingItem
                            }
                        }
                        appLockEnabled = target
                        AppSettings.appLockEnabled = target
                    },
                )
            }

            // ---- 本地备份与恢复 ----
            item { SectionHeader("本地备份与恢复") }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.Backup,
                    title = "导出本地备份 (JSON)",
                    subtitle = "备份应用设置、观看历史、阅读进度与搜索历史（不含账号 Cookie）",
                    onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                        exportBackupLauncher.launch("yomii_backup_$stamp.json")
                    },
                )
            }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.Restore,
                    title = "从本地备份恢复 (JSON)",
                    subtitle = "原子校验并还原之前导出的备份文件",
                    onClick = {
                        importBackupLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                    },
                )
            }

            // ---- 关于 ----
            item { SectionHeader("关于") }
            item {
                val currentVersion = remember {
                    try {
                        "v" + (context.packageManager
                            .getPackageInfo(context.packageName, 0).versionName ?: "4.4.0")
                    } catch (_: Exception) {
                        "v4.4.0"
                    }
                }
                ActionSettingItem(
                    icon = Icons.Filled.SystemUpdateAlt,
                    title = "检查更新",
                    subtitle = "当前版本 $currentVersion，点击检查 GitHub 上的最新版本",
                    onClick = { UpdateManager.checkForUpdate() },
                )
            }
            item { Spacer(modifier = Modifier.height(32.dp)) }
        }
    }
}

// ---------------------------------------------------------------------------
// Visual Latency Statistics Dashboard (API + Image CDN)
// ---------------------------------------------------------------------------

@Composable
private fun VisualLatencyPanel(
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    apiResults: List<DomainProbeResult>,
    cdnResults: List<DomainProbeResult>,
    selectedApi: String?,
    selectedCdn: String?,
    dohEnabled: Boolean,
    http2Enabled: Boolean,
    testing: Boolean,
    onSelectApi: (String) -> Unit,
    onSelectCdn: (String) -> Unit,
    onRunTestAndAutoPick: () -> Unit,
    onRunTestOnly: () -> Unit,
) {
    val activeList = if (selectedTab == 0) apiResults else cdnResults
    val activeSelection = if (selectedTab == 0) selectedApi else selectedCdn
    val reachableCount = activeList.count { it.success }
    val fastestMs = activeList.filter { it.success }.minOfOrNull { it.avgMs ?: Double.MAX_VALUE }
    val maxScaleMs = activeList.mapNotNull { it.avgMs }.maxOrNull()?.coerceAtLeast(250.0) ?: 600.0

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Speed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "分流延迟可视化统计",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (dohEnabled) MiniTag("DoH", Color(0xFF1565C0))
                    if (http2Enabled) MiniTag("H2", Color(0xFF2E7D32))
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Tab chips: API vs Image CDN
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = selectedTab == 0,
                    onClick = { onSelectTab(0) },
                    label = { Text("API 线路 (${apiResults.size})") },
                    shape = RoundedCornerShape(16.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                )
                FilterChip(
                    selected = selectedTab == 1,
                    onClick = { onSelectTab(1) },
                    label = { Text("图片 CDN (${cdnResults.size})") },
                    shape = RoundedCornerShape(16.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                )
            }

            // Summary strip
            Text(
                text = buildString {
                    append("当前生效：${activeSelection ?: "自动默认"}")
                    if (activeList.isNotEmpty()) {
                        append("  ·  可用 $reachableCount/${activeList.size}")
                        if (fastestMs != null && fastestMs < Double.MAX_VALUE) {
                            append("  ·  最快 ${fastestMs.toInt()} ms")
                        }
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp),
            )

            Spacer(modifier = Modifier.height(6.dp))

            if (activeList.isEmpty()) {
                Text(
                    text = "暂无测速数据，点击下方「测速并优选」查看各线路真实延迟柱状图与成功率。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                activeList.forEach { item ->
                    LatencyVisualBarRow(
                        item = item,
                        maxScaleMs = maxScaleMs,
                        selected = activeSelection == item.domain,
                        onClick = {
                            if (selectedTab == 0) onSelectApi(item.domain) else onSelectCdn(item.domain)
                        },
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onRunTestAndAutoPick,
                    enabled = !testing,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    if (testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("正在探测…")
                    } else {
                        Text("全部测速并优选")
                    }
                }
                OutlinedButton(
                    onClick = onRunTestOnly,
                    enabled = !testing,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("仅测速")
                }
            }
        }
    }
}

@Composable
private fun LatencyVisualBarRow(
    item: DomainProbeResult,
    maxScaleMs: Double,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val barColor = when {
        !item.success || item.avgMs == null -> Color(0xFFC62828)
        item.avgMs < 150.0 -> Color(0xFF2E7D32)
        item.avgMs < 400.0 -> Color(0xFFEF6C00)
        else -> Color(0xFFC62828)
    }
    val targetFraction = if (!item.success || item.avgMs == null) {
        1f
    } else {
        (item.avgMs / maxScaleMs).toFloat().coerceIn(0.08f, 1f)
    }
    val animatedFraction by animateFloatAsState(targetValue = targetFraction, label = "latBar")

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surface
        },
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.28f),
                    modifier = Modifier.size(18.dp),
                ) {
                    if (selected) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.domain,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.resolvedIp.isNotBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = item.resolvedIp,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (item.viaDoh) MiniTag("DoH", Color(0xFF1565C0))
                            if (item.http2Supported) MiniTag("H2", Color(0xFF2E7D32))
                        }
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = if (item.success && item.avgMs != null) "${item.avgMs.toInt()} ms" else "超时/不可达",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = barColor,
                    )
                    val detailText = if (item.success && item.minMs != null && item.maxMs != null) {
                        "${item.minMs.toInt()}-${item.maxMs.toInt()}ms · ${item.successCount}/${item.totalProbes}"
                    } else {
                        "0/${item.totalProbes}"
                    }
                    Text(
                        text = detailText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Horizontal proportional latency bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedFraction)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .background(barColor.copy(alpha = if (item.success) 0.85f else 0.35f)),
                )
            }
        }
    }
}

@Composable
private fun MiniTag(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = color.copy(alpha = 0.14f),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

// ---------------------------------------------------------------------------
// Reusable Settings Components
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipGroupSettingItem(
    title: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    subtitle: String = "",
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                options.forEach { (key, label) ->
                    FilterChip(
                        selected = selectedKey == key,
                        onClick = { onSelect(key) },
                        label = { Text(label) },
                        shape = RoundedCornerShape(18.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun SwitchSettingItem(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (subtitle.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onSurface,
                    checkedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                    checkedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                    uncheckedThumbColor = MaterialTheme.colorScheme.surface,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                    uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                ),
            )
        }
    }
}

@Composable
private fun ActionSettingItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (subtitle.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
