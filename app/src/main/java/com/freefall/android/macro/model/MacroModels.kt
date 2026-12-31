package com.freefall.android.macro.model

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * Explicit 10-state machine for the Hybrid Macro + Qwen3.7 Flash Popup Exception Agent.
 */
@Serializable
enum class HybridMacroState(val label: String) {
    IDLE("Idle"),
    LEARNING_MACRO("Learning Macro"),
    CAPTURING_ANCHOR("Capturing Anchor"),
    RUNNING_MACRO("Running Macro (0원)"),
    DETECTING_ANOMALY("Detecting Anomaly"),
    RESOLVING_POPUP_CACHE("Resolving Popup (Cache 0원)"),
    RESOLVING_POPUP_AI("Resolving Popup (AI)"),
    VERIFYING_RECOVERY("Verifying Recovery"),
    PAUSED("Paused"),
    HALTED_CIRCUIT_BREAKER("Halted (Circuit Breaker)")
}

@Serializable
enum class MacroAiEndpoint(val id: String, val label: String, val defaultBaseUrl: String, val defaultModel: String) {
    OPENROUTER(
        id = "openrouter",
        label = "OpenRouter (qwen/qwen3.7-flash)",
        defaultBaseUrl = "https://openrouter.ai/api/v1/chat/completions",
        defaultModel = "qwen/qwen3.7-flash"
    ),
    DASHSCOPE(
        id = "dashscope",
        label = "Alibaba DashScope (Compatible)",
        defaultBaseUrl = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions",
        defaultModel = "qwen3.7-flash"
    )
}

@Serializable
enum class ImageCompressionFormat(val mimeType: String, val label: String) {
    JPEG("image/jpeg", "JPEG"),
    WEBP("image/webp", "WebP")
}

/**
 * Single normalized tap step (0..1000) in a repeating local macro sequence.
 */
@Serializable
data class MacroTapStep(
    val id: String = UUID.randomUUID().toString().take(8),
    val label: String,
    val x: Int, // 0..1000 normalized
    val y: Int, // 0..1000 normalized
    val delayMs: Long = 1_500L,
    val enabled: Boolean = true
)

/**
 * Fixed UI region registered as a normal-screen Anchor.
 * Coordinates are normalized 0..1000 so orientation / resolution changes stay accurate.
 */
@Serializable
data class AnchorRegion(
    val id: String = UUID.randomUUID().toString().take(8),
    val label: String,
    val left: Int,   // 0..1000
    val top: Int,    // 0..1000
    val right: Int,  // 0..1000
    val bottom: Int, // 0..1000
    val dHash: Long = 0L,
    val averageLuminance: Double = 0.0, // 0.0..255.0
    val maxHammingDistance: Int = 12,
    val minSimilarity: Double = 0.80
)

/**
 * Multi-grid popup signature (center + 4 corners/header) resistant to changing counters/timers.
 */
@Serializable
data class PopupSignature(
    val centerHash: Long,
    val topLeftHash: Long,
    val topRightHash: Long,
    val bottomLeftHash: Long,
    val bottomRightHash: Long,
    val averageLuminance: Double
) {
    fun toList(): List<Long> = listOf(centerHash, topLeftHash, topRightHash, bottomLeftHash, bottomRightHash)
}

/**
 * Self-learning local popup cache entry (0-cost resolution on repeat popups).
 */
@Serializable
data class PopupCacheEntry(
    val id: String = UUID.randomUUID().toString().take(8),
    val signature: PopupSignature,
    val tapX: Int, // 0..1000
    val tapY: Int, // 0..1000
    val targetLabel: String,
    val hitCount: Int = 0,
    val failCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastUsedAtMs: Long = System.currentTimeMillis()
)

/**
 * Per-game detection thresholds and loop parameters.
 */
@Serializable
data class DetectionConfig(
    val captureIntervalMs: Long = 3_000L,          // 1000..10000 ms (minimum guard >= 1500ms recommended)
    val minScreenshotIntervalMs: Long = 1_500L,    // Guard against ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
    val postTapVerifyDelayMs: Long = 600L,
    val anchorMismatchRatioThreshold: Double = 0.50, // Trigger anomaly when >= 50% of anchors mismatch
    val dimDropRatioThreshold: Double = 0.25,        // Trigger anomaly when screen luminance drops >= 25%
    val freezeDurationMs: Long = 20_000L,            // Trigger anomaly when frame unchanged >= 20s
    val freezeMaxHammingDistance: Int = 2,
    val anomalyDebounceCount: Int = 2,               // Require N consecutive anomaly ticks before popup entry
    val jitterRadiusPx: Int = 4,                     // Conservative micro random jitter (+/- px)
    val enableRandomJitter: Boolean = true,
    val popupCacheMaxAvgHamming: Int = 10,
    val maxPopupCacheFailuresBeforeEvict: Int = 1,
    val maxAiRetryAttempts: Int = 2,                 // 1st non-thinking, 2nd thinking
    val recoverySettleDelayMs: Long = 1_200L
)

