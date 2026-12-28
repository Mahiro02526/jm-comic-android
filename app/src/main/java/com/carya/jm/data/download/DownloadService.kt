package com.carya.jm.data.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.model.Episode
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.ui.reader.ImageDescrambler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/**
 * 前台下载服务：支持多本漫画并发下载、按选中章节下载、图片格式转换（原始/WebP/JPG/PNG）
 * 以及导出为 CBZ / ZIP / PDF。
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private val progressMap = ConcurrentHashMap<String, DownloadProgress>()
    private val progressLock = Any()
    private val runningCount = AtomicInteger(0)
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                val albumId = intent.getStringExtra(EXTRA_ALBUM_ID)
                if (albumId != null) {
                    cancelAlbum(albumId)
                } else {
                    jobs.keys.toList().forEach { cancelAlbum(it) }
                }
                maybeStopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val albumId = intent?.getStringExtra(EXTRA_ALBUM_ID) ?: run {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "漫画下载"
                val author = intent.getStringExtra(EXTRA_AUTHOR) ?: ""
                val coverUrl = intent.getStringExtra(EXTRA_COVER_URL) ?: ""
                val episodesJson = intent.getStringExtra(EXTRA_EPISODES) ?: "[]"
                val exportFormat = intent.getStringExtra(EXTRA_EXPORT_FORMAT)
                    ?: AppSettings.defaultDownloadExportFormat
                val imageFormat = intent.getStringExtra(EXTRA_IMAGE_FORMAT)
                    ?: AppSettings.defaultDownloadImageFormat
                val imageQuality = intent.getIntExtra(EXTRA_IMAGE_QUALITY, AppSettings.downloadImageQuality)
                val exportPerChapter = intent.getBooleanExtra(EXTRA_EXPORT_PER_CHAPTER, AppSettings.exportPerChapter)
                val description = intent.getStringExtra(EXTRA_DESCRIPTION) ?: ""
                val tagsJson = intent.getStringExtra(EXTRA_TAGS) ?: "[]"
                val pubDate = intent.getStringExtra(EXTRA_PUB_DATE) ?: ""
                val updateDate = intent.getStringExtra(EXTRA_UPDATE_DATE) ?: ""
                val likes = intent.getStringExtra(EXTRA_LIKES) ?: ""
                val views = intent.getStringExtra(EXTRA_VIEWS) ?: ""

                if (jobs.containsKey(albumId)) return START_NOT_STICKY

                if (progressMap.isEmpty()) {
                    startForegroundCompat()
                }

                jobs[albumId] = scope.launch {
                    try {
                        if (AppSettings.downloadWifiOnly && !NetworkManager.isOnWifi(applicationContext)) {
                            throw IllegalStateException("已开启仅 Wi-Fi 下载，请连接 Wi-Fi 后重试")
                        }

                        // 尊重并发上限配置（排队等待空闲槽位）
                        while (true) {
                            val current = runningCount.get()
                            if (current < AppSettings.downloadMaxConcurrent) {
                                if (runningCount.compareAndSet(current, current + 1)) break
                            }
                            updateProgress(
                                albumId,
                                DownloadProgress(
                                    albumId = albumId,
                                    title = title,
                                    coverUrl = coverUrl,
                                    isDownloading = true,
                                    chapterTitle = "排队等待下载槽位…",
                                ),
                            )
                            delay(500)
                        }
                        try {
                            downloadSelectedChapters(
                                albumId = albumId,
                                title = title,
                                author = author,
                                coverUrl = coverUrl,
                                episodesJson = episodesJson,
                                exportFormat = exportFormat,
                                imageFormat = imageFormat,
                                imageQuality = imageQuality,
                                exportPerChapter = exportPerChapter,
                                description = description,
                                tagsJson = tagsJson,
                                pubDate = pubDate,
                                updateDate = updateDate,
                                likes = likes,
                                views = views,
                            )
                        } finally {
                            runningCount.decrementAndGet()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        updateProgress(
                            albumId,
                            DownloadProgress(
                                albumId = albumId,
                                title = title,
                                coverUrl = coverUrl,
                                isDownloading = false,
                                error = e.message ?: "下载失败",
                            ),
                        )
                        notificationManager.cancel(notificationId(albumId))
                        scheduleFinish(albumId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun cancelAlbum(albumId: String) {
        jobs.remove(albumId)?.cancel()
        synchronized(progressLock) {
            progressMap.remove(albumId)
            publishMap()
        }
        notificationManager.cancel(notificationId(albumId))
    }

    private fun maybeStopSelf() {
        if (jobs.isEmpty() && progressMap.values.none { it.isDownloading }) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            updateSummaryNotification()
        }
    }

    private fun scheduleFinish(albumId: String) {
        scope.launch {
            delay(FINISH_RETAIN_MS)
            synchronized(progressLock) {
                progressMap.remove(albumId)
                publishMap()
            }
            notificationManager.cancel(notificationId(albumId))
            jobs.remove(albumId)
            maybeStopSelf()
        }
    }

    private fun updateProgress(albumId: String, progress: DownloadProgress) {
        if (albumId.isBlank()) return
        synchronized(progressLock) {
            progressMap[albumId] = progress
            publishMap()
        }
    }

    /** Atomically transforms [DownloadProgress] under [progressLock] so concurrent pollers/workers never clobber fields. */
    private fun mutateProgress(
        albumId: String,
        transform: (DownloadProgress) -> DownloadProgress,
    ): DownloadProgress {
        if (albumId.isBlank()) return DownloadProgress()
        synchronized(progressLock) {
            val prev = progressMap[albumId] ?: DownloadProgress(albumId = albumId)
            val next = transform(prev)
            progressMap[albumId] = next
            publishMap()
            return next
        }
    }

    private fun publishMap() {
        _activeDownloads.value = progressMap.toMap()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun downloadSelectedChapters(
        albumId: String,
        title: String,
        author: String,
        coverUrl: String,
        episodesJson: String,
        exportFormat: String,
        imageFormat: String,
        imageQuality: Int,
        exportPerChapter: Boolean,
        description: String = "",
        tagsJson: String = "[]",
        pubDate: String = "",
        updateDate: String = "",
        likes: String = "",
        views: String = "",
    ) {
        val episodes = parseEpisodes(JSONArray(episodesJson))
        if (episodes.isEmpty()) {
            updateProgress(albumId, DownloadProgress(albumId = albumId, error = "没有可下载的章节"))
            return
        }

        val python = PythonService()
        val offlineDir = DownloadManager.get().getOfflineDir(albumId)
        offlineDir.mkdirs()

        val safeAlbumId = albumId.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
            .ifEmpty { throw IllegalArgumentException("Invalid albumId") }

        val progressFile = File(cacheDir, "download_progress_$safeAlbumId.json")
        val descrambleFile = File(cacheDir, "download_descramble_$safeAlbumId.json")
        progressFile.delete()
        descrambleFile.delete()

        updateProgress(
            albumId,
            DownloadProgress(
                albumId = albumId,
                title = title,
                coverUrl = coverUrl,
                isDownloading = true,
                totalChapters = episodes.size,
            ),
        )
        updateAlbumNotification(albumId, title, 0, episodes.size, 0, 0, 0)
        updateSummaryNotification()

        val workerPool = Dispatchers.IO.limitedParallelism(
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        )
        val processedPaths = ConcurrentHashMap.newKeySet<String>()
        val processedCount = AtomicInteger(0)

        val selectedPhotoIds = episodes.map { it.id }

        val download = scope.async(Dispatchers.IO) {
            python.downloadChaptersApi(
                albumId = albumId,
                photoIds = selectedPhotoIds,
                outputDir = offlineDir.absolutePath,
                progressFile = progressFile.absolutePath,
                descrambleFile = descrambleFile.absolutePath,
            )
        }
        val poller = scope.launch {
            while (isActive) {
                val p = readProgress(progressFile)
                if (p != null) {
                    val cur = mutateProgress(albumId) { prev ->
                        val totalImgs = maxOf(prev.totalImages, p.totalImages)
                        val monoDownloaded = maxOf(prev.downloadedImages, p.downloadedImages)
                            .let { if (totalImgs > 0) it.coerceAtMost(totalImgs) else it }
                        val totalChaps = p.totalChapters.takeIf { it > 0 } ?: prev.totalChapters
                        val monoChap = maxOf(prev.currentChapter, p.currentChapter)
                            .let { if (totalChaps > 0) it.coerceAtMost(totalChaps) else it }
                        prev.copy(
                            totalImages = totalImgs,
                            downloadedImages = monoDownloaded,
                            currentChapter = monoChap,
                            chapterTitle = p.chapterTitle.ifBlank { prev.chapterTitle },
                            totalChapters = totalChaps,
                        )
                    }
                    updateAlbumNotification(
                        albumId,
                        title,
                        cur.currentChapter.coerceAtLeast(1),
                        episodes.size,
                        cur.downloadedImages,
                        cur.processedImages,
                        cur.totalImages,
                    )
                    updateSummaryNotification()
                }
                delay(PROGRESS_POLL_MS)
            }
        }

        val worker = scope.launch {
            try {
                while (isActive) {
                    val work = collectPendingWork(
                        readDescrambleMap(descrambleFile),
                        offlineDir,
                        processedPaths,
                    )
                    if (work.isNotEmpty()) {
                        processBatch(albumId, work, imageFormat, imageQuality, workerPool, processedPaths, processedCount)
                    } else if (download.isCompleted) {
                        break
                    } else {
                        delay(PROGRESS_POLL_MS)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        val result = try {
            download.await()
        } catch (e: Throwable) {
            worker.cancel()
            throw e
        } finally {
            poller.cancel()
        }

        worker.join()
        val descrambleMap = readDescrambleMap(descrambleFile)
        val totalImages = descrambleMap.values.sumOf { it.files.size }
        if (totalImages == 0) {
            throw Exception("下载完成但未找到图片文件，请检查网络或登录状态")
        }
        mutateProgress(albumId) { prev ->
            prev.copy(
                chapterTitle = "正在处理图片…",
                totalImages = totalImages,
                downloadedImages = totalImages,
                processedImages = maxOf(prev.processedImages, processedCount.get()).coerceAtMost(totalImages),
                currentChapter = episodes.size,
            )
        }
        val leftover = collectPendingWork(descrambleMap, offlineDir, processedPaths)
        if (leftover.isNotEmpty()) {
            processBatch(albumId, leftover, imageFormat, imageQuality, workerPool, processedPaths, processedCount)
        }
        worker.cancel()

        if (!result.optBoolean("ok", false)) {
            throw Exception(result.optString("error", "下载失败"))
        }
        val totalProcessed = processedCount.get()
        if (totalProcessed == 0) {
            throw Exception("图片处理失败，请重试")
        }

        // Phase 3: optional format export (CBZ / ZIP / PDF / EPUB) to public Downloads/JM/
        if (exportFormat != EXPORT_NONE) {
            mutateProgress(albumId) { cur ->
                cur.copy(
                    chapterTitle = "正在导出 ${exportFormat.uppercase()}…",
                    downloadedImages = totalImages,
                    processedImages = totalProcessed.coerceAtMost(totalImages),
                )
            }
            val chapterDirs = episodes.mapNotNull { ep ->
                val d = File(offlineDir, ep.id)
                if (d.isDirectory) ep to d else null
            }
            val exportCtx = coroutineContext
            ComicExporter.exportChaptersToDownloads(
                context = applicationContext,
                title = title,
                author = author,
                chapterDirs = chapterDirs,
                exportFormat = exportFormat,
                perChapter = exportPerChapter,
                isCancelled = { !exportCtx.isActive },
                onProgress = { exp ->
                    mutateProgress(albumId) { prevExp ->
                        prevExp.copy(chapterTitle = exp.message)
                    }
                },
            )
        }

        val parsedTags = try {
            val arr = JSONArray(tagsJson)
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { t -> t.isNotEmpty() } }
        } catch (_: Exception) {
            emptyList()
        }
        val cachedDetail = try { CacheManager.get().getCachedAlbumDetail(albumId) } catch (_: Exception) { null }

        DownloadManager.get().addDownload(
            DownloadedComic(
                albumId = albumId,
                title = title,
                author = author.ifBlank { cachedDetail?.author.orEmpty() },
                coverUrl = coverUrl.ifBlank { cachedDetail?.coverUrl.orEmpty() },
                episodes = episodes,
                downloadDate = System.currentTimeMillis(),
                totalImages = totalProcessed,
                description = description.ifBlank { cachedDetail?.description.orEmpty() },
                tags = if (parsedTags.isNotEmpty()) parsedTags else (cachedDetail?.tags ?: emptyList()),
                pubDate = pubDate.ifBlank { cachedDetail?.pubDate.orEmpty() },
                updateDate = updateDate.ifBlank { cachedDetail?.updateDate.orEmpty() },
                likes = likes.ifBlank { cachedDetail?.likes.orEmpty() },
                views = views.ifBlank { cachedDetail?.views.orEmpty() },
            )
        )

        updateProgress(
            albumId,
            DownloadProgress(
                albumId = albumId,
                title = title,
                coverUrl = coverUrl,
                isDownloading = false,
                completed = true,
                totalChapters = episodes.size,
                currentChapter = episodes.size,
                totalImages = totalImages,
                downloadedImages = totalImages,
                processedImages = totalProcessed.coerceAtMost(totalImages),
            ),
        )

        showCompleteNotification(albumId, title, exportFormat)
        updateSummaryNotification()
        scheduleFinish(albumId)
    }

    // ---- Progress / descramble sidecar readers ---------------------------

    private data class ProgressSnapshot(
        val totalImages: Int,
        val downloadedImages: Int,
        val totalChapters: Int,
        val currentChapter: Int,
        val chapterTitle: String,
    )

    private data class DescrambleChapter(
        val title: String,
        val files: List<DescrambleFile>,
    )

    private data class DescrambleFile(
        val filename: String,
        val num: Int,
    )

    private data class DescrambleWork(
        val file: File,
        val num: Int,
    )

    private fun readProgress(file: File): ProgressSnapshot? {
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            ProgressSnapshot(
                totalImages = json.optInt("total_images"),
                downloadedImages = json.optInt("downloaded_images"),
                totalChapters = json.optInt("total_chapters"),
                currentChapter = json.optInt("current_chapter"),
                chapterTitle = json.optString("chapter_title"),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun readDescrambleMap(file: File): LinkedHashMap<String, DescrambleChapter> {
        val map = LinkedHashMap<String, DescrambleChapter>()
        if (!file.exists()) return map
        return try {
            val root = JSONObject(file.readText())
            val keys = root.keys()
            while (keys.hasNext()) {
                val photoId = keys.next()
                val chapter = root.getJSONObject(photoId)
                val filesArr = chapter.optJSONArray("files") ?: continue
                val files = (0 until filesArr.length()).mapNotNull { i ->
                    val f = filesArr.optJSONObject(i) ?: return@mapNotNull null
                    DescrambleFile(
                        filename = f.optString("filename"),
                        num = f.optInt("num"),
                    )
                }
                if (files.isNotEmpty()) {
                    map[photoId] = DescrambleChapter(
                        title = chapter.optString("title"),
                        files = files,
                    )
                }
            }
            map
        } catch (_: Exception) {
            map
        }
    }

    private fun collectPendingWork(
        map: LinkedHashMap<String, DescrambleChapter>,
        offlineDir: File,
        processedPaths: MutableSet<String>,
    ): List<DescrambleWork> {
        val work = ArrayList<DescrambleWork>()
        val offlineCanonical = offlineDir.canonicalFile
        val offlinePrefix = offlineCanonical.path.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        for ((photoId, chapter) in map) {
            if (photoId.contains("..") || photoId.contains('/') || photoId.contains('\\')) continue
            for (f in chapter.files) {
                if (f.filename.contains("..") || f.filename.contains('/') || f.filename.contains('\\')) continue
                val file = File(File(offlineCanonical, photoId), f.filename).canonicalFile
                if (!file.path.startsWith(offlinePrefix)) continue
                if (!file.exists()) continue
                if (!processedPaths.add(file.absolutePath)) continue
                work.add(DescrambleWork(file, f.num))
            }
        }
        return work
    }

    private suspend fun processBatch(
        albumId: String,
        work: List<DescrambleWork>,
        imageFormat: String,
        imageQuality: Int,
        pool: CoroutineDispatcher,
        processedPaths: MutableSet<String>,
        processedCount: AtomicInteger,
    ) {
        withContext(pool) {
            coroutineScope {
                work.forEach { w ->
                    launch {
                        coroutineContext.ensureActive()
                        val rawFile = w.file
                        if (rawFile.exists()) {
                            val targetName = ImageDescrambler.targetFileName(rawFile.name, imageFormat)
                            val targetFile = File(rawFile.parentFile, targetName)
                            val tmpFile = File(rawFile.parentFile, "tmp_$targetName")
                            if (ImageDescrambler.descramble(
                                    rawPath = rawFile.absolutePath,
                                    outputPath = tmpFile.absolutePath,
                                    num = w.num,
                                    targetFormat = imageFormat,
                                    quality = imageQuality,
                                )
                            ) {
                                rawFile.delete()
                                if (targetFile.exists() && targetFile != tmpFile) {
                                    targetFile.delete()
                                }
                                tmpFile.renameTo(targetFile)
                                val done = processedCount.incrementAndGet()
                                mutateProgress(albumId) { prev ->
                                    val capped = if (prev.totalImages > 0) {
                                        maxOf(prev.processedImages, done).coerceAtMost(prev.totalImages)
                                    } else {
                                        maxOf(prev.processedImages, done)
                                    }
                                    prev.copy(processedImages = capped)
                                }
                            } else {
                                tmpFile.delete()
                                processedPaths.remove(rawFile.absolutePath)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun parseEpisodes(arr: JSONArray): List<Episode> =
        (0 until arr.length()).map { i ->
            val ep = arr.getJSONObject(i)
            Episode(
                id = ep.optString("id"),
                index = ep.optString("index"),
                title = ep.optString("title"),
            )
        }

    // ---- Notifications ----------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "漫画下载",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "漫画下载进度通知" }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun notificationId(albumId: String): Int =
        NOTIFICATION_ID + (albumId.hashCode() and 0x7fffffff) % 10000 + 1

    private fun buildAlbumNotification(
        title: String,
        chapter: Int,
        totalChapters: Int,
        downloaded: Int,
        processed: Int,
        total: Int,
    ): Notification {
        val pct = if (total > 0) {
            ((downloaded.coerceIn(0, total) * 70 + processed.coerceIn(0, total) * 30) / total).coerceIn(0, 100)
        } else {
            0
        }
        val progressText = when {
            total > 0 && downloaded > 0 -> "已下载 $downloaded/$total · 已处理 $processed 张 ($pct%)"
            totalChapters > 0 && chapter > 0 -> "第 $chapter/$totalChapters 章"
            else -> "准备中…"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("正在下载: $title")
            .setContentText(progressText)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setSilent(true)
            .apply {
                if (total > 0) setProgress(100, pct, false)
                else if (totalChapters > 0) setProgress(totalChapters, chapter, false)
                else setProgress(0, 0, true)
            }
            .build()
    }

    private fun updateAlbumNotification(
        albumId: String,
        title: String,
        chapter: Int,
        totalChapters: Int,
        downloaded: Int,
        processed: Int,
        total: Int,
    ) {
        notificationManager.notify(
            notificationId(albumId),
            buildAlbumNotification(title, chapter, totalChapters, downloaded, processed, total),
        )
    }

    private fun buildSummaryNotification(): Notification {
        val active = progressMap.values.filter { it.isDownloading }
        val count = active.size
        val sumDownloaded = active.sumOf { it.downloadedImages }
        val sumTotal = active.sumOf { it.totalImages }
        val first = active.firstOrNull()
        val title = if (count > 0) "正在下载 $count 本漫画" else "漫画下载"
        val text = when {
            sumTotal > 0 -> "共 $sumDownloaded/$sumTotal 张${first?.let { " · ${it.title}" } ?: ""}"
            first != null -> first.title
            else -> "准备中…"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setSilent(true)
            .apply {
                if (sumTotal > 0) setProgress(sumTotal, sumDownloaded, false)
                else setProgress(0, 0, true)
            }
            .build()
    }

    private fun updateSummaryNotification() {
        notificationManager.notify(NOTIFICATION_ID, buildSummaryNotification())
    }

    private fun showCompleteNotification(albumId: String, title: String, exportFormat: String) {
        val text = when (exportFormat) {
            EXPORT_CBZ -> "已保存离线并按章节导出 CBZ 至 Downloads/JM"
            EXPORT_ZIP -> "已保存离线并按章节导出 ZIP 至 Downloads/JM"
            EXPORT_PDF -> "已保存离线并按章节导出 PDF 至 Downloads/JM"
            EXPORT_EPUB -> "已保存离线并按章节导出 EPUB 至 Downloads/JM"
            else -> "所选章节已保存到离线书架"
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("下载完成: $title")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(notificationId(albumId) + 10000, notification)
    }

    @Suppress("DEPRECATION")
    private fun startForegroundCompat() {
        val notification = buildSummaryNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        jobs.values.forEach { it.cancel() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val NOTIFICATION_ID = 1234
        const val CHANNEL_ID = "comic_download"
        const val ACTION_START = "com.carya.jm.START_DOWNLOAD"
        const val ACTION_CANCEL = "com.carya.jm.CANCEL_DOWNLOAD"
        const val EXTRA_ALBUM_ID = "albumId"
        const val EXTRA_TITLE = "title"
        const val EXTRA_AUTHOR = "author"
        const val EXTRA_COVER_URL = "coverUrl"
        const val EXTRA_EPISODES = "episodes"
        const val EXTRA_EXPORT_FORMAT = "exportFormat"
        const val EXTRA_IMAGE_FORMAT = "imageFormat"
        const val EXTRA_IMAGE_QUALITY = "imageQuality"
        const val EXTRA_EXPORT_PER_CHAPTER = "exportPerChapter"
        const val EXTRA_DESCRIPTION = "description"
        const val EXTRA_TAGS = "tags"
        const val EXTRA_PUB_DATE = "pubDate"
        const val EXTRA_UPDATE_DATE = "updateDate"
        const val EXTRA_LIKES = "likes"
        const val EXTRA_VIEWS = "views"

        const val EXPORT_NONE = ComicExporter.EXPORT_NONE
        const val EXPORT_CBZ = ComicExporter.EXPORT_CBZ
        const val EXPORT_ZIP = ComicExporter.EXPORT_ZIP
        const val EXPORT_PDF = ComicExporter.EXPORT_PDF
        const val EXPORT_EPUB = ComicExporter.EXPORT_EPUB

        private const val PROGRESS_POLL_MS = 400L
        private const val FINISH_RETAIN_MS = 3000L

        private val _activeDownloads = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
        val activeDownloads: StateFlow<Map<String, DownloadProgress>> = _activeDownloads.asStateFlow()

        fun startDownload(
            context: Context,
            albumId: String,
            title: String,
            author: String,
            coverUrl: String,
            episodes: List<Episode>,
            exportFormat: String = AppSettings.defaultDownloadExportFormat,
            imageFormat: String = AppSettings.defaultDownloadImageFormat,
            imageQuality: Int = AppSettings.downloadImageQuality,
            exportPerChapter: Boolean = AppSettings.exportPerChapter,
            description: String = "",
            tags: List<String> = emptyList(),
            pubDate: String = "",
            updateDate: String = "",
            likes: String = "",
            views: String = "",
        ) {
            val episodesJson = JSONArray().apply {
                episodes.forEach { ep ->
                    put(JSONObject().apply {
                        put("id", ep.id)
                        put("index", ep.index)
                        put("title", ep.title)
                    })
                }
            }.toString()
            val tagsJson = JSONArray().apply { tags.forEach { put(it) } }.toString()

            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ALBUM_ID, albumId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_AUTHOR, author)
                putExtra(EXTRA_COVER_URL, coverUrl)
                putExtra(EXTRA_EPISODES, episodesJson)
                putExtra(EXTRA_EXPORT_FORMAT, exportFormat)
                putExtra(EXTRA_IMAGE_FORMAT, imageFormat)
                putExtra(EXTRA_IMAGE_QUALITY, imageQuality)
                putExtra(EXTRA_EXPORT_PER_CHAPTER, exportPerChapter)
                putExtra(EXTRA_DESCRIPTION, description)
                putExtra(EXTRA_TAGS, tagsJson)
                putExtra(EXTRA_PUB_DATE, pubDate)
                putExtra(EXTRA_UPDATE_DATE, updateDate)
                putExtra(EXTRA_LIKES, likes)
                putExtra(EXTRA_VIEWS, views)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancelDownload(context: Context, albumId: String? = null) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                if (albumId != null) putExtra(EXTRA_ALBUM_ID, albumId)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
