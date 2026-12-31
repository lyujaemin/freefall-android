package com.freefall.android.macro.vision

import com.freefall.android.macro.model.AnchorRegion
import com.freefall.android.macro.model.PopupSignature
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Compact 8-bit grayscale raster used for ultra-fast, low-memory dHash and luminance
 * calculations (e.g. 180x320 occupies only ~57 KB) and pure-JVM unit testing.
 */
class LumaRaster(
    val width: Int,
    val height: Int,
    val luma: ByteArray
) {
    init {
        require(width > 0 && height > 0) { "Raster dimensions must be positive" }
        require(luma.size == width * height) { "Luma array size must equal width * height" }
    }

    fun getLuma(x: Int, y: Int): Int {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return luma[cy * width + cx].toInt() and 0xFF
    }
}

/**
 * Normalized (0..1000) <-> screen pixel coordinate mapping and aspect-preserving resize math.
 * Always queries actual screenshot bitmap dimensions so portrait/landscape rotation and
 * system-bar/notch offsets stay accurate.
 */
object CoordinateMapper {
    const val NORM_MAX = 1000

    fun normalizedToPixel(
        normX: Double,
        normY: Double,
        screenWidth: Int,
        screenHeight: Int
    ): Pair<Int, Int> {
        require(screenWidth > 0 && screenHeight > 0) { "Screen dimensions must be positive" }
        val cx = normX.coerceIn(0.0, NORM_MAX.toDouble())
        val cy = normY.coerceIn(0.0, NORM_MAX.toDouble())
        val px = ((cx / NORM_MAX.toDouble()) * (screenWidth - 1)).roundToInt().coerceIn(0, screenWidth - 1)
        val py = ((cy / NORM_MAX.toDouble()) * (screenHeight - 1)).roundToInt().coerceIn(0, screenHeight - 1)
        return px to py
    }

    fun pixelToNormalized(
        px: Int,
        py: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Pair<Int, Int> {
        if (screenWidth <= 1 || screenHeight <= 1) return 0 to 0
        val nx = ((px.coerceIn(0, screenWidth - 1).toDouble() / (screenWidth - 1)) * NORM_MAX).roundToInt().coerceIn(0, NORM_MAX)
        val ny = ((py.coerceIn(0, screenHeight - 1).toDouble() / (screenHeight - 1)) * NORM_MAX).roundToInt().coerceIn(0, NORM_MAX)
        return nx to ny
    }

    data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(1)
        val height: Int get() = (bottom - top).coerceAtLeast(1)
    }

    fun normalizedBoxToPixelRect(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        screenWidth: Int,
        screenHeight: Int
    ): PixelRect {
        val nl = min(left, right).coerceIn(0, NORM_MAX)
        val nr = max(left, right).coerceIn(0, NORM_MAX)
        val nt = min(top, bottom).coerceIn(0, NORM_MAX)
        val nb = max(top, bottom).coerceIn(0, NORM_MAX)
        val pl = ((nl / 1000.0) * screenWidth).roundToInt().coerceIn(0, screenWidth - 1)
        val pr = ((nr / 1000.0) * screenWidth).roundToInt().coerceIn(pl + 1, screenWidth)
        val pt = ((nt / 1000.0) * screenHeight).roundToInt().coerceIn(0, screenHeight - 1)
        val pb = ((nb / 1000.0) * screenHeight).roundToInt().coerceIn(pt + 1, screenHeight)
        return PixelRect(pl, pt, pr, pb)
    }

    /**
     * Aspect-ratio-preserving downscale so the longest edge is at most `maxLongSidePx`
     * (default 960 -> ~540x960 for 9:16 portrait; adjustable up to 1280 -> ~720x1280).
     */
    fun computeResizedDimensions(srcW: Int, srcH: Int, maxLongSidePx: Int): Pair<Int, Int> {
        require(srcW > 0 && srcH > 0) { "Source dimensions must be positive" }
        val clampedMax = maxLongSidePx.coerceIn(320, 1920)
        val longSide = max(srcW, srcH)
        if (longSide <= clampedMax) return srcW to srcH
        val scale = clampedMax.toDouble() / longSide.toDouble()
        val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
        val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)
        return dstW to dstH
    }
}

/**
 * 64-bit Difference Hash (dHash), Hamming distance, luminance, and multi-grid popup signature.
 */
object ImageHasher {

