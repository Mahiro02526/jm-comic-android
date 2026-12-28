package com.carya.jm.data.download

import android.content.Context
import android.provider.MediaStore
import com.carya.jm.data.model.ComicDetail
import com.carya.jm.data.model.Episode
import com.carya.jm.ui.reader.ImageDescrambler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class DownloadedComic(
    val albumId: String,
    val title: String,
    val author: String,
    val coverUrl: String,
    val episodes: List<Episode>,
    val downloadDate: Long,
    val totalImages: Int,
    val description: String = "",
    val tags: List<String> = emptyList(),
    val pubDate: String = "",
    val updateDate: String = "",
    val likes: String = "",
    val views: String = "",
)

data class DownloadProgress(
    val albumId: String = "",
    val title: String = "",
    val coverUrl: String = "",
    val isDownloading: Boolean = false,
    val currentChapter: Int = 0,
    val totalChapters: Int = 0,
    val chapterTitle: String = "",
    val downloadedImages: Int = 0,
    val processedImages: Int = 0,
    val totalImages: Int = 0,
    val error: String? = null,
    val completed: Boolean = false,
) {
    /** Strictly monotonic overall progress fraction in [0f, 1f] combining download (70%) + local processing (30%). */
    val overallProgress: Float
        get() {
            if (completed) return 1f
            if (totalImages > 0) {
                val dl = downloadedImages.coerceIn(0, totalImages)
                val proc = processedImages.coerceIn(0, totalImages)
                return ((dl * 0.7f + proc * 0.3f) / totalImages.toFloat()).coerceIn(0f, 1f)
            }
            if (totalChapters > 0) {
                return (currentChapter.toFloat() / totalChapters.toFloat()).coerceIn(0f, 1f)
            }
            return 0f
        }
}

data class ChapterStorageInfo(
    val episode: Episode,
    val pageCount: Int,
    val sizeBytes: Long,
    val isArchive: Boolean = false,
    val isPdf: Boolean = false,
)

class DownloadManager private constructor(private val context: Context) {

    private val metadataFile = File(context.filesDir, "downloaded_comics.json")
    private val metadataBackupFile = File(context.filesDir, "downloaded_comics.json.bak")
    private val lock = Any()

    @Volatile
    private var cachedList: List<DownloadedComic>? = null

    private val _downloadsVersion = MutableStateFlow(0)
    val downloadsVersion: StateFlow<Int> = _downloadsVersion.asStateFlow()

    companion object {
        const val ARCHIVE_MANIFEST_NAME = "archive_pages.json"
        const val PDF_MANIFEST_NAME = "pdf_manifest.json"
        private const val ALBUM_META_NAME = "comic_meta.json"

        @Volatile
        private var instance: DownloadManager? = null

        fun init(context: Context) {
            if (instance == null) {
                synchronized(this) {
                    if (instance == null) instance = DownloadManager(context.applicationContext)
                }
            }
        }

        fun get(): DownloadManager =
            instance ?: throw IllegalStateException("DownloadManager not initialized")
    }

    private fun sanitizeId(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
        require(cleaned.isNotEmpty() && cleaned != "." && cleaned != "..") { "Invalid id" }
        return cleaned
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim('.', ' ')
        return cleaned.ifEmpty { "comic" }
    }

    private fun safeChild(baseDir: File, childName: String): File {
        val baseCanonical = baseDir.canonicalFile
        val target = File(baseCanonical, childName).canonicalFile
        val basePath = baseCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        require(target.path.startsWith(basePath)) { "Path escapes base directory" }
        return target
    }

    /** 离线阅读漫画根目录: filesDir/offline_comics/{albumId}/ */
    fun getOfflineDir(albumId: String): File {
        val root = File(context.filesDir, "offline_comics").also { it.mkdirs() }
        return safeChild(root, sanitizeId(albumId)).also { it.mkdirs() }
    }

    /** 离线阅读单章目录: filesDir/offline_comics/{albumId}/{photoId}/ */
    fun getOfflineChapterDir(albumId: String, photoId: String): File =
        safeChild(getOfflineDir(albumId), sanitizeId(photoId)).also { it.mkdirs() }

