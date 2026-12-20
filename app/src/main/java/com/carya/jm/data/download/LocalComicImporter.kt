package com.carya.jm.data.download

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.carya.jm.data.model.Episode
import com.carya.jm.ui.reader.ImageDescrambler
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

data class LocalImportResult(
    val ok: Boolean,
    val comic: DownloadedComic? = null,
    val error: String = "",
)

/**
 * 本地多格式漫画导入器（CBZ / ZIP / PDF）：
 * - 通过 Android SAF（无需危险存储权限）读取用户选择的本地漫画文件
 * - 严格防护 Zip-Slip 路径穿越与过大单文件风险
 * - 支持自动按子目录分章节导入，并生成本地封面以便在离线书架直接阅读
 */
object LocalComicImporter {

    private const val MAX_IMAGES_PER_IMPORT = 3000
    private const val MAX_SINGLE_ENTRY_BYTES = 40L * 1024L * 1024L

    fun importFromUri(context: Context, uri: Uri): LocalImportResult {
        val displayName = resolveDisplayName(context, uri)
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val title = displayName.substringBeforeLast('.').ifBlank { "本地漫画" }
        val albumId = "local_${System.currentTimeMillis()}"

        return try {
            when (ext) {
                "cbz", "zip" -> importArchive(context, uri, albumId, title)
                "pdf" -> importPdf(context, uri, albumId, title)
                else -> {
                    val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
                    when {
                        mime.contains("pdf") -> importPdf(context, uri, albumId, title)
                        mime.contains("zip") || mime.contains("cbz") || mime.contains("comicbook") ->
                            importArchive(context, uri, albumId, title)
                        else -> LocalImportResult(false, error = "暂不支持的文件格式（仅支持 CBZ / ZIP / PDF）")
                    }
                }
            }
        } catch (e: Exception) {
            try {
                DownloadManager.get().getOfflineDir(albumId).deleteRecursively()
            } catch (_: Exception) {
            }
            LocalImportResult(false, error = e.message ?: "导入失败")
        }
    }