/**
 * Per-game profile isolating tap sequence, anchor regions, popup cache, and thresholds.
 */
@Serializable
data class GameMacroProfile(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val packageName: String = "",
    val steps: List<MacroTapStep> = emptyList(),
    val anchors: List<AnchorRegion> = emptyList(),
    val baselineLuminance: Double = 128.0,
    val popupCache: List<PopupCacheEntry> = emptyList(),
    val detection: DetectionConfig = DetectionConfig(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * AI endpoint, image resize, fallback, and cost estimation settings.
 */
@Serializable
data class MacroAiSettings(
    val endpoint: MacroAiEndpoint = MacroAiEndpoint.OPENROUTER,
    val openRouterUrl: String = MacroAiEndpoint.OPENROUTER.defaultBaseUrl,
    val openRouterModel: String = MacroAiEndpoint.OPENROUTER.defaultModel,
    val dashScopeUrl: String = MacroAiEndpoint.DASHSCOPE.defaultBaseUrl,
    val dashScopeModel: String = MacroAiEndpoint.DASHSCOPE.defaultModel,
    val fallbackEnabled: Boolean = false,
    val fallbackModel: String = "openai/gpt-6-luna",
    val maxImageLongSidePx: Int = 960, // 540x960 default; user adjustable up to 1280 (720x1280)
    val imageFormat: ImageCompressionFormat = ImageCompressionFormat.JPEG,
    val imageQuality: Int = 82, // 80..85%
    val dryRunMode: Boolean = false,
    val useMediaProjectionFallback: Boolean = false,
    // Pricing defaults for qwen/qwen3.7-flash <= 32K tier (USD per 1M tokens)
    val inputPricePerMillionUsd: Double = 0.03,
    val cachedInputPricePerMillionUsd: Double = 0.006,
    val outputPricePerMillionUsd: Double = 0.13,
    val usdToKrwRate: Double = 1334.0
)

@Serializable
data class TokenUsage(
    val promptTokens: Long = 0,
    val cachedTokens: Long = 0,
    val completionTokens: Long = 0
)

@Serializable
data class UsagePeriodBucket(
    val periodKey: String, // YYYY-MM-DD or YYYY-MM
    val aiCalls: Long = 0,
    val cacheHits: Long = 0,
    val promptTokens: Long = 0,
    val cachedTokens: Long = 0,
    val completionTokens: Long = 0,
    val estimatedCostUsd: Double = 0.0
)

@Serializable
data class MacroUsageSummary(
    val today: UsagePeriodBucket = UsagePeriodBucket(""),
    val month: UsagePeriodBucket = UsagePeriodBucket(""),
    val lifetimeAiCalls: Long = 0,
    val lifetimeCacheHits: Long = 0
)

@Serializable
data class MacroExecutionLog(
    val id: String = UUID.randomUUID().toString().take(8),
    val timestampMs: Long = System.currentTimeMillis(),
    val state: HybridMacroState,
    val message: String,
    val anchorHammingSummary: String? = null,
    val luminanceDeltaPct: Double? = null,
    val cacheHit: Boolean = false,
    val modelUsed: String? = null,
    val thinkingEnabled: Boolean? = null,
    val latencyMs: Long? = null,
    val usage: TokenUsage? = null,
    val rawOrParsedJson: String? = null,
    val recoverySucceeded: Boolean? = null
)

@Serializable
data class DryRunOverlayTarget(
    val normalizedX: Int,
    val normalizedY: Int,
    val pixelX: Int,
    val pixelY: Int,
    val label: String,
    val source: String, // "macro" | "cache" | "ai"
    val confidence: Double = 1.0,
    val timestampMs: Long = System.currentTimeMillis()
)

@Serializable
data class MacroStoreSnapshot(
    val activeProfileId: String = "",
    val profiles: List<GameMacroProfile> = emptyList(),
    val aiSettings: MacroAiSettings = MacroAiSettings(),
    val usage: MacroUsageSummary = MacroUsageSummary(),
    val logs: List<MacroExecutionLog> = emptyList()
)