    /** 统计单个章节的页数与占用空间（支持图片目录、懒加载 CBZ/ZIP 清单与懒加载 PDF 清单）。 */
    fun inspectChapter(albumId: String, episode: Episode): ChapterStorageInfo {
        return try {
            val chapterDir = File(File(File(context.filesDir, "offline_comics"), sanitizeId(albumId)), sanitizeId(episode.id))
            if (!chapterDir.isDirectory) {
                return ChapterStorageInfo(episode, 0, 0L)
            }

            val archiveManifest = File(chapterDir, ARCHIVE_MANIFEST_NAME)
            if (archiveManifest.isFile) {
                val json = JSONObject(archiveManifest.readText())
                val count = json.optJSONArray("entries")?.length() ?: 0
                val archivePath = json.optString("archive", "")
                val size = if (archivePath.isNotBlank()) File(archivePath).length() else 0L
                return ChapterStorageInfo(episode, count, size, isArchive = true)
            }

            val pdfManifest = File(chapterDir, PDF_MANIFEST_NAME)
            if (pdfManifest.isFile) {
                val json = JSONObject(pdfManifest.readText())
                val count = json.optInt("page_count", 0)
                val pdfPath = json.optString("pdf", "")
                val size = if (pdfPath.isNotBlank()) File(pdfPath).length() else 0L
                return ChapterStorageInfo(episode, count, size, isPdf = true)
            }

            val imgs = chapterDir.listFiles()?.filter { ImageDescrambler.isSupportedImageFile(it) } ?: emptyList()
            val bytes = imgs.sumOf { it.length() }
            ChapterStorageInfo(episode, imgs.size, bytes)
        } catch (_: Exception) {
            ChapterStorageInfo(episode, 0, 0L)
        }
    }

    /** 检查单章目录是否有可阅读的离线内容（图片目录 / archive_pages.json / pdf_manifest.json）。 */
    fun chapterHasContent(chapterDir: File): Boolean {
        if (!chapterDir.isDirectory) return false
        if (File(chapterDir, ARCHIVE_MANIFEST_NAME).isFile) return true
        if (File(chapterDir, PDF_MANIFEST_NAME).isFile) return true
        return chapterDir.listFiles()?.any { ImageDescrambler.isSupportedImageFile(it) } == true
    }

    /** 返回该漫画在本地已有离线内容的章节 photoId 集合。 */
    fun getDownloadedChapterIds(albumId: String): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val dir = File(File(context.filesDir, "offline_comics"), sanitizeId(albumId))
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { sub ->
                    if (sub.name != "_archives" && chapterHasContent(sub)) result.add(sub.name)
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    /**
     * 快速定位本地已下载章节目录（不依赖 metadata 缓存、绝不发起任何网络请求）：
     * 优先匹配 `offline_comics/{albumId}/{photoId}`，单章节本子同时兼容 `offline_comics/{photoId}/{photoId}`。
     */
    fun findOfflineChapterDir(albumId: String, photoId: String): File? {
        val root = File(context.filesDir, "offline_comics")
        if (!root.isDirectory) return null
        val safePhoto = try { sanitizeId(photoId) } catch (_: Exception) { return null }
        val candidates = buildList {
            try {
                add(File(File(root, sanitizeId(albumId)), safePhoto))
            } catch (_: Exception) {
            }
            if (albumId != photoId) {
                add(File(File(root, safePhoto), safePhoto))
            }
        }
        for (dir in candidates) {
            if (chapterHasContent(dir)) return dir
        }
        return null
    }

    /** 检查指定章节是否已有可用本地离线内容。 */
    fun isChapterDownloaded(albumId: String, photoId: String): Boolean =
        findOfflineChapterDir(albumId, photoId) != null

    /** 统计该漫画当前已下载的离线总页数。 */
    fun countOfflineImages(albumId: String): Int {
        var count = 0
        try {
            val dir = File(File(context.filesDir, "offline_comics"), sanitizeId(albumId))
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { sub ->
                    if (!sub.isDirectory) return@forEach
                    val arch = File(sub, ARCHIVE_MANIFEST_NAME)
                    val pdf = File(sub, PDF_MANIFEST_NAME)
                    count += when {
                        arch.isFile -> try {
                            JSONObject(arch.readText()).optJSONArray("entries")?.length() ?: 0
                        } catch (_: Exception) {
                            0
                        }
                        pdf.isFile -> try {
                            JSONObject(pdf.readText()).optInt("page_count", 0)
                        } catch (_: Exception) {
                            0
                        }
                        else -> sub.listFiles()?.count { ImageDescrambler.isSupportedImageFile(it) } ?: 0
                    }
                }
            }
        } catch (_: Exception) {
        }
        return count
    }

