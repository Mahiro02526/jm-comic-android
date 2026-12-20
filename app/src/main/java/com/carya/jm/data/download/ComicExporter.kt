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
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 统一的多格式漫画导出与转换器：
 * 支持 CBZ / ZIP / PDF / EPUB 导出，支持整本合并或按章节独立输出，
 * 以及对已下载离线图片执行格式重编码（WebP / JPG / PNG）。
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
     * 对指定章节目录下的已下载图片执行格式转换（例如将 WebP 转为 JPG 或 PNG）。
     * 返回成功转换的文件数。
     */
    fun convertChapterImages(
        chapterDirs: List<Pair<Episode, File>>,
        targetFormat: String,
        quality: Int = 92,
    ): Int {
        if (targetFormat == ImageDescrambler.TARGET_ORIGINAL) return 0
        var converted = 0
        for ((_, dir) in chapterDirs) {
            val images = dir.listFiles()
                ?.filter { ImageDescrambler.isSupportedImageFile(it) }
                ?.sortedBy { it.name }
                ?: continue
            for (img in images) {
                val targetName = ImageDescrambler.targetFileName(img.name, targetFormat)
                val targetFile = File(dir, targetName)
                if (targetFile.absolutePath == img.absolutePath) continue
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
     * 导出指定章节到设备公共下载目录（Downloads/JM/）。
     *
     * @param exportFormat cbz / zip / pdf / epub
     * @param perChapter true 时按章节分别生成独立文件；false 时整本合并为单个文件
     * @return 实际导出的文件数量
     */
    fun exportChaptersToDownloads(
        context: Context,
        title: String,
        author: String,
        chapterDirs: List<Pair<Episode, File>>,
        exportFormat: String,
        perChapter: Boolean = false,
    ): Int {
        if (exportFormat == EXPORT_NONE || chapterDirs.isEmpty()) return 0

        val groups: List<Pair<String, List<Pair<Episode, File>>>> = if (perChapter && chapterDirs.size > 1) {
            chapterDirs.mapIndexed { idx, pair ->
                val epLabel = sanitizeTitle(pair.first.title.ifBlank { "Chapter_${pair.first.index.ifBlank { (idx + 1).toString() }}" })
                "${sanitizeTitle(title)}_${String.format("%03d", idx + 1)}_$epLabel" to listOf(pair)
            }
        } else {
            listOf(sanitizeTitle(title) to chapterDirs)
        }

        var exportedCount = 0
        for ((baseName, group) in groups) {
            when (exportFormat) {
                EXPORT_CBZ -> {
                    val file = createArchive(context, group, baseName, "cbz")
                    saveFileToDownloads(context, file, baseName, "cbz", "application/vnd.comicbook+zip")
                    exportedCount++
                }
                EXPORT_ZIP -> {
                    val file = createArchive(context, group, baseName, "zip")
                    saveFileToDownloads(context, file, baseName, "zip", "application/zip")
                    exportedCount++
                }
                EXPORT_PDF -> {
                    val file = createPdf(context, group, baseName)
                    saveFileToDownloads(context, file, baseName, "pdf", "application/pdf")
                    exportedCount++
                }
                EXPORT_EPUB -> {
                    val file = createEpub(context, group, baseName, title, author)
                    saveFileToDownloads(context, file, baseName, "epub", "application/epub+zip")
                    exportedCount++
                }
            }
        }
        return exportedCount
    }

    private fun createArchive(
        context: Context,
        chapterDirs: List<Pair<Episode, File>>,
        safeBaseName: String,
        ext: String,
    ): File {
        val downloadsDir = File(context.filesDir, "downloads").also { it.mkdirs() }
        val archiveFile = File(downloadsDir, "$safeBaseName.$ext")

        ZipOutputStream(archiveFile.outputStream().buffered()).use { zos ->
            chapterDirs.forEachIndexed { idx, (ep, dir) ->
                val folderName = if (chapterDirs.size == 1) {
                    ""
                } else {
                    val safeEp = sanitizeTitle(ep.title.ifBlank { "Chapter_${ep.index}" })
                    String.format("%03d_%s/", idx + 1, safeEp)
                }
                val images = dir.listFiles()
                    ?.filter { ImageDescrambler.isSupportedImageFile(it) }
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

    private fun createPdf(
        context: Context,
        chapterDirs: List<Pair<Episode, File>>,
        safeBaseName: String,
    ): File {
        val downloadsDir = File(context.filesDir, "downloads").also { it.mkdirs() }
        val pdfFile = File(downloadsDir, "$safeBaseName.pdf")

        val pdf = PdfDocument()
        var pageNumber = 1
        try {
            for ((_, dir) in chapterDirs) {
                val images = dir.listFiles()
                    ?.filter { ImageDescrambler.isSupportedImageFile(it) }
                    ?.sortedBy { it.name }
                    ?: continue
                for (img in images) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(img.absolutePath, bounds)

                    val maxWidth = 1200
                    val bmp = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        var sample = 1
                        while (bounds.outWidth / (sample * 2) >= maxWidth) {
                            sample *= 2
                        }
                        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                        BitmapFactory.decodeFile(img.absolutePath, decodeOpts)
                    } else {
                        ImageDescrambler.decodeBitmapMultiFormat(img.absolutePath)
                    } ?: continue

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

    /**
     * 生成标准 EPUB 3 固定版面漫画电子书（兼容 Apple Books / Kindle / Moon+ / 静读天下等阅读器）。
     */
    private fun createEpub(
        context: Context,
        chapterDirs: List<Pair<Episode, File>>,
        safeBaseName: String,
        displayTitle: String,
        author: String,
    ): File {
        val downloadsDir = File(context.filesDir, "downloads").also { it.mkdirs() }
        val epubFile = File(downloadsDir, "$safeBaseName.epub")

        val bookUid = "urn:uuid:${UUID.randomUUID()}"
        val xmlTitle = escapeXml(displayTitle.ifBlank { safeBaseName })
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
        chapterDirs.forEachIndexed { chIdx, (ep, dir) ->
            val images = dir.listFiles()
                ?.filter { ImageDescrambler.isSupportedImageFile(it) }
                ?.sortedBy { it.name }
                ?: emptyList()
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

        ZipOutputStream(epubFile.outputStream().buffered()).use { zos ->
            // 1. EPUB spec requires uncompressed 'mimetype' as the very first entry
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

            // 2. META-INF/container.xml
            val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"""
            writeZipText(zos, "META-INF/container.xml", containerXml)

            // 3. OEBPS/style.css
            val styleCss = """html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; text-align: center; }
img { max-width: 100%; max-height: 100%; width: auto; height: auto; display: block; margin: 0 auto; }"""
            writeZipText(zos, "OEBPS/style.css", styleCss)

            // 4. Write images + XHTML page wrappers
            for (p in pages) {
                zos.putNextEntry(ZipEntry("OEBPS/${p.imgHref}"))
                FileInputStream(p.imgFile).use { it.copyTo(zos) }
                zos.closeEntry()

                val pageXhtml = """<?xml version="1.0" encoding="UTF-8"?>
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
</html>"""
                writeZipText(zos, "OEBPS/${p.xhtmlHref}", pageXhtml)
            }

            // 5. OEBPS/nav.xhtml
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
            val navXhtml = """<?xml version="1.0" encoding="UTF-8"?>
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
</html>"""
            writeZipText(zos, "OEBPS/nav.xhtml", navXhtml)

            // 6. OEBPS/content.opf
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
            val opf = """<?xml version="1.0" encoding="UTF-8"?>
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
</package>"""
            writeZipText(zos, "OEBPS/content.opf", opf)
        }

        return epubFile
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
        safeBaseName: String,
        ext: String,
        mimeType: String,
    ) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$safeBaseName.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/JM")
            }
        }
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = context.contentResolver.insert(collection, values) ?: return
        context.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(file).use { fis -> fis.copyTo(out) }
        }
    }
}
