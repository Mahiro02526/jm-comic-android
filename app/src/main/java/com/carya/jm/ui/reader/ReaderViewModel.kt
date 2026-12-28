package com.carya.jm.ui.reader

import android.app.Application
import android.graphics.BitmapFactory
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.download.DownloadManager
import com.carya.jm.data.download.LocalArchiveReader
import com.carya.jm.data.download.NaturalOrderComparator
import com.carya.jm.data.model.Episode
import com.carya.jm.data.model.PhotoImageInfo
import com.carya.jm.data.model.PhotoInfo
import com.carya.jm.data.model.parseComicDetail
import com.carya.jm.data.model.parseDownloadedImage
import com.carya.jm.data.model.parsePhotoInfo
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Fallback aspect ratio (width / height) for typical manga pages. */
private const val DEFAULT_ASPECT_RATIO = 2f / 3f

/** Max concurrent in-flight network image fetches in the sliding reader window. */
private const val READER_MAX_CONCURRENT_DOWNLOADS = 6

/** Number of local archive/PDF pages to extract concurrently per batch. */
private const val BATCH_SIZE = 4

/** How far behind current position to backfill. */
private const val PREFETCH_BEHIND = 2

/** 解扰/裁切并发数：3 线程流水线解码，配合快速 JPEG 缓存输出，消除翻页等待。 */
private const val DESCRAMBLE_WORKERS = 3

/** 接近章尾时，异步预加载下一章的前几张图片（由 6 降为 3，省流且够首屏秒开）。 */
private const val PRELOAD_NEXT_CHAPTER_IMAGES = 3

/** State of a single page image in the reader. */
sealed class ReaderImageState {
    data class Loading(val index: Int, val aspectRatio: Float) : ReaderImageState()
    data class Ready(val index: Int, val path: String, val aspectRatio: Float) : ReaderImageState()
    data class Error(val index: Int, val message: String) : ReaderImageState()
}

data class ReaderUiState(
    val isLoading: Boolean = false,
    val images: List<ReaderImageState> = emptyList(),
    val title: String = "",
    val currentEpisodeId: String = "",
    val episodes: List<Episode> = emptyList(),
    val error: String? = null,
    val initialPageIndex: Int = 0,
    val chapterLoadNonce: Int = 0,
    val isOfflineChapter: Boolean = false,
)

/** Mihon-style lazy local page providers (never block the main thread). */
private sealed class LocalPageSource {
    data class ZipArchive(
        val archiveFile: File,
        val entries: List<String>,
        val extractDir: File,
        val cropMargins: Boolean,
        val cropDir: File,
    ) : LocalPageSource()

    data class PdfBook(
        val pdfFile: File,
        val pageCount: Int,
        val renderDir: File,
        val cropMargins: Boolean,
        val cropDir: File,
    ) : LocalPageSource()

    data class DirectoryCrop(
        val imageFiles: List<File>,
        val cropDir: File,
    ) : LocalPageSource()
}

