package com.carya.jm.data.download

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import com.carya.jm.ui.reader.ImageDescrambler
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * Mihon-inspired lazy local archive & PDF page reader.
 *
 * - Reads CBZ/ZIP central directory in milliseconds without extracting the whole archive upfront.
 * - Extracts or renders individual pages on demand on Dispatchers.IO into a cache directory.
 * - Sorts entries & chapters with [NaturalOrderComparator] ("2.jpg" < "10.jpg").
 * - Guards strictly against Zip-Slip traversal and oversized single entries.
 */
object LocalArchiveReader {

    private const val MAX_ENTRY_BYTES = 45L * 1024L * 1024L

    /**
     * Inspect a CBZ/ZIP file and group supported image entry names by chapter folder.
     * Returns an ordered map of `chapterTitle -> naturally-sorted entryNames`.
     */
    fun inspectZipChapters(archiveFile: File): LinkedHashMap<String, List<String>> {
        val grouped = HashMap<String, MutableList<String>>()
        ZipFile(archiveFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val raw = entry.name.replace('\\', '/').trimStart('/')
                if (raw.contains("..") || raw.startsWith("__MACOSX/")) continue
                val fileName = raw.substringAfterLast('/')
                if (fileName.startsWith(".")) continue
                val ext = fileName.substringAfterLast('.', "").lowercase()
                if (ext !in ImageDescrambler.SUPPORTED_IMAGE_EXTENSIONS) continue

                val folder = if (raw.contains('/')) {
                    raw.substringBeforeLast('/').trim('/')
                } else {
                    ""
                }
                grouped.getOrPut(folder) { mutableListOf() }.add(entry.name)
            }
        }

        val sortedFolders = grouped.keys.sortedWith(NaturalOrderComparator)
        val result = LinkedHashMap<String, List<String>>()
        for (folder in sortedFolders) {
            val sortedEntries = grouped[folder].orEmpty().sortedWith(NaturalOrderComparator)
            if (sortedEntries.isNotEmpty()) {
                val displayFolder = folder.substringAfterLast('/').ifBlank { "正文" }
                val uniqueKey = if (displayFolder in result) folder else displayFolder
                result[uniqueKey] = sortedEntries
            }
        }
        return result
    }

    /** Lazily extract a single entry from a CBZ/ZIP file to [targetFile] atomically. */
    fun extractZipEntry(archiveFile: File, entryName: String, targetFile: File): Boolean {
        if (targetFile.exists() && targetFile.length() > 32L) return true
        return try {
            targetFile.parentFile?.mkdirs()
            val tmpFile = File(targetFile.parentFile, ".tmp_${targetFile.name}_${System.nanoTime()}")
            ZipFile(archiveFile).use { zip ->
                val entry = zip.getEntry(entryName) ?: return false
                if (entry.isDirectory) return false
                zip.getInputStream(entry).use { input ->
                    var total = 0L
                    FileOutputStream(tmpFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_ENTRY_BYTES) {
                                tmpFile.delete()
                                return false
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    if (total < 32L) {
                        tmpFile.delete()
                        return false
                    }
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Count pages in a PDF file without rendering any bitmaps (< 5ms). */
    fun countPdfPages(pdfFile: File): Int {
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer -> renderer.pageCount }
            }
        } catch (_: Exception) {
            0
        }
    }

    /** Lazily render a single 0-based PDF page to [targetFile] (WebP) on demand. */
    fun renderPdfPage(
        pdfFile: File,
        pageIndex: Int,
        targetFile: File,
        maxWidth: Int = 1440,
    ): Boolean {
        if (targetFile.exists() && targetFile.length() > 64L) return true
        return try {
            targetFile.parentFile?.mkdirs()
            val tmpFile = File(targetFile.parentFile, ".tmp_${targetFile.name}_${System.nanoTime()}")
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) return false
                    renderer.openPage(pageIndex).use { page ->
                        val targetW = (page.width * 2).coerceIn(720, maxWidth)
                        val targetH = ((page.height.toFloat() / page.width.coerceAtLeast(1).toFloat()) * targetW)
                            .toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(bmp)
                            canvas.drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            FileOutputStream(tmpFile).use { fos ->
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, fos)
                                } else {
                                    @Suppress("DEPRECATION")
                                    bmp.compress(Bitmap.CompressFormat.WEBP, 90, fos)
                                }
                            }
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
