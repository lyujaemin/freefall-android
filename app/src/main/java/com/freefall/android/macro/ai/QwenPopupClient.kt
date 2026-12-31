package com.freefall.android.macro.ai

import com.freefall.android.core.security.SecretRedactor
import com.freefall.android.macro.model.MacroAiEndpoint
import com.freefall.android.macro.model.MacroAiSettings
import com.freefall.android.macro.model.MacroTapStep
import com.freefall.android.macro.model.TokenUsage
import com.freefall.android.macro.vision.EncodedMacroImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class PopupAiCallOutcome(
    val parseResult: PopupParseResult,
    val modelUsed: String,
    val thinkingEnabled: Boolean,
    val usage: TokenUsage,
    val costUsd: Double,
    val latencyMs: Long,
    val rawContent: String
)

interface PopupAiSolver {
    suspend fun resolvePopupSingleTurn(
        image: EncodedMacroImage,
        settings: MacroAiSettings,
        apiKey: String,
        enableThinking: Boolean,
        overrideModelId: String? = null
    ): Result<PopupAiCallOutcome>

    suspend fun learnMacroSequence(
        images: List<EncodedMacroImage>,
        settings: MacroAiSettings,
        apiKey: String,
        userHint: String = ""
    ): Result<Pair<List<MacroTapStep>, TokenUsage>>
}

/**
 * Exact fixed system prompt for `qwen/qwen3.7-flash` popup resolution.
 * Kept 100% immutable across every single-turn popup call to maximize automatic
 * prefix prompt caching and visual coordinate accuracy.
 */
object QwenSystemPrompts {
    const val POPUP_SOLVER_SYSTEM_PROMPT: String =
        "You are a mobile game UI popup detector and single-tap coordinate locator.\n" +
            "Inspect the attached screenshot and return ONLY a single JSON object.\n" +
            "Use normalized coordinates from 0 to 1000 where (0,0) is top-left and (1000,1000) is bottom-right.\n" +
            "\n" +
            "Visual button priority (pick the first clearly visible safe element):\n" +
            "1. Corner close icon such as a white, gray, or dark \"X\" button inside or outside the popup frame (usually top-right or bottom-center).\n" +
            "2. Safe dismissal text buttons such as \"닫기\", \"취소\", \"나중에\", \"건너뛰기\", \"Close\", \"Cancel\", \"Later\", \"Skip\", \"No thanks\".\n" +
            "3. Neutral acknowledgement or reward claim buttons such as \"확인\", \"수령\", \"보상 받기\", \"OK\", \"Confirm\", \"Claim\" ONLY when no purchase or deletion is involved.\n" +
            "4. Empty dimmed backdrop outside a modal card when no button exists.\n" +
            "\n" +
            "Strict safety blacklist — NEVER tap these:\n" +
            "- \"데이터 삭제\", \"계정 삭제\", \"초기화\", \"탈퇴\", \"해제\", \"Delete\", \"Reset\", \"Erase\"\n" +
            "- \"결제\", \"구매\", \"충전\", \"구독\", \"유료\", \"원\", \"USD\", \"\$\", \"Pay\", \"Buy\", \"Purchase\", \"Subscribe\"\n" +
            "- \"광고 시청\", \"광고 보고\", \"Watch Ad\"\n" +
            "If a popup requires tapping any blacklisted item, or if no safe close/confirm element exists, return action=\"abort\".\n" +
            "\n" +
            "Output JSON format strictly:\n" +
            "{\"action\":\"tap\",\"x\":885,\"y\":142,\"target_label\":\"top-right white X close button\",\"reason\":\"modal close button\",\"confidence\":0.92}\n" +
            "or\n" +
            "{\"action\":\"abort\",\"x\":0,\"y\":0,\"target_label\":\"none\",\"reason\":\"payment or delete confirmation detected\",\"confidence\":0.95}"

