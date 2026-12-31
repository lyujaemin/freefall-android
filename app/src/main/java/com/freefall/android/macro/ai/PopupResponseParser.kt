package com.freefall.android.macro.ai

import com.freefall.android.macro.model.MacroTapStep
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

enum class PopupAction { TAP, ABORT }

data class ParsedPopupDecision(
    val action: PopupAction,
    val x: Int,
    val y: Int,
    val targetLabel: String,
    val reason: String,
    val confidence: Double,
    val forcedAbortByLocalGuard: Boolean = false,
    val extractedJson: String = ""
) {
    val isCacheable: Boolean
        get() = action == PopupAction.TAP &&
            !forcedAbortByLocalGuard &&
            !PopupResponseParser.containsBlacklistedKeyword("$targetLabel $reason")
}

sealed class PopupParseResult {
    data class Valid(val decision: ParsedPopupDecision) : PopupParseResult()
    data class Invalid(val error: String, val rawText: String) : PopupParseResult()
}

/**
 * Strict defensive parser & local safety guard for `qwen/qwen3.7-flash` responses.
 *
 * Because OpenRouter supports `response_format: { "type": "json_object" }` without
 * strict JSON Schema enforcement, this parser:
 * 1. Extracts the balanced JSON object block even if wrapped in markdown code fences or prose
 * 2. Validates `action` in {"tap", "abort"}
 * 3. Validates `x` and `y` are finite numbers within 0..1000 for "tap"
 * 4. Enforces local safety blacklist on `target_label` and `reason` -> forces `abort`
 */
object PopupResponseParser {

    private val CODE_FENCE_RE = Regex("""```(?:json)?\s*([\s\S]*?)```""", RegexOption.IGNORE_CASE)

    // Local safety blacklist (Korean + English destructive, payment, and ad keywords)
    private val BLACKLIST_KO_PLAIN = Regex(
        """삭제|초기화|탈퇴|결제|구매|충전|구독|유료|광고"""
    )
    private val BLACKLIST_EN_BOUNDED = Regex(
        """\b(?:delete|reset|erase|buy|purchase|pay|subscribe|watch\s+ad)\b""",
        RegexOption.IGNORE_CASE
    )

    fun containsBlacklistedKeyword(text: String): Boolean {
        if (text.isBlank()) return false
        return BLACKLIST_KO_PLAIN.containsMatchIn(text) || BLACKLIST_EN_BOUNDED.containsMatchIn(text)
    }

    /**
     * Extract the first balanced JSON object `{ ... }` from raw LLM output,
     * preferring fenced JSON blocks if present.
     */
    fun extractJsonObject(raw: String): String? {
        if (raw.isBlank()) return null
        // Try inside ```json ... ``` fences first
        for (match in CODE_FENCE_RE.findAll(raw)) {
            extractBalancedBlock(match.groupValues[1], '{', '}')?.let { return it }
        }
        return extractBalancedBlock(raw, '{', '}')
    }

    fun extractJsonArray(raw: String): String? {
        if (raw.isBlank()) return null
        for (match in CODE_FENCE_RE.findAll(raw)) {
            extractBalancedBlock(match.groupValues[1], '[', ']')?.let { return it }
        }
        return extractBalancedBlock(raw, '[', ']')
    }