class ReaderViewModel(
    application: Application,
    private val albumId: String,
    private val photoId: String,
    episodes: List<Episode>? = null,
) : AndroidViewModel(application) {

    private val python = PythonService()
    private val cacheDir = application.cacheDir.absolutePath

    private val stateLock = Any()
    private val preloadedChapters = mutableSetOf<String>()
    private val inFlightPages = java.util.Collections.synchronizedSet(HashSet<Int>())
    private var windowWakeup = Channel<Unit>(Channel.CONFLATED)

    private var defaultAspectRatio: Float = DEFAULT_ASPECT_RATIO
    private var currentVisibleIndex: Int = 0
    private var lastJobAnchorIndex: Int = -1
    private var currentPhotoImages: List<PhotoImageInfo> = emptyList()
    private var currentLocalSource: LocalPageSource? = null
    private var pendingIndices: List<Int> = emptyList()
    private var lastSavedChapterId: String = ""
    private var lastSavedPageIndex: Int = -1

    private val _state = MutableStateFlow(
        ReaderUiState(
            isLoading = true,
            currentEpisodeId = photoId,
            episodes = episodes ?: emptyList(),
        )
    )
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    private var chapterLoadJob: Job? = null
    private var downloadJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private val descrambleDispatcher = Dispatchers.IO.limitedParallelism(DESCRAMBLE_WORKERS)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val pdfDispatcher = Dispatchers.IO.limitedParallelism(1)

    init {
        loadChapter(photoId, resumeSavedPage = true)
        if (episodes.isNullOrEmpty()) {
            loadEpisodes()
        }
    }

    private fun decodedChapterDir(chapterId: String, cropped: Boolean = AppSettings.readerCropMargins): File {
        val sub = if (cropped) "photos_decoded_crop" else "photos_decoded"
        return File(cacheDir, "$sub/$chapterId")
    }

    /** Update visible index for prioritized lazy loading & reading progress persistence. */
    fun updateVisibleIndex(index: Int) {
        val total = _state.value.images.size
        val clamped = if (total > 0) index.coerceIn(0, total - 1) else index.coerceAtLeast(0)
        val chapterId = _state.value.currentEpisodeId
        if (clamped != currentVisibleIndex) {
            currentVisibleIndex = clamped
            reprioritizeIfNeeded()
        }
        if (currentLocalSource == null && chapterId.isNotBlank() && total > 0) {
            maybePreloadNextChapter(chapterId, clamped, total)
        }
        if (AppSettings.incognitoMode) return

        if (total > 0 && chapterId.isNotBlank() &&
            (chapterId != lastSavedChapterId || clamped != lastSavedPageIndex)
        ) {
            lastSavedChapterId = chapterId
            lastSavedPageIndex = clamped
            val chapterTitle = currentEpisodeTitle()
            viewModelScope.launch(Dispatchers.IO) {
                CacheManager.get().saveReadingProgress(
                    albumId = albumId,
                    chapterId = chapterId,
                    chapterTitle = chapterTitle,
                    pageIndex = clamped,
                    totalPages = total,
                )
            }
        }
    }

    /** Reload current chapter (e.g. after toggling auto white-margin crop). */
    fun reloadCurrentChapterPreservingPage() {
        val currentId = _state.value.currentEpisodeId
        if (currentId.isBlank()) return
        loadChapter(currentId, resumeSavedPage = false, overrideInitialPage = currentVisibleIndex)
    }

    /** Retry loading/extracting/rendering a single failed page asynchronously. */
    fun retryImage(index: Int) {
        val currentChapterId = _state.value.currentEpisodeId
        if (currentChapterId.isBlank() || index < 0) return
        updateImageState(index, ReaderImageState.Loading(index, defaultAspectRatio))
        viewModelScope.launch {
            val local = currentLocalSource
            if (local != null) {
                materializeSingleLocalPage(currentChapterId, local, index)
            } else {
                fetchAndDecodeSinglePage(currentChapterId, index, forceRedownload = true)
            }
        }
    }

    fun currentChapterPosition(): Int {
        val eps = _state.value.episodes
        return eps.indexOfFirst { it.id == _state.value.currentEpisodeId }
    }

    fun prevEpisode(): Episode? {
        val idx = currentChapterPosition()
        return if (idx > 0) _state.value.episodes[idx - 1] else null
    }

    fun nextEpisode(): Episode? {
        val idx = currentChapterPosition()
        val eps = _state.value.episodes
        return if (idx >= 0 && idx + 1 < eps.size) eps[idx + 1] else null
    }

    fun loadPrevChapter() {
        prevEpisode()?.let { loadChapter(it.id, resumeSavedPage = false) }
    }

    fun loadNextChapter() {
        nextEpisode()?.let { loadChapter(it.id, resumeSavedPage = false) }
    }

    /**
     * 异步加载指定章节（完全在 Dispatchers.IO 上执行磁盘扫描、清单读取与首图尺寸探测，
     * 绝不阻塞主线程，彻底解决打开离线/本地章节卡死的问题）。
     */
    fun loadChapter(
        newPhotoId: String,
        resumeSavedPage: Boolean = false,
        overrideInitialPage: Int? = null,
    ) {
        chapterLoadJob?.cancel()
        downloadJob?.cancel()
        currentLocalSource = null
        pendingIndices = emptyList()
        inFlightPages.clear()

        _state.value = _state.value.copy(
            isLoading = true,
            error = null,
            currentEpisodeId = newPhotoId,
            images = emptyList(),
            isOfflineChapter = false,
        )

        chapterLoadJob = viewModelScope.launch {
            try {
                val savedPage = overrideInitialPage ?: withContext(Dispatchers.IO) {
                    if (resumeSavedPage) {
                        val saved = CacheManager.get().getReadingProgress(albumId)
                        if (saved != null && saved.chapterId == newPhotoId) saved.pageIndex else 0
                    } else {
                        0
                    }
                }
                currentVisibleIndex = savedPage

                // 1. 优先在 IO 线程检查离线章节（支持图片目录 / 懒加载 CBZ / 懒加载 PDF）
                val loadedOffline = tryLoadOfflineAsync(newPhotoId, savedPage)
                if (loadedOffline) return@launch

                // 2. 在 IO 线程检查在线章节元数据缓存（24h 内新鲜缓存免重复请求 API）
                val cachedPair = withContext(Dispatchers.IO) {
                    CacheManager.get().getCachedPhotoInfoWithFreshness(newPhotoId)
                }
                if (cachedPair != null) {
                    val (cachedJson, isFresh) = cachedPair
                    val cachedInfo = try {
                        parsePhotoInfo(JSONObject(cachedJson))
                    } catch (_: Exception) {
                        null
                    }
                    if (cachedInfo != null && cachedInfo.images.isNotEmpty()) {
                        applyPhotoInfoAsync(newPhotoId, cachedInfo, initialPage = savedPage, bumpNonce = true)
                        if (!isFresh) {
                            refreshPhotoInfo(newPhotoId)
                        }
                        return@launch
                    }
                }

                // 3. 网络拉取章节元数据
                fetchPhotoInfo(newPhotoId, savedPage)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = e.message ?: "加载章节失败",
                )
            }
        }
    }

    /**
     * Mihon 风格零卡顿离线章节加载（完全运行在 Dispatchers.IO）：
     * - CBZ/ZIP 归档：只读 manifest 清单，按可视区域懒解包单页；
     * - PDF 文档：只读页数清单，按可视区域懒渲染单页；
     * - 普通图片目录：自然排序文件列表，仅探测首张图片头尺寸，瞬时展示（若开启白边裁切则异步懒裁切）。
     */
    private suspend fun tryLoadOfflineAsync(newPhotoId: String, savedPage: Int): Boolean {
        val offlineLookup = withContext(Dispatchers.IO) {
            val dir = DownloadManager.get().findOfflineChapterDir(albumId, newPhotoId)
                ?: return@withContext null
            val fallbackTitle = DownloadManager.get().getComic(albumId)?.let { comic ->
                comic.episodes.find { it.id == newPhotoId }?.title?.ifBlank { comic.title } ?: comic.title
            } ?: ""
            dir to fallbackTitle
        } ?: return false

        val (offlineChapterDir, offlineFallbackTitle) = offlineLookup
        val episodeTitle = _state.value.episodes.find { it.id == newPhotoId }?.title?.ifBlank { offlineFallbackTitle }
            ?: offlineFallbackTitle
        val crop = AppSettings.readerCropMargins

        // Case A: Lazy CBZ/ZIP Archive Chapter
        val archiveManifest = File(offlineChapterDir, DownloadManager.ARCHIVE_MANIFEST_NAME)
        if (withContext(Dispatchers.IO) { archiveManifest.isFile }) {
            val parsed = withContext(Dispatchers.IO) {
                try {
                    val json = JSONObject(archiveManifest.readText())
                    val archiveFile = File(json.optString("archive", ""))
                    val arr = json.optJSONArray("entries")
                    if (!archiveFile.isFile || arr == null || arr.length() == 0) null
                    else archiveFile to (0 until arr.length()).map { arr.getString(it) }
                } catch (_: Exception) {
                    null
                }
            } ?: return false

            val (archiveFile, entries) = parsed
            val extractDir = File(cacheDir, "local_extract/${albumId}_$newPhotoId")
            val cropDir = decodedChapterDir("local_${albumId}_$newPhotoId", cropped = true)
            val source = LocalPageSource.ZipArchive(archiveFile, entries, extractDir, crop, cropDir)
            currentLocalSource = source
            defaultAspectRatio = DEFAULT_ASPECT_RATIO

            val (states, pending) = withContext(Dispatchers.IO) {
                val list = ArrayList<ReaderImageState>(entries.size)
                val pend = ArrayList<Int>()
                entries.forEachIndexed { idx, entryName ->
                    val ext = entryName.substringAfterLast('.', "jpg").lowercase()
                    val name = String.format("%05d.%s", idx + 1, ext)
                    val target = File(if (crop) cropDir else extractDir, name)
                    if (target.isFile && target.length() > 32L) {
                        list.add(ReaderImageState.Ready(idx, target.absolutePath, readImageAspectRatioFast(target.absolutePath) ?: defaultAspectRatio))
                    } else {
                        list.add(ReaderImageState.Loading(idx, defaultAspectRatio))
                        pend.add(idx)
                    }
                }
                list to pend
            }

            val clampedPage = savedPage.coerceIn(0, (states.size - 1).coerceAtLeast(0))
            currentVisibleIndex = clampedPage
            pendingIndices = pending
            _state.value = _state.value.copy(
                isLoading = false,
                error = null,
                images = states,
                title = episodeTitle,
                currentEpisodeId = newPhotoId,
                initialPageIndex = clampedPage,
                chapterLoadNonce = _state.value.chapterLoadNonce + 1,
                isOfflineChapter = true,
            )
            if (pendingIndices.isNotEmpty()) {
                startLocalLazyLoader(newPhotoId, source)
            }
            return true
        }

        // Case B: Lazy PDF Chapter
        val pdfManifest = File(offlineChapterDir, DownloadManager.PDF_MANIFEST_NAME)
        if (withContext(Dispatchers.IO) { pdfManifest.isFile }) {
            val parsed = withContext(Dispatchers.IO) {
                try {
                    val json = JSONObject(pdfManifest.readText())
                    val pdfFile = File(json.optString("pdf", ""))
                    val pageCount = json.optInt("page_count", 0)
                    if (!pdfFile.isFile || pageCount <= 0) null else pdfFile to pageCount
                } catch (_: Exception) {
                    null
                }
            } ?: return false

            val (pdfFile, pageCount) = parsed
            val renderDir = File(cacheDir, "local_pdf/${albumId}_$newPhotoId")
            val cropDir = decodedChapterDir("localpdf_${albumId}_$newPhotoId", cropped = true)
            val source = LocalPageSource.PdfBook(pdfFile, pageCount, renderDir, crop, cropDir)
            currentLocalSource = source
            defaultAspectRatio = DEFAULT_ASPECT_RATIO

            val (states, pending) = withContext(Dispatchers.IO) {
                val list = ArrayList<ReaderImageState>(pageCount)
                val pend = ArrayList<Int>()
                for (idx in 0 until pageCount) {
                    val name = String.format("%05d.webp", idx + 1)
                    val target = File(if (crop) cropDir else renderDir, name)
                    if (target.isFile && target.length() > 64L) {
                        list.add(ReaderImageState.Ready(idx, target.absolutePath, readImageAspectRatioFast(target.absolutePath) ?: defaultAspectRatio))
                    } else {
                        list.add(ReaderImageState.Loading(idx, defaultAspectRatio))
                        pend.add(idx)
                    }
                }
                list to pend
            }

            val clampedPage = savedPage.coerceIn(0, (states.size - 1).coerceAtLeast(0))
            currentVisibleIndex = clampedPage
            pendingIndices = pending
            _state.value = _state.value.copy(
                isLoading = false,
                error = null,
                images = states,
                title = episodeTitle,
                currentEpisodeId = newPhotoId,
                initialPageIndex = clampedPage,
                chapterLoadNonce = _state.value.chapterLoadNonce + 1,
                isOfflineChapter = true,
            )
            if (pendingIndices.isNotEmpty()) {
                startLocalLazyLoader(newPhotoId, source)
            }
            return true
        }

        // Case C: Standard Offline Directory Chapter (Mihon DirectoryPageLoader style)
        val imageFiles = withContext(Dispatchers.IO) {
            offlineChapterDir.listFiles()
                ?.filter { ImageDescrambler.isSupportedImageFile(it) }
                ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
                ?: emptyList()
        }
        if (imageFiles.isEmpty()) return false

        // Only probe first image header on IO thread for instant chapter open!
        val firstRatio = withContext(Dispatchers.IO) {
            readImageAspectRatioFast(imageFiles.first().absolutePath) ?: DEFAULT_ASPECT_RATIO
        }
        defaultAspectRatio = firstRatio

        if (!crop) {
            // Fast path: directly bind Ready files with zero upfront full-chapter bitmap decoding!
            val imageStates = withContext(Dispatchers.IO) {
                imageFiles.mapIndexed { index, file ->
                    // Fast header-only bounds check (no pixel decode) for exact aspect ratio
                    val ratio = readImageAspectRatioBoundsOnly(file.absolutePath) ?: firstRatio
                    ReaderImageState.Ready(index, file.absolutePath, ratio)
                }
            }
            val clampedPage = savedPage.coerceIn(0, (imageStates.size - 1).coerceAtLeast(0))
            currentVisibleIndex = clampedPage
            currentPhotoImages = emptyList()
            pendingIndices = emptyList()

            _state.value = _state.value.copy(
                isLoading = false,
                error = null,
                images = imageStates,
                title = episodeTitle,
                currentEpisodeId = newPhotoId,
                initialPageIndex = clampedPage,
                chapterLoadNonce = _state.value.chapterLoadNonce + 1,
                isOfflineChapter = true,
            )
            return true
        } else {
            // Lazy async white-margin cropping (never blocks opening!)
            val cropDir = decodedChapterDir("offline_${albumId}_$newPhotoId", cropped = true)
            val source = LocalPageSource.DirectoryCrop(imageFiles, cropDir)
            currentLocalSource = source

            val (states, pending) = withContext(Dispatchers.IO) {
                val list = ArrayList<ReaderImageState>(imageFiles.size)
                val pend = ArrayList<Int>()
                imageFiles.forEachIndexed { idx, file ->
                    val croppedFile = File(cropDir, file.name)
                    if (croppedFile.isFile && croppedFile.length() > 32L) {
                        val r = readImageAspectRatioBoundsOnly(croppedFile.absolutePath) ?: firstRatio
                        list.add(ReaderImageState.Ready(idx, croppedFile.absolutePath, r))
                    } else {
                        list.add(ReaderImageState.Loading(idx, firstRatio))
                        pend.add(idx)
                    }
                }
                list to pend
            }

            val clampedPage = savedPage.coerceIn(0, (states.size - 1).coerceAtLeast(0))
            currentVisibleIndex = clampedPage
            pendingIndices = pending
            _state.value = _state.value.copy(
                isLoading = false,
                error = null,
                images = states,
                title = episodeTitle,
                currentEpisodeId = newPhotoId,
                initialPageIndex = clampedPage,
                chapterLoadNonce = _state.value.chapterLoadNonce + 1,
                isOfflineChapter = true,
            )
            if (pendingIndices.isNotEmpty()) {
                startLocalLazyLoader(newPhotoId, source)
            }
            return true
        }
    }

    private fun startLocalLazyLoader(photoId: String, source: LocalPageSource) {
        lastJobAnchorIndex = currentVisibleIndex
        downloadJob = viewModelScope.launch {
            while (pendingIndices.isNotEmpty()) {
                if (_state.value.currentEpisodeId != photoId) return@launch
                val batchSize = if (source is LocalPageSource.PdfBook) 2 else BATCH_SIZE
                val batch = buildWindowBatch(pendingIndices, batchSize, restrictToWindow = true)
                if (batch.isEmpty()) break
                lastJobAnchorIndex = currentVisibleIndex

                coroutineScope {
                    batch.forEach { pageIndex ->
                        launch(if (source is LocalPageSource.PdfBook) pdfDispatcher else descrambleDispatcher) {
                            coroutineContext.ensureActive()
                            materializeSingleLocalPage(photoId, source, pageIndex)
                        }
                    }
                }

                val done = batch.toSet()
                pendingIndices = pendingIndices.filter { it !in done }
            }
        }
    }

    private suspend fun materializeSingleLocalPage(
        photoId: String,
        source: LocalPageSource,
        index: Int,
    ) {
        try {
            if (_state.value.currentEpisodeId != photoId) return
            when (source) {
                is LocalPageSource.ZipArchive -> {
                    val entry = source.entries.getOrNull(index) ?: return
                    val ext = entry.substringAfterLast('.', "jpg").lowercase()
                    val name = String.format("%05d.%s", index + 1, ext)
                    val extracted = File(source.extractDir, name)
                    val ok = withContext(Dispatchers.IO) {
                        LocalArchiveReader.extractZipEntry(source.archiveFile, entry, extracted)
                    }
                    if (!ok || !extracted.exists()) {
                        updateImageState(index, ReaderImageState.Error(index, "解压页面失败，点击重试"))
                        return
                    }
                    val finalPath = if (source.cropMargins) {
                        val cropped = File(source.cropDir, name)
                        val cropOk = withContext(descrambleDispatcher) {
                            ImageDescrambler.descramble(extracted.absolutePath, cropped.absolutePath, 0, trimWhiteMargins = true)
                        }
                        if (cropOk && cropped.exists()) cropped.absolutePath else extracted.absolutePath
                    } else {
                        extracted.absolutePath
                    }
                    val ratio = withContext(Dispatchers.IO) {
                        readImageAspectRatioFast(finalPath) ?: defaultAspectRatio
                    }
                    if (_state.value.currentEpisodeId == photoId) {
                        updateImageState(index, ReaderImageState.Ready(index, finalPath, ratio))
                    }
                }

                is LocalPageSource.PdfBook -> {
                    val name = String.format("%05d.webp", index + 1)
                    val rendered = File(source.renderDir, name)
                    val ok = withContext(pdfDispatcher) {
                        LocalArchiveReader.renderPdfPage(source.pdfFile, index, rendered)
                    }
                    if (!ok || !rendered.exists()) {
                        updateImageState(index, ReaderImageState.Error(index, "渲染 PDF 页面失败，点击重试"))
                        return
                    }
                    val finalPath = if (source.cropMargins) {
                        val cropped = File(source.cropDir, name)
                        val cropOk = withContext(descrambleDispatcher) {
                            ImageDescrambler.descramble(rendered.absolutePath, cropped.absolutePath, 0, trimWhiteMargins = true)
                        }
                        if (cropOk && cropped.exists()) cropped.absolutePath else rendered.absolutePath
                    } else {
                        rendered.absolutePath
                    }
                    val ratio = withContext(Dispatchers.IO) {
                        readImageAspectRatioFast(finalPath) ?: defaultAspectRatio
                    }
                    if (_state.value.currentEpisodeId == photoId) {
                        updateImageState(index, ReaderImageState.Ready(index, finalPath, ratio))
                    }
                }

                is LocalPageSource.DirectoryCrop -> {
                    val file = source.imageFiles.getOrNull(index) ?: return
                    val cropped = File(source.cropDir, file.name)
                    val finalPath = withContext(descrambleDispatcher) {
                        if (cropped.isFile && cropped.length() > 32L) {
                            cropped.absolutePath
                        } else {
                            val ok = ImageDescrambler.descramble(file.absolutePath, cropped.absolutePath, 0, trimWhiteMargins = true)
                            if (ok && cropped.exists()) cropped.absolutePath else file.absolutePath
                        }
                    }
                    val ratio = withContext(Dispatchers.IO) {
                        readImageAspectRatioFast(finalPath) ?: defaultAspectRatio
                    }
                    if (_state.value.currentEpisodeId == photoId) {
                        updateImageState(index, ReaderImageState.Ready(index, finalPath, ratio))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_state.value.currentEpisodeId == photoId) {
                updateImageState(index, ReaderImageState.Error(index, e.message ?: "加载失败，点击重试"))
            }
        }
    }

    private suspend fun fetchPhotoInfo(newPhotoId: String, savedPage: Int) {
        val infoJson = withContext(Dispatchers.IO) {
            python.getPhotoInfo(newPhotoId, cacheDir)
        }
        val info = parsePhotoInfo(infoJson)
        if (info == null) {
            _state.value = _state.value.copy(
                isLoading = false,
                error = infoJson.optString("error", "加载失败"),
            )
            return
        }

        withContext(Dispatchers.IO) {
            CacheManager.get().cachePhotoInfo(newPhotoId, infoJson.toString())
        }
        applyPhotoInfoAsync(newPhotoId, info, initialPage = savedPage, bumpNonce = true)
    }

    private fun refreshPhotoInfo(newPhotoId: String) {
        viewModelScope.launch {
            try {
                val infoJson = withContext(Dispatchers.IO) {
                    python.getPhotoInfo(newPhotoId, cacheDir)
                }
                if (_state.value.currentEpisodeId != newPhotoId) return@launch

                val info = parsePhotoInfo(infoJson)
                if (info != null) {
                    withContext(Dispatchers.IO) {
                        CacheManager.get().cachePhotoInfo(newPhotoId, infoJson.toString())
                    }
                    currentPhotoImages = info.images
                    applyPhotoInfoAsync(newPhotoId, info, initialPage = currentVisibleIndex, bumpNonce = false)
                }
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun applyPhotoInfoAsync(
        newPhotoId: String,
        info: PhotoInfo,
        initialPage: Int,
        bumpNonce: Boolean,
    ) {
        currentPhotoImages = info.images
        defaultAspectRatio = if (info.defaultWidth > 0 && info.defaultHeight > 0) {
            info.defaultWidth.toFloat() / info.defaultHeight.toFloat()
        } else {
            DEFAULT_ASPECT_RATIO
        }

        val (imageStates, pending) = withContext(Dispatchers.IO) {
            val decodedDir = decodedChapterDir(newPhotoId)
            val offlineDir = DownloadManager.get().findOfflineChapterDir(albumId, newPhotoId)

            val states = ArrayList<ReaderImageState>(info.images.size)
            val pend = ArrayList<Int>()

            for (img in info.images) {
                val decodedFile = File(decodedDir, img.filename)
                if (decodedFile.exists()) {
                    val ratio = readImageAspectRatioBoundsOnly(decodedFile.absolutePath) ?: defaultAspectRatio
                    states.add(ReaderImageState.Ready(img.index, decodedFile.absolutePath, ratio))
                } else {
                    val offlineFile = offlineDir?.let { File(it, img.filename) }
                    if (offlineFile != null && offlineFile.exists()) {
                        val ratio = readImageAspectRatioBoundsOnly(offlineFile.absolutePath) ?: defaultAspectRatio
                        states.add(ReaderImageState.Ready(img.index, offlineFile.absolutePath, ratio))
                    } else {
                        states.add(ReaderImageState.Loading(img.index, defaultAspectRatio))
                        pend.add(img.index)
                    }
                }
            }
            states to pend
        }

        val clampedPage = initialPage.coerceIn(0, (imageStates.size - 1).coerceAtLeast(0))
        currentVisibleIndex = clampedPage
        pendingIndices = pending

        _state.value = _state.value.copy(
            isLoading = false,
            error = null,
            images = imageStates,
            title = info.title,
            currentEpisodeId = newPhotoId,
            initialPageIndex = clampedPage,
            chapterLoadNonce = if (bumpNonce) _state.value.chapterLoadNonce + 1 else _state.value.chapterLoadNonce,
            isOfflineChapter = false,
        )

        if (pendingIndices.isNotEmpty()) {
            startAsyncBatchDownloads(newPhotoId)
        }

        maybePreloadNextChapter(newPhotoId, clampedPage, imageStates.size)
    }

    /** 仅当读者阅读至本章 70%（或距章尾 ≤ 5 页）且未开启省流时，才触发下一章预加载。 */
    private fun maybePreloadNextChapter(currentPhotoId: String, visibleIndex: Int, totalPages: Int) {
        if (totalPages <= 1) return
        if (NetworkManager.isDataSaverActive(getApplication())) return
        val nearEnd = visibleIndex >= (totalPages * 0.7f).toInt() ||
            (totalPages > 5 && totalPages - 1 - visibleIndex <= 5)
        if (nearEnd) {
            preloadNextChapter(currentPhotoId)
        }
    }

    private fun preloadNextChapter(currentPhotoId: String) {
        val episodes = _state.value.episodes
        if (episodes.size < 2) return
        val idx = episodes.indexOfFirst { it.id == currentPhotoId }
        if (idx < 0) return
        val next = episodes.getOrNull(idx + 1) ?: return
        if (!preloadedChapters.add(next.id)) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Skip network preload entirely if the next chapter is already downloaded locally
                if (DownloadManager.get().isChapterDownloaded(albumId, next.id)) return@launch

                val cachedPair = CacheManager.get().getCachedPhotoInfoWithFreshness(next.id)
                val info = if (cachedPair != null && cachedPair.second) {
                    parsePhotoInfo(JSONObject(cachedPair.first))
                } else {
                    val infoJson = python.getPhotoInfo(next.id, cacheDir)
                    val parsed = parsePhotoInfo(infoJson)
                    if (parsed != null && parsed.images.isNotEmpty()) {
                        CacheManager.get().cachePhotoInfo(next.id, infoJson.toString())
                    }
                    parsed
                } ?: return@launch
                if (info.images.isEmpty()) return@launch

                val rawDir = File(cacheDir, "photos_raw/${next.id}").also { it.mkdirs() }
                val firstN = info.images.take(PRELOAD_NEXT_CHAPTER_IMAGES)
                coroutineScope {
                    firstN.forEach { img ->
                        if (img.url.isNotBlank()) {
                            launch(Dispatchers.IO) {
                                val target = File(rawDir, img.filename)
                                if (!target.exists()) {
                                    NetworkManager.downloadImageToFile(img.url, target)
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 持续流水线滑动窗口下载器（消除 4 页同步屏障队头阻塞）：
     * 最多 6 张图并行通过 HTTP/2 多路复用拉取；任意 1 张下完立即补位窗口内下一张，
     * 滚动进入新页时通过 conflated channel 即时唤醒，离开窗口范围自动停止。
     */
    private fun startAsyncBatchDownloads(photoId: String) {
        lastJobAnchorIndex = currentVisibleIndex
        windowWakeup = Channel(Channel.CONFLATED)
        val wakeup = windowWakeup
        downloadJob = viewModelScope.launch {
            val semaphore = Semaphore(READER_MAX_CONCURRENT_DOWNLOADS)
            coroutineScope {
                while (true) {
                    if (_state.value.currentEpisodeId != photoId) break
                    val nextPage = pickNextWindowPage()
                    if (nextPage == null) {
                        if (inFlightPages.isEmpty()) break
                        wakeup.receive()
                        continue
                    }
                    lastJobAnchorIndex = currentVisibleIndex
                    inFlightPages.add(nextPage)
                    pendingIndices = pendingIndices.filter { it != nextPage }

                    semaphore.acquire()
                    launch(Dispatchers.IO) {
                        try {
                            coroutineContext.ensureActive()
                            fetchAndDecodeSinglePage(photoId, nextPage, forceRedownload = false)
                        } finally {
                            inFlightPages.remove(nextPage)
                            semaphore.release()
                            wakeup.trySend(Unit)
                        }
                    }
                }
            }
        }
    }

    /** Pick the highest-priority pending page strictly inside `[current - behind .. current + ahead]`. */
    private fun pickNextWindowPage(): Int? {
        if (pendingIndices.isEmpty()) return null
        val (winStart, winEnd) = activeWindowBounds()
        val current = currentVisibleIndex
        val pendingSet = pendingIndices.toHashSet()

        for (i in current..winEnd) {
            if (i in pendingSet && i !in inFlightPages) return i
        }
        for (i in winStart until current) {
            if (i in pendingSet && i !in inFlightPages) return i
        }
        return null
    }

    private suspend fun fetchAndDecodeSinglePage(
        photoId: String,
        index: Int,
        forceRedownload: Boolean,
    ) {
        try {
            if (_state.value.currentEpisodeId != photoId) return
            val imgInfo = currentPhotoImages.find { it.index == index }
            val rawDir = File(cacheDir, "photos_raw/$photoId").also { it.mkdirs() }
            val decodedDir = decodedChapterDir(photoId)

            var rawPath: String? = null
            var filename = imgInfo?.filename.orEmpty()
            var scrambleNum = imgInfo?.scrambleNum ?: 0

            if (imgInfo != null && filename.isNotBlank()) {
                val rawFile = File(rawDir, filename)
                if (forceRedownload && rawFile.exists()) {
                    rawFile.delete()
                }
                if (rawFile.exists() && rawFile.length() > 64L) {
                    rawPath = rawFile.absolutePath
                } else if (imgInfo.url.isNotBlank()) {
                    val ok = NetworkManager.downloadImageToFile(imgInfo.url, rawFile)
                    if (ok && rawFile.exists()) {
                        rawPath = rawFile.absolutePath
                    }
                }
            }

            if (rawPath == null) {
                val res = withContext(Dispatchers.IO) {
                    python.downloadImage(photoId, index, cacheDir)
                }
                if (_state.value.currentEpisodeId != photoId) return
                val downloaded = parseDownloadedImage(res)
                if (downloaded == null) {
                    updateImageState(
                        index,
                        ReaderImageState.Error(index, res.optString("error", "下载失败，点击重试")),
                    )
                    return
                }
                rawPath = downloaded.path
                filename = downloaded.filename
                scrambleNum = imgInfo?.scrambleNum ?: downloaded.scrambleNum
            }

            if (_state.value.currentEpisodeId != photoId) return

            val decodedPath = File(decodedDir, filename).absolutePath
            val (finalPath, ratio) = withContext(descrambleDispatcher) {
                coroutineContext.ensureActive()
                // 在线阅读临时缓存使用快速 JPEG(88) 写出（比软件 WebP 编码快 5~7 倍，且仅用于临时 decoded 缓存）
                val cacheTargetFmt = if (scrambleNum > 0 || AppSettings.readerCropMargins) {
                    ImageDescrambler.TARGET_JPG
                } else {
                    ImageDescrambler.TARGET_ORIGINAL
                }
                val ok = ImageDescrambler.descramble(
                    rawPath = rawPath,
                    outputPath = decodedPath,
                    num = scrambleNum,
                    targetFormat = cacheTargetFmt,
                    quality = 88,
                    trimWhiteMargins = AppSettings.readerCropMargins,
                )
                val path = if (ok) decodedPath else rawPath
                val r = readImageAspectRatioFast(path) ?: defaultAspectRatio
                path to r
            }

            if (_state.value.currentEpisodeId == photoId) {
                updateImageState(index, ReaderImageState.Ready(index, finalPath, ratio))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_state.value.currentEpisodeId == photoId) {
                updateImageState(
                    index,
                    ReaderImageState.Error(index, e.message ?: "加载失败，点击重试"),
                )
            }
        }
    }

    private fun activeWindowBounds(): Pair<Int, Int> {
        val app = getApplication<Application>()
        val ahead = NetworkManager.effectivePrefetchAhead(app)
        val behind = if (NetworkManager.isDataSaverActive(app)) 1 else PREFETCH_BEHIND
        val cur = currentVisibleIndex
        return maxOf(0, cur - behind) to (cur + ahead)
    }

    /**
     * 滑动窗口批次构建器：
     * 仅抓取当前可视页 `[current - behind, current + ahead]` 窗口内未就绪的页面，
     * 绝不把整章几十/上百页全部拉完，避免用户中途退出时浪费大量流量与配额。
     */
    private fun buildWindowBatch(
        pending: List<Int>,
        maxSize: Int,
        restrictToWindow: Boolean,
    ): List<Int> {
        if (pending.isEmpty()) return emptyList()

        val (winStart, winEnd) = activeWindowBounds()
        val current = currentVisibleIndex
        val result = mutableListOf<Int>()
        val pendingSet = pending.toHashSet()

        for (i in current..winEnd) {
            if (i in pendingSet && result.size < maxSize) {
                result.add(i)
                pendingSet.remove(i)
            }
        }

        for (i in winStart until current) {
            if (i in pendingSet && result.size < maxSize) {
                result.add(i)
                pendingSet.remove(i)
            }
        }

        if (!restrictToWindow && result.size < maxSize) {
            for (i in pending) {
                if (i in pendingSet && result.size < maxSize) {
                    result.add(i)
                    pendingSet.remove(i)
                }
            }
        }

        return result
    }

    private fun reprioritizeIfNeeded() {
        val photoId = _state.value.currentEpisodeId
        if (photoId.isBlank()) return
        val (winStart, winEnd) = activeWindowBounds()
        val loadingIndices = _state.value.images
            .filterIsInstance<ReaderImageState.Loading>()
            .map { it.index }
            .filter { it !in inFlightPages }
        pendingIndices = loadingIndices
        if (loadingIndices.isEmpty()) return

        val hasLoadingInWindow = loadingIndices.any { it in winStart..winEnd }
        if (!hasLoadingInWindow) return

        val isRunning = downloadJob?.isActive == true
        val windowAhead = (winEnd - currentVisibleIndex).coerceAtLeast(2)
        val jumpedFar = lastJobAnchorIndex >= 0 &&
            kotlin.math.abs(currentVisibleIndex - lastJobAnchorIndex) > maxOf(4, windowAhead)

        // 仅在窗口休眠或大幅拖动进度条跳转时重启任务；正在运行时直接唤醒流水线补位新进入窗口的页
        if (!isRunning || jumpedFar) {
            if (jumpedFar) {
                downloadJob?.cancel()
                inFlightPages.clear()
            }
            val local = currentLocalSource
            if (local != null) {
                startLocalLazyLoader(photoId, local)
            } else {
                startAsyncBatchDownloads(photoId)
            }
        } else {
            windowWakeup.trySend(Unit)
        }
    }

    private fun updateImageState(index: Int, newState: ReaderImageState) {
        synchronized(stateLock) {
            val current = _state.value.images.toMutableList()
            if (index in current.indices) {
                current[index] = newState
                _state.value = _state.value.copy(images = current)
            }
        }
    }

    /** Header-only bounds check (zero pixel allocation, < 0.2ms per file). */
    private fun readImageAspectRatioBoundsOnly(path: String): Float? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, options)
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth.toFloat() / options.outHeight.toFloat()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readImageAspectRatioFast(path: String): Float? {
        readImageAspectRatioBoundsOnly(path)?.let { return it }
        return try {
            val bmp = ImageDescrambler.decodeBitmapMultiFormat(path) ?: return null
            val r = bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat()
            bmp.recycle()
            r
        } catch (_: Exception) {
            null
        }
    }

    private fun loadEpisodes() {
        viewModelScope.launch {
            // 1. Local-first: check cached full album detail & offline downloads before touching network
            val localEpisodes = withContext(Dispatchers.IO) {
                val cachedEps = CacheManager.get().getCachedAlbumDetail(albumId)?.episodes.orEmpty()
                val offlineEps = DownloadManager.get().getComic(albumId)?.episodes.orEmpty()
                when {
                    cachedEps.size >= offlineEps.size && cachedEps.isNotEmpty() -> cachedEps
                    offlineEps.isNotEmpty() -> offlineEps
                    else -> emptyList()
                }
            }
            if (localEpisodes.isNotEmpty()) {
                _state.value = _state.value.copy(episodes = localEpisodes)
                return@launch
            }
            if (albumId.startsWith("local_")) return@launch

            // 2. Fallback to online API only when neither DownloadManager nor CacheManager has episodes
            try {
                val result = withContext(Dispatchers.IO) {
                    python.getAlbumDetail(albumId)
                }
                val detail = parseComicDetail(result)
                if (detail != null) {
                    withContext(Dispatchers.IO) {
                        CacheManager.get().cacheAlbumDetail(detail)
                    }
                    _state.value = _state.value.copy(episodes = detail.episodes)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun currentEpisodeTitle(): String {
        val ep = _state.value.episodes.find { it.id == _state.value.currentEpisodeId }
        return when {
            ep != null && ep.title.isNotBlank() -> ep.title
            _state.value.title.isNotBlank() -> _state.value.title
            else -> "阅读"
        }
    }

    companion object {
        fun factory(
            application: Application,
            albumId: String,
            photoId: String,
            episodes: List<Episode>? = null,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ReaderViewModel(application, albumId, photoId, episodes) as T
            }
        }
    }
}
