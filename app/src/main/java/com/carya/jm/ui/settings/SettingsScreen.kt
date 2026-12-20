package com.carya.jm.ui.settings

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Public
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.data.update.UpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Locale

private data class DomainTestResult(
    val domain: String,
    val avgLatencyMs: Double?,
)

private fun parseDomainResults(json: String?): List<DomainTestResult> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            DomainTestResult(
                domain = o.optString("domain"),
                avgLatencyMs = if (o.isNull("avg_latency_ms")) null else o.optDouble("avg_latency_ms"),
            )
        }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun formatCacheSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024f * 1024f * 1024f))
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
    else -> "$bytes B"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
) {
    val themeMode by AppSettings.themeModeFlow.collectAsState()
    val gridColumns by AppSettings.gridColumnsFlow.collectAsState()
    val readerMode by AppSettings.readerModeFlow.collectAsState()

    var keepScreenOn by remember { mutableStateOf(AppSettings.readerKeepScreenOn) }
    var volumeKeyNav by remember { mutableStateOf(AppSettings.readerVolumeKeyNav) }
    var storeZip by remember { mutableStateOf(AppSettings.storeZipToDownloads) }
    var cacheLimitMb by remember { mutableIntStateOf(AppSettings.cacheMaxSizeMb) }
    var cacheSizeBytes by remember { mutableLongStateOf(0L) }
    var clearingCache by remember { mutableStateOf(false) }

    var proxyUrl by remember { mutableStateOf(AppSettings.proxyUrl) }
    var showProxyDialog by remember { mutableStateOf(false) }

    var selectedDomain by remember { mutableStateOf(AppSettings.selectedDomain) }
    var domainManual by remember { mutableStateOf(AppSettings.domainManual) }
    var domainResults by remember { mutableStateOf(parseDomainResults(AppSettings.domainTestResults)) }
    var testing by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        cacheSizeBytes = withContext(Dispatchers.IO) {
            CacheManager.get().getReadingCacheSizeBytes()
        }
    }

    fun runSpeedTest(applyBest: Boolean) {
        if (testing) return
        testing = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    PythonService().testDomains(PythonService.DOMAIN_CANDIDATES)
                }
                if (result.optBoolean("ok", false)) {
                    val resultsJson = result.optJSONArray("results")?.toString()
                    AppSettings.domainTestResults = resultsJson
                    domainResults = parseDomainResults(resultsJson)
                    if (applyBest) {
                        val best = result.optJSONObject("best")
                        if (best != null) {
                            AppSettings.selectedDomain = best.optString("domain")
                            selectedDomain = best.optString("domain")
                            domainManual = false
                            AppSettings.domainManual = false
                        }
                    } else {
                        selectedDomain = AppSettings.selectedDomain
                        domainManual = AppSettings.domainManual
                    }
                }
            } catch (_: Exception) {
            } finally {
                testing = false
            }
        }
    }

    fun selectDomain(domain: String) {
        AppSettings.selectedDomain = domain
        AppSettings.domainManual = true
        selectedDomain = domain
        domainManual = true
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    PythonService().setDomain(domain)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun selectAuto() {
        AppSettings.domainManual = false
        runSpeedTest(applyBest = true)
    }

    fun selectManual() {
        domainManual = true
        AppSettings.domainManual = true
    }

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
                        placeholder = { Text("http://127.0.0.1:7890") },
                        isError = errorText != null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (errorText != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = errorText!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showProxyDialog = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = inputText.trim()
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            try {
                                PythonService().setProxy(trimmed)
                            } catch (e: Exception) {
                                org.json.JSONObject().put("ok", false).put("error", e.message ?: "设置失败")
                            }
                        }
                        if (res.optBoolean("ok", false)) {
                            AppSettings.proxyUrl = trimmed
                            proxyUrl = trimmed
                            showProxyDialog = false
                            Toast.makeText(
                                context,
                                if (trimmed.isEmpty()) "已关闭代理（直连模式）" else "代理已生效",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            errorText = res.optString("error", "代理格式无效")
                        }
                    }
                }) { Text("保存") }
            },
        )
    }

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

            // ---- 网络与代理 ----
            item { SectionHeader("网络与代理") }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.Public,
                    title = "自定义代理 (HTTP / SOCKS5)",
                    subtitle = if (proxyUrl.isBlank()) "当前直连（点击配置本地或远程代理）" else "当前代理：$proxyUrl",
                    onClick = { showProxyDialog = true },
                )
            }
            item {
                Text(
                    text = "当前 API 域名：${selectedDomain ?: "未选择（jmcomic 默认域名）"}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }
            item {
                DomainToggleRow(
                    title = "自动选择（推荐）",
                    subtitle = "启动时自动测速并选择延迟最低的域名",
                    selected = !domainManual,
                    onClick = { selectAuto() },
                )
            }
            item {
                DomainToggleRow(
                    title = "手动选择",
                    subtitle = if (domainManual) "点击下方域名进行选择" else "展开域名列表手动指定",
                    selected = domainManual,
                    onClick = { selectManual() },
                )
            }
            if (domainManual) {
                item {
                    AnimatedVisibility(
                        visible = domainManual,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Column {
                            if (domainResults.isEmpty()) {
                                Text(
                                    text = "暂无测速数据，点击「重新测速」获取各域名延迟",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                                )
                            } else {
                                domainResults.forEach { r ->
                                    DomainRow(
                                        title = r.domain,
                                        latencyText = r.avgLatencyMs?.let { "${it.toInt()} ms" },
                                        selected = selectedDomain == r.domain,
                                        onClick = { selectDomain(r.domain) },
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    onClick = { runSpeedTest(applyBest = false) },
                                    enabled = !testing,
                                ) {
                                    if (testing) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onPrimary,
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("测速中…")
                                    } else {
                                        Text("重新测速")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ---- 缓存与下载 ----
            item { SectionHeader("缓存与下载") }
            item {
                ChipGroupSettingItem(
                    title = "图片缓存上限（LRU 智能保留最近阅读）",
                    options = listOf(
                        "100" to "100 MB",
                        "300" to "300 MB",
                        "500" to "500 MB",
                        "1000" to "1 GB",
                        "0" to "每次启动清空",
                    ),
                    selectedKey = cacheLimitMb.toString(),
                    onSelect = {
                        val v = it.toIntOrNull() ?: 300
                        cacheLimitMb = v
                        AppSettings.cacheMaxSizeMb = v
                    },
                )
            }
            item {
                ActionSettingItem(
                    icon = Icons.Filled.CleaningServices,
                    title = "清理图片缓存",
                    subtitle = if (clearingCache) "正在清理…" else "当前阅读缓存占用：${formatCacheSize(cacheSizeBytes)}",
                    onClick = {
                        if (clearingCache) return@ActionSettingItem
                        clearingCache = true
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                CacheManager.get().clearReadingCache()
                            }
                            cacheSizeBytes = withContext(Dispatchers.IO) {
                                CacheManager.get().getReadingCacheSizeBytes()
                            }
                            clearingCache = false
                            Toast.makeText(context, "图片缓存已清理", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
            item {
                SwitchSettingItem(
                    title = "在下载目录保存副本",
                    subtitle = "下载完成后，在设备默认下载目录（Downloads/JM）额外保存一份 zip 文件。\n关闭时仅保存在应用内部，供离线阅读使用。",
                    checked = storeZip,
                    onCheckedChange = { checked ->
                        storeZip = checked
                        AppSettings.storeZipToDownloads = checked
                    },
                )
            }

            // ---- 关于 ----
            item { SectionHeader("关于") }
            item {
                val currentVersion = remember {
                    try {
                        "v" + (context.packageManager
                            .getPackageInfo(context.packageName, 0).versionName ?: "1.0")
                    } catch (_: Exception) {
                        "v1.0"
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipGroupSettingItem(
    title: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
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
private fun DomainToggleRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.surface
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = if (selected) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                },
                modifier = Modifier.size(20.dp),
            ) {
                if (selected) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DomainRow(
    title: String,
    latencyText: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.surface
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = if (selected) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                },
                modifier = Modifier.size(20.dp),
            ) {
                if (selected) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (latencyText != null) {
                Text(
                    text = latencyText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
