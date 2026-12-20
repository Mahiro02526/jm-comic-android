package com.carya.jm.ui.reader

import android.app.Application
import android.graphics.BitmapFactory
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.download.DownloadManager
import com.carya.jm.data.model.Episode
import com.carya.jm.data.model.PhotoImageInfo
import com.carya.jm.data.model.PhotoInfo
import com.carya.jm.data.model.parseComicDetail
import com.carya.jm.data.model.parseDownloadedImage
import com.carya.jm.data.model.parsePhotoInfo
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Fallback aspect ratio (width / height) for typical manga pages. */
private const val DEFAULT_ASPECT_RATIO = 2f / 3f

/** Number of images to fetch concurrently via HTTP/2 per batch. */
private const val BATCH_SIZE = 4

/** How far ahead of current position to prefetch. */
private const val PREFETCH_AHEAD = 10

/** How far behind current position to backfill. */
private const val PREFETCH_BEHIND = 2

/** 解扰并发数：平衡解码速度与内存峰值。 */
private const val DESCRAMBLE_WORKERS = 2

/** 阅读第 N 章时，异步预加载第 N+1 章的前几张图片。 */
private const val PRELOAD_NEXT_CHAPTER_IMAGES = 6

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
)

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

    private var defaultAspectRatio: Float = DEFAULT_ASPECT_RATIO
    private var currentVisibleIndex: Int = 0
    private var currentPhotoImages: List<PhotoImageInfo> = emptyList()
    private var pendingIndices: List<Int> = emptyList()
    private var lastSavedChapterId: String = ""
    private var lastSavedPageIndex: Int = -1

    private val _state = MutableStateFlow(
        ReaderUiState(
            isLoading = false,
            currentEpisodeId = photoId,
            episodes = episodes ?: emptyList(),
        )
    )
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    private var downloadJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private val descrambleDispatcher = Dispatchers.IO.limitedParallelism(DESCRAMBLE_WORKERS)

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

    /** Update visible index for download prioritization and reading progress persistence (skipped in incognito). */
    fun updateVisibleIndex(index: Int) {
        val total = _state.value.images.size
        val clamped = if (total > 0) index.coerceIn(0, total - 1) else index.coerceAtLeast(0)
        if (clamped != currentVisibleIndex) {
            currentVisibleIndex = clamped
            reprioritizeIfNeeded()
        }
        if (AppSettings.incognitoMode) return

        val chapterId = _state.value.currentEpisodeId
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

    /** Retry downloading and descrambling a single failed page asynchronously. */
    fun retryImage(index: Int) {
        val currentChapterId = _state.value.currentEpisodeId
        if (currentChapterId.isBlank() || index < 0) return
        updateImageState(index, ReaderImageState.Loading(index, defaultAspectRatio))
        viewModelScope.launch {
            fetchAndDecodeSinglePage(currentChapterId, index, forceRedownload = true)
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

    /** Load (or switch to) a chapter by photo id. */
    fun loadChapter(
        newPhotoId: String,
        resumeSavedPage: Boolean = false,
        overrideInitialPage: Int? = null,
    ) {
        downloadJob?.cancel()
        val savedPage = overrideInitialPage ?: if (resumeSavedPage) {
            val saved = CacheManager.get().getReadingProgress(albumId)
            if (saved != null && saved.chapterId == newPhotoId) saved.pageIndex else 0
        } else {
            0
        }
        currentVisibleIndex = savedPage

        // 1. 优先检查离线下载（包括本地导入的 CBZ/ZIP/PDF 漫画）
        if (tryLoadOffline(newPhotoId, savedPage)) return

        // 2. 检查本地缓存 — 命中则直接展示，后台静默刷新
        val cachedJson = CacheManager.get().getCachedPhotoInfo(newPhotoId)
        if (cachedJson != null) {
            try {
                val cachedInfo = parsePhotoInfo(JSONObject(cachedJson))
                if (cachedInfo != null && cachedInfo.images.isNotEmpty()) {
                    applyPhotoInfo(newPhotoId, cachedInfo, initialPage = savedPage, bumpNonce = true)
                    refreshPhotoInfo(newPhotoId)
                    return
                }
            } catch (_: Exception) {
            }
        }

        // 3. 无缓存，显示 loading 并从网络获取章节信息
        _state.value = _state.value.copy(
            isLoading = true,
            error = null,
            currentEpisodeId = newPhotoId,
            images = emptyList(),
            initialPageIndex = savedPage,
        )

        fetchPhotoInfo(newPhotoId, savedPage)
    }

    private fun tryLoadOffline(newPhotoId: String, savedPage: Int): Boolean {
        if (!DownloadManager.get().isDownloaded(albumId)) return false

        val offlineChapterDir = File(
            getApplication<Application>().filesDir,
            "offline_comics/$albumId/$newPhotoId",
        )
        if (!offlineChapterDir.exists()) return false

        val imageFiles = offlineChapterDir.listFiles()
            ?.filter { ImageDescrambler.isSupportedImageFile(it) }
            ?.sortedBy { it.name }
            ?: return false

        if (imageFiles.isEmpty()) return false

        val crop = AppSettings.readerCropMargins
        val cropDir = if (crop) decodedChapterDir("offline_${albumId}_$newPhotoId", cropped = true) else null

        val imageStates = imageFiles.mapIndexed { index, file ->
            val displayPath = if (crop && cropDir != null) {
                val croppedFile = File(cropDir, file.name)
                if (croppedFile.exists()) {
                    croppedFile.absolutePath
                } else {
                    val ok = ImageDescrambler.descramble(
                        rawPath = file.absolutePath,
                        outputPath = croppedFile.absolutePath,
                        num = 0,
                        trimWhiteMargins = true,
                    )
                    if (ok) croppedFile.absolutePath else file.absolutePath
                }
            } else {
                file.absolutePath
            }
            val ratio = readImageAspectRatio(displayPath) ?: DEFAULT_ASPECT_RATIO
            ReaderImageState.Ready(index, displayPath, ratio)
        }

        val episodeTitle = _state.value.episodes.find { it.id == newPhotoId }?.title ?: ""
        val clampedPage = savedPage.coerceIn(0, (imageStates.size - 1).coerceAtLeast(0))
        currentVisibleIndex = clampedPage
        currentPhotoImages = emptyList()

        _state.value = _state.value.copy(
            isLoading = false,
            error = null,
            images = imageStates,
            title = episodeTitle,
            currentEpisodeId = newPhotoId,
            initialPageIndex = clampedPage,
            chapterLoadNonce = _state.value.chapterLoadNonce + 1,
        )

        pendingIndices = emptyList()
        return true
    }

    private fun fetchPhotoInfo(newPhotoId: String, savedPage: Int) {
        viewModelScope.launch {
            try {
                val infoJson = withContext(Dispatchers.IO) {
                    python.getPhotoInfo(newPhotoId, cacheDir)
                }
                val info = parsePhotoInfo(infoJson)
                if (info == null) {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        error = infoJson.optString("error", "加载失败"),
                    )
                    return@launch
                }

                CacheManager.get().cachePhotoInfo(newPhotoId, infoJson.toString())
                applyPhotoInfo(newPhotoId, info, initialPage = savedPage, bumpNonce = true)
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = e.message ?: "网络错误",
                )
            }
        }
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
                    CacheManager.get().cachePhotoInfo(newPhotoId, infoJson.toString())
                    currentPhotoImages = info.images
                    applyPhotoInfo(newPhotoId, info, initialPage = currentVisibleIndex, bumpNonce = false)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun applyPhotoInfo(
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

        val decodedDir = decodedChapterDir(newPhotoId)
        val isDownloaded = DownloadManager.get().isDownloaded(albumId)
        val offlineDir = if (isDownloaded) {
            File(getApplication<Application>().filesDir, "offline_comics/$albumId/$newPhotoId")
        } else {
            null
        }

        val imageStates = info.images.map { img ->
            val decodedPath = File(decodedDir, img.filename).absolutePath
            val decodedFile = File(decodedPath)
            if (decodedFile.exists()) {
                val ratio = readImageAspectRatio(decodedPath) ?: defaultAspectRatio
                ReaderImageState.Ready(img.index, decodedPath, ratio)
            } else {
                val offlineFile = offlineDir?.let { File(it, img.filename) }
                if (offlineFile != null && offlineFile.exists()) {
                    val ratio = readImageAspectRatio(offlineFile.absolutePath) ?: defaultAspectRatio
                    ReaderImageState.Ready(img.index, offlineFile.absolutePath, ratio)
                } else {
                    ReaderImageState.Loading(img.index, defaultAspectRatio)
                }
            }
        }

        val clampedPage = initialPage.coerceIn(0, (imageStates.size - 1).coerceAtLeast(0))
        currentVisibleIndex = clampedPage

        _state.value = _state.value.copy(
            isLoading = false,
            error = null,
            images = imageStates,
            title = info.title,
            currentEpisodeId = newPhotoId,
            initialPageIndex = clampedPage,
            chapterLoadNonce = if (bumpNonce) _state.value.chapterLoadNonce + 1 else _state.value.chapterLoadNonce,
        )

        pendingIndices = info.images.filter { img ->
            val decodedExists = File(decodedDir, img.filename).exists()
            val offlineExists = offlineDir?.let { File(it, img.filename).exists() } ?: false
            !decodedExists && !offlineExists
        }.map { it.index }

        if (pendingIndices.isNotEmpty()) {
            startAsyncBatchDownloads(newPhotoId)
        }

        preloadNextChapter(newPhotoId)
    }

    /** 异步预加载下一话的前几张原图（纯 Kotlin HTTP/2 协程，不阻塞 Python GIL）。 */
    private fun preloadNextChapter(currentPhotoId: String) {
        val episodes = _state.value.episodes
        if (episodes.size < 2) return
        val idx = episodes.indexOfFirst { it.id == currentPhotoId }
        if (idx < 0) return
        val next = episodes.getOrNull(idx + 1) ?: return
        if (DownloadManager.get().isDownloaded(albumId)) return
        if (!preloadedChapters.add(next.id)) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val infoJson = python.getPhotoInfo(next.id, cacheDir)
                val info = parsePhotoInfo(infoJson) ?: return@launch
                if (info.images.isEmpty()) return@launch
                CacheManager.get().cachePhotoInfo(next.id, infoJson.toString())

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
     * 异步批量下载与解扰调度循环：
     * 每批最多 [BATCH_SIZE] 张并发通过 Kotlin OkHttp HTTP/2 拉取原图，
     * 任意单张下载完毕立即异步解扰并刷新 UI，零等待整批完成。
     */
    private fun startAsyncBatchDownloads(photoId: String) {
        downloadJob = viewModelScope.launch {
            while (pendingIndices.isNotEmpty()) {
                if (_state.value.currentEpisodeId != photoId) return@launch

                val batch = buildPriorityBatch(pendingIndices)
                if (batch.isEmpty()) break

                coroutineScope {
                    batch.forEach { pageIndex ->
                        launch(Dispatchers.IO) {
                            coroutineContext.ensureActive()
                            fetchAndDecodeSinglePage(photoId, pageIndex, forceRedownload = false)
                        }
                    }
                }

                val completedSet = batch.toSet()
                pendingIndices = pendingIndices.filter { it !in completedSet }
            }
        }
    }

    /**
     * 单页异步下载 + 解扰：
     * 1. 优先复用本地 photos_raw 缓存（切换裁切模式时 0 网络流量）；
     * 2. 优先使用 Kotlin NetworkManager.downloadImageToFile（HTTP/2 复用 + DoH + CDN 故障切换，无 GIL 锁）；
     * 3. 兜底调用 Python downloadImage（保证任何特殊场景都不断链）。
     */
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

            // Fallback to Python downloader if direct URL missing or failed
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
                val ok = ImageDescrambler.descramble(
                    rawPath = rawPath,
                    outputPath = decodedPath,
                    num = scrambleNum,
                    trimWhiteMargins = AppSettings.readerCropMargins,
                )
                val path = if (ok) decodedPath else rawPath
                val r = readImageAspectRatio(path) ?: defaultAspectRatio
                path to r
            }

            if (_state.value.currentEpisodeId == photoId) {
                updateImageState(index, ReaderImageState.Ready(index, finalPath, ratio))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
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

    private fun buildPriorityBatch(pending: List<Int>): List<Int> {
        if (pending.isEmpty()) return emptyList()

        val current = currentVisibleIndex
        val result = mutableListOf<Int>()
        val remaining = pending.toMutableList()

        for (i in current..(current + PREFETCH_AHEAD)) {
            if (i in remaining && result.size < BATCH_SIZE) {
                result.add(i)
                remaining.remove(i)
            }
        }

        for (i in maxOf(0, current - PREFETCH_BEHIND) until current) {
            if (i in remaining && result.size < BATCH_SIZE) {
                result.add(i)
                remaining.remove(i)
            }
        }

        while (result.size < BATCH_SIZE && remaining.isNotEmpty()) {
            result.add(remaining.first())
            remaining.removeAt(0)
        }

        return result
    }

    private fun reprioritizeIfNeeded() {
        if (pendingIndices.isEmpty()) return
        val photoId = _state.value.currentEpisodeId
        pendingIndices = _state.value.images
            .filterIsInstance<ReaderImageState.Loading>()
            .map { it.index }
        if (pendingIndices.isEmpty()) return
        downloadJob?.cancel()
        startAsyncBatchDownloads(photoId)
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

    private fun readImageAspectRatio(path: String): Float? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, options)
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth.toFloat() / options.outHeight.toFloat()
            } else {
                // Fallback for AVIF/HEIF where BitmapFactory bounds may return 0
                val bmp = ImageDescrambler.decodeBitmapMultiFormat(path) ?: return null
                val r = bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat()
                bmp.recycle()
                r
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun loadEpisodes() {
        if (albumId.startsWith("local_")) return
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    python.getAlbumDetail(albumId)
                }
                val detail = parseComicDetail(result)
                if (detail != null) {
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
