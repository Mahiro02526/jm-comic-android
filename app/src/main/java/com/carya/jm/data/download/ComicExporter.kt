package com.carya.jm.data.download

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.carya.jm.data.model.Episode
import com.carya.jm.ui.reader.ImageDescrambler
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ExportProgress(
    val currentChapter: Int,
    val totalChapters: Int,
    val currentPage: Int,
    val totalPages: Int,
    val message: String,
)

/**
 * Mihon 风格的分章节漫画导出与格式转换器：
 * - 默认按章节独立导出至 `Downloads/JM/<漫画名>/<001_章节名>.<格式>`，不将多章节强行合并为巨型单文件。
 * - 支持目录章节、懒加载 CBZ/ZIP 章节、懒加载 PDF 章节三种离线存储格式。
 * - 完整支持逐页进度回调与即时取消（CancellationException），且对 PDF 强制分章避免大文件内存溢出/卡死。
 */
object ComicExporter {

    const val EXPORT_NONE = "none"
    const val EXPORT_CBZ = "cbz"
    const val EXPORT_ZIP = "zip"
    const val EXPORT_PDF = "pdf"
    const val EXPORT_EPUB = "epub"

    fun sanitizeTitle(title: String): String {
        val cleaned = title
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim('.', ' ')
        return cleaned.ifEmpty { "comic" }
    }

    /**
     * 解析单个章节目录中的所有页文件（支持普通图片目录、懒加载 CBZ/ZIP 清单与 PDF 清单）。
     * 若为压缩包/PDF 章节，会按需解包/渲染至临时目录，用完后由调用方清理。
     */
    private fun materializeChapterImages(
        chapterDir: File,
        tempWorkDir: File,
        isCancelled: () -> Boolean,
    ): List<File> {
        val archiveManifest = File(chapterDir, DownloadManager.ARCHIVE_MANIFEST_NAME)
        if (archiveManifest.isFile) {
            val json = JSONObject(archiveManifest.readText())
            val archiveFile = File(json.optString("archive", ""))
            val entries = json.optJSONArray("entries") ?: return emptyList()
            if (!archiveFile.isFile) return emptyList()
            val outList = ArrayList<File>(entries.length())
            for (i in 0 until entries.length()) {
                if (isCancelled()) throw CancellationException("已取消")
                val entryName = entries.optString(i)
                val ext = entryName.substringAfterLast('.', "jpg").lowercase()
                val outFile = File(tempWorkDir, String.format("%05d.%s", i + 1, ext))
                if (LocalArchiveReader.extractZipEntry(archiveFile, entryName, outFile)) {
                    outList.add(outFile)
                }
            }
            return outList
        }

        val pdfManifest = File(chapterDir, DownloadManager.PDF_MANIFEST_NAME)
        if (pdfManifest.isFile) {
            val json = JSONObject(pdfManifest.readText())
            val pdfFile = File(json.optString("pdf", ""))
            val count = json.optInt("page_count", 0)
            if (!pdfFile.isFile || count <= 0) return emptyList()
            val outList = ArrayList<File>(count)
            for (i in 0 until count) {
                if (isCancelled()) throw CancellationException("已取消")
                val outFile = File(tempWorkDir, String.format("%05d.webp", i + 1))
                if (LocalArchiveReader.renderPdfPage(pdfFile, i, outFile, maxWidth = 1200)) {
                    outList.add(outFile)
                }
            }
            return outList
        }

        return chapterDir.listFiles()
            ?.filter { ImageDescrambler.isSupportedImageFile(it) }
            ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
            ?: emptyList()
    }

