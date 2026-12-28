package com.carya.jm.ui.download

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Visibility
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
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.cache.ReadingProgress
import com.carya.jm.data.download.ChapterStorageInfo
import com.carya.jm.data.download.ComicExporter
import com.carya.jm.data.download.DownloadManager
import com.carya.jm.data.download.DownloadedComic
import com.carya.jm.data.download.ExportProgress
import com.carya.jm.data.download.LocalComicImporter
import com.carya.jm.data.model.Episode
import com.carya.jm.data.model.parseComicDetail
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.ui.reader.ImageDescrambler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private fun formatFileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024f * 1024f * 1024f))
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
    bytes > 0L -> "$bytes B"
    else -> "0 B"
}

/**
 * Mihon 风格离线 / 本地漫画详情页：
 * - 清晰展示已下载或导入的每一个独立章节（页数、占用大小、格式标识）
 * - 点击任意章节直接进入阅读器；顶部提供「继续阅读」与「从第一章开始」
 * - 支持多选章节批量导出/格式转换（默认按章独立输出至 Downloads/JM/<漫画名>/，带实时进度与取消按钮）
 * - 支持单章或批量删除章节，无需整本删除
 * - 支持追加导入本地 CBZ / ZIP / PDF 作为新章节
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun OfflineDetailScreen(
    albumId: String,
    onBack: () -> Unit,
    onReadChapter: (albumId: String, photoId: String, episodes: List<Episode>) -> Unit,
    onTagClick: (String) -> Unit = {},
    onAuthorClick: (String) -> Unit = {},
    onOpenOnlineDetail: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val downloadsVersion by DownloadManager.get().downloadsVersion.collectAsState()
    val progressVersion by CacheManager.get().progressVersion.collectAsState()
    val isLocalImport = albumId.startsWith("local_")

    var comic by remember { mutableStateOf<DownloadedComic?>(null) }
    var chapters by remember { mutableStateOf<List<ChapterStorageInfo>>(emptyList()) }
    var savedProgress by remember { mutableStateOf<ReadingProgress?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var isHydratingMetadata by remember { mutableStateOf(false) }
    var triedAutoHydrate by remember(albumId) { mutableStateOf(false) }

    var selectedChapterIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val isMultiSelect = selectedChapterIds.isNotEmpty()

    var chaptersToExport by remember { mutableStateOf<List<Episode>?>(null) }
    var chaptersToDelete by remember { mutableStateOf<Set<String>?>(null) }

    var activeTaskJob by remember { mutableStateOf<Job?>(null) }
    var exportProgress by remember { mutableStateOf<ExportProgress?>(null) }
    var importStatus by remember { mutableStateOf<String?>(null) }

    fun syncOnlineMetadata(showFeedback: Boolean) {
        if (isLocalImport || isHydratingMetadata) return
        isHydratingMetadata = true
        scope.launch {
            val synced = try {
                withContext(Dispatchers.IO) {
                    val res = PythonService().getAlbumDetail(albumId)
                    val detail = parseComicDetail(res)
                    if (detail != null) {
                        CacheManager.get().cacheAlbumDetail(detail)
                        DownloadManager.get().updateComicMetadata(albumId, detail)
                        true
                    } else {
                        false
                    }
                }
            } catch (_: Exception) {
                false
            } finally {
                isHydratingMetadata = false
            }
            if (showFeedback) {
                Toast.makeText(
                    context,
                    if (synced) "已同步漫画简介、标签与统计信息" else "同步失败，当前可能处于离线状态",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    fun openChapterForReading(targetComic: DownloadedComic, episode: Episode) {
        if (!AppSettings.incognitoMode && !isLocalImport) {
            scope.launch(Dispatchers.IO) {
                CacheManager.get().addHistory(
                    albumId = albumId,
                    title = targetComic.title,
                    author = targetComic.author,
                    coverUrl = targetComic.coverUrl,
                    chapterId = episode.id,
                    chapterTitle = episode.title,
                )
            }
        }
        onReadChapter(albumId, episode.id, targetComic.episodes)
    }

    LaunchedEffect(albumId, downloadsVersion, progressVersion) {
        val loaded = withContext(Dispatchers.IO) {
            var c = DownloadManager.get().getComic(albumId)
            if (c != null && !isLocalImport) {
                val cached = CacheManager.get().getCachedAlbumDetail(albumId)
                val needsCacheMerge = cached != null && (
                    (c.description.isBlank() && cached.description.isNotBlank()) ||
                        (c.tags.isEmpty() && cached.tags.isNotEmpty()) ||
                        (c.pubDate.isBlank() && cached.pubDate.isNotBlank()) ||
                        (c.updateDate.isBlank() && cached.updateDate.isNotBlank()) ||
                        (c.likes.isBlank() && cached.likes.isNotBlank()) ||
                        (c.views.isBlank() && cached.views.isNotBlank()) ||
                        (c.author.isBlank() && cached.author.isNotBlank())
                    )
                if (needsCacheMerge && cached != null) {
                    DownloadManager.get().updateComicMetadata(albumId, cached)
                    c = DownloadManager.get().getComic(albumId) ?: c
                }
            }
            val chs = c?.episodes?.map { ep -> DownloadManager.get().inspectChapter(albumId, ep) } ?: emptyList()
            val prog = CacheManager.get().getReadingProgress(albumId)
            Triple(c, chs, prog)
        }
        comic = loaded.first
        chapters = loaded.second
        savedProgress = loaded.third
        isLoading = false
        val c = loaded.first
        if (c == null) {
            onBack()
        } else if (!isLocalImport && !triedAutoHydrate && c.tags.isEmpty() && c.description.isBlank()) {
            // Silently hydrate metadata once in background for older downloads (never blocks offline viewing)
            triedAutoHydrate = true
            syncOnlineMetadata(showFeedback = false)
        }
    }

    val appendChaptersLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        importStatus = "正在索引所选的 ${uris.size} 个文件…"
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                LocalComicImporter.importUris(
                    context = context,
                    uris = uris,
                    targetAlbumId = albumId,
                    onStatus = { status -> importStatus = status },
                )
            }
            importStatus = null
            Toast.makeText(
                context,
                if (res.ok) "已追加导入新章节" else res.error.ifBlank { "导入失败" },
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    val currentComic = comic

    // Cancellable export / convert progress dialog (NEVER freezes UI!)
    val currentProgress = exportProgress
    if (currentProgress != null) {
        AlertDialog(
            onDismissRequest = { /* User must tap cancel */ },
            title = { Text("正在处理章节") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = currentProgress.message,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    if (currentProgress.totalPages > 0) {
                        LinearProgressIndicator(
                            progress = {
                                (currentProgress.currentPage.toFloat() / currentProgress.totalPages.toFloat()).coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "章节进度：${currentProgress.currentChapter} / ${currentProgress.totalChapters}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    activeTaskJob?.cancel()
                    activeTaskJob = null
                    exportProgress = null
                    Toast.makeText(context, "已取消转换/导出", Toast.LENGTH_SHORT).show()
                }) {
                    Text("取消")
                }
            },
        )
    }

    // Delete chapters confirmation dialog
    val pendingDel = chaptersToDelete
    if (pendingDel != null && pendingDel.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { chaptersToDelete = null },
            title = { Text("删除章节") },
            text = { Text("确认删除所选的 ${pendingDel.size} 个章节？仅删除所选章节，其余章节保留。") },
            confirmButton = {
                TextButton(onClick = {
                    val toRemove = pendingDel
                    chaptersToDelete = null
                    selectedChapterIds = emptySet()
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            DownloadManager.get().removeChapters(albumId, toRemove)
                        }
                        Toast.makeText(context, "已删除 ${toRemove.size} 个章节", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { chaptersToDelete = null }) { Text("取消") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (isMultiSelect) "已选 ${selectedChapterIds.size} 章" else currentComic?.title ?: "离线章节",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (isMultiSelect) selectedChapterIds = emptySet() else onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (isMultiSelect) {
                        IconButton(onClick = {
                            val allIds = chapters.map { it.episode.id }.toSet()
                            selectedChapterIds = if (selectedChapterIds.size == allIds.size) emptySet() else allIds
                        }) {
                            Icon(Icons.Default.SelectAll, contentDescription = "全选")
                        }
                        IconButton(onClick = {
                            val chosen = chapters.map { it.episode }.filter { it.id in selectedChapterIds }
                            if (chosen.isNotEmpty()) chaptersToExport = chosen
                        }) {
                            Icon(Icons.Default.IosShare, contentDescription = "导出/转换选中章节")
                        }
                        IconButton(onClick = {
                            chaptersToDelete = selectedChapterIds
                        }) {
                            Icon(Icons.Default.Delete, contentDescription = "删除选中章节")
                        }
                    } else {
                        if (!isLocalImport) {
                            IconButton(
                                onClick = { syncOnlineMetadata(showFeedback = true) },
                                enabled = !isHydratingMetadata,
                            ) {
                                if (isHydratingMetadata) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(Icons.Default.Refresh, contentDescription = "同步在线详情信息")
                                }
                            }
                        }
                        IconButton(onClick = {
                            appendChaptersLauncher.launch(
                                arrayOf(
                                    "application/zip",
                                    "application/x-cbz",
                                    "application/vnd.comicbook+zip",
                                    "application/pdf",
                                    "application/octet-stream",
                                ),
                            )
                        }) {
                            Icon(Icons.Default.UploadFile, contentDescription = "追加导入本地章节")
                        }
                        if (chapters.isNotEmpty()) {
                            IconButton(onClick = {
                                chaptersToExport = chapters.map { it.episode }
                            }) {
                                Icon(Icons.Default.IosShare, contentDescription = "导出/转换章节")
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        if (isLoading || currentComic == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(32.dp), strokeWidth = 2.dp)
            }
        } else {
            val totalSizeBytes = remember(chapters) { chapters.sumOf { it.sizeBytes } }
            val totalPages = remember(chapters) { chapters.sumOf { it.pageCount } }
            val coverModel: Any? = remember(currentComic.coverUrl) {
                when {
                    currentComic.coverUrl.isBlank() -> null
                    currentComic.coverUrl.startsWith("/") -> File(currentComic.coverUrl)
                    else -> currentComic.coverUrl
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (importStatus != null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = importStatus!!,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Rich Header Card matching Online ComicDetailScreen
                    item(key = "offline_header") {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(116.dp)
                                        .aspectRatio(0.75f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (coverModel != null) {
                                        val coverCacheKey = remember(currentComic.coverUrl) {
                                            if (currentComic.coverUrl.startsWith("http")) {
                                                NetworkManager.normalizeCoverCacheKey(currentComic.coverUrl)
                                            } else {
                                                null
                                            }
                                        }
                                        AsyncImage(
                                            model = ImageRequest.Builder(context)
                                                .data(coverModel)
                                                .apply {
                                                    if (coverCacheKey != null) diskCacheKey(coverCacheKey)
                                                }
                                                .crossfade(true)
                                                .build(),
                                            contentDescription = currentComic.title,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    SelectionContainer {
                                        Text(
                                            text = currentComic.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }

                                    if (currentComic.author.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .combinedClickable(
                                                    onClick = { onAuthorClick(currentComic.author) },
                                                    onLongClick = {
                                                        clipboard.setText(AnnotatedString(currentComic.author))
                                                        Toast.makeText(
                                                            context,
                                                            "已复制作者: ${currentComic.author}",
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    },
                                                ),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = "作者: ${currentComic.author}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Icon(
                                                    imageVector = Icons.Default.Search,
                                                    contentDescription = "搜索该作者",
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            }
                                        }
                                    }

                                    if (!isLocalImport && currentComic.albumId.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable {
                                                    clipboard.setText(AnnotatedString(currentComic.albumId))
                                                    Toast.makeText(
                                                        context,
                                                        "已复制 JM号: ${currentComic.albumId}",
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = "JM${currentComic.albumId}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                )
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Icon(
                                                    imageVector = Icons.Default.ContentCopy,
                                                    contentDescription = "复制JM号",
                                                    modifier = Modifier.size(13.dp),
                                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                                )
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = "页数: $totalPages",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = "章节: ${chapters.size}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = formatFileSize(totalSizeBytes),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        if (currentComic.likes.isNotBlank()) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    imageVector = Icons.Filled.Favorite,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                                                    modifier = Modifier.size(13.dp),
                                                )
                                                Spacer(modifier = Modifier.width(3.dp))
                                                Text(
                                                    text = currentComic.likes,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        if (currentComic.views.isNotBlank()) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Icon(
                                                    imageVector = Icons.Filled.Visibility,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                                Spacer(modifier = Modifier.width(3.dp))
                                                Text(
                                                    text = currentComic.views,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }

                                    if (currentComic.pubDate.isNotBlank() || currentComic.updateDate.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        val dateLine = buildList {
                                            if (currentComic.pubDate.isNotBlank()) add("发布: ${currentComic.pubDate}")
                                            if (currentComic.updateDate.isNotBlank() && currentComic.updateDate != currentComic.pubDate) {
                                                add("更新: ${currentComic.updateDate}")
                                            }
                                        }.joinToString(" · ")
                                        Text(
                                            text = dateLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }

                            // Clickable & long-press-copyable Tags row (matches online ComicDetailScreen)
                            if (currentComic.tags.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(12.dp))
                                OfflineTagRow(
                                    tags = currentComic.tags,
                                    onTagClick = onTagClick,
                                )
                            }

                            // Selectable Description section (matches online ComicDetailScreen)
                            if (currentComic.description.isNotBlank()) {
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "简介",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                SelectionContainer {
                                    Text(
                                        text = currentComic.description,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            // Resume / Start reading bar
                            val resumeEp = savedProgress?.let { prog ->
                                currentComic.episodes.find { it.id == prog.chapterId }
                            }
                            if (savedProgress != null && resumeEp != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Button(
                                        onClick = { openChapterForReading(currentComic, resumeEp) },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "继续阅读 (${resumeEp.title.ifBlank { "第${resumeEp.index}话" }} · P${savedProgress!!.pageIndex + 1})",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            currentComic.episodes.firstOrNull()?.let { first ->
                                                openChapterForReading(currentComic, first)
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Text("第一章")
                                    }
                                }
                            } else if (currentComic.episodes.isNotEmpty()) {
                                Button(
                                    onClick = {
                                        val first = currentComic.episodes.first()
                                        openChapterForReading(currentComic, first)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("开始阅读")
                                }
                            }

                            if (!isLocalImport && onOpenOnlineDetail != null) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { onOpenOnlineDetail(albumId) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("查看在线详情 / 评论 / 补全章节")
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "已保存章节（点击直接离线阅读，长按多选导出/删除）",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Per-chapter selectable rows
                    items(chapters, key = { it.episode.id }) { info ->
                        val ep = info.episode
                        val isSelected = ep.id in selectedChapterIds
                        val isLastRead = savedProgress?.chapterId == ep.id

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = when {
                                isSelected -> MaterialTheme.colorScheme.primaryContainer
                                isLastRead -> MaterialTheme.colorScheme.surfaceContainerHigh
                                else -> MaterialTheme.colorScheme.surface
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = {
                                        if (isMultiSelect) {
                                            selectedChapterIds = if (isSelected) selectedChapterIds - ep.id else selectedChapterIds + ep.id
                                        } else {
                                            openChapterForReading(currentComic, ep)
                                        }
                                    },
                                    onLongClick = {
                                        selectedChapterIds = if (isSelected) selectedChapterIds - ep.id else selectedChapterIds + ep.id
                                    },
                                ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isMultiSelect) {
                                    Icon(
                                        imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Outlined.Circle,
                                        contentDescription = null,
                                        tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = ep.title.ifBlank { "第 ${ep.index} 话" },
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (isLastRead) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(modifier = Modifier.height(3.dp))
                                    val kindTag = when {
                                        info.isArchive -> "CBZ/ZIP 懒加载"
                                        info.isPdf -> "PDF 懒加载"
                                        else -> "离线目录"
                                    }
                                    val progressHint = if (isLastRead && savedProgress != null) {
                                        " · 上次读到第 ${savedProgress!!.pageIndex + 1} 页"
                                    } else ""
                                    Text(
                                        text = "${info.pageCount} 页 · ${formatFileSize(info.sizeBytes)} · $kindTag$progressHint",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                if (!isMultiSelect) {
                                    IconButton(onClick = { chaptersToExport = listOf(ep) }) {
                                        Icon(
                                            imageVector = Icons.Default.IosShare,
                                            contentDescription = "转换/导出本章",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                    IconButton(onClick = { chaptersToDelete = setOf(ep.id) }) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "删除本章",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Per-chapter Export / Format Conversion Sheet
    val targetChapters = chaptersToExport
    if (targetChapters != null && currentComic != null) {
        ChapterConvertExportSheet(
            comicTitle = currentComic.title,
            chapters = targetChapters,
            onDismiss = { chaptersToExport = null },
            onConfirm = { chosenEpisodes, exportFormat, imageFormat, quality, perChapter ->
                chaptersToExport = null
                selectedChapterIds = emptySet()
                activeTaskJob?.cancel()
                exportProgress = ExportProgress(0, chosenEpisodes.size, 0, 0, "正在准备…")

                activeTaskJob = scope.launch {
                    val resultMsg = try {
                        withContext(Dispatchers.IO) {
                            val offlineDir = DownloadManager.get().getOfflineDir(currentComic.albumId)
                            val chapterDirs = chosenEpisodes.mapNotNull { ep ->
                                val d = File(offlineDir, ep.id)
                                if (d.isDirectory) ep to d else null
                            }
                            if (chapterDirs.isEmpty()) {
                                "未找到选中章节的离线文件"
                            } else {
                                var convertedCount = 0
                                if (imageFormat != ImageDescrambler.TARGET_ORIGINAL) {
                                    convertedCount = ComicExporter.convertChapterImages(
                                        chapterDirs = chapterDirs,
                                        targetFormat = imageFormat,
                                        quality = quality,
                                        isCancelled = { !isActive },
                                        onProgress = { p -> exportProgress = p },
                                    )
                                }
                                val exportedFiles = if (exportFormat != ComicExporter.EXPORT_NONE) {
                                    ComicExporter.exportChaptersToDownloads(
                                        context = context,
                                        title = currentComic.title,
                                        author = currentComic.author,
                                        chapterDirs = chapterDirs,
                                        exportFormat = exportFormat,
                                        perChapter = perChapter,
                                        isCancelled = { !isActive },
                                        onProgress = { p -> exportProgress = p },
                                    )
                                } else {
                                    0
                                }
                                buildString {
                                    if (convertedCount > 0) append("已转换 $convertedCount 张图片为 ${imageFormat.uppercase()}")
                                    if (exportedFiles > 0) {
                                        if (isNotEmpty()) append("，")
                                        val dest = if (perChapter || (exportFormat == ComicExporter.EXPORT_PDF && chapterDirs.size > 1)) {
                                            "Downloads/JM/${ComicExporter.sanitizeTitle(currentComic.title)}/"
                                        } else {
                                            "Downloads/JM/"
                                        }
                                        append("已导出 $exportedFiles 个 ${exportFormat.uppercase()} 到 $dest")
                                    }
                                    if (isEmpty()) append("操作完成")
                                }
                            }
                        }
                    } catch (_: CancellationException) {
                        null
                    } catch (e: Exception) {
                        "操作失败：${e.message ?: "未知错误"}"
                    } finally {
                        exportProgress = null
                        activeTaskJob = null
                    }
                    if (!resultMsg.isNullOrBlank()) {
                        Toast.makeText(context, resultMsg, Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChapterConvertExportSheet(
    comicTitle: String,
    chapters: List<Episode>,
    onDismiss: () -> Unit,
    onConfirm: (
        selectedEpisodes: List<Episode>,
        exportFormat: String,
        imageFormat: String,
        quality: Int,
        perChapter: Boolean,
    ) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedIds by remember(chapters) { mutableStateOf(chapters.map { it.id }.toSet()) }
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "选择章节导出 / 转换 (${selectedIds.size}/${chapters.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (chapters.size > 1) {
                    TextButton(onClick = {
                        val all = chapters.map { it.id }.toSet()
                        selectedIds = if (selectedIds.size == all.size) emptySet() else all
                    }) {
                        Text(if (selectedIds.size == chapters.size) "全不选" else "全选")
                    }
                }
            }

            if (chapters.size > 1) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (chapters.size > 4) 170.dp else (chapters.size * 42).dp),
                ) {
                    items(chapters, key = { "exp_${it.id}" }) { ep ->
                        val checked = ep.id in selectedIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    selectedIds = if (checked) selectedIds - ep.id else selectedIds + ep.id
                                }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (checked) Icons.Default.CheckCircle else Icons.Outlined.Circle,
                                contentDescription = null,
                                tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = ep.title.ifBlank { "第 ${ep.index} 话" },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            } else {
                Text(
                    text = "$comicTitle · ${chapters.firstOrNull()?.title.orEmpty()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(10.dp))
            }

            Text("导出打包格式", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    ComicExporter.EXPORT_CBZ to "CBZ（推荐）",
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
                    ImageDescrambler.TARGET_ORIGINAL to "保持原格式",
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

            if (selectedIds.size > 1 && exportFormat != ComicExporter.EXPORT_NONE) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("按章节分别输出独立文件（推荐）", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (exportFormat == ComicExporter.EXPORT_PDF) {
                                "PDF 多章节将自动按章独立输出，防止内存占用过高卡死"
                            } else {
                                "每章单独输出至 Downloads/JM/漫画名/，便于自由选章阅读"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = if (exportFormat == ComicExporter.EXPORT_PDF) true else perChapter,
                        enabled = exportFormat != ComicExporter.EXPORT_PDF,
                        onCheckedChange = { perChapter = it },
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Button(
                onClick = {
                    val chosen = chapters.filter { it.id in selectedIds }
                    onConfirm(chosen, exportFormat, imageFormat, quality, perChapter)
                },
                enabled = selectedIds.isNotEmpty() &&
                    (exportFormat != ComicExporter.EXPORT_NONE || imageFormat != ImageDescrambler.TARGET_ORIGINAL),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("开始转换 / 导出 (${selectedIds.size} 章)")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OfflineTagRow(
    tags: List<String>,
    onTagClick: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var longPressedTag by remember { mutableStateOf<String?>(null) }

    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(tags, key = { "offline_tag_$it" }) { tag ->
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .combinedClickable(
                        onClick = { onTagClick(tag) },
                        onLongClick = { longPressedTag = tag },
                    ),
            ) {
                Text(
                    text = "# $tag",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
    }

    val activeTag = longPressedTag
    if (activeTag != null) {
        AlertDialog(
            onDismissRequest = { longPressedTag = null },
            title = { Text("标签操作") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "可长按下方文字自由划选，或直接点击快捷复制：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        SelectionContainer {
                            Text(
                                text = activeTag,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString("+$activeTag"))
                                Toast.makeText(context, "已复制: +$activeTag", Toast.LENGTH_SHORT).show()
                                longPressedTag = null
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("复制 +标签")
                        }
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString("-$activeTag"))
                                Toast.makeText(context, "已复制: -$activeTag", Toast.LENGTH_SHORT).show()
                                longPressedTag = null
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("复制 -排除")
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    longPressedTag = null
                    onTagClick(activeTag)
                }) {
                    Text("搜索该标签")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(activeTag))
                    Toast.makeText(context, "已复制标签: $activeTag", Toast.LENGTH_SHORT).show()
                    longPressedTag = null
                }) {
                    Text("复制标签")
                }
            },
        )
    }
}