    fun getDownloads(): List<DownloadedComic> {
        cachedList?.let { return it }
        synchronized(lock) {
            cachedList?.let { return it }
            val loaded = readMetadataFromDisk()
            cachedList = loaded
            return loaded
        }
    }

    fun getComic(albumId: String): DownloadedComic? =
        getDownloads().find { it.albumId == albumId }

    fun isDownloaded(albumId: String): Boolean =
        getDownloads().any { it.albumId == albumId }

    /**
     * 添加或合并已下载的章节记录。
     * 同一本漫画分批下载不同章节时，会按自然顺序合并已下载章节列表而非覆盖旧章节。
     */
    fun addDownload(comic: DownloadedComic) {
        synchronized(lock) {
            val existingList = getDownloads()
            val prev = existingList.find { it.albumId == comic.albumId }
            val mergedEpisodes = if (prev != null) {
                val byId = LinkedHashMap<String, Episode>()
                prev.episodes.forEach { byId[it.id] = it }
                comic.episodes.forEach { byId[it.id] = it }
                byId.values.sortedWith(
                    compareBy<Episode>({ it.index.toIntOrNull() ?: Int.MAX_VALUE })
                        .thenComparator { a, b -> NaturalOrderComparator.compare(a.title, b.title) },
                )
            } else {
                comic.episodes
            }
            val actualCount = countOfflineImages(comic.albumId).takeIf { it > 0 } ?: comic.totalImages
            val merged = comic.copy(
                episodes = mergedEpisodes,
                totalImages = actualCount,
                title = comic.title.ifBlank { prev?.title.orEmpty() },
                author = comic.author.ifBlank { prev?.author.orEmpty() },
                coverUrl = comic.coverUrl.ifBlank { prev?.coverUrl.orEmpty() },
                description = comic.description.ifBlank { prev?.description.orEmpty() },
                tags = if (comic.tags.isNotEmpty()) comic.tags else (prev?.tags ?: emptyList()),
                pubDate = comic.pubDate.ifBlank { prev?.pubDate.orEmpty() },
                updateDate = comic.updateDate.ifBlank { prev?.updateDate.orEmpty() },
                likes = comic.likes.ifBlank { prev?.likes.orEmpty() },
                views = comic.views.ifBlank { prev?.views.orEmpty() },
            )
            val list = existingList.filter { it.albumId != comic.albumId }.toMutableList()
            list.add(0, merged)
            saveDownloadsLocked(list)
            _downloadsVersion.value += 1
        }
    }

    /** 补全或刷新已下载漫画的详细元数据（标签/简介/日期/点赞/浏览量等），并持久化到磁盘。 */
    fun updateComicMetadata(albumId: String, detail: ComicDetail) {
        synchronized(lock) {
            val existingList = getDownloads()
            val prev = existingList.find { it.albumId == albumId } ?: return
            val updated = prev.copy(
                title = detail.title.ifBlank { prev.title },
                author = detail.author.ifBlank { prev.author },
                coverUrl = prev.coverUrl.ifBlank { detail.coverUrl },
                description = detail.description.ifBlank { prev.description },
                tags = if (detail.tags.isNotEmpty()) detail.tags else prev.tags,
                pubDate = detail.pubDate.ifBlank { prev.pubDate },
                updateDate = detail.updateDate.ifBlank { prev.updateDate },
                likes = detail.likes.ifBlank { prev.likes },
                views = detail.views.ifBlank { prev.views },
            )
            if (updated == prev) return
            val list = existingList.map { if (it.albumId == albumId) updated else it }
            saveDownloadsLocked(list)
            _downloadsVersion.value += 1
        }
    }

