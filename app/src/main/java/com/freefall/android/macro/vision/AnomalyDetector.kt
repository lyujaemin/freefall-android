package com.freefall.android.macro.vision

import com.freefall.android.macro.model.AnchorRegion
import com.freefall.android.macro.model.GameMacroProfile

enum class AnomalyReason {
    NONE,
    ANCHOR_MISMATCH,
    MODAL_DIM,
    FRAME_FREEZE
}

data class AnchorCheckDetail(
    val anchorId: String,
    val label: String,
    val hammingDistance: Int,
    val similarity: Double,
    val matched: Boolean
)

data class AnomalyEvaluation(
    val rawAnomalous: Boolean,
    val confirmedAnomaly: Boolean,
    val reasons: Set<AnomalyReason>,
    val consecutiveAnomalyCount: Int,
    val anchorDetails: List<AnchorCheckDetail>,
    val anchorMismatchRatio: Double,
    val currentLuminance: Double,
    val luminanceDropRatio: Double,
    val frozenDurationMs: Long
) {
    fun anchorSummary(): String =
        if (anchorDetails.isEmpty()) "none"
        else anchorDetails.joinToString(",") { "${it.label}:d=${it.hammingDistance}" }
}

/**
 * 3-factor local popup / anomaly detector (0-cost, runs offline):
 * 1. Anchor dHash match ratio drops below threshold
 * 2. Modal Dim detection (full-screen average luminance drops sharply vs baseline)
 * 3. Frame Freeze detection (frame nearly identical for >= freezeDurationMs)
 *
 * Applies consecutive-frame debounce (`anomalyDebounceCount`) to avoid false positives.
 */
class AnomalyDetector {
    private var consecutiveAnomalies = 0
    private var lastFrameHash: Long? = null
    private var freezeStartedAtMs: Long? = null

    fun reset() {
        consecutiveAnomalies = 0
        lastFrameHash = null
        freezeStartedAtMs = null
    }

    fun evaluate(
        raster: LumaRaster,
        profile: GameMacroProfile,
        nowMs: Long = System.currentTimeMillis()
    ): AnomalyEvaluation {
        val cfg = profile.detection
        val reasons = linkedSetOf<AnomalyReason>()

        // 1. Multi-region Anchor dHash check
        val anchorDetails = evaluateAnchors(raster, profile.anchors)
        val mismatchRatio = if (anchorDetails.isEmpty()) 0.0
        else anchorDetails.count { !it.matched }.toDouble() / anchorDetails.size.toDouble()
        if (anchorDetails.isNotEmpty() && mismatchRatio >= cfg.anchorMismatchRatioThreshold) {
            reasons.add(AnomalyReason.ANCHOR_MISMATCH)
        }

        // 2. Modal Dim detection (overall screen luminance drop vs normal baseline)
        val currentLum = ImageHasher.averageLuminance(raster)
        val baseline = profile.baselineLuminance.coerceAtLeast(1.0)
        val dropRatio = ((baseline - currentLum) / baseline).coerceAtLeast(0.0)
        if (profile.baselineLuminance > 10.0 && dropRatio >= cfg.dimDropRatioThreshold) {
            reasons.add(AnomalyReason.MODAL_DIM)
        }

        // 3. Frame Freeze detection
        val fullHash = ImageHasher.computeDHash(raster)
        val prevHash = lastFrameHash
        var frozenMs = 0L
        if (prevHash != null && ImageHasher.hammingDistance(prevHash, fullHash) <= cfg.freezeMaxHammingDistance) {
            val start = freezeStartedAtMs ?: nowMs
            freezeStartedAtMs = start
            frozenMs = (nowMs - start).coerceAtLeast(0L)
            if (cfg.freezeDurationMs > 0L && frozenMs >= cfg.freezeDurationMs) {
                reasons.add(AnomalyReason.FRAME_FREEZE)
            }
        } else {
            freezeStartedAtMs = nowMs
        }
        lastFrameHash = fullHash

        val rawAnomalous = reasons.isNotEmpty()
        if (rawAnomalous) {
            consecutiveAnomalies++
        } else {
            consecutiveAnomalies = 0
        }

        val required = cfg.anomalyDebounceCount.coerceAtLeast(1)
        val confirmed = rawAnomalous && consecutiveAnomalies >= required

        return AnomalyEvaluation(
            rawAnomalous = rawAnomalous,
            confirmedAnomaly = confirmed,
            reasons = reasons,
            consecutiveAnomalyCount = consecutiveAnomalies,
            anchorDetails = anchorDetails,
            anchorMismatchRatio = mismatchRatio,
            currentLuminance = currentLum,
            luminanceDropRatio = dropRatio,
            frozenDurationMs = frozenMs
        )
    }

    /**
     * Direct recovery check after tapping a popup (no debounce):
     * screen is considered recovered when anchors match again AND screen is not dimmed.
     */
    fun isRecoveredToNormal(
        raster: LumaRaster,
        profile: GameMacroProfile
    ): Boolean {
        val cfg = profile.detection
        val anchorDetails = evaluateAnchors(raster, profile.anchors)
        val anchorsOk = if (anchorDetails.isEmpty()) true else {
            val mismatchRatio = anchorDetails.count { !it.matched }.toDouble() / anchorDetails.size.toDouble()
            mismatchRatio < cfg.anchorMismatchRatioThreshold
        }
        val currentLum = ImageHasher.averageLuminance(raster)
        val baseline = profile.baselineLuminance.coerceAtLeast(1.0)
        val dropRatio = ((baseline - currentLum) / baseline).coerceAtLeast(0.0)
        val notDimmed = profile.baselineLuminance <= 10.0 || dropRatio < cfg.dimDropRatioThreshold
        return anchorsOk && notDimmed
    }

    fun evaluateAnchors(
        raster: LumaRaster,
        anchors: List<AnchorRegion>
    ): List<AnchorCheckDetail> = anchors.map { anchor ->
        val currentHash = ImageHasher.computeDHash(raster, anchor.left, anchor.top, anchor.right, anchor.bottom)
        val dist = ImageHasher.hammingDistance(anchor.dHash, currentHash)
        val sim = ImageHasher.similarity(anchor.dHash, currentHash)
        val matched = dist <= anchor.maxHammingDistance && sim >= anchor.minSimilarity
        AnchorCheckDetail(
            anchorId = anchor.id,
            label = anchor.label,
            hammingDistance = dist,
            similarity = sim,
            matched = matched
        )
    }
}