    /**
     * 对指定章节目录下的已下载图片执行格式转换（带逐页进度回调与取消检查）。
     */
    fun convertChapterImages(
        chapterDirs: List<Pair<Episode, File>>,
        targetFormat: String,
        quality: Int = 92,
        isCancelled: () -> Boolean = { false },
        onProgress: (ExportProgress) -> Unit = {},
    ): Int {
        if (targetFormat == ImageDescrambler.TARGET_ORIGINAL || chapterDirs.isEmpty()) return 0
        var converted = 0
        val totalChapters = chapterDirs.size

        chapterDirs.forEachIndexed { chIdx, (ep, dir) ->
            if (isCancelled()) throw CancellationException("已取消")
            val images = dir.listFiles()
                ?.filter { ImageDescrambler.isSupportedImageFile(it) }
                ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
                ?: return@forEachIndexed
            val chName = ep.title.ifBlank { "第 ${ep.index} 话" }

            images.forEachIndexed { imgIdx, img ->
                if (isCancelled()) throw CancellationException("已取消")
                onProgress(
                    ExportProgress(
                        currentChapter = chIdx + 1,
                        totalChapters = totalChapters,
                        currentPage = imgIdx + 1,
                        totalPages = images.size,
                        message = "正在转换格式：$chName (${imgIdx + 1}/${images.size})",
                    )
                )

                val targetName = ImageDescrambler.targetFileName(img.name, targetFormat)
                val targetFile = File(dir, targetName)
                if (targetFile.absolutePath == img.absolutePath) return@forEachIndexed

                val tmpFile = File(dir, ".conv_$targetName")
                val ok = ImageDescrambler.descramble(
                    rawPath = img.absolutePath,
                    outputPath = tmpFile.absolutePath,
                    num = 0,
                    targetFormat = targetFormat,
                    quality = quality,
                )
                if (ok && tmpFile.exists()) {
                    img.delete()
                    if (targetFile.exists()) targetFile.delete()
                    if (!tmpFile.renameTo(targetFile)) {
                        tmpFile.copyTo(targetFile, overwrite = true)
                        tmpFile.delete()
                    }
                    converted++
                } else {
                    tmpFile.delete()
                }
            }
        }
        return converted
    }

    /**
     * 导出指定章节到设备公共下载目录：
     * - 分章模式（默认）：`Downloads/JM/<漫画名>/<001_章节名>.<格式>`
     * - 合并模式：`Downloads/JM/<漫画名>.<格式>`（PDF 多章节自动安全分章，防止内存爆炸/卡死）
     */
    fun exportChaptersToDownloads(
        context: Context,
        title: String,
        author: String,
        chapterDirs: List<Pair<Episode, File>>,
        exportFormat: String,
        perChapter: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgress: (ExportProgress) -> Unit = {},
    ): Int {
        if (exportFormat == EXPORT_NONE || chapterDirs.isEmpty()) return 0

        // PDF buffers all pages in native memory until writeTo(): ALWAYS split per chapter when exporting >1 chapters
        val effectivePerChapter = perChapter || (exportFormat == EXPORT_PDF && chapterDirs.size > 1)
        val safeMangaTitle = sanitizeTitle(title)
        val subFolder = if (effectivePerChapter) "JM/$safeMangaTitle" else "JM"

        val groups: List<Pair<String, List<Pair<Episode, File>>>> = if (effectivePerChapter) {
            chapterDirs.mapIndexed { idx, pair ->
                val ep = pair.first
                val epLabel = sanitizeTitle(ep.title.ifBlank { "第${ep.index.ifBlank { (idx + 1).toString() }}话" })
                val prefix = String.format("%03d", ep.index.toIntOrNull() ?: (idx + 1))
                "${prefix}_$epLabel" to listOf(pair)
            }
        } else {
            listOf(safeMangaTitle to chapterDirs)
        }

        val totalGroups = groups.size
        var exportedCount = 0

        for ((groupIdx, pair) in groups.withIndex()) {
            if (isCancelled()) throw CancellationException("已取消")
            val (baseName, group) = pair
            val tempStage = File(context.cacheDir, "export_stage_${System.nanoTime()}").also { it.mkdirs() }
            try {
                val materialized = group.mapIndexed { chIdx, (ep, dir) ->
                    val chTmp = File(tempStage, "ch_$chIdx").also { it.mkdirs() }
                    ep to materializeChapterImages(dir, chTmp, isCancelled)
                }.filter { it.second.isNotEmpty() }

                if (materialized.isEmpty()) continue

                val groupLabel = if (effectivePerChapter) {
                    group.first().first.title.ifBlank { baseName }
                } else {
                    title
                }

                when (exportFormat) {
                    EXPORT_CBZ -> {
                        val file = createArchive(context, materialized, baseName, "cbz", groupIdx + 1, totalGroups, groupLabel, isCancelled, onProgress)
                        saveFileToDownloads(context, file, subFolder, baseName, "cbz", "application/vnd.comicbook+zip")
                        file.delete()
                        exportedCount++
                    }
                    EXPORT_ZIP -> {
                        val file = createArchive(context, materialized, baseName, "zip", groupIdx + 1, totalGroups, groupLabel, isCancelled, onProgress)
                        saveFileToDownloads(context, file, subFolder, baseName, "zip", "application/zip")
                        file.delete()
                        exportedCount++
                    }
                    EXPORT_PDF -> {
                        val file = createPdf(context, materialized, baseName, groupIdx + 1, totalGroups, groupLabel, isCancelled, onProgress)
                        saveFileToDownloads(context, file, subFolder, baseName, "pdf", "application/pdf")
                        file.delete()
                        exportedCount++
                    }
                    EXPORT_EPUB -> {
                        val file = createEpub(context, materialized, baseName, title, author, groupIdx + 1, totalGroups, groupLabel, isCancelled, onProgress)
                        saveFileToDownloads(context, file, subFolder, baseName, "epub", "application/epub+zip")
                        file.delete()
                        exportedCount++
                    }
                }
            } finally {
                tempStage.deleteRecursively()
            }
        }
        return exportedCount
    }

