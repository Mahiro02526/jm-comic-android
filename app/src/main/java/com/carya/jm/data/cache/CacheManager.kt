package com.carya.jm.data.cache

import android.content.Context
import com.carya.jm.data.model.ComicDetail
import com.carya.jm.data.model.ComicItem
import com.carya.jm.data.model.Episode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Saved per-comic reading progress (chapter + exact page). */
data class ReadingProgress(
    val albumId: String,
    val chapterId: String,
    val chapterTitle: String,
    val pageIndex: Int,
    val totalPages: Int,
    val updatedAt: Long,
)

class CacheManager private constructor(
    private val cacheDir: File,
    private val persistentDir: File,
) {

    private val albumsDir = File(cacheDir, "albums").apply { mkdirs() }
    private val photosDir = File(cacheDir, "photos").apply { mkdirs() }
    // Persist user history, reading progress & favorites in filesDir (never wiped on app update or OS cache clear)
    private val progressFile = File(persistentDir, "reading_progress.json")
    private val historyFile = File(persistentDir, "history.json")
    private val favoritesFile = File(persistentDir, "favorites.json")
    private val progressLock = Any()

    companion object {
        @Volatile
        private var instance: CacheManager? = null

        fun init(context: Context) {
            if (instance == null) {
                synchronized(this) {
                    if (instance == null) {
                        val cDir = File(context.cacheDir, "jm_cache").apply { mkdirs() }
                        val pDir = File(context.filesDir, "jm_user_data").apply { mkdirs() }
                        // One-time transparent migration from legacy cacheDir -> persistent filesDir
                        listOf("reading_progress.json", "history.json", "favorites.json").forEach { name ->
                            val oldFile = File(cDir, name)
                            val newFile = File(pDir, name)
                            if (oldFile.isFile && oldFile.length() > 0L && (!newFile.isFile || newFile.length() == 0L)) {
                                try {
                                    oldFile.copyTo(newFile, overwrite = true)
                                } catch (_: Exception) {
                                }
                            }
                        }
                        instance = CacheManager(cDir, pDir)
                    }
                }
            }
        }

        fun get(): CacheManager =
            instance ?: throw IllegalStateException("CacheManager not initialized")
    }

    // ---- Path safety helpers ----

    private fun safeSegment(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        require(cleaned.isNotEmpty() && cleaned != "." && cleaned != ".." && !cleaned.contains("..")) {
            "Invalid cache path segment"
        }
        return cleaned
    }

    private fun safeChild(baseDir: File, fileName: String): File {
        val baseCanonical = baseDir.canonicalFile
        val target = File(baseCanonical, fileName).canonicalFile
        val basePath = baseCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        require(target.path.startsWith(basePath)) { "Path escapes cache directory" }
        return target
    }

    // ---- Home comics ----

    fun cacheHomeComics(items: List<ComicItem>, time: String, category: String, orderBy: String) {
        val file = safeChild(
            cacheDir,
            "home_${safeSegment(time)}_${safeSegment(category)}_${safeSegment(orderBy)}.json",
        )
        val arr = JSONArray()
        items.forEach { it.toJson().let(arr::put) }
        JSONObject().apply {
            put("items", arr)
            put("cached_at", System.currentTimeMillis())
        }.toString().let { file.writeText(it) }
    }

    fun getCachedHomeComics(time: String, category: String, orderBy: String): List<ComicItem>? {
        val file = try {
            safeChild(
                cacheDir,
                "home_${safeSegment(time)}_${safeSegment(category)}_${safeSegment(orderBy)}.json",
            )
        } catch (_: Exception) {
            return null
        }
        if (!file.exists()) return null
        return readItemList(file)
    }

    // ---- Reading progress (per album: chapter + page index) ----

    private val _progressVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val progressVersion: kotlinx.coroutines.flow.StateFlow<Int> = _progressVersion

    fun saveReadingProgress(
        albumId: String,
        chapterId: String,
        chapterTitle: String,
        pageIndex: Int,
        totalPages: Int,
    ) {
        if (albumId.isBlank() || chapterId.isBlank()) return
        synchronized(progressLock) {
            try {
                val root = if (progressFile.exists()) {
                    try {
                        JSONObject(progressFile.readText())
                    } catch (_: Exception) {
                        JSONObject()
                    }
                } else {
                    JSONObject()
                }
                root.put(
                    albumId,
                    JSONObject().apply {
                        put("chapter_id", chapterId)
                        put("chapter_title", chapterTitle)
                        put("page_index", pageIndex.coerceAtLeast(0))
                        put("total_pages", totalPages.coerceAtLeast(0))
                        put("updated_at", System.currentTimeMillis())
                    },
                )
                progressFile.writeText(root.toString())
                _progressVersion.value += 1

                // Also update matching entry in history.json if present so History shows exact page
                updateHistoryProgressLocked(albumId, chapterId, chapterTitle, pageIndex, totalPages)
            } catch (_: Exception) {
            }
        }
    }

    fun getReadingProgress(albumId: String): ReadingProgress? {
        if (albumId.isBlank()) return null
        synchronized(progressLock) {
            if (!progressFile.exists()) return null
            return try {
                val root = JSONObject(progressFile.readText())
                val obj = root.optJSONObject(albumId) ?: return null
                val chapterId = obj.optString("chapter_id", "")
                if (chapterId.isBlank()) return null
                ReadingProgress(
                    albumId = albumId,
                    chapterId = chapterId,
                    chapterTitle = obj.optString("chapter_title", ""),
                    pageIndex = obj.optInt("page_index", 0).coerceAtLeast(0),
                    totalPages = obj.optInt("total_pages", 0).coerceAtLeast(0),
                    updatedAt = obj.optLong("updated_at", 0L),
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun updateHistoryProgressLocked(
        albumId: String,
        chapterId: String,
        chapterTitle: String,
        pageIndex: Int,
        totalPages: Int,
    ) {
        val current = getHistory()
        if (current.isEmpty()) return
        var changed = false
        val updated = current.map { item ->
            if (item.optString("album_id") == albumId) {
                changed = true
                JSONObject(item.toString()).apply {
                    put("chapter_id", chapterId)
                    if (chapterTitle.isNotBlank()) put("chapter_title", chapterTitle)
                    put("page_index", pageIndex.coerceAtLeast(0))
                    put("total_pages", totalPages.coerceAtLeast(0))
                    put("last_read_at", System.currentTimeMillis())
                }
            } else {
                item
            }
        }
        if (changed) {
            writeHistoryList(updated)
            _historyVersion.value += 1
        }
    }

    // ---- Reading history ----

    /** 历史记录版本号：每次写入 +1，供同会话 UI 监听变化后重新读缓存。 */
    private val _historyVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val historyVersion: kotlinx.coroutines.flow.StateFlow<Int> = _historyVersion

    /** 最多保留的历史记录条数。 */
    private val maxHistorySize = 100

    /**
     * 记录一次观看：点击开始阅读或选择章节进入阅读器时调用。
     * 若该漫画已在历史中，则更新到最前面并更新章节信息和时间。
     */
    fun addHistory(
        albumId: String,
        title: String,
        author: String,
        coverUrl: String,
        chapterId: String,
        chapterTitle: String,
        pageIndex: Int = 0,
        totalPages: Int = 0,
    ) {
        val current = getHistory()
        val now = System.currentTimeMillis()

        val newItem = JSONObject().apply {
            put("album_id", albumId)
            put("title", title)
            put("author", author)
            put("cover_url", coverUrl)
            put("chapter_id", chapterId)
            put("chapter_title", chapterTitle)
            put("page_index", pageIndex.coerceAtLeast(0))
            put("total_pages", totalPages.coerceAtLeast(0))
            put("last_read_at", now)
        }

        val filtered = current.filter { it.optString("album_id") != albumId }
        val result = listOf(newItem) + filtered
        val trimmed = result.take(maxHistorySize)

        writeHistoryList(trimmed)
        _historyVersion.value += 1
    }

    /** 获取全部历史记录，按阅读时间倒序（最新在前）。 */
    fun getHistory(): List<JSONObject> {
        if (!historyFile.exists()) return emptyList()
        return try {
            val json = JSONObject(historyFile.readText())
            val arr = json.optJSONArray("items") ?: return emptyList()
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 批量删除指定漫画的历史记录。 */
    fun removeHistoryItems(albumIds: Set<String>) {
        if (albumIds.isEmpty()) return
        val remaining = getHistory().filter { it.optString("album_id") !in albumIds }
        writeHistoryList(remaining)
        _historyVersion.value += 1
    }

    /** 清空全部观看历史。 */
    fun clearHistory() {
        if (historyFile.exists()) historyFile.delete()
        _historyVersion.value += 1
    }

    private fun writeHistoryList(items: List<JSONObject>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        val tmp = File(persistentDir, "history.json.tmp")
        tmp.writeText(
            JSONObject().apply {
                put("items", arr)
                put("cached_at", System.currentTimeMillis())
            }.toString()
        )
        if (!tmp.renameTo(historyFile)) {
            tmp.copyTo(historyFile, overwrite = true)
            tmp.delete()
        }
    }

    // ---- Favorites ----

    private val _favoritesVersion = kotlinx.coroutines.flow.MutableStateFlow(0)
    val favoritesVersion: kotlinx.coroutines.flow.StateFlow<Int> = _favoritesVersion

    fun cacheFavorites(items: List<ComicItem>) {
        val arr = JSONArray()
        items.forEach { it.toJson().let(arr::put) }
        val tmp = File(persistentDir, "favorites.json.tmp")
        tmp.writeText(
            JSONObject().apply {
                put("items", arr)
                put("cached_at", System.currentTimeMillis())
            }.toString()
        )
        if (!tmp.renameTo(favoritesFile)) {
            tmp.copyTo(favoritesFile, overwrite = true)
            tmp.delete()
        }
        _favoritesVersion.value += 1
    }

    fun getCachedFavorites(): List<ComicItem>? {
        if (!favoritesFile.exists()) return null
        return readItemList(favoritesFile)
    }

    // ---- Album detail ----

    fun cacheAlbumDetail(detail: ComicDetail) {
        val file = safeChild(albumsDir, "${safeSegment(detail.id)}.json")
        val episodes = JSONArray()
        detail.episodes.forEach { ep ->
            episodes.put(JSONObject().apply {
                put("id", ep.id)
                put("index", ep.index)
                put("title", ep.title)
            })
        }
        val tags = JSONArray()
        detail.tags.forEach { tags.put(it) }
        JSONObject().apply {
            put("id", detail.id)
            put("title", detail.title)
            put("author", detail.author)
            put("description", detail.description)
            put("tags", tags)
            put("page_count", detail.pageCount)
            put("pub_date", detail.pubDate)
            put("update_date", detail.updateDate)
            put("likes", detail.likes)
            put("views", detail.views)
            put("cover_url", detail.coverUrl)
            put("episodes", episodes)
            put("cached_at", System.currentTimeMillis())
        }.toString().let { file.writeText(it) }
    }

    fun getCachedAlbumDetail(albumId: String): ComicDetail? {
        val file = try {
            safeChild(albumsDir, "${safeSegment(albumId)}.json")
        } catch (_: Exception) {
            return null
        }
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            val epArr = json.optJSONArray("episodes")
            val episodes = if (epArr != null) {
                (0 until epArr.length()).map { i ->
                    val ep = epArr.getJSONObject(i)
                    Episode(
                        id = ep.optString("id"),
                        index = ep.optString("index"),
                        title = ep.optString("title"),
                    )
                }
            } else emptyList()

            val tagArr = json.optJSONArray("tags")
            val tags = if (tagArr != null) {
                (0 until tagArr.length()).map { tagArr.getString(it) }
            } else emptyList()

            ComicDetail(
                id = json.optString("id"),
                title = json.optString("title"),
                author = json.optString("author"),
                description = json.optString("description"),
                tags = tags,
                pageCount = json.optInt("page_count", 0),
                pubDate = json.optString("pub_date"),
                updateDate = json.optString("update_date"),
                coverUrl = json.optString("cover_url"),
                episodes = episodes,
                likes = json.optString("likes"),
                views = json.optString("views"),
            )
        } catch (_: Exception) {
            null
        }
    }

    // ---- Photo info (chapter page metadata) ----

    fun cachePhotoInfo(photoId: String, jsonString: String) {
        safeChild(photosDir, "${safeSegment(photoId)}.json").writeText(jsonString)
    }

    fun getCachedPhotoInfo(photoId: String): String? {
        val file = try {
            safeChild(photosDir, "${safeSegment(photoId)}.json")
        } catch (_: Exception) {
            return null
        }
        return if (file.exists()) file.readText() else null
    }

    /**
     * 读取章节元数据缓存并判断是否仍在有效期内（默认 24 小时），
     * 有效期内无需每次翻章都重复请求远端 getPhotoInfo API。
     */
    fun getCachedPhotoInfoWithFreshness(
        photoId: String,
        maxAgeMs: Long = 24L * 3600L * 1000L,
    ): Pair<String, Boolean>? {
        val file = try {
            safeChild(photosDir, "${safeSegment(photoId)}.json")
        } catch (_: Exception) {
            return null
        }
        if (!file.exists()) return null
        val ageMs = (System.currentTimeMillis() - file.lastModified()).coerceAtLeast(0L)
        return file.readText() to (ageMs < maxAgeMs)
    }

    // ---- Smart LRU reading cache management ----

    private fun imageCacheDirs(): List<File> {
        val parent = cacheDir.parentFile ?: return emptyList()
        return listOf(
            File(parent, "photos_raw"),
            File(parent, "photos_decoded"),
            File(parent, "photos_decoded_crop"),
            File(parent, "local_extract"),
            File(parent, "local_pdf"),
        )
    }

    /** Compute current disk usage of cached manga page images in bytes. */
    fun getReadingCacheSizeBytes(): Long {
        var total = 0L
        for (dir in imageCacheDirs()) {
            if (!dir.exists()) continue
            dir.walkTopDown().forEach { f ->
                if (f.isFile) total += f.length()
            }
        }
        return total
    }

    /**
     * Enforce a bounded LRU disk cache for reading images on startup.
     * - If [maxSizeMb] <= 0, clears all reading image caches immediately.
     * - Otherwise trims oldest-modified files until total size <= [maxSizeMb] MB,
     *   preserving recently read manga for instant re-opening and lower data usage.
     */
    fun trimReadingCacheIfNeeded(maxSizeMb: Int) {
        if (maxSizeMb <= 0) {
            clearReadingCache()
            return
        }
        val limitBytes = maxSizeMb.toLong() * 1024L * 1024L
        val files = mutableListOf<File>()
        var totalBytes = 0L
        for (dir in imageCacheDirs()) {
            if (!dir.exists()) continue
            dir.walkTopDown().forEach { f ->
                if (f.isFile) {
                    files.add(f)
                    totalBytes += f.length()
                }
            }
        }
        if (totalBytes <= limitBytes) return

        // Delete oldest files first until below 85% of limit (avoid thrashing on next launch)
        val targetBytes = (limitBytes * 85L) / 100L
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (totalBytes <= targetBytes) break
            val len = f.length()
            if (f.delete()) {
                totalBytes -= len
            }
        }
        // Clean up empty chapter subdirectories
        for (dir in imageCacheDirs()) {
            if (!dir.exists()) continue
            dir.listFiles()?.forEach { sub ->
                if (sub.isDirectory && sub.listFiles().isNullOrEmpty()) {
                    sub.delete()
                }
            }
        }
    }

    /** Clear all cached reading images and chapter metadata immediately. */
    fun clearReadingCache() {
        for (dir in imageCacheDirs()) {
            dir.deleteRecursively()
        }
        albumsDir.listFiles()?.forEach { it.delete() }
        photosDir.listFiles()?.forEach { it.delete() }
    }

    // ---- Backup / Restore helpers (history + reading progress) ----

    fun exportReadingProgressJson(): JSONObject {
        synchronized(progressLock) {
            if (!progressFile.exists()) return JSONObject()
            return try {
                JSONObject(progressFile.readText())
            } catch (_: Exception) {
                JSONObject()
            }
        }
    }

    fun importReadingProgressJson(root: JSONObject) {
        synchronized(progressLock) {
            val tmp = File(persistentDir, "reading_progress.json.tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(progressFile)) {
                tmp.copyTo(progressFile, overwrite = true)
                tmp.delete()
            }
            _progressVersion.value += 1
        }
    }

    fun exportHistoryJson(): JSONArray {
        val arr = JSONArray()
        getHistory().forEach { arr.put(it) }
        return arr
    }

    fun importHistoryJson(arr: JSONArray) {
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        val tmp = File(persistentDir, "history.json.tmp")
        val outArr = JSONArray()
        items.take(maxHistorySize).forEach { outArr.put(it) }
        tmp.writeText(
            JSONObject().apply {
                put("items", outArr)
                put("cached_at", System.currentTimeMillis())
            }.toString()
        )
        if (!tmp.renameTo(historyFile)) {
            tmp.copyTo(historyFile, overwrite = true)
            tmp.delete()
        }
        _historyVersion.value += 1
    }

    // ---- Helpers ----

    private fun readItemList(file: File): List<ComicItem>? {
        return try {
            val json = JSONObject(file.readText())
            val arr = json.optJSONArray("items") ?: return null
            (0 until arr.length()).map { i ->
                val item = arr.getJSONObject(i)
                ComicItem(
                    id = item.optString("id"),
                    title = item.optString("title"),
                    author = item.optString("author"),
                    coverUrl = item.optString("cover_url"),
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}

private fun ComicItem.toJson() = JSONObject().apply {
    put("id", id)
    put("title", title)
    put("author", author)
    put("cover_url", coverUrl)
}
