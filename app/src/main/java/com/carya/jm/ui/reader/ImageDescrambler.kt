package com.carya.jm.ui.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import java.io.File
import java.io.FileOutputStream

/**
 * Descrambles a JM comic page image and saves the result to disk,
 * with optional output image format conversion ("original", "webp", "jpg", "png").
 */
object ImageDescrambler {

    private const val FORMAT_JPEG = 1
    private const val FORMAT_PNG = 2
    private const val FORMAT_WEBP = 3

    const val TARGET_ORIGINAL = "original"
    const val TARGET_WEBP = "webp"
    const val TARGET_JPG = "jpg"
    const val TARGET_PNG = "png"

    /**
     * Descramble [rawPath] and save to [outputPath].
     *
     * @param num strip count; 0 means no scramble
     * @param targetFormat "original" | "webp" | "jpg" | "png"
     * @return true on success, false on failure
     */
    fun descramble(
        rawPath: String,
        outputPath: String,
        num: Int,
        targetFormat: String = TARGET_ORIGINAL,
    ): Boolean {
        val desiredFormat = resolveFormat(rawPath, targetFormat)
        val sourceFormat = detectFormat(rawPath)

        if (num <= 0 && (targetFormat == TARGET_ORIGINAL || desiredFormat == sourceFormat)) {
            File(outputPath).parentFile?.mkdirs()
            File(rawPath).copyTo(File(outputPath), overwrite = true)
            return true
        }

        val input = BitmapFactory.decodeFile(rawPath) ?: return false

        return try {
            val bitmapToSave: Bitmap = if (num <= 0) {
                input
            } else {
                val w = input.width
                val h = input.height
                val config = input.config ?: Bitmap.Config.ARGB_8888
                val result = Bitmap.createBitmap(w, h, config)
                val canvas = Canvas(result)

                val move = h / num
                val over = h % num

                for (i in 0 until num) {
                    val stripHeight: Int
                    val ySrc: Int
                    val yDst: Int

                    if (i == 0) {
                        stripHeight = move + over
                        ySrc = h - move - over
                        yDst = 0
                    } else {
                        stripHeight = move
                        ySrc = h - move * (i + 1) - over
                        yDst = move * i + over
                    }

                    val srcRect = Rect(0, ySrc, w, ySrc + stripHeight)
                    val dstRect = Rect(0, yDst, w, yDst + stripHeight)
                    canvas.drawBitmap(input, srcRect, dstRect, null)
                }
                result
            }

            try {
                File(outputPath).parentFile?.mkdirs()
                FileOutputStream(outputPath).use { out ->
                    when (desiredFormat) {
                        FORMAT_JPEG -> bitmapToSave.compress(Bitmap.CompressFormat.JPEG, 92, out)
                        FORMAT_PNG -> bitmapToSave.compress(Bitmap.CompressFormat.PNG, 100, out)
                        else -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                bitmapToSave.compress(Bitmap.CompressFormat.WEBP_LOSSY, 92, out)
                            } else {
                                @Suppress("DEPRECATION")
                                bitmapToSave.compress(Bitmap.CompressFormat.WEBP, 92, out)
                            }
                        }
                    }
                }
            } finally {
                if (bitmapToSave !== input) {
                    bitmapToSave.recycle()
                }
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            input.recycle()
        }
    }

    /** Compute the target filename after applying [targetFormat]. */
    fun targetFileName(originalName: String, targetFormat: String): String {
        if (targetFormat == TARGET_ORIGINAL) return originalName
        val base = originalName.substringBeforeLast('.', originalName)
        val ext = when (targetFormat.lowercase()) {
            TARGET_JPG, "jpeg" -> "jpg"
            TARGET_PNG -> "png"
            TARGET_WEBP -> "webp"
            else -> return originalName
        }
        return "$base.$ext"
    }

    private fun resolveFormat(rawPath: String, targetFormat: String): Int = when (targetFormat.lowercase()) {
        TARGET_JPG, "jpeg" -> FORMAT_JPEG
        TARGET_PNG -> FORMAT_PNG
        TARGET_WEBP -> FORMAT_WEBP
        else -> detectFormat(rawPath)
    }

    private fun detectFormat(path: String): Int = when (path.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> FORMAT_JPEG
        "png" -> FORMAT_PNG
        else -> FORMAT_WEBP
    }

    fun isCached(decodedPath: String): Boolean = File(decodedPath).exists()
}
