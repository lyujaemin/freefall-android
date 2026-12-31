package com.freefall.android.macro

import com.freefall.android.macro.model.DetectionConfig
import com.freefall.android.macro.model.GameMacroProfile
import com.freefall.android.macro.vision.AnomalyDetector
import com.freefall.android.macro.vision.AnomalyReason
import com.freefall.android.macro.vision.CoordinateMapper
import com.freefall.android.macro.vision.ImageHasher
import com.freefall.android.macro.vision.LumaRaster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroVisionAndAnomalyTest {

    private fun makePatternRaster(
        width: Int = 180,
        height: Int = 320,
        baseLuma: Int = 180,
        invertPattern: Boolean = false
    ): LumaRaster {
        val data = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val grad = ((x * 90) / width) + ((y * 50) / height)
                val stripe = if (((x / 18) + (y / 24)) % 2 == 0) 25 else -25
                val raw = if (invertPattern) {
                    255 - (baseLuma - 60 + grad + stripe)
                } else {
                    baseLuma - 60 + grad + stripe
                }
                data[y * width + x] = raw.coerceIn(0, 255).toByte()
            }
        }
        return LumaRaster(width, height, data)
    }

    private fun makeUniformRaster(width: Int = 180, height: Int = 320, luma: Int): LumaRaster {
        val data = ByteArray(width * height) { luma.coerceIn(0, 255).toByte() }
        return LumaRaster(width, height, data)
    }

    @Test
    fun dHash_identicalRastersHaveZeroHamming_invertedPatternHasLargeDistance() {
        val normal = makePatternRaster(invertPattern = false)
        val same = makePatternRaster(invertPattern = false)
        val inverted = makePatternRaster(invertPattern = true)

        val h1 = ImageHasher.computeDHash(normal)
        val h2 = ImageHasher.computeDHash(same)
        val hInv = ImageHasher.computeDHash(inverted)

        assertEquals(0, ImageHasher.hammingDistance(h1, h2))
        assertEquals(1.0, ImageHasher.similarity(h1, h2), 1e-6)
        assertTrue("Inverted gradient should produce large Hamming distance, got ${ImageHasher.hammingDistance(h1, hInv)}",
            ImageHasher.hammingDistance(h1, hInv) >= 32)
    }

    @Test
    fun modalDimDetector_boundaryJustBelowAndAtThreshold() {
        val detector = AnomalyDetector()
        val profile = GameMacroProfile(
            name = "DimTest",
            baselineLuminance = 200.0,
            detection = DetectionConfig(
                dimDropRatioThreshold = 0.25, // triggers at <= 150.0 (25% drop)
                freezeDurationMs = 60_000L,
                anomalyDebounceCount = 1
            )
        )

        // 24% drop -> luminance 152 (just below 25% threshold -> NOT dim)
        val barelyBright = makeUniformRaster(luma = 152)
        val evalOk = detector.evaluate(barelyBright, profile, nowMs = 1_000L)
        assertFalse(AnomalyReason.MODAL_DIM in evalOk.reasons)
        assertFalse(evalOk.confirmedAnomaly)

        // 25% drop -> luminance 150 (at threshold -> MODAL_DIM triggered)
        val dimmed = makeUniformRaster(luma = 150)
        val evalDim = detector.evaluate(dimmed, profile, nowMs = 4_000L)
        assertTrue(AnomalyReason.MODAL_DIM in evalDim.reasons)
        assertTrue(evalDim.confirmedAnomaly)
    }

    @Test
    fun frameFreezeDetector_boundaryAndResetOnChange() {
        val detector = AnomalyDetector()
        val profile = GameMacroProfile(
            name = "FreezeTest",
            baselineLuminance = 120.0,
            detection = DetectionConfig(
                dimDropRatioThreshold = 0.50,
                freezeDurationMs = 20_000L,
                freezeMaxHammingDistance = 2,
                anomalyDebounceCount = 1
            )
        )
        val frameA = makePatternRaster(invertPattern = false)
        val frameB = makePatternRaster(invertPattern = true)

        // t=0: first frame initializes freeze timer
        assertFalse(AnomalyReason.FRAME_FREEZE in detector.evaluate(frameA, profile, nowMs = 0L).reasons)
        // t=19_999ms: 1ms shy of freezeDurationMs -> NOT frozen
        assertFalse(AnomalyReason.FRAME_FREEZE in detector.evaluate(frameA, profile, nowMs = 19_999L).reasons)
        // t=20_000ms: exact boundary -> FRAME_FREEZE triggered
        val frozen = detector.evaluate(frameA, profile, nowMs = 20_000L)
        assertTrue(AnomalyReason.FRAME_FREEZE in frozen.reasons)
        assertTrue(frozen.confirmedAnomaly)

        // Visual change resets freeze clock cleanly
        val changed = detector.evaluate(frameB, profile, nowMs = 21_000L)
        assertFalse(AnomalyReason.FRAME_FREEZE in changed.reasons)
        assertEquals(0L, changed.frozenDurationMs)
    }

    @Test
    fun anchorMismatchAndDebounce_requiresConsecutiveNFrames() {
        val detector = AnomalyDetector()
        val normal = makePatternRaster(invertPattern = false)
        val popup = makePatternRaster(invertPattern = true)

        val topAnchor = ImageHasher.buildAnchorFromRaster(normal, "Top", 40, 20, 960, 140, maxHammingDistance = 10)
        val bottomAnchor = ImageHasher.buildAnchorFromRaster(normal, "Bottom", 40, 840, 960, 980, maxHammingDistance = 10)
        val profile = GameMacroProfile(
            name = "AnchorTest",
            anchors = listOf(topAnchor, bottomAnchor),
            baselineLuminance = ImageHasher.averageLuminance(normal),
            detection = DetectionConfig(
                anchorMismatchRatioThreshold = 0.50,
                dimDropRatioThreshold = 0.80,
                freezeDurationMs = 60_000L,
                anomalyDebounceCount = 2
            )
        )

        // Normal screen: 0 mismatches
        val okEval = detector.evaluate(normal, profile, nowMs = 1_000L)
        assertFalse(okEval.rawAnomalous)
        assertEquals(0.0, okEval.anchorMismatchRatio, 1e-6)

        // 1st popup tick: rawAnomalous=true, but debounce N=2 -> confirmedAnomaly=false
        val firstPopup = detector.evaluate(popup, profile, nowMs = 4_000L)
        assertTrue(firstPopup.rawAnomalous)
        assertTrue(AnomalyReason.ANCHOR_MISMATCH in firstPopup.reasons)
        assertFalse(firstPopup.confirmedAnomaly)
        assertEquals(1, firstPopup.consecutiveAnomalyCount)

        // Transient recovery resets debounce counter
        val transientOk = detector.evaluate(normal, profile, nowMs = 7_000L)
        assertFalse(transientOk.rawAnomalous)
        assertEquals(0, transientOk.consecutiveAnomalyCount)

        // Two consecutive anomalous ticks confirm anomaly
        assertFalse(detector.evaluate(popup, profile, nowMs = 10_000L).confirmedAnomaly)
        val secondPopup = detector.evaluate(popup, profile, nowMs = 13_000L)
        assertTrue(secondPopup.confirmedAnomaly)
        assertEquals(2, secondPopup.consecutiveAnomalyCount)

        // Direct recovery helper returns true on normal screen, false on popup
        assertTrue(detector.isRecoveredToNormal(normal, profile))
        assertFalse(detector.isRecoveredToNormal(popup, profile))
    }

    @Test
    fun coordinateMapper_portraitAndLandscapeRoundTripAndClamping() {
        // Portrait 1080x2400
        assertEquals(0 to 0, CoordinateMapper.normalizedToPixel(0.0, 0.0, 1080, 2400))
        assertEquals(1079 to 2399, CoordinateMapper.normalizedToPixel(1000.0, 1000.0, 1080, 2400))
        val (pMidX, pMidY) = CoordinateMapper.normalizedToPixel(500.0, 500.0, 1080, 2400)
        assertEquals(540, pMidX)
        assertEquals(1200, pMidY)
        assertEquals(500 to 500, CoordinateMapper.pixelToNormalized(pMidX, pMidY, 1080, 2400))

        // Landscape 2400x1080 (rotated device)
        val (lX, lY) = CoordinateMapper.normalizedToPixel(885.0, 142.0, 2400, 1080)
        assertEquals(2123, lX)
        assertEquals(153, lY)
        val (backNx, backNy) = CoordinateMapper.pixelToNormalized(lX, lY, 2400, 1080)
        assertTrue(kotlin.math.abs(backNx - 885) <= 1)
        assertTrue(kotlin.math.abs(backNy - 142) <= 1)

        // Out-of-bounds clamping
        assertEquals(0 to 2399, CoordinateMapper.normalizedToPixel(-50.0, 1500.0, 1080, 2400))

        // Aspect-preserving AI resize (1080x1920 -> 540x960 at 960px, 720x1280 at 1280px)
        assertEquals(540 to 960, CoordinateMapper.computeResizedDimensions(1080, 1920, 960))
        assertEquals(720 to 1280, CoordinateMapper.computeResizedDimensions(1080, 1920, 1280))
    }
}
