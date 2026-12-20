package com.carya.jm.ui.download

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.carya.jm.data.download.ComicExporter
import com.carya.jm.data.download.DownloadManager
import com.carya.jm.data.download.DownloadProgress
import com.carya.jm.data.download.DownloadService
import com.carya.jm.data.download.DownloadedComic
import com.carya.jm.data.download.LocalComicImporter
import com.carya.jm.data.model.Episode
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.ui.reader.ImageDescrambler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadScreen(
    onBack: () -> Unit,
    onReadComic: (albumId: String, photoId: String, episodes: List<Episode>) -> Unit,
    viewModel: DownloadViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
) {
    LaunchedEffect(Unit) { viewModel.loadDownloads() }

    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val showDeleteDialog = remember { mutableStateOf(false) }
    var showFormatConfigSheet by remember { mutableStateOf(false) }
    var comicToExport by remember { mutableStateOf<DownloadedComic?>(null) }
    var isImporting by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || isImporting) return@rememberLauncherForActivityResult
        isImporting = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                LocalComicImporter.importFromUri(context, uri)
            }
            isImporting = false
            if (res.ok && res.comic != null) {
                viewModel.loadDownloads()
                Toast.makeText(
                    context,
                    "已导入「${res.comic.title}」(${res.comic.totalImages} 页)",
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(
                    context,
                    res.error.ifBlank { "导入失败" },
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    if (showDeleteDialog.value) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog.value = false },
            title = { Text("删除下载") },
            text = {
                val count = if (state.isMultiSelectMode) state.selectedIds.size else 1
                Text("确认删除 $count 个已下载的漫画？相关文件将被清除。")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteSelected()
                    showDeleteDialog.value = false
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog.value = false }) { Text("取消") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (state.isMultiSelectMode)
                            "已选 ${state.selectedIds.size} 项"
                        else "下载与本地书架"
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (state.isMultiSelectMode) viewModel.clearSelection()
                        else onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (state.isMultiSelectMode && state.selectedIds.isNotEmpty()) {
                        IconButton(onClick = { showDeleteDialog.value = true }) {
                            Icon(Icons.Default.Delete, contentDescription = "删除")
                        }
                    } else {
                        IconButton(
                            onClick = {
                                importLauncher.launch(
                                    arrayOf(
                                        "application/zip",
                                        "application/x-cbz",
                                        "application/vnd.comicbook+zip",
                                        "application/pdf",
                                        "application/octet-stream",
                                    ),
                                )
                            },
                            enabled = !isImporting,
                        ) {
                            Icon(
                                imageVector = Icons.Default.UploadFile,
                                contentDescription = "导入本地 CBZ/ZIP/PDF",
                            )
                        }
                        IconButton(onClick = { showFormatConfigSheet = true }) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = "格式转换与下载配置",
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        val activeDownloads = state.activeDownloads
        val hasDownloads = state.downloads.isNotEmpty()
        val hasActive = activeDownloads.isNotEmpty()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (isImporting || isExporting) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = if (isImporting) "正在导入本地漫画文件，请稍候…" else "正在转换并导出漫画文件…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            when {
                state.isLoading && !hasDownloads && !hasActive -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(32.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }

                !hasDownloads && !hasActive -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "暂无下载或本地导入的漫画",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "点击右上角图标可导入本地 CBZ / ZIP / PDF，或配置格式转换选项",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        activeDownloads.forEach { progress ->
                            item(key = "active_${progress.albumId}") {
                                DownloadingItem(
                                    progress = progress,
                                    onCancel = {
                                        DownloadService.cancelDownload(context, progress.albumId)
                                    },
                                )
                            }
                        }

                        items(state.downloads, key = { it.albumId }) { comic ->
                            DownloadItem(
                                comic = comic,
                                isSelected = comic.albumId in state.selectedIds,
                                isMultiSelectMode = state.isMultiSelectMode,
                                onClick = {
                                    if (state.isMultiSelectMode) {
                                        viewModel.toggleSelection(comic.albumId)
                                    } else {
                                        val firstEpisode = comic.episodes.firstOrNull()
                                        if (firstEpisode != null) {
                                            onReadComic(
                                                comic.albumId,
                                                firstEpisode.id,
                                                comic.episodes,
                                            )
                                        }
                                    }
                                },
                                onLongClick = { viewModel.toggleSelection(comic.albumId) },
                                onExport = { comicToExport = comic },
                                onDelete = { viewModel.deleteSingle(comic.albumId) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showFormatConfigSheet) {
        DownloadFormatConfigSheet(
            onDismiss = { showFormatConfigSheet = false },
        )
    }

    val targetExportComic = comicToExport
    if (targetExportComic != null) {
        ExportDownloadedComicSheet(
            comic = targetExportComic,
            onDismiss = { comicToExport = null },
            onConfirm = { exportFormat, imageFormat, quality, perChapter ->
                comicToExport = null
                isExporting = true
                scope.launch {
                    val msg = withContext(Dispatchers.IO) {
                        try {
                            val offlineDir = DownloadManager.get().getOfflineDir(targetExportComic.albumId)
                            val chapterDirs = targetExportComic.episodes.mapNotNull { ep ->
                                val d = File(offlineDir, ep.id)
                                if (d.isDirectory) ep to d else null
                            }
                            if (chapterDirs.isEmpty()) {
                                "未找到离线图片文件"
                            } else {
                                var convertedCount = 0
                                if (imageFormat != ImageDescrambler.TARGET_ORIGINAL) {
                                    convertedCount = ComicExporter.convertChapterImages(
                                        chapterDirs = chapterDirs,
                                        targetFormat = imageFormat,
                                        quality = quality,
                                    )
                                }
                                val exportedFiles = if (exportFormat != ComicExporter.EXPORT_NONE) {
                                    ComicExporter.exportChaptersToDownloads(
                                        context = context,
                                        title = targetExportComic.title,
                                        author = targetExportComic.author,
                                        chapterDirs = chapterDirs,
                                        exportFormat = exportFormat,
                                        perChapter = perChapter,
                                    )
                                } else {
                                    0
                                }
                                buildString {
                                    if (convertedCount > 0) append("已转换 $convertedCount 张图片为 ${imageFormat.uppercase()}")
                                    if (exportedFiles > 0) {
                                        if (isNotEmpty()) append("，")
                                        append("已导出 $exportedFiles 个 ${exportFormat.uppercase()} 到 Downloads/JM")
                                    }
                                    if (isEmpty()) append("操作完成")
                                }
                            }
                        } catch (e: Exception) {
                            "导出失败：${e.message ?: "未知错误"}"
                        }
                    }
                    isExporting = false
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun DownloadFormatConfigSheet(
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var defaultImgFmt by remember { mutableStateOf(AppSettings.defaultDownloadImageFormat) }
    var imgQuality by remember { mutableIntStateOf(AppSettings.downloadImageQuality) }
    var defaultExportFmt by remember { mutableStateOf(AppSettings.defaultDownloadExportFormat) }
    var exportPerChapter by remember { mutableStateOf(AppSettings.exportPerChapter) }
    var wifiOnly by remember { mutableStateOf(AppSettings.downloadWifiOnly) }
    var maxConcurrent by remember { mutableIntStateOf(AppSettings.downloadMaxConcurrent) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 20.dp,
                    end = 20.dp,
                    bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 20.dp,
                ),
        ) {
            Text(
                text = "下载格式转换与队列配置",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = "默认图片转换格式",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    ImageDescrambler.TARGET_ORIGINAL to "保持原格式",
                    ImageDescrambler.TARGET_WEBP to "WebP（推荐）",
                    ImageDescrambler.TARGET_JPG to "JPG",
                    ImageDescrambler.TARGET_PNG to "PNG（无损）",
                ).forEach { (key, label) ->
                    FilterChip(
                        selected = defaultImgFmt == key,
                        onClick = {
                            defaultImgFmt = key
                            AppSettings.defaultDownloadImageFormat = key
                        },
                        label = { Text(label) },
                        shape = RoundedCornerShape(16.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
            }

            if (defaultImgFmt == ImageDescrambler.TARGET_WEBP || defaultImgFmt == ImageDescrambler.TARGET_JPG) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "有损压缩质量",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "$imgQuality%",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = imgQuality.toFloat(),
                    onValueChange = {
                        val v = it.roundToInt().coerceIn(60, 100)
                        imgQuality = v
                        AppSettings.downloadImageQuality = v
                    },
                    valueRange = 60f..100f,
                    steps = 7,
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "默认导出打包格式（保存到 Downloads/JM）",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    ComicExporter.EXPORT_NONE to "仅应用内离线",
                    ComicExporter.EXPORT_CBZ to "CBZ",
                    ComicExporter.EXPORT_ZIP to "ZIP",
                    ComicExporter.EXPORT_PDF to "PDF",
                    ComicExporter.EXPORT_EPUB to "EPUB",
                ).forEach { (key, label) ->
                    FilterChip(
                        selected = defaultExportFmt == key,
                        onClick = {
                            defaultExportFmt = key
                            AppSettings.defaultDownloadExportFormat = key
                            AppSettings.storeZipToDownloads = (key == ComicExporter.EXPORT_ZIP)
                        },
                        label = { Text(label) },
                        shape = RoundedCornerShape(16.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("按章节分别导出独立文件", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "开启后每章生成单独的 CBZ/ZIP/PDF/EPUB；关闭则整本合并",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = exportPerChapter,
                    onCheckedChange = {
                        exportPerChapter = it
                        AppSettings.exportPerChapter = it
                    },
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("仅在 Wi-Fi 下下载", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "避免在移动流量下误触大体积下载任务",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = wifiOnly,
                    onCheckedChange = {
                        wifiOnly = it
                        AppSettings.downloadWifiOnly = it
                    },
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "同时下载并发上限",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 2, 3).forEach { n ->
                    FilterChip(
                        selected = maxConcurrent == n,
                        onClick = {
                            maxConcurrent = n
                            AppSettings.downloadMaxConcurrent = n
                        },
                        label = { Text("$n 本并发") },
                        shape = RoundedCornerShape(16.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("完成")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ExportDownloadedComicSheet(
    comic: DownloadedComic,
    onDismiss: () -> Unit,
    onConfirm: (exportFormat: String, imageFormat: String, quality: Int, perChapter: Boolean) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var exportFormat by remember {
        mutableStateOf(
            AppSettings.defaultDownloadExportFormat.takeIf { it != ComicExporter.EXPORT_NONE }
                ?: ComicExporter.EXPORT_CBZ
        )
    }
    var imageFormat by remember { mutableStateOf(ImageDescrambler.TARGET_ORIGINAL) }
    var quality by remember { mutableIntStateOf(AppSettings.downloadImageQuality) }
    var perChapter by remember { mutableStateOf(AppSettings.exportPerChapter) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 20.dp,
                    end = 20.dp,
                    bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 20.dp,
                ),
        ) {
            Text(
                text = "格式转换 / 导出：${comic.title}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(12.dp))

            Text("导出打包格式", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    ComicExporter.EXPORT_CBZ to "CBZ",
                    ComicExporter.EXPORT_ZIP to "ZIP",
                    ComicExporter.EXPORT_PDF to "PDF",
                    ComicExporter.EXPORT_EPUB to "EPUB",
                    ComicExporter.EXPORT_NONE to "仅原地转图片",
                ).forEach { (key, label) ->
                    FilterChip(
                        selected = exportFormat == key,
                        onClick = { exportFormat = key },
                        label = { Text(label) },
                        shape = RoundedCornerShape(16.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text("重编码离线图片格式", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    ImageDescrambler.TARGET_ORIGINAL to "不转换",
                    ImageDescrambler.TARGET_WEBP to "转为 WebP",
                    ImageDescrambler.TARGET_JPG to "转为 JPG",
                    ImageDescrambler.TARGET_PNG to "转为 PNG",
                ).forEach { (key, label) ->
                    FilterChip(
                        selected = imageFormat == key,
                        onClick = { imageFormat = key },
                        label = { Text(label) },
                        shape = RoundedCornerShape(16.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
            }

            if (imageFormat == ImageDescrambler.TARGET_WEBP || imageFormat == ImageDescrambler.TARGET_JPG) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("转换画质", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "$quality%",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = quality.toFloat(),
                    onValueChange = { quality = it.roundToInt().coerceIn(60, 100) },
                    valueRange = 60f..100f,
                    steps = 7,
                )
            }

            if (comic.episodes.size > 1 && exportFormat != ComicExporter.EXPORT_NONE) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("按章节分别导出（${comic.episodes.size} 个文件）", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = perChapter, onCheckedChange = { perChapter = it })
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Button(
                onClick = { onConfirm(exportFormat, imageFormat, quality, perChapter) },
                enabled = exportFormat != ComicExporter.EXPORT_NONE || imageFormat != ImageDescrambler.TARGET_ORIGINAL,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("开始转换 / 导出")
            }
        }
    }
}

@Composable
private fun DownloadingItem(
    progress: DownloadProgress,
    onCancel: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(64.dp)
                    .aspectRatio(0.75f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (progress.coverUrl.isNotBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(progress.coverUrl)
                            .crossfade(true)
                            .build(),
                        contentDescription = progress.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = progress.title.ifBlank { "正在下载" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = when {
                        progress.error != null -> progress.error
                        progress.chapterTitle.isNotBlank() -> progress.chapterTitle
                        else -> "正在下载漫画…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (progress.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(6.dp))
                if (progress.totalImages > 0) {
                    LinearProgressIndicator(
                        progress = {
                            (progress.downloadedImages.toFloat() / progress.totalImages.toFloat()).coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${progress.downloadedImages}/${progress.totalImages} 张 · 第 ${progress.currentChapter}/${progress.totalChapters} 章",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (progress.totalChapters > 0) {
                    LinearProgressIndicator(
                        progress = {
                            (progress.currentChapter.toFloat() / progress.totalChapters.toFloat()).coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "第 ${progress.currentChapter}/${progress.totalChapters} 章",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            IconButton(onClick = onCancel) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "取消下载",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadItem(
    comic: DownloadedComic,
    isSelected: Boolean,
    isMultiSelectMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    val dateStr = remember(comic.downloadDate) {
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            .format(Date(comic.downloadDate))
    }
    val coverModel: Any? = remember(comic.coverUrl) {
        when {
            comic.coverUrl.isBlank() -> null
            comic.coverUrl.startsWith("/") -> File(comic.coverUrl)
            else -> comic.coverUrl
        }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected)
            MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isMultiSelectMode) {
                Icon(
                    imageVector = if (isSelected)
                        Icons.Default.CheckCircle
                    else Icons.Outlined.Circle,
                    contentDescription = null,
                    tint = if (isSelected)
                        MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
            }

            Box(
                modifier = Modifier
                    .width(64.dp)
                    .aspectRatio(0.75f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                if (coverModel != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(coverModel)
                            .crossfade(true)
                            .build(),
                        contentDescription = comic.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = comic.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${comic.episodes.size} 章 · ${comic.totalImages} 张图片",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (comic.albumId.startsWith("local_")) "本地导入 · $dateStr" else "下载于 $dateStr",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!isMultiSelectMode) {
                IconButton(onClick = onExport) {
                    Icon(
                        imageVector = Icons.Default.IosShare,
                        contentDescription = "转换/导出",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}