    private fun extractBalancedBlock(text: String, openChar: Char, closeChar: Char): String? {
        var startIdx = -1
        var depth = 0
        var inString = false
        var escaped = false

        for (i in text.indices) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                openChar -> {
                    if (depth == 0) startIdx = i
                    depth++
                }
                closeChar -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && startIdx >= 0) {
                            return text.substring(startIdx, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    fun parsePopupDecision(rawText: String): PopupParseResult {
        val jsonBlock = extractJsonObject(rawText)
            ?: return PopupParseResult.Invalid("No JSON object found in model output", rawText.take(300))

        val obj = runCatching { JSONObject(jsonBlock) }.getOrElse {
            return PopupParseResult.Invalid("Malformed JSON object: ${it.message}", rawText.take(300))
        }

        val actionStr = obj.optString("action", "").trim().lowercase()
        val action = when (actionStr) {
            "tap" -> PopupAction.TAP
            "abort" -> PopupAction.ABORT
            else -> return PopupParseResult.Invalid("Invalid action '$actionStr' (expected tap or abort)", jsonBlock)
        }

        val targetLabel = obj.optString("target_label", "").trim()
        val reason = obj.optString("reason", "").trim()
        val confidenceRaw = obj.optDouble("confidence", 0.5)
        val confidence = if (confidenceRaw.isFinite()) confidenceRaw.coerceIn(0.0, 1.0) else 0.5

        if (action == PopupAction.ABORT) {
            return PopupParseResult.Valid(
                ParsedPopupDecision(
                    action = PopupAction.ABORT,
                    x = 0,
                    y = 0,
                    targetLabel = targetLabel.ifEmpty { "none" },
                    reason = reason.ifEmpty { "Model requested abort" },
                    confidence = confidence,
                    forcedAbortByLocalGuard = false,
                    extractedJson = jsonBlock
                )
            )
        }

        // Strict coordinate validation for TAP: finite numbers strictly inside 0..1000
        val xNum = parseFiniteNumber(obj, "x")
            ?: return PopupParseResult.Invalid("Missing or non-numeric x coordinate", jsonBlock)
        val yNum = parseFiniteNumber(obj, "y")
            ?: return PopupParseResult.Invalid("Missing or non-numeric y coordinate", jsonBlock)

        if (xNum < 0.0 || xNum > 1000.0 || yNum < 0.0 || yNum > 1000.0) {
            return PopupParseResult.Invalid(
                "Coordinates out of 0..1000 range: x=$xNum, y=$yNum",
                jsonBlock
            )
        }

        // Local safety blacklist guard: force abort if forbidden words appear in target_label or reason
        if (containsBlacklistedKeyword(targetLabel) || containsBlacklistedKeyword(reason)) {
            return PopupParseResult.Valid(
                ParsedPopupDecision(
                    action = PopupAction.ABORT,
                    x = 0,
                    y = 0,
                    targetLabel = targetLabel,
                    reason = "Local safety guard blocked forbidden keyword in ($targetLabel / $reason)",
                    confidence = 1.0,
                    forcedAbortByLocalGuard = true,
                    extractedJson = jsonBlock
                )
            )
        }

        return PopupParseResult.Valid(
            ParsedPopupDecision(
                action = PopupAction.TAP,
                x = xNum.roundToInt().coerceIn(0, 1000),
                y = yNum.roundToInt().coerceIn(0, 1000),
                targetLabel = targetLabel.ifEmpty { "popup button" },
                reason = reason.ifEmpty { "dismiss popup" },
                confidence = confidence,
                forcedAbortByLocalGuard = false,
                extractedJson = jsonBlock
            )
        )
    }

    /**
     * Parse Stage 1 multi-screenshot macro sequence JSON returned by Qwen3.7 Flash.
     * Supports either `{"steps": [...]}` or a top-level `[...]` array.
     */
    fun parseLearnedSequence(rawText: String): Result<List<MacroTapStep>> = runCatching {
        val arr: JSONArray = extractJsonObject(rawText)?.let { objStr ->
            val obj = runCatching { JSONObject(objStr) }.getOrNull()
            obj?.optJSONArray("steps") ?: obj?.optJSONArray("sequence")
        } ?: extractJsonArray(rawText)?.let { JSONArray(it) }
            ?: error("No valid JSON steps array found in response")

        val out = mutableListOf<MacroTapStep>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val xNum = parseFiniteNumber(item, "x") ?: continue
            val yNum = parseFiniteNumber(item, "y") ?: continue
            if (xNum !in 0.0..1000.0 || yNum !in 0.0..1000.0) continue
            val label = item.optString("label", item.optString("target_label", "Step ${i + 1}")).trim()
            if (containsBlacklistedKeyword(label)) continue
            val delayMs = item.optLong("delayMs", item.optLong("delay_ms", 1500L)).coerceIn(300L, 60_000L)
            out.add(
                MacroTapStep(
                    label = label.ifEmpty { "Step ${i + 1}" },
                    x = xNum.roundToInt().coerceIn(0, 1000),
                    y = yNum.roundToInt().coerceIn(0, 1000),
                    delayMs = delayMs
                )
            )
        }
        require(out.isNotEmpty()) { "Parsed sequence contained zero safe tap steps" }
        out
    }

    private fun parseFiniteNumber(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key) ?: return null
        val d = when (value) {
            is Number -> value.toDouble()
            is String -> value.trim().toDoubleOrNull() ?: return null
            else -> return null
        }
        return if (d.isFinite()) d else null
    }
}