    /** 删除单本漫画中的指定章节；若所有章节都被删除则一并移除整本记录。 */
    fun removeChapters(albumId: String, chapterIds: Set<String>) {
        if (chapterIds.isEmpty()) return
        synchronized(lock) {
            val existingList = getDownloads()
            val comic = existingList.find { it.albumId == albumId } ?: return
            val offlineDir = getOfflineDir(albumId)

            for (chId in chapterIds) {
                try {
                    val chDir = safeChild(offlineDir, sanitizeId(chId))
                    // If this chapter owned an exclusive archive/pdf inside chDir, deleteRecursively cleans it too
                    chDir.deleteRecursively()
                } catch (_: Exception) {
                }
            }

            val remainingEpisodes = comic.episodes.filter { it.id !in chapterIds }
            if (remainingEpisodes.isEmpty()) {
                offlineDir.deleteRecursively()
                val updatedList = existingList.filter { it.albumId != albumId }
                saveDownloadsLocked(updatedList)
            } else {
                val newTotal = countOfflineImages(albumId)
                val updatedComic = comic.copy(
                    episodes = remainingEpisodes,
                    totalImages = newTotal,
                )
                val updatedList = existingList.map { if (it.albumId == albumId) updatedComic else it }
                saveDownloadsLocked(updatedList)
            }
            _downloadsVersion.value += 1
        }
    }

    fun removeDownload(albumId: String) {
        synchronized(lock) {
            val existing = getDownloads()
            val comic = existing.find { it.albumId == albumId }
            val list = existing.filter { it.albumId != albumId }
            saveDownloadsLocked(list)

            getOfflineDir(albumId).deleteRecursively()

            if (comic != null) {
                val downloadsDir = File(context.filesDir, "downloads")
                val safe = sanitizeFileName(comic.title)
                listOf("zip", "cbz", "pdf", "epub").forEach { ext ->
                    safeChild(downloadsDir, "$safe.$ext").delete()
                    deleteExportFromMediaStore("$safe.$ext")
                }
            }
            _downloadsVersion.value += 1
        }
    }

    fun removeDownloads(albumIds: List<String>) {
        synchronized(lock) {
            val set = albumIds.toSet()
            val existing = getDownloads()
            val toRemove = existing.filter { it.albumId in set }
            val list = existing.filter { it.albumId !in set }
            saveDownloadsLocked(list)

            albumIds.forEach { getOfflineDir(it).deleteRecursively() }

            val downloadsDir = File(context.filesDir, "downloads")
            for (comic in toRemove) {
                val safe = sanitizeFileName(comic.title)
                listOf("zip", "cbz", "pdf", "epub").forEach { ext ->
                    safeChild(downloadsDir, "$safe.$ext").delete()
                    deleteExportFromMediaStore("$safe.$ext")
                }
            }
            _downloadsVersion.value += 1
        }
    }

    private fun deleteExportFromMediaStore(displayName: String) {
        try {
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
            val selectionArgs = arrayOf(displayName)
            context.contentResolver.delete(collection, selection, selectionArgs)
        } catch (_: Exception) {
        }
    }

    private fun readMetadataFromDisk(): List<DownloadedComic> {
        val loaded = parseMetadataFile(metadataFile)
            ?: parseMetadataFile(metadataBackupFile)
            ?: emptyList()
        val reconciled = reconcileWithDisk(loaded)
        if (reconciled != loaded && reconciled.isNotEmpty()) {
            try {
                saveDownloadsLocked(reconciled)
            } catch (_: Exception) {
            }
        }
        return reconciled
    }