    private fun createArchive(
        context: Context,
        chapters: List<Pair<Episode, List<File>>>,
        safeBaseName: String,
        ext: String,
        groupIdx: Int,
        totalGroups: Int,
        label: String,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress) -> Unit,
    ): File {
        val outDir = File(context.cacheDir, "export_out").also { it.mkdirs() }
        val archiveFile = File(outDir, "${safeBaseName}_${System.nanoTime()}.$ext")
        val totalPages = chapters.sumOf { it.second.size }
        var writtenPages = 0

        try {
            ZipOutputStream(archiveFile.outputStream().buffered()).use { zos ->
                // Images (WebP/JPG/PNG) are already compressed — STORED (level 0) is 5x faster & prevents CPU freeze!
                zos.setLevel(0)
                chapters.forEachIndexed { idx, (ep, images) ->
                    val folderName = if (chapters.size == 1) {
                        ""
                    } else {
                        val safeEp = sanitizeTitle(ep.title.ifBlank { "Chapter_${ep.index}" })
                        String.format("%03d_%s/", idx + 1, safeEp)
                    }
                    for (img in images) {
                        if (isCancelled()) throw CancellationException("已取消")
                        writtenPages++
                        onProgress(
                            ExportProgress(
                                currentChapter = groupIdx,
                                totalChapters = totalGroups,
                                currentPage = writtenPages,
                                totalPages = totalPages,
                                message = "正在打包 ${ext.uppercase()}：$label ($writtenPages/$totalPages)",
                            )
                        )
                        zos.putNextEntry(ZipEntry(folderName + img.name))
                        FileInputStream(img).use { fis -> fis.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            }
            return archiveFile
        } catch (e: Throwable) {
            archiveFile.delete()
            throw e
        }
    }

    private fun createPdf(
        context: Context,
        chapters: List<Pair<Episode, List<File>>>,
        safeBaseName: String,
        groupIdx: Int,
        totalGroups: Int,
        label: String,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress) -> Unit,
    ): File {
        val outDir = File(context.cacheDir, "export_out").also { it.mkdirs() }
        val pdfFile = File(outDir, "${safeBaseName}_${System.nanoTime()}.pdf")
        val totalPages = chapters.sumOf { it.second.size }
        val pdf = PdfDocument()
        var pageNumber = 1

        try {
            for ((_, images) in chapters) {
                for (img in images) {
                    if (isCancelled()) throw CancellationException("已取消")
                    onProgress(
                        ExportProgress(
                            currentChapter = groupIdx,
                            totalChapters = totalGroups,
                            currentPage = pageNumber,
                            totalPages = totalPages,
                            message = "正在生成 PDF：$label ($pageNumber/$totalPages)",
                        )
                    )

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(img.absolutePath, bounds)

                    // Cap PDF page width at 1080px so native memory stays well within mobile limits
                    val maxWidth = 1080
                    val bmp = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        var sample = 1
                        while (bounds.outWidth / (sample * 2) >= maxWidth) {
                            sample *= 2
                        }
                        val decodeOpts = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                        }
                        BitmapFactory.decodeFile(img.absolutePath, decodeOpts)
                    } else {
                        ImageDescrambler.decodeBitmapMultiFormat(img.absolutePath)
                    } ?: continue

                    try {
                        val pageW = bmp.width.coerceAtMost(maxWidth)
                        val pageH = ((bmp.height.toFloat() / bmp.width.coerceAtLeast(1).toFloat()) * pageW)
                            .toInt().coerceAtLeast(1)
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
            return pdfFile
        } catch (e: Throwable) {
            pdfFile.delete()
            throw e
        } finally {
            pdf.close()
        }
    }

    private fun createEpub(
        context: Context,
        chapters: List<Pair<Episode, List<File>>>,
        safeBaseName: String,
        displayTitle: String,
        author: String,
        groupIdx: Int,
        totalGroups: Int,
        label: String,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress) -> Unit,
    ): File {
        val outDir = File(context.cacheDir, "export_out").also { it.mkdirs() }
        val epubFile = File(outDir, "${safeBaseName}_${System.nanoTime()}.epub")
        val bookUid = "urn:uuid:${UUID.randomUUID()}"
        val xmlTitle = escapeXml(if (totalGroups > 1) "$displayTitle - $label" else displayTitle.ifBlank { safeBaseName })
        val xmlAuthor = escapeXml(author.ifBlank { "Unknown" })

        data class EpubPage(
            val index: Int,
            val imgFile: File,
            val imgHref: String,
            val mediaType: String,
            val xhtmlHref: String,
            val chapterLabel: String?,
        )

        val pages = mutableListOf<EpubPage>()
        var pageSeq = 1
        chapters.forEachIndexed { chIdx, (ep, images) ->
            val chLabel = ep.title.ifBlank { "第 ${ep.index.ifBlank { (chIdx + 1).toString() }} 话" }
            images.forEachIndexed { imgIdx, img ->
                val ext = img.extension.lowercase().ifBlank { "jpg" }
                val mime = when (ext) {
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    "gif" -> "image/gif"
                    "avif" -> "image/avif"
                    else -> "image/jpeg"
                }
                val numStr = String.format("%05d", pageSeq)
                pages.add(
                    EpubPage(
                        index = pageSeq,
                        imgFile = img,
                        imgHref = "images/p_$numStr.$ext",
                        mediaType = mime,
                        xhtmlHref = "pages/p_$numStr.xhtml",
                        chapterLabel = if (imgIdx == 0) chLabel else null,
                    )
                )
                pageSeq++
            }
        }

        try {
            ZipOutputStream(epubFile.outputStream().buffered()).use { zos ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                val mimeEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                }
                zos.putNextEntry(mimeEntry)
                zos.write(mimeBytes)
                zos.closeEntry()

                writeZipText(
                    zos,
                    "META-INF/container.xml",
                    """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>""",
                )
                writeZipText(
                    zos,
                    "OEBPS/style.css",
                    """html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; text-align: center; }
img { max-width: 100%; max-height: 100%; width: auto; height: auto; display: block; margin: 0 auto; }""",
                )

                for (p in pages) {
                    if (isCancelled()) throw CancellationException("已取消")
                    onProgress(
                        ExportProgress(
                            currentChapter = groupIdx,
                            totalChapters = totalGroups,
                            currentPage = p.index,
                            totalPages = pages.size,
                            message = "正在生成 EPUB：$label (${p.index}/${pages.size})",
                        )
                    )
                    zos.putNextEntry(ZipEntry("OEBPS/${p.imgHref}"))
                    FileInputStream(p.imgFile).use { it.copyTo(zos) }
                    zos.closeEntry()

                    writeZipText(
                        zos,
                        "OEBPS/${p.xhtmlHref}",
                        """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml">
<head>
  <meta charset="utf-8"/>
  <title>$xmlTitle - ${p.index}</title>
  <link rel="stylesheet" type="text/css" href="../style.css"/>
</head>
<body>
  <img src="../${p.imgHref}" alt="Page ${p.index}"/>
</body>
</html>""",
                    )
                }

                val navItems = buildString {
                    val chapterEntries = pages.filter { it.chapterLabel != null }
                    if (chapterEntries.isNotEmpty()) {
                        for (ce in chapterEntries) {
                            append("      <li><a href=\"${ce.xhtmlHref}\">${escapeXml(ce.chapterLabel!!)}</a></li>\n")
                        }
                    } else if (pages.isNotEmpty()) {
                        append("      <li><a href=\"${pages.first().xhtmlHref}\">$xmlTitle</a></li>\n")
                    }
                }
                writeZipText(
                    zos,
                    "OEBPS/nav.xhtml",
                    """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><meta charset="utf-8"/><title>目录</title></head>
<body>
  <nav epub:type="toc" id="toc">
    <h1>$xmlTitle</h1>
    <ol>
$navItems    </ol>
  </nav>
</body>
</html>""",
                )

                val manifest = buildString {
                    append("    <item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
                    append("    <item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>\n")
                    pages.forEachIndexed { i, p ->
                        val coverProp = if (i == 0) " properties=\"cover-image\"" else ""
                        append("    <item id=\"img_${p.index}\" href=\"${p.imgHref}\" media-type=\"${p.mediaType}\"$coverProp/>\n")
                        append("    <item id=\"page_${p.index}\" href=\"${p.xhtmlHref}\" media-type=\"application/xhtml+xml\"/>\n")
                    }
                }
                val spine = buildString {
                    for (p in pages) {
                        append("    <itemref idref=\"page_${p.index}\"/>\n")
                    }
                }
                writeZipText(
                    zos,
                    "OEBPS/content.opf",
                    """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="pub-id">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="pub-id">$bookUid</dc:identifier>
    <dc:title>$xmlTitle</dc:title>
    <dc:creator>$xmlAuthor</dc:creator>
    <dc:language>zh</dc:language>
    <meta property="dcterms:modified">2026-01-01T00:00:00Z</meta>
  </metadata>
  <manifest>
$manifest  </manifest>
  <spine>
$spine  </spine>
</package>""",
                )
            }
            return epubFile
        } catch (e: Throwable) {
            epubFile.delete()
            throw e
        }
    }

    private fun writeZipText(zos: ZipOutputStream, entryName: String, content: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun saveFileToDownloads(
        context: Context,
        file: File,
        relativeSubFolder: String,
        safeBaseName: String,
        ext: String,
        mimeType: String,
    ) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$safeBaseName.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$relativeSubFolder")
            }
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = context.contentResolver.insert(collection, values) ?: return
        context.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(file).use { fis -> fis.copyTo(out) }
        }
    }
}
