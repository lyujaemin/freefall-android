package com.freefall.android.macro.vision

import android.graphics.Bitmap
import android.os.Build
import com.freefall.android.macro.model.ImageCompressionFormat
import java.io.ByteArrayOutputStream
import java.util.Base64

data class EncodedMacroImage(
    val base64: String,
    val mimeType: String,
    val encodedWidth: Int,
    val encodedHeight: Int,
    val byteCount: Int
)

/**
 * Low-memory Android Bitmap processor for the hybrid macro loop:
 * - Produces tiny grayscale `LumaRaster` (max long side 320px -> <= 60KB) for local 0-cost detection
 * - Produces aspect-ratio-preserving resized JPEG (80-85%) or WebP Base64 only when AI is invoked
 * - Immediately recycles every intermediate Bitmap in `try/finally` to prevent OOM on 4GB RAM devices.
 */
object BitmapImageProcessor {
    private const val ANALYSIS_MAX_LONG_SIDE = 320

    fun toLumaRaster(source: Bitmap): LumaRaster {
        val (dstW, dstH) = CoordinateMapper.computeResizedDimensions(
            source.width,
            source.height,
            ANALYSIS_MAX_LONG_SIDE
        )
        val scaled = if (dstW != source.width || dstH != source.height) {
            Bitmap.createScaledBitmap(source, dstW, dstH, true)
        } else {
            source
        }
        try {
            val count = dstW * dstH
            val argb = IntArray(count)
            scaled.getPixels(argb, 0, dstW, 0, 0, dstW, dstH)
            val luma = ByteArray(count)
            for (i in 0 until count) {
                val px = argb[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                // ITU-R BT.601 integer luminance approximation
                val y = ((r * 77 + g * 150 + b * 29) ushr 8).coerceIn(0, 255)
                luma[i] = y.toByte()
            }
            return LumaRaster(dstW, dstH, luma)
        } finally {
            if (scaled !== source && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Resize source Bitmap preserving aspect ratio (default max long side 960px -> 540x960;
     * user configurable up to 1280px -> 720x1280) and encode as JPEG or WebP Base64.
     */
    fun encodeForAi(
        source: Bitmap,
        maxLongSidePx: Int = 960,
        format: ImageCompressionFormat = ImageCompressionFormat.JPEG,
        quality: Int = 82
    ): EncodedMacroImage {
        val (dstW, dstH) = CoordinateMapper.computeResizedDimensions(source.width, source.height, maxLongSidePx)
        val resized = if (dstW != source.width || dstH != source.height) {
            Bitmap.createScaledBitmap(source, dstW, dstH, true)
        } else {
            source
        }
        try {
            val clampedQuality = quality.coerceIn(60, 95)
            val baos = ByteArrayOutputStream(32 * 1024)
            val compressFormat = when (format) {
                ImageCompressionFormat.JPEG -> Bitmap.CompressFormat.JPEG
                ImageCompressionFormat.WEBP -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                }
            }
            resized.compress(compressFormat, clampedQuality, baos)
            val bytes = baos.toByteArray()
            return EncodedMacroImage(
                base64 = Base64.getEncoder().encodeToString(bytes),
                mimeType = format.mimeType,
                encodedWidth = dstW,
                encodedHeight = dstH,
                byteCount = bytes.size
            )
        } finally {
            if (resized !== source && !resized.isRecycled) {
                resized.recycle()
            }
        }
    }

    /**
     * Compact JPEG bytes for Compose preview UI (tap calibration & Anchor drag overlay).
     */
    fun encodePreviewJpeg(
        source: Bitmap,
        maxLongSidePx: Int = 720,
        quality: Int = 78
    ): ByteArray {
        val (dstW, dstH) = CoordinateMapper.computeResizedDimensions(source.width, source.height, maxLongSidePx)
        val resized = if (dstW != source.width || dstH != source.height) {
            Bitmap.createScaledBitmap(source, dstW, dstH, true)
        } else {
            source
        }
        return try {
            val baos = ByteArrayOutputStream(24 * 1024)
            resized.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(60, 90), baos)
            baos.toByteArray()
        } finally {
            if (resized !== source && !resized.isRecycled) {
                resized.recycle()
            }
        }
    }
}