    private fun parseMetadataFile(file: File): List<DownloadedComic>? {
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { i ->
                val json = arr.optJSONObject(i) ?: return@mapNotNull null
                val aid = json.optString("albumId").trim()
                if (aid.isEmpty()) return@mapNotNull null
                val epArr = json.optJSONArray("episodes")
                val episodes = if (epArr != null) {
                    (0 until epArr.length()).mapNotNull { j ->
                        val ep = epArr.optJSONObject(j) ?: return@mapNotNull null
                        val eid = ep.optString("id").trim()
                        if (eid.isEmpty()) return@mapNotNull null
                        Episode(
                            id = eid,
                            index = ep.optString("index"),
                            title = ep.optString("title"),
                        )
                    }
                } else emptyList()

                val tagArr = json.optJSONArray("tags")
                val tags = if (tagArr != null) {
                    (0 until tagArr.length()).mapNotNull { j ->
                        tagArr.optString(j).trim().takeIf { it.isNotEmpty() }
                    }
                } else emptyList()

                DownloadedComic(
                    albumId = aid,
                    title = json.optString("title"),
                    author = json.optString("author"),
                    coverUrl = json.optString("coverUrl"),
                    episodes = episodes,
                    downloadDate = json.optLong("downloadDate"),
                    totalImages = json.optInt("totalImages"),
                    description = json.optString("description"),
                    tags = tags,
                    pubDate = json.optString("pubDate"),
                    updateDate = json.optString("updateDate"),
                    likes = json.optString("likes"),
                    views = json.optString("views"),
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 升级防丢失磁盘自愈扫描：
     * 扫描 `filesDir/offline_comics/` 下所有已下载章节目录；
     * 即使 `downloaded_comics.json` 损坏或缺失，也能从每本目录内的 `comic_meta.json`
     * 或实际章节目录自动恢复全部已下载漫画与章节，确保版本更新永不丢失离线漫画。
     */
    private fun reconcileWithDisk(existing: List<DownloadedComic>): List<DownloadedComic> {
        val root = File(context.filesDir, "offline_comics")
        if (!root.isDirectory) return existing

        val byId = LinkedHashMap<String, DownloadedComic>()
        existing.forEach { byId[it.albumId] = it }

        val albumDirs = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: return existing
        for (albumDir in albumDirs) {
            val aid = albumDir.name
            val chapterDirs = albumDir.listFiles()
                ?.filter { it.isDirectory && it.name != "_archives" && chapterHasContent(it) }
                ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
                ?: emptyList()
            if (chapterDirs.isEmpty()) continue

            val sidecar = readAlbumSidecar(albumDir)
            val prev = byId[aid]
            if (prev == null) {
                val recoveredEpisodes = if (sidecar != null && sidecar.episodes.isNotEmpty()) {
                    val existingIds = chapterDirs.map { it.name }.toSet()
                    val fromSidecar = sidecar.episodes.filter { it.id in existingIds }.toMutableList()
                    val knownIds = fromSidecar.map { it.id }.toSet()
                    chapterDirs.forEachIndexed { idx, dir ->
                        if (dir.name !in knownIds) {
                            fromSidecar.add(Episode(id = dir.name, index = (fromSidecar.size + idx + 1).toString(), title = "章节 ${dir.name}"))
                        }
                    }
                    fromSidecar
                } else {
                    chapterDirs.mapIndexed { idx, dir ->
                        Episode(id = dir.name, index = (idx + 1).toString(), title = "第 ${idx + 1} 章")
                    }
                }
                val coverFile = albumDir.listFiles()?.firstOrNull {
                    it.isFile && it.name.startsWith("cover.") && ImageDescrambler.isSupportedImageFile(it)
                }
                val totalImgs = countOfflineImages(aid)
                byId[aid] = DownloadedComic(
                    albumId = aid,
                    title = sidecar?.title?.ifBlank { null } ?: "已下载漫画 ($aid)",
                    author = sidecar?.author.orEmpty(),
                    coverUrl = sidecar?.coverUrl?.ifBlank { null } ?: coverFile?.absolutePath.orEmpty(),
                    episodes = recoveredEpisodes,
                    downloadDate = sidecar?.downloadDate?.takeIf { it > 0L } ?: albumDir.lastModified(),
                    totalImages = totalImgs,
                    description = sidecar?.description.orEmpty(),
                    tags = sidecar?.tags ?: emptyList(),
                    pubDate = sidecar?.pubDate.orEmpty(),
                    updateDate = sidecar?.updateDate.orEmpty(),
                    likes = sidecar?.likes.orEmpty(),
                    views = sidecar?.views.orEmpty(),
                )
            } else {
                // Ensure any on-disk chapter not yet recorded in episodes is recovered too
                val knownEpIds = prev.episodes.map { it.id }.toSet()
                val missingDirs = chapterDirs.filter { it.name !in knownEpIds }
                if (missingDirs.isNotEmpty()) {
                    val merged = prev.episodes.toMutableList()
                    missingDirs.forEach { dir ->
                        val fromSidecar = sidecar?.episodes?.find { it.id == dir.name }
                        merged.add(
                            fromSidecar ?: Episode(
                                id = dir.name,
                                index = (merged.size + 1).toString(),
                                title = "章节 ${dir.name}",
                            )
                        )
                    }
                    byId[aid] = prev.copy(
                        episodes = merged,
                        totalImages = countOfflineImages(aid).takeIf { it > 0 } ?: prev.totalImages,
                    )
                }
            }
        }
        return byId.values.toList()
    }

    private fun comicToJson(comic: DownloadedComic): JSONObject {
        val epArr = JSONArray()
        comic.episodes.forEach { ep ->
            epArr.put(JSONObject().apply {
                put("id", ep.id)
                put("index", ep.index)
                put("title", ep.title)
            })
        }
        val tagArr = JSONArray()
        comic.tags.forEach { tagArr.put(it) }
        return JSONObject().apply {
            put("albumId", comic.albumId)
            put("title", comic.title)
            put("author", comic.author)
            put("coverUrl", comic.coverUrl)
            put("episodes", epArr)
            put("downloadDate", comic.downloadDate)
            put("totalImages", comic.totalImages)
            put("description", comic.description)
            put("tags", tagArr)
            put("pubDate", comic.pubDate)
            put("updateDate", comic.updateDate)
            put("likes", comic.likes)
            put("views", comic.views)
        }
    }

    private fun readAlbumSidecar(albumDir: File): DownloadedComic? {
        val f = File(albumDir, ALBUM_META_NAME)
        if (!f.isFile) return null
        return try {
            val json = JSONObject(f.readText())
            val epArr = json.optJSONArray("episodes")
            val episodes = if (epArr != null) {
                (0 until epArr.length()).mapNotNull { j ->
                    val ep = epArr.optJSONObject(j) ?: return@mapNotNull null
                    val eid = ep.optString("id").trim()
                    if (eid.isEmpty()) return@mapNotNull null
                    Episode(eid, ep.optString("index"), ep.optString("title"))
                }
            } else emptyList()
            val tagArr = json.optJSONArray("tags")
            val tags = if (tagArr != null) {
                (0 until tagArr.length()).mapNotNull { j ->
                    tagArr.optString(j).trim().takeIf { it.isNotEmpty() }
                }
            } else emptyList()
            DownloadedComic(
                albumId = json.optString("albumId", albumDir.name),
                title = json.optString("title"),
                author = json.optString("author"),
                coverUrl = json.optString("coverUrl"),
                episodes = episodes,
                downloadDate = json.optLong("downloadDate"),
                totalImages = json.optInt("totalImages"),
                description = json.optString("description"),
                tags = tags,
                pubDate = json.optString("pubDate"),
                updateDate = json.optString("updateDate"),
                likes = json.optString("likes"),
                views = json.optString("views"),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeAlbumSidecarSafe(comic: DownloadedComic) {
        try {
            val dir = getOfflineDir(comic.albumId)
            val tmp = File(dir, "$ALBUM_META_NAME.tmp")
            val target = File(dir, ALBUM_META_NAME)
            tmp.writeText(comicToJson(comic).toString())
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun saveDownloadsLocked(list: List<DownloadedComic>) {
        cachedList = list
        val arr = JSONArray()
        list.forEach { comic ->
            arr.put(comicToJson(comic))
            writeAlbumSidecarSafe(comic)
        }
        val payload = arr.toString()
        val tmp = File(context.filesDir, "downloaded_comics.json.tmp")
        tmp.writeText(payload)
        // Preserve rolling backup BEFORE touching the primary metadata file
        if (metadataFile.isFile && metadataFile.length() > 0L) {
            try {
                metadataFile.copyTo(metadataBackupFile, overwrite = true)
            } catch (_: Exception) {
            }
        }
        if (!tmp.renameTo(metadataFile)) {
            tmp.copyTo(metadataFile, overwrite = true)
            tmp.delete()
        }
    }
}