    /**
     * Compute 64-bit horizontal gradient dHash (9x8 downsampled grid -> 8x8 = 64 comparisons)
     * over a normalized region `[left..right, top..bottom]` (0..1000).
     */
    fun computeDHash(
        raster: LumaRaster,
        left: Int = 0,
        top: Int = 0,
        right: Int = 1000,
        bottom: Int = 1000
    ): Long {
        val rect = CoordinateMapper.normalizedBoxToPixelRect(left, top, right, bottom, raster.width, raster.height)
        val gridCols = 9
        val gridRows = 8
        val samples = DoubleArray(gridCols * gridRows)

        val cellW = rect.width.toDouble() / gridCols
        val cellH = rect.height.toDouble() / gridRows

        for (row in 0 until gridRows) {
            val yStart = (rect.top + row * cellH).toInt().coerceIn(rect.top, rect.bottom - 1)
            val yEnd = (rect.top + (row + 1) * cellH).toInt().coerceIn(yStart + 1, rect.bottom)
            for (col in 0 until gridCols) {
                val xStart = (rect.left + col * cellW).toInt().coerceIn(rect.left, rect.right - 1)
                val xEnd = (rect.left + (col + 1) * cellW).toInt().coerceIn(xStart + 1, rect.right)
                var sum = 0L
                var count = 0
                for (y in yStart until yEnd) {
                    val rowOffset = y * raster.width
                    for (x in xStart until xEnd) {
                        sum += raster.luma[rowOffset + x].toInt() and 0xFF
                        count++
                    }
                }
                samples[row * gridCols + col] = if (count > 0) sum.toDouble() / count else 0.0
            }
        }

        var hash = 0L
        var bit = 0
        for (row in 0 until gridRows) {
            val base = row * gridCols
            for (col in 0 until 8) {
                if (samples[base + col] > samples[base + col + 1]) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    fun hammingDistance(hashA: Long, hashB: Long): Int =
        java.lang.Long.bitCount(hashA xor hashB)

    fun similarity(hashA: Long, hashB: Long): Double =
        1.0 - (hammingDistance(hashA, hashB).toDouble() / 64.0)

    /**
     * Mean luminance (0.0..255.0) over a normalized region.
     */
    fun averageLuminance(
        raster: LumaRaster,
        left: Int = 0,
        top: Int = 0,
        right: Int = 1000,
        bottom: Int = 1000
    ): Double {
        val rect = CoordinateMapper.normalizedBoxToPixelRect(left, top, right, bottom, raster.width, raster.height)
        var sum = 0L
        var count = 0L
        val stepX = max(1, rect.width / 64)
        val stepY = max(1, rect.height / 64)
        var y = rect.top
        while (y < rect.bottom) {
            val rowOffset = y * raster.width
            var x = rect.left
            while (x < rect.right) {
                sum += raster.luma[rowOffset + x].toInt() and 0xFF
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count > 0L) sum.toDouble() / count.toDouble() else 0.0
    }

    /**
     * 5-grid popup fingerprint (center modal + 4 corner/header/footer bands) to minimize
     * interference from animated counters or timers inside idle game popups.
     */
    fun computePopupSignature(raster: LumaRaster): PopupSignature = PopupSignature(
        centerHash = computeDHash(raster, 220, 220, 780, 780),
        topLeftHash = computeDHash(raster, 0, 0, 380, 260),
        topRightHash = computeDHash(raster, 620, 0, 1000, 260),
        bottomLeftHash = computeDHash(raster, 0, 740, 380, 1000),
        bottomRightHash = computeDHash(raster, 620, 740, 1000, 1000),
        averageLuminance = averageLuminance(raster)
    )

    fun buildAnchorFromRaster(
        raster: LumaRaster,
        label: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        maxHammingDistance: Int = 12,
        minSimilarity: Double = 0.80
    ): AnchorRegion {
        val nl = min(left, right).coerceIn(0, 990)
        val nr = max(left, right).coerceIn(nl + 10, 1000)
        val nt = min(top, bottom).coerceIn(0, 990)
        val nb = max(top, bottom).coerceIn(nt + 10, 1000)
        return AnchorRegion(
            label = label.trim().ifEmpty { "Anchor" },
            left = nl,
            top = nt,
            right = nr,
            bottom = nb,
            dHash = computeDHash(raster, nl, nt, nr, nb),
            averageLuminance = averageLuminance(raster, nl, nt, nr, nb),
            maxHammingDistance = maxHammingDistance,
            minSimilarity = minSimilarity
        )
    }
}