    const val SEQUENCE_LEARNER_SYSTEM_PROMPT: String =
        "You are a mobile idle-game macro sequence planner. Inspect the attached game screenshots and identify safe repeating farm/upgrade/claim buttons to tap in a loop.\n" +
            "Use normalized coordinates 0..1000 where (0,0) is top-left and (1000,1000) is bottom-right.\n" +
            "NEVER include payment, purchase, delete, reset, logout, or ad-watching buttons.\n" +
            "Return ONLY a single JSON object:\n" +
            "{\"steps\":[{\"label\":\"Upgrade Hero\",\"x\":500,\"y\":820,\"delayMs\":1500}]}"
}

/**
 * Stateless single-turn OpenAI-compatible HTTP client for `Qwen3.7 Flash`:
 * - Default endpoint: OpenRouter (`qwen/qwen3.7-flash`) with `"reasoning": {"enabled": false/true}`
 * - Secondary endpoint: Alibaba Cloud DashScope compatible with `"enable_thinking": false/true`
 * - Optional fallback model override for 1 final escalation attempt
 * - Never accumulates conversation history (strictly 1 system + 1 user message per call)
 */
class QwenPopupClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
) : PopupAiSolver {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun buildPopupRequestBody(
        image: EncodedMacroImage,
        settings: MacroAiSettings,
        enableThinking: Boolean,
        overrideModelId: String? = null
    ): JSONObject {
        val useFallbackOpenRouter = !overrideModelId.isNullOrBlank()
        val endpoint = if (useFallbackOpenRouter) MacroAiEndpoint.OPENROUTER else settings.endpoint
        val modelId = overrideModelId?.trim()?.takeIf { it.isNotEmpty() } ?: when (endpoint) {
            MacroAiEndpoint.OPENROUTER -> settings.openRouterModel.trim().ifEmpty { MacroAiEndpoint.OPENROUTER.defaultModel }
            MacroAiEndpoint.DASHSCOPE -> settings.dashScopeModel.trim().ifEmpty { MacroAiEndpoint.DASHSCOPE.defaultModel }
        }

        val userContent = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", "Locate the safest single tap to close this popup, or abort if unsafe."))
            put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:${image.mimeType};base64,${image.base64}")
                    )
            )
        }

        return JSONObject().apply {
            put("model", modelId)
            put("temperature", 0.0)
            put("max_tokens", if (enableThinking) 1024 else 256)
            put("response_format", JSONObject().put("type", "json_object"))
            when (endpoint) {
                MacroAiEndpoint.OPENROUTER -> {
                    put("reasoning", JSONObject().put("enabled", enableThinking))
                }
                MacroAiEndpoint.DASHSCOPE -> {
                    put("enable_thinking", enableThinking)
                }
            }
            // Strictly stateless single-turn: fixed system prompt + 1 current user screenshot
            put(
                "messages",
                JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", QwenSystemPrompts.POPUP_SOLVER_SYSTEM_PROMPT))
                    put(JSONObject().put("role", "user").put("content", userContent))
                }
            )
        }
    }

    override suspend fun resolvePopupSingleTurn(
        image: EncodedMacroImage,
        settings: MacroAiSettings,
        apiKey: String,
        enableThinking: Boolean,
        overrideModelId: String?
    ): Result<PopupAiCallOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "API key is missing. Configure OpenRouter or DashScope key in Settings." }
            val startMs = System.currentTimeMillis()
            val bodyJson = buildPopupRequestBody(image, settings, enableThinking, overrideModelId)
            val modelUsed = bodyJson.getString("model")
            val endpoint = if (!overrideModelId.isNullOrBlank()) MacroAiEndpoint.OPENROUTER else settings.endpoint
            val url = when (endpoint) {
                MacroAiEndpoint.OPENROUTER -> settings.openRouterUrl.trim().ifEmpty { MacroAiEndpoint.OPENROUTER.defaultBaseUrl }
                MacroAiEndpoint.DASHSCOPE -> settings.dashScopeUrl.trim().ifEmpty { MacroAiEndpoint.DASHSCOPE.defaultBaseUrl }
            }

            val req = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .apply {
                    if (endpoint == MacroAiEndpoint.OPENROUTER) {
                        header("HTTP-Referer", "https://freefall.run")
                        header("X-Title", "Freefall Android Hybrid Macro")
                    }
                }
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${SecretRedactor.redact(rawBody.take(300))}")
                }
                val parsedRoot = JSONObject(rawBody)
                val content = extractMessageText(parsedRoot)
                val usage = UsageCostTracker.parseUsage(parsedRoot)
                val costUsd = UsageCostTracker.estimateCostUsd(usage, settings)
                val latency = System.currentTimeMillis() - startMs
                val parseResult = PopupResponseParser.parsePopupDecision(content)
                PopupAiCallOutcome(
                    parseResult = parseResult,
                    modelUsed = modelUsed,
                    thinkingEnabled = enableThinking,
                    usage = usage,
                    costUsd = costUsd,
                    latencyMs = latency,
                    rawContent = content.take(500)
                )
            }
        }
    }

    override suspend fun learnMacroSequence(
        images: List<EncodedMacroImage>,
        settings: MacroAiSettings,
        apiKey: String,
        userHint: String
    ): Result<Pair<List<MacroTapStep>, TokenUsage>> = withContext(Dispatchers.IO) {
        runCatching {
            require(images.isNotEmpty()) { "Capture at least one screenshot to learn a sequence." }
            require(apiKey.isNotBlank()) { "API key is missing." }

            val endpoint = settings.endpoint
            val url = when (endpoint) {
                MacroAiEndpoint.OPENROUTER -> settings.openRouterUrl.trim().ifEmpty { MacroAiEndpoint.OPENROUTER.defaultBaseUrl }
                MacroAiEndpoint.DASHSCOPE -> settings.dashScopeUrl.trim().ifEmpty { MacroAiEndpoint.DASHSCOPE.defaultBaseUrl }
            }
            val modelId = when (endpoint) {
                MacroAiEndpoint.OPENROUTER -> settings.openRouterModel.trim().ifEmpty { MacroAiEndpoint.OPENROUTER.defaultModel }
                MacroAiEndpoint.DASHSCOPE -> settings.dashScopeModel.trim().ifEmpty { MacroAiEndpoint.DASHSCOPE.defaultModel }
            }

            val promptText = buildString {
                append("Analyze these ${images.size} sequential game screenshots and output the repeating safe tap steps JSON.")
                if (userHint.isNotBlank()) append(" User focus: ${userHint.take(200)}")
            }
            val userContent = JSONArray().apply {
                put(JSONObject().put("type", "text").put("text", promptText))
                images.take(4).forEach { img ->
                    put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:${img.mimeType};base64,${img.base64}"))
                    )
                }
            }

            val bodyJson = JSONObject().apply {
                put("model", modelId)
                put("temperature", 0.1)
                put("max_tokens", 1024)
                put("response_format", JSONObject().put("type", "json_object"))
                when (endpoint) {
                    MacroAiEndpoint.OPENROUTER -> put("reasoning", JSONObject().put("enabled", false))
                    MacroAiEndpoint.DASHSCOPE -> put("enable_thinking", false)
                }
                put(
                    "messages",
                    JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", QwenSystemPrompts.SEQUENCE_LEARNER_SYSTEM_PROMPT))
                        put(JSONObject().put("role", "user").put("content", userContent))
                    }
                )
            }

            val req = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .apply {
                    if (endpoint == MacroAiEndpoint.OPENROUTER) {
                        header("HTTP-Referer", "https://freefall.run")
                        header("X-Title", "Freefall Android Hybrid Macro")
                    }
                }
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${SecretRedactor.redact(rawBody.take(300))}")
                }
                val root = JSONObject(rawBody)
                val content = extractMessageText(root)
                val usage = UsageCostTracker.parseUsage(root)
                val steps = PopupResponseParser.parseLearnedSequence(content).getOrThrow()
                steps to usage
            }
        }
    }

    private fun extractMessageText(root: JSONObject): String {
        val msg = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return ""
        val content = msg.opt("content")
        return when (content) {
            is String -> content
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    append(content.optJSONObject(i)?.optString("text").orEmpty())
                }
            }
            else -> ""
        }
    }
}