    private fun importArchive(
        context: Context,
        uri: Uri,
        albumId: String,
        title: String,
    ): LocalImportResult {
        val dm = DownloadManager.get()
        val offlineDir = dm.getOfflineDir(albumId)

        // Group extracted entries by top-level subfolder (or "001" if flat)
        val chapterFolders = LinkedHashMap<String, String>() // rawFolder -> chapterId
        val chapterFileCounters = HashMap<String, Int>()
        var totalImages = 0
        var firstCoverPath = ""

        context.contentResolver.openInputStream(uri)?.buffered()?.use { rawIn ->
            ZipInputStream(rawIn).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && totalImages < MAX_IMAGES_PER_IMPORT) {
                        val rawName = entry.name.replace('\\', '/').trimStart('/')
                        if (!rawName.contains("..") &&
                            !rawName.startsWith("__MACOSX/") &&
                            !rawName.substringAfterLast('/').startsWith(".")
                        ) {
                            val fileName = rawName.substringAfterLast('/')
                            val imgExt = fileName.substringAfterLast('.', "").lowercase()
                            if (imgExt in ImageDescrambler.SUPPORTED_IMAGE_EXTENSIONS) {
                                val folderKey = if (rawName.contains('/')) {
                                    rawName.substringBeforeLast('/').substringAfterLast('/')
                                } else {
                                    "默认章节"
                                }
                                val chapterId = chapterFolders.getOrPut(folderKey) {
                                    String.format("ch_%03d", chapterFolders.size + 1)
                                }
                                val chapterDir = File(offlineDir, chapterId).also { it.mkdirs() }
                                val seq = (chapterFileCounters[chapterId] ?: 0) + 1
                                chapterFileCounters[chapterId] = seq

                                val safeFile = sanitizeEntryName(fileName, seq, imgExt)
                                val outFile = File(chapterDir, safeFile).canonicalFile
                                val chapterCanonical = chapterDir.canonicalPath + File.separator
                                if (outFile.path.startsWith(chapterCanonical)) {
                                    var written = 0L
                                    FileOutputStream(outFile).use { fos ->
                                        val buf = ByteArray(16 * 1024)
                                        while (true) {
                                            val n = zis.read(buf)
                                            if (n <= 0) break
                                            written += n
                                            if (written > MAX_SINGLE_ENTRY_BYTES) {
                                                throw IllegalStateException("压缩包内单张图片体积过大")
                                            }
                                            fos.write(buf, 0, n)
                                        }
                                    }
                                    if (written > 32L) {
                                        totalImages++
                                        if (firstCoverPath.isEmpty()) {
                                            firstCoverPath = outFile.absolutePath
                                        }
                                    } else {
                                        outFile.delete()
                                    }
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } ?: return LocalImportResult(false, error = "无法读取所选文件")

        if (totalImages == 0) {
            offlineDir.deleteRecursively()
            return LocalImportResult(false, error = "压缩包中未发现可阅读的图片文件")
        }

        val episodes = chapterFolders.entries.mapIndexed { idx, (folderTitle, chapterId) ->
            Episode(
                id = chapterId,
                index = (idx + 1).toString(),
                title = if (chapterFolders.size == 1 && folderTitle == "默认章节") title else folderTitle,
            )
        }

        val comic = DownloadedComic(
            albumId = albumId,
            title = title,
            author = "本地导入 (${episodes.size} 章)",
            coverUrl = firstCoverPath,
            episodes = episodes,
            downloadDate = System.currentTimeMillis(),
            totalImages = totalImages,
        )
        dm.addDownload(comic)
        return LocalImportResult(true, comic = comic)
    }

    private fun importPdf(
        context: Context,
        uri: Uri,
        albumId: String,
        title: String,
    ): LocalImportResult {
        val dm = DownloadManager.get()
        val chapterId = "ch_001"
        val chapterDir = dm.getOfflineChapterDir(albumId, chapterId)

        val tmpPdf = File(context.cacheDir, "import_$albumId.pdf")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpPdf).use { output -> input.copyTo(output) }
            } ?: return LocalImportResult(false, error = "无法读取 PDF 文件")

            var totalImages = 0
            var firstCoverPath = ""

            ParcelFileDescriptor.open(tmpPdf, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val count = renderer.pageCount.coerceAtMost(MAX_IMAGES_PER_IMPORT)
                    if (count <= 0) {
                        dm.getOfflineDir(albumId).deleteRecursively()
                        return LocalImportResult(false, error = "PDF 文件为空")
                    }
                    for (i in 0 until count) {
                        renderer.openPage(i).use { page ->
                            val targetW = (page.width * 2).coerceIn(720, 1440)
                            val targetH = ((page.height.toFloat() / page.width.coerceAtLeast(1).toFloat()) * targetW)
                                .toInt().coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                            try {
                                val canvas = Canvas(bmp)
                                canvas.drawColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                                val outFile = File(chapterDir, String.format("%05d.webp", i + 1))
                                FileOutputStream(outFile).use { fos ->
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                        bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, fos)
                                    } else {
                                        @Suppress("DEPRECATION")
                                        bmp.compress(Bitmap.CompressFormat.WEBP, 90, fos)
                                    }
                                }
                                totalImages++
                                if (firstCoverPath.isEmpty()) {
                                    firstCoverPath = outFile.absolutePath
                                }
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                }
            }

            val comic = DownloadedComic(
                albumId = albumId,
                title = title,
                author = "本地 PDF 导入",
                coverUrl = firstCoverPath,
                episodes = listOf(Episode(id = chapterId, index = "1", title = title)),
                downloadDate = System.currentTimeMillis(),
                totalImages = totalImages,
            )
            dm.addDownload(comic)
            return LocalImportResult(true, comic = comic)
        } finally {
            tmpPdf.delete()
        }
    }

    private fun sanitizeEntryName(original: String, seq: Int, ext: String): String {
        val base = original.substringBeforeLast('.')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(64)
            .ifEmpty { String.format("%05d", seq) }
        return "${String.format("%05d", seq)}_$base.$ext"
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
