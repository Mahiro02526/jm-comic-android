package com.carya.jm.data.download

import android.content.Context
import android.provider.MediaStore
import com.carya.jm.data.model.Episode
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
    val totalImages: Int = 0,
    val error: String? = null,
    val completed: Boolean = false,
)

class DownloadManager private constructor(private val context: Context) {

    private val metadataFile = File(context.filesDir, "downloaded_comics.json")
    private val _downloadsVersion = MutableStateFlow(0)
    val downloadsVersion: StateFlow<Int> = _downloadsVersion.asStateFlow()

    companion object {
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

    /** 离线阅读图片目录: filesDir/offline_comics/{albumId}/{photoId}/ *.webp|jpg|png */
    fun getOfflineDir(albumId: String): File {
        val root = File(context.filesDir, "offline_comics").also { it.mkdirs() }
        return safeChild(root, sanitizeId(albumId)).also { it.mkdirs() }
    }

    fun getOfflineChapterDir(albumId: String, photoId: String): File =
        safeChild(getOfflineDir(albumId), sanitizeId(photoId)).also { it.mkdirs() }

    /** 返回该漫画在本地已有离线图片的章节 photoId 集合。 */
    fun getDownloadedChapterIds(albumId: String): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val dir = File(File(context.filesDir, "offline_comics"), sanitizeId(albumId))
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { sub ->
                    if (sub.isDirectory) {
                        val hasImg = sub.listFiles()?.any { f ->
                            f.isFile && f.extension.lowercase() in setOf("webp", "jpg", "jpeg", "png")
                        } == true
                        if (hasImg) result.add(sub.name)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    /** 统计该漫画当前已下载的离线图片总数。 */
    fun countOfflineImages(albumId: String): Int {
        var count = 0
        try {
            val dir = File(File(context.filesDir, "offline_comics"), sanitizeId(albumId))
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { sub ->
                    if (sub.isDirectory) {
                        count += sub.listFiles()?.count { f ->
                            f.isFile && f.extension.lowercase() in setOf("webp", "jpg", "jpeg", "png")
                        } ?: 0
                    }
                }
            }
        } catch (_: Exception) {
        }
        return count
    }

    fun getDownloads(): List<DownloadedComic> {
        if (!metadataFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(metadataFile.readText())
            (0 until arr.length()).map { i ->
                val json = arr.getJSONObject(i)
                val epArr = json.optJSONArray("episodes")
                val episodes = if (epArr != null) {
                    (0 until epArr.length()).map { j ->
                        val ep = epArr.getJSONObject(j)
                        Episode(
                            id = ep.optString("id"),
                            index = ep.optString("index"),
                            title = ep.optString("title"),
                        )
                    }
                } else emptyList()

                DownloadedComic(
                    albumId = json.optString("albumId"),
                    title = json.optString("title"),
                    author = json.optString("author"),
                    coverUrl = json.optString("coverUrl"),
                    episodes = episodes,
                    downloadDate = json.optLong("downloadDate"),
                    totalImages = json.optInt("totalImages"),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun isDownloaded(albumId: String): Boolean =
        getDownloads().any { it.albumId == albumId }

    /**
     * 添加或合并已下载的章节记录。
     * 同一本漫画分批下载不同章节时，会合并已下载章节列表而非覆盖旧章节。
     */
    fun addDownload(comic: DownloadedComic) {
        val existingList = getDownloads()
        val prev = existingList.find { it.albumId == comic.albumId }
        val mergedEpisodes = if (prev != null) {
            val byId = LinkedHashMap<String, Episode>()
            prev.episodes.forEach { byId[it.id] = it }
            comic.episodes.forEach { byId[it.id] = it }
            byId.values.sortedWith(
                compareBy<Episode>({ it.index.toIntOrNull() ?: Int.MAX_VALUE }, { it.id }),
            )
        } else {
            comic.episodes
        }
        val actualCount = countOfflineImages(comic.albumId).takeIf { it > 0 } ?: comic.totalImages
        val merged = comic.copy(
            episodes = mergedEpisodes,
            totalImages = actualCount,
        )
        val list = existingList.filter { it.albumId != comic.albumId }.toMutableList()
        list.add(0, merged)
        saveDownloads(list)
        _downloadsVersion.value += 1
    }

    fun removeDownload(albumId: String) {
        val comic = getDownloads().find { it.albumId == albumId }
        val list = getDownloads().filter { it.albumId != albumId }
        saveDownloads(list)

        getOfflineDir(albumId).deleteRecursively()

        if (comic != null) {
            val downloadsDir = File(context.filesDir, "downloads")
            val safe = sanitizeFileName(comic.title)
            listOf("zip", "cbz", "pdf").forEach { ext ->
                safeChild(downloadsDir, "$safe.$ext").delete()
                deleteExportFromMediaStore("$safe.$ext")
            }
        }
        _downloadsVersion.value += 1
    }

    fun removeDownloads(albumIds: List<String>) {
        val set = albumIds.toSet()
        val toRemove = getDownloads().filter { it.albumId in set }
        val list = getDownloads().filter { it.albumId !in set }
        saveDownloads(list)

        albumIds.forEach { getOfflineDir(it).deleteRecursively() }

        val downloadsDir = File(context.filesDir, "downloads")
        for (comic in toRemove) {
            val safe = sanitizeFileName(comic.title)
            listOf("zip", "cbz", "pdf").forEach { ext ->
                safeChild(downloadsDir, "$safe.$ext").delete()
                deleteExportFromMediaStore("$safe.$ext")
            }
        }
        _downloadsVersion.value += 1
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

    private fun saveDownloads(list: List<DownloadedComic>) {
        val arr = JSONArray()
        list.forEach { comic ->
            val epArr = JSONArray()
            comic.episodes.forEach { ep ->
                epArr.put(JSONObject().apply {
                    put("id", ep.id)
                    put("index", ep.index)
                    put("title", ep.title)
                })
            }
            arr.put(JSONObject().apply {
                put("albumId", comic.albumId)
                put("title", comic.title)
                put("author", comic.author)
                put("coverUrl", comic.coverUrl)
                put("episodes", epArr)
                put("downloadDate", comic.downloadDate)
                put("totalImages", comic.totalImages)
            })
        }
        metadataFile.writeText(arr.toString())
    }
}
