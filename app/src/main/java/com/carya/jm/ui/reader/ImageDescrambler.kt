package com.carya.jm.ui.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.os.Build
import java.io.File
import java.io.FileOutputStream

/**
 * Descrambles JM comic page images and saves them to disk with:
 * - Multi-format decoding (JPG / PNG / WebP / GIF / BMP / HEIF / AVIF via ImageDecoder fallback)
 * - Optional format conversion ("original" / "webp" / "jpg" / "png") and quality control (60..100)
 * - Animated GIF passthrough when unscrambling/conversion isn't needed
 * - Optional safe white-margin auto-cropping (capped at 15% per side)
 */
object ImageDescrambler {

    private const val FORMAT_JPEG = 1
    private const val FORMAT_PNG = 2
    private const val FORMAT_WEBP = 3

    const val TARGET_ORIGINAL = "original"
    const val TARGET_WEBP = "webp"
    const val TARGET_JPG = "jpg"
    const val TARGET_PNG = "png"

    val SUPPORTED_IMAGE_EXTENSIONS: Set<String> = setOf(
        "webp", "jpg", "jpeg", "png", "gif", "avif", "bmp", "heif", "heic", "jxl",
    )

    fun isSupportedImageFile(file: File): Boolean =
        file.isFile && file.extension.lowercase() in SUPPORTED_IMAGE_EXTENSIONS

    /**
     * Descramble [rawPath] and save to [outputPath].
     *
     * @param num strip count; 0 means no scramble
     * @param targetFormat "original" | "webp" | "jpg" | "png"
     * @param quality compression quality (60..100) for lossy formats
     * @param trimWhiteMargins safely crop uniform near-white horizontal margins (max 15% per side)
     * @return true on success, false on failure
     */
    fun descramble(
        rawPath: String,
        outputPath: String,
        num: Int,
        targetFormat: String = TARGET_ORIGINAL,
        quality: Int = 92,
        trimWhiteMargins: Boolean = false,
    ): Boolean {
        val rawExt = rawPath.substringAfterLast('.', "").lowercase()
        val desiredFormat = resolveFormat(rawPath, targetFormat)
        val sourceFormat = detectFormat(rawPath)
        val clampedQuality = quality.coerceIn(60, 100)

        // Direct passthrough for unscrambled files when no conversion or margin crop is requested
        // (preserves animated GIFs, animated WebP, AVIF, JXL, etc. losslessly!)
        if (num <= 0 && !trimWhiteMargins &&
            (targetFormat == TARGET_ORIGINAL || (desiredFormat == sourceFormat && rawExt != "gif" && rawExt != "avif" && rawExt != "jxl"))
        ) {
            File(outputPath).parentFile?.mkdirs()
            File(rawPath).copyTo(File(outputPath), overwrite = true)
            return true
        }

        val input = decodeBitmapMultiFormat(rawPath) ?: return false

        return try {
            val unscrambled: Bitmap = if (num <= 0) {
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

            val bitmapToSave: Bitmap = if (trimWhiteMargins) {
                cropWhiteMarginsSafe(unscrambled)
            } else {
                unscrambled
            }

            try {
                File(outputPath).parentFile?.mkdirs()
                FileOutputStream(outputPath).use { out ->
                    when (desiredFormat) {
                        FORMAT_JPEG -> bitmapToSave.compress(Bitmap.CompressFormat.JPEG, clampedQuality, out)
                        FORMAT_PNG -> bitmapToSave.compress(Bitmap.CompressFormat.PNG, 100, out)
                        else -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                bitmapToSave.compress(Bitmap.CompressFormat.WEBP_LOSSY, clampedQuality, out)
                            } else {
                                @Suppress("DEPRECATION")
                                bitmapToSave.compress(Bitmap.CompressFormat.WEBP, clampedQuality, out)
                            }
                        }
                    }
                }
            } finally {
                if (bitmapToSave !== unscrambled && bitmapToSave !== input) {
                    bitmapToSave.recycle()
                }
                if (unscrambled !== input) {
                    unscrambled.recycle()
                }
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            input.recycle()
        }
    }

    /** Decode via BitmapFactory first, falling back to Android ImageDecoder (for AVIF / HEIF / etc.). */
    fun decodeBitmapMultiFormat(path: String): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = try {
            BitmapFactory.decodeFile(path, opts)
        } catch (_: Exception) {
            null
        }
        if (bmp != null) return bmp

        return try {
            val source = ImageDecoder.createSource(File(path))
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Safely trims uniform near-white horizontal margins (max 15% per side)
     * so comic panels fill mobile screens cleanly without clipping artwork.
     */
    private fun cropWhiteMarginsSafe(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 120 || h < 120) return src

        val maxCropX = (w * 0.15f).toInt()
        val yStep = (h / 24).coerceAtLeast(1)

        fun isNearWhiteColumn(x: Int): Boolean {
            var y = yStep
            var nonWhite = 0
            while (y < h - yStep) {
                val c = src.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (r < 242 || g < 242 || b < 242) {
                    nonWhite++
                    if (nonWhite > 1) return false
                }
                y += yStep
            }
            return true
        }

        var left = 0
        while (left < maxCropX && isNearWhiteColumn(left)) {
            left += 2
        }
        var right = w - 1
        while (w - 1 - right < maxCropX && right > left + 100 && isNearWhiteColumn(right)) {
            right -= 2
        }

        val newW = (right - left + 1)
        if (left < 8 && (w - 1 - right) < 8) return src
        if (newW < (w * 0.70f).toInt()) return src

        return try {
            Bitmap.createBitmap(src, left, 0, newW, h)
        } catch (_: Exception) {
            src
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
