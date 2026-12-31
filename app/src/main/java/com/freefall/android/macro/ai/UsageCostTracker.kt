package com.freefall.android.macro.ai

import com.freefall.android.macro.model.MacroAiSettings
import com.freefall.android.macro.model.TokenUsage
import org.json.JSONObject

/**
 * Extracts token usage from OpenRouter / DashScope responses and computes estimated
 * USD and KRW cost using configurable pricing rates.
 *
 * Defaults for `qwen/qwen3.7-flash` (<= 32K tier):
 * - Uncached input: $0.03 / 1M tokens
 * - Cached input read: $0.006 / 1M tokens
 * - Output: $0.13 / 1M tokens
 * - Exchange rate: 1334 KRW / USD
 */
object UsageCostTracker {

    fun parseUsage(responseJson: JSONObject): TokenUsage {
        val usage = responseJson.optJSONObject("usage") ?: return TokenUsage()
        val prompt = usage.optLong("prompt_tokens", 0L).coerceAtLeast(0L)
        val completion = usage.optLong("completion_tokens", 0L).coerceAtLeast(0L)
        val details = usage.optJSONObject("prompt_tokens_details")
        val cached = when {
            details != null && details.has("cached_tokens") -> details.optLong("cached_tokens", 0L)
            usage.has("cached_tokens") -> usage.optLong("cached_tokens", 0L)
            else -> 0L
        }.coerceIn(0L, prompt)
        return TokenUsage(
            promptTokens = prompt,
            cachedTokens = cached,
            completionTokens = completion
        )
    }

    fun estimateCostUsd(usage: TokenUsage, settings: MacroAiSettings): Double {
        val uncachedInput = (usage.promptTokens - usage.cachedTokens).coerceAtLeast(0L)
        val inputUsd = (uncachedInput.toDouble() / 1_000_000.0) * settings.inputPricePerMillionUsd
        val cachedUsd = (usage.cachedTokens.toDouble() / 1_000_000.0) * settings.cachedInputPricePerMillionUsd
        val outputUsd = (usage.completionTokens.toDouble() / 1_000_000.0) * settings.outputPricePerMillionUsd
        return (inputUsd + cachedUsd + outputUsd).coerceAtLeast(0.0)
    }

    fun estimateCostKrw(costUsd: Double, settings: MacroAiSettings): Double =
        costUsd * settings.usdToKrwRate
}
