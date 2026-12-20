package com.carya.jm.data.download

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.carya.jm.data.model.Episode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class LocalImportResult(
    val ok: Boolean,
    val comic: DownloadedComic? = null,
    val error: String = "",
)

/**
 * Mihon 风格零卡顿本地漫画导入器（CBZ / ZIP / PDF）：
 * - 支持一次选择多个章节文件（例如同时选中 10 个 .cbz 章节，自动按自然顺序编入同一本漫画的可选章节）
 * - 支持单个包含多章节子目录的 CBZ/ZIP 自动拆分为独立可选章节
 * - 采用懒加载索引（仅复制原始归档 + 索引 ZIP 中央目录 / PDF 页数 + 提取首图作封面），
 *   秒级导入且阅读时按需流式解码，彻底消除导入与打开卡顿！
 */
object LocalComicImporter {

    fun importFromUri(context: Context, uri: Uri): LocalImportResult =
        importUris(context, listOf(uri))

    /**
     * 导入一个或多个本地文件（CBZ / ZIP / PDF）。
     * 若传入 [targetAlbumId]，将新文件作为新章节追加到该已有漫画中。
     */
    fun importUris(
        context: Context,
        uris: List<Uri>,
        targetAlbumId: String? = null,
        onStatus: (String) -> Unit = {},
    ): LocalImportResult {
        if (uris.isEmpty()) return LocalImportResult(false, error = "未选择任何文件")

        val dm = DownloadManager.get()
        val existingComic = targetAlbumId?.let { dm.getComic(it) }
        val albumId = existingComic?.albumId ?: "local_${System.currentTimeMillis()}"
        val offlineDir = dm.getOfflineDir(albumId)

        // Resolve names & sort naturally so multi-selected "ch2.cbz" comes before "ch10.cbz"
        val namedUris = uris
            .map { uri -> uri to resolveDisplayName(context, uri) }
            .sortedWith(compareBy(NaturalOrderComparator) { it.second })

        val baseTitle = existingComic?.title?.ifBlank { null } ?: run {
            val firstBase = namedUris.first().second.substringBeforeLast('.').ifBlank { "本地漫画" }
            if (namedUris.size == 1) firstBase else inferSeriesTitle(namedUris.map { it.second })
        }

        val addedEpisodes = mutableListOf<Episode>()
        var nextIndex = (existingComic?.episodes?.size ?: 0) + 1
        var firstCoverPath = existingComic?.coverUrl.orEmpty()
        var totalAddedPages = 0

        try {
            namedUris.forEachIndexed { idx, (uri, displayName) ->
                onStatus("正在索引 (${idx + 1}/${namedUris.size})：$displayName")
                val ext = displayName.substringAfterLast('.', "").lowercase()
                val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
                val isPdf = ext == "pdf" || mime.contains("pdf")
                val isZip = ext in setOf("cbz", "zip") ||
                    mime.contains("zip") || mime.contains("cbz") || mime.contains("comicbook")

                if (!isPdf && !isZip) return@forEachIndexed

                val fileTitle = displayName.substringBeforeLast('.').ifBlank { "章节 $nextIndex" }

                if (isZip) {
                    val archivesDir = File(offlineDir, "_archives").also { it.mkdirs() }
                    val localArchive = File(archivesDir, "src_${System.nanoTime()}_${idx}.cbz")
                    copyUriToFile(context, uri, localArchive)

                    val chapterMap = LocalArchiveReader.inspectZipChapters(localArchive)
                    if (chapterMap.isEmpty()) {
                        localArchive.delete()
                        return@forEachIndexed
                    }

                    for ((folderTitle, entries) in chapterMap) {
                        val chId = "ch_${System.currentTimeMillis()}_${nextIndex}"
                        val chDir = dm.getOfflineChapterDir(albumId, chId)
                        val manifest = JSONObject().apply {
                            put("archive", localArchive.absolutePath)
                            put("entries", JSONArray(entries))
                        }
                        File(chDir, DownloadManager.ARCHIVE_MANIFEST_NAME).writeText(manifest.toString())

                        if (firstCoverPath.isBlank() && entries.isNotEmpty()) {
                            val coverExt = entries.first().substringAfterLast('.', "jpg").lowercase()
                            val coverFile = File(offlineDir, "cover.$coverExt")
                            if (LocalArchiveReader.extractZipEntry(localArchive, entries.first(), coverFile)) {
                                firstCoverPath = coverFile.absolutePath
                            }
                        }

                        val epTitle = if (chapterMap.size == 1) fileTitle else folderTitle
                        addedEpisodes.add(
                            Episode(
                                id = chId,
                                index = nextIndex.toString(),
                                title = epTitle,
                            )
                        )
                        totalAddedPages += entries.size
                        nextIndex++
                    }
                } else {
                    val chId = "ch_${System.currentTimeMillis()}_${nextIndex}"
                    val chDir = dm.getOfflineChapterDir(albumId, chId)
                    val localPdf = File(chDir, "source.pdf")
                    copyUriToFile(context, uri, localPdf)

                    val pageCount = LocalArchiveReader.countPdfPages(localPdf)
                    if (pageCount <= 0) {
                        chDir.deleteRecursively()
                        return@forEachIndexed
                    }

                    val manifest = JSONObject().apply {
                        put("pdf", localPdf.absolutePath)
                        put("page_count", pageCount)
                    }
                    File(chDir, DownloadManager.PDF_MANIFEST_NAME).writeText(manifest.toString())

                    if (firstCoverPath.isBlank()) {
                        val coverFile = File(offlineDir, "cover.webp")
                        if (LocalArchiveReader.renderPdfPage(localPdf, 0, coverFile, maxWidth = 720)) {
                            firstCoverPath = coverFile.absolutePath
                        }
                    }

                    addedEpisodes.add(
                        Episode(
                            id = chId,
                            index = nextIndex.toString(),
                            title = fileTitle,
                        )
                    )
                    totalAddedPages += pageCount
                    nextIndex++
                }
            }

            if (addedEpisodes.isEmpty()) {
                if (existingComic == null) offlineDir.deleteRecursively()
                return LocalImportResult(false, error = "所选文件中未发现可阅读的 CBZ / ZIP / PDF 漫画内容")
            }

            val comic = DownloadedComic(
                albumId = albumId,
                title = baseTitle,
                author = existingComic?.author ?: "本地漫画",
                coverUrl = firstCoverPath,
                episodes = addedEpisodes,
                downloadDate = System.currentTimeMillis(),
                totalImages = totalAddedPages,
            )
            dm.addDownload(comic)
            return LocalImportResult(true, comic = dm.getComic(albumId) ?: comic)
        } catch (e: Exception) {
            if (existingComic == null) {
                try {
                    offlineDir.deleteRecursively()
                } catch (_: Exception) {
                }
            }
            return LocalImportResult(false, error = e.message ?: "导入失败")
        }
    }

    private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
        dest.parentFile?.mkdirs()
        context.contentResolver.openInputStream(uri)?.buffered()?.use { input ->
            FileOutputStream(dest).buffered().use { output ->
                input.copyTo(output)
            }
        } ?: throw IllegalStateException("无法读取所选文件")
    }

    /** When user selects multiple chapter files (e.g. "Manga_001.cbz", "Manga_002.cbz"), infer shared prefix as series title. */
    private fun inferSeriesTitle(names: List<String>): String {
        val bases = names.map { it.substringBeforeLast('.') }
        if (bases.size < 2) return bases.firstOrNull().orEmpty().ifBlank { "本地漫画" }
        var prefix = bases.first()
        for (b in bases.drop(1)) {
            prefix = prefix.commonPrefixWith(b)
            if (prefix.isEmpty()) break
        }
        val cleaned = prefix.trimEnd('_', '-', ' ', '.', '第', '话', '章', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9')
        return if (cleaned.length >= 2) cleaned else bases.first()
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "local_comic.cbz" } ?: "local_comic.cbz"
    }
}
