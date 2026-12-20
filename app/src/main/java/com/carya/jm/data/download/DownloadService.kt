package com.carya.jm.data.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.carya.jm.data.model.Episode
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
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/**
 * 前台下载服务：支持多本漫画并发下载、按选中章节下载、图片格式转换（原始/WebP/JPG/PNG）
 * 以及导出为 CBZ / ZIP / PDF。
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private val progressMap = ConcurrentHashMap<String, DownloadProgress>()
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
                    ?: if (AppSettings.storeZipToDownloads) EXPORT_ZIP else EXPORT_NONE
                val imageFormat = intent.getStringExtra(EXTRA_IMAGE_FORMAT)
                    ?: ImageDescrambler.TARGET_ORIGINAL

                if (jobs.containsKey(albumId)) return START_NOT_STICKY

                if (progressMap.isEmpty()) {
                    startForegroundCompat()
                }

                jobs[albumId] = scope.launch {
                    try {
                        downloadSelectedChapters(
                            albumId = albumId,
                            title = title,
                            author = author,
                            coverUrl = coverUrl,
                            episodesJson = episodesJson,
                            exportFormat = exportFormat,
                            imageFormat = imageFormat,
                        )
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
        progressMap.remove(albumId)
        publishMap()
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
            progressMap.remove(albumId)
            publishMap()
            notificationManager.cancel(notificationId(albumId))
            jobs.remove(albumId)
            maybeStopSelf()
        }
    }

    private fun updateProgress(albumId: String, progress: DownloadProgress) {
        if (albumId.isBlank()) return
        progressMap[albumId] = progress
        publishMap()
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
        updateAlbumNotification(albumId, title, 0, episodes.size, 0, 0)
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
                    val prev = progressMap[albumId] ?: DownloadProgress(albumId = albumId, title = title)
                    updateProgress(
                        albumId,
                        prev.copy(
                            totalImages = p.totalImages.takeIf { it > 0 } ?: prev.totalImages,
                            downloadedImages = p.downloadedImages,
                            currentChapter = p.currentChapter,
                            chapterTitle = p.chapterTitle,
                            totalChapters = p.totalChapters.takeIf { it > 0 } ?: prev.totalChapters,
                        ),
                    )
                    val cur = progressMap[albumId] ?: prev
                    updateAlbumNotification(
                        albumId,
                        title,
                        cur.currentChapter.coerceAtLeast(1),
                        episodes.size,
                        cur.downloadedImages,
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
                        processBatch(albumId, work, imageFormat, workerPool, processedPaths, processedCount)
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
        val prev = progressMap[albumId] ?: DownloadProgress(albumId = albumId, title = title)
        updateProgress(
            albumId,
            prev.copy(
                chapterTitle = "正在处理图片…",
                totalImages = totalImages,
                currentChapter = episodes.size,
            ),
        )
        val leftover = collectPendingWork(descrambleMap, offlineDir, processedPaths)
        if (leftover.isNotEmpty()) {
            processBatch(albumId, leftover, imageFormat, workerPool, processedPaths, processedCount)
        }
        worker.cancel()

        if (!result.optBoolean("ok", false)) {
            throw Exception(result.optString("error", "下载失败"))
        }
        val totalProcessed = processedCount.get()
        if (totalProcessed == 0) {
            throw Exception("图片处理失败，请重试")
        }

        // Phase 3: optional format export (CBZ / ZIP / PDF) to public Downloads/JM/
        if (exportFormat != EXPORT_NONE) {
            val cur = progressMap[albumId] ?: DownloadProgress(albumId = albumId, title = title)
            updateProgress(
                albumId,
                cur.copy(
                    chapterTitle = "正在导出 ${exportFormat.uppercase()}…",
                    downloadedImages = totalProcessed,
                ),
            )
            val chapterDirs = episodes.mapNotNull { ep ->
                val d = File(offlineDir, ep.id)
                if (d.isDirectory) ep to d else null
            }
            when (exportFormat) {
                EXPORT_CBZ -> {
                    val file = createArchive(chapterDirs, title, "cbz")
                    saveFileToDownloads(file, title, "cbz", "application/vnd.comicbook+zip")
                }
                EXPORT_ZIP -> {
                    val file = createArchive(chapterDirs, title, "zip")
                    saveFileToDownloads(file, title, "zip", "application/zip")
                }
                EXPORT_PDF -> {
                    val file = createPdf(chapterDirs, title)
                    saveFileToDownloads(file, title, "pdf", "application/pdf")
                }
            }
        }

        DownloadManager.get().addDownload(
            DownloadedComic(
                albumId = albumId,
                title = title,
                author = author,
                coverUrl = coverUrl,
                episodes = episodes,
                downloadDate = System.currentTimeMillis(),
                totalImages = totalProcessed,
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
                totalImages = totalImages,
                downloadedImages = totalProcessed,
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
                                )
                            ) {
                                rawFile.delete()
                                if (targetFile.exists() && targetFile != tmpFile) {
                                    targetFile.delete()
                                }
                                tmpFile.renameTo(targetFile)
                                processedCount.incrementAndGet()
                            } else {
                                tmpFile.delete()
                                processedPaths.remove(rawFile.absolutePath)
                            }
                        }
                        val prev = progressMap[albumId] ?: DownloadProgress(albumId = albumId)
                        updateProgress(albumId, prev.copy(downloadedImages = processedCount.get()))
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

    private fun sanitizeExportTitle(title: String): String {
        val cleaned = title
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim('.', ' ')
        return cleaned.ifEmpty { "comic" }
    }

    /** Create a ZIP or CBZ archive containing ONLY the selected chapters. */
    private fun createArchive(
        chapterDirs: List<Pair<Episode, File>>,
        title: String,
        ext: String,
    ): File {
        val downloadsDir = File(filesDir, "downloads").also { it.mkdirs() }
        val safeTitle = sanitizeExportTitle(title)
        val archiveFile = File(downloadsDir, "$safeTitle.$ext")

        ZipOutputStream(archiveFile.outputStream().buffered()).use { zos ->
            chapterDirs.forEachIndexed { idx, (ep, dir) ->
                val folderName = if (chapterDirs.size == 1) {
                    ""
                } else {
                    val safeEp = sanitizeExportTitle(ep.title.ifBlank { "Chapter_${ep.index}" })
                    String.format("%03d_%s/", idx + 1, safeEp)
                }
                val images = dir.listFiles()
                    ?.filter { it.isFile && it.extension.lowercase() in setOf("webp", "jpg", "jpeg", "png") }
                    ?.sortedBy { it.name }
                    ?: emptyList()
                for (img in images) {
                    zos.putNextEntry(ZipEntry(folderName + img.name))
                    FileInputStream(img).use { fis -> fis.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
        return archiveFile
    }

    /** Create a multi-page PDF document containing ONLY the selected chapters (memory-safe streaming). */
    private fun createPdf(
        chapterDirs: List<Pair<Episode, File>>,
        title: String,
    ): File {
        val downloadsDir = File(filesDir, "downloads").also { it.mkdirs() }
        val safeTitle = sanitizeExportTitle(title)
        val pdfFile = File(downloadsDir, "$safeTitle.pdf")

        val pdf = PdfDocument()
        var pageNumber = 1
        try {
            for ((_, dir) in chapterDirs) {
                val images = dir.listFiles()
                    ?.filter { it.isFile && it.extension.lowercase() in setOf("webp", "jpg", "jpeg", "png") }
                    ?.sortedBy { it.name }
                    ?: continue
                for (img in images) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(img.absolutePath, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) continue

                    // Cap page width at 1200px to keep PDF size & RAM bounded on mobile
                    val maxWidth = 1200
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= maxWidth) {
                        sample *= 2
                    }
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = BitmapFactory.decodeFile(img.absolutePath, decodeOpts) ?: continue
                    try {
                        val pageW = bmp.width.coerceAtMost(maxWidth)
                        val pageH = ((bmp.height.toFloat() / bmp.width.toFloat()) * pageW).toInt().coerceAtLeast(1)
                        val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber++).create()
                        val page = pdf.startPage(pageInfo)
                        page.canvas.drawBitmap(bmp, null, Rect(0, 0, pageW, pageH), null)
                        pdf.finishPage(page)
                    } finally {
                        bmp.recycle()
                    }
                }
            }
            pdfFile.outputStream().buffered().use { out ->
                pdf.writeTo(out)
            }
        } finally {
            pdf.close()
        }
        return pdfFile
    }

    private fun saveFileToDownloads(file: File, title: String, ext: String, mimeType: String) {
        val safeTitle = sanitizeExportTitle(title)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$safeTitle.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/JM")
            }
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = contentResolver.insert(collection, values) ?: return
        contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(file).use { fis -> fis.copyTo(out) }
        }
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
        total: Int,
    ): Notification {
        val progressText = when {
            total > 0 && downloaded > 0 -> "$downloaded/$total 张图片"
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
                if (total > 0) setProgress(total, downloaded, false)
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
        total: Int,
    ) {
        notificationManager.notify(
            notificationId(albumId),
            buildAlbumNotification(title, chapter, totalChapters, downloaded, total),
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
            EXPORT_CBZ -> "已保存离线并导出 CBZ 到 Downloads/JM"
            EXPORT_ZIP -> "已保存离线并导出 ZIP 到 Downloads/JM"
            EXPORT_PDF -> "已保存离线并导出 PDF 到 Downloads/JM"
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

        const val EXPORT_NONE = "none"
        const val EXPORT_CBZ = "cbz"
        const val EXPORT_ZIP = "zip"
        const val EXPORT_PDF = "pdf"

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
            exportFormat: String = if (AppSettings.storeZipToDownloads) EXPORT_ZIP else EXPORT_NONE,
            imageFormat: String = ImageDescrambler.TARGET_ORIGINAL,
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

            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ALBUM_ID, albumId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_AUTHOR, author)
                putExtra(EXTRA_COVER_URL, coverUrl)
                putExtra(EXTRA_EPISODES, episodesJson)
                putExtra(EXTRA_EXPORT_FORMAT, exportFormat)
                putExtra(EXTRA_IMAGE_FORMAT, imageFormat)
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
