package com.freefall.android.core.providers

import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.model.ScreenFrame
import com.freefall.android.core.model.ThinkingLevel
import com.freefall.android.core.safety.OnlineRiskDecider
import com.freefall.android.core.safety.OnlineRiskResult
import com.freefall.android.core.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class ProviderRequestConfig(
    val provider: ProviderType,
    val modelId: String,
    val apiKey: String?,
    val baseUrl: String,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.AUTO
)

interface LlmProvider {
    val spec: String
    /**
     * Gemini models output coordinates on a 0-1000 normalized grid regardless of prompt wording.
     * When true, Freefall emits 0-1000 element coordinates and converts model output back to screen pixels.
     */
    val usesNorm1000Coordinates: Boolean get() = false

    fun streamTurn(
        systemPrompt: String,
        userContext: String,
        frame: ScreenFrame?,
        mode: InputMode
    ): Flow<String>

    suspend fun ping(): Result<String>
}

object ProviderFactory {
    fun createHttpClient(connectSec: Long = 15, readSec: Long = 90): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

    fun create(config: ProviderRequestConfig, client: OkHttpClient = createHttpClient()): LlmProvider {
        return when (config.provider) {
            ProviderType.DEMO -> DemoProvider()
            ProviderType.ANTHROPIC -> AnthropicProvider(config, client)
            ProviderType.GEMINI -> GeminiProvider(config, client)
            ProviderType.OPENROUTER,
            ProviderType.OPENAI,
            ProviderType.DEEPSEEK,
            ProviderType.OLLAMA -> OpenAiCompatibleProvider(config, client)
        }
    }
}

/**
 * Gemini 4 / Helium / Neon / Carbon / Hydrogen & 3.5+ API compatibility rules
 * ported directly from Freefall v0.4.0 `providers/gemini.py`.
 */
object GeminiModelCompat {
    const val THINKING_HEADROOM = 2048
    const val MAX_OUTPUT_CAP = 32768
    private val VERSION_RE = Regex("""gemini-(\d+)(?:\.(\d+))?""", RegexOption.IGNORE_CASE)
    private const val GENERIC_INVALID_ARG = "request contains an invalid argument"

    /**
     * Parse `(major, minor)` of a Gemini model ID.
     * Gemini 4 models named without a number (such as `gemini-helium` or `google/gemini-helium`)
     * read as generation `(4, 0)`.
     */
    fun modelVersion(model: String): Pair<Int, Int> {
        val low = model.lowercase().removePrefix("models/")
        VERSION_RE.find(low)?.let { m ->
            val major = m.groupValues[1].toIntOrNull() ?: 2
            val minor = m.groupValues[2].toIntOrNull() ?: 0
            return major to minor
        }
        val afterGemini = if ("gemini-" in low) low.substringAfterLast("gemini-") else ""
        if (afterGemini.isNotEmpty() && afterGemini.none { it.isDigit() }) {
            return 4 to 0
        }
        return 2 to 0
    }

    fun isGeminiModel(model: String): Boolean = model.lowercase().contains("gemini")

    /**
     * Gemini 4 models (including `gemini-helium`, `gemini-4-neon`, `gemini-4-carbon`,
     * `gemini-4-hydrogen`) and Gemini 3.5+ Flash/Flash-Lite deprecate `temperature`
     * and may reject requests containing it with HTTP 400.
     */
    fun supportsTemperature(model: String): Boolean {
        val (major, minor) = modelVersion(model)
        if (major >= 4) return false
        if (major == 3 && minor >= 5) {
            return !model.lowercase().contains("flash")
        }
        return true
    }

    /**
     * Compute `thinkingConfig` for Gemini models based on model generation and user preference.
     */
    fun resolveThinkingConfig(model: String, requested: ThinkingLevel): JSONObject? {
        val low = model.lowercase().removePrefix("models/")
        if (listOf("live", "image", "tts", "embedding", "decision").any { it in low }) {
            return null
        }
        val (major, minor) = modelVersion(low)

        // Explicit user choice
        if (requested != ThinkingLevel.AUTO) {
            if (major < 3) {
                return if (requested == ThinkingLevel.MINIMAL) JSONObject().put("thinkingBudget", 0) else null
            }
            // Gemini 4 models other than `gemini-helium` reject `minimal`; clamp to `low`.
            val level = if (major >= 4 && requested == ThinkingLevel.MINIMAL && !low.contains("helium")) {
                "low"
            } else {
                requested.wireValue
            }
            return JSONObject().put("thinkingLevel", level)
        }

        // AUTO: lowest-latency setting for screen control loops (matching Freefall gemini.py)
        return when {
            major >= 4 -> JSONObject().put("thinkingLevel", "low")
            !low.contains("flash") -> null
            major < 3 -> JSONObject().put("thinkingBudget", 0)
            major == 3 && minor >= 8 -> JSONObject().put("thinkingLevel", "low")
            else -> JSONObject().put("thinkingLevel", "minimal")
        }
    }

    /**
     * Gemini counts thinking tokens against `maxOutputTokens`. Add `THINKING_HEADROOM`
     * whenever the model may think so it never exhausts tokens before emitting commands.
     */
    fun outputBudget(baseMaxTokens: Int, thinkingConfig: JSONObject?): Int {
        val noHeadroom = thinkingConfig != null && (
            thinkingConfig.optInt("thinkingBudget", -1) == 0 ||
                thinkingConfig.optString("thinkingLevel") == "minimal"
            )
        if (noHeadroom) return baseMaxTokens
        return maxOf(baseMaxTokens, minOf(baseMaxTokens + THINKING_HEADROOM, MAX_OUTPUT_CAP))
    }

    fun isThinkingRejection(httpCode: Int, errorBody: String): Boolean {
        if (httpCode != 400) return false
        val lower = errorBody.lowercase().trim().trimEnd('.')
        return "think" in lower || lower.endsWith(GENERIC_INVALID_ARG)
    }

    fun buildGenerationPayload(
        model: String,
        systemPrompt: String?,
        userContext: String,
        frame: ScreenFrame?,
        baseMaxTokens: Int,
        thinkingConfig: JSONObject?
    ): JSONObject {
        val parts = JSONArray().apply {
            if (frame != null && frame.jpegBytes.isNotEmpty()) {
                val b64 = Base64.getEncoder().encodeToString(frame.jpegBytes)
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject().put("mimeType", "image/jpeg").put("data", b64)
                    )
                )
            }
            put(JSONObject().put("text", userContext))
        }

        val genConfig = JSONObject().apply {
            put("maxOutputTokens", outputBudget(baseMaxTokens, thinkingConfig))
            if (supportsTemperature(model)) {
                put("temperature", 0.2)
            }
            if (thinkingConfig != null) {
                put("thinkingConfig", thinkingConfig)
            }
        }

        return JSONObject().apply {
            if (!systemPrompt.isNullOrBlank()) {
                put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                )
            }
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put("generationConfig", genConfig)
        }
    }

    /**
     * Extract visible non-thought text from a Gemini candidate payload.
     */
    fun extractVisibleText(payload: JSONObject): String {
        val cands = payload.optJSONArray("candidates") ?: return ""
        val sb = StringBuilder()
        for (c in 0 until cands.length()) {
            val partArr = cands.optJSONObject(c)?.optJSONObject("content")?.optJSONArray("parts") ?: continue
            for (i in 0 until partArr.length()) {
                val part = partArr.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val txt = part.optString("text").orEmpty()
                if (txt.isNotEmpty()) sb.append(txt)
            }
        }
        return sb.toString()
    }
}

/**
 * Thin SSE streaming HTTP adapter for OpenRouter, OpenAI, DeepSeek, Ollama, LM Studio, vLLM,
 * and any OpenAI-compatible server — zero vendor SDKs, instant cancellation on Stop,
 * multi-line SSE JSON reassembly (#3462), and OpenRouter mandatory-reasoning handling
 * for Gemini Helium / Gemini 4 Neon / Carbon / 3.5 Flash-Lite.
 */
class OpenAiCompatibleProvider(
    private val config: ProviderRequestConfig,
    private val client: OkHttpClient
) : LlmProvider {
    override val spec: String = "${config.provider.id}:${config.modelId}"
    override val usesNorm1000Coordinates: Boolean = GeminiModelCompat.isGeminiModel(config.modelId)

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    @Volatile
    private var openRouterReasoningRequired = false

    fun buildOpenRouterReasoning(forceMandatory: Boolean): Pair<JSONObject?, Int> {
        if (config.provider != ProviderType.OPENROUTER) return null to 0
        val requested = config.thinkingLevel
        val isGemini4OrMandatory = forceMandatory || openRouterReasoningRequired ||
            (GeminiModelCompat.isGeminiModel(config.modelId) && GeminiModelCompat.modelVersion(config.modelId).first >= 4) ||
            config.modelId.contains("gemini-3.5-flash", ignoreCase = true)

        if (requested != ThinkingLevel.AUTO) {
            val effort = when (requested) {
                ThinkingLevel.MINIMAL -> "minimal"
                ThinkingLevel.LOW -> "low"
                ThinkingLevel.MEDIUM -> "medium"
                ThinkingLevel.HIGH -> "high"
                ThinkingLevel.EXTRA -> "xhigh"
                ThinkingLevel.AUTO -> "low"
            }
            val headroom = if (requested == ThinkingLevel.MINIMAL) 0 else GeminiModelCompat.THINKING_HEADROOM
            return JSONObject().put("effort", effort).put("exclude", true) to headroom
        }
        return if (isGemini4OrMandatory) {
            JSONObject().put("effort", "low").put("exclude", true) to GeminiModelCompat.THINKING_HEADROOM
        } else {
            JSONObject().put("enabled", false) to 0
        }
    }

    override fun streamTurn(
        systemPrompt: String,
        userContext: String,
        frame: ScreenFrame?,
        mode: InputMode
    ): Flow<String> = callbackFlow {
        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val userContent = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", userContext))
            if (frame != null && frame.jpegBytes.isNotEmpty()) {
                val b64 = Base64.getEncoder().encodeToString(frame.jpegBytes)
                put(
                    JSONObject()
                        .put("type", "image_url")
                        .put(
                            "image_url",
                            JSONObject()
                                .put("url", "data:image/jpeg;base64,$b64")
                                .put("detail", "high")
                        )
                )
            }
        }

        fun buildRequest(forceMandatoryReasoning: Boolean): Request {
            val (reasoningObj, headroom) = buildOpenRouterReasoning(forceMandatoryReasoning)
            val bodyJson = JSONObject().apply {
                put("model", config.modelId)
                put("stream", true)
                if (!GeminiModelCompat.isGeminiModel(config.modelId) || GeminiModelCompat.supportsTemperature(config.modelId)) {
                    put("temperature", 0.1)
                }
                put("max_tokens", 1024 + headroom)
                if (reasoningObj != null) {
                    put("reasoning", reasoningObj)
                }
                put(
                    "messages",
                    JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                        put(JSONObject().put("role", "user").put("content", userContent))
                    }
                )
            }
            return Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .apply {
                    if (!config.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${config.apiKey.trim()}")
                    if (config.provider == ProviderType.OPENROUTER) {
                        header("HTTP-Referer", "https://freefall.run")
                        header("X-Title", "Freefall Android")
                    }
                }
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()
        }

        val activeCall = AtomicReference(client.newCall(buildRequest(forceMandatoryReasoning = false)))
        val worker = Thread {
            try {
                var retriedMandatory = false
                while (true) {
                    val call = activeCall.get()
                    var shouldRetry = false
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val rawErr = resp.body?.string().orEmpty()
                            if (config.provider == ProviderType.OPENROUTER &&
                                resp.code == 400 &&
                                !retriedMandatory &&
                                rawErr.contains("reasoning is mandatory", ignoreCase = true)
                            ) {
                                openRouterReasoningRequired = true
                                retriedMandatory = true
                                shouldRetry = true
                                return@use
                            }
                            val err = SecretRedactor.redact(rawErr.take(400).ifBlank { "HTTP ${resp.code}" })
                            close(IOException("Provider error (${resp.code}): $err"))
                            return@use
                        }
                        val reader = resp.body?.charStream()?.let { BufferedReader(it) }
                        if (reader == null) {
                            close(IOException("Empty response stream from ${config.provider.displayName}"))
                            return@use
                        }
                        readSseStream(reader) { payload ->
                            if (payload == "[DONE]") return@readSseStream
                            parseOpenAiDelta(payload)?.let { delta ->
                                if (delta.isNotEmpty()) trySend(delta)
                            }
                        }
                    }
                    if (shouldRetry) {
                        activeCall.set(client.newCall(buildRequest(forceMandatoryReasoning = true)))
                        continue
                    }
                    break
                }
                close()
            } catch (e: Exception) {
                if (!activeCall.get().isCanceled()) {
                    close(IOException(SecretRedactor.redact(e.message ?: "Network error"), e))
                } else {
                    close()
                }
            }
        }
        worker.isDaemon = true
        worker.start()

        awaitClose {
            activeCall.get().cancel()
        }
    }

    override suspend fun ping(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
            val (reasoningObj, headroom) = buildOpenRouterReasoning(forceMandatory = false)
            val bodyJson = JSONObject().apply {
                put("model", config.modelId)
                put("max_tokens", 24 + headroom)
                if (reasoningObj != null) put("reasoning", reasoningObj)
                put(
                    "messages",
                    JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with OK"))
                )
            }
            val req = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .apply {
                    if (!config.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${config.apiKey.trim()}")
                    if (config.provider == ProviderType.OPENROUTER) {
                        header("HTTP-Referer", "https://freefall.run")
                        header("X-Title", "Freefall Android")
                    }
                }
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code}: ${SecretRedactor.redact(txt.take(240))}")
                }
                val parsed = JSONObject(txt)
                val reply = parsed.optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    ?.trim()
                    .orEmpty()
                if (reply.isEmpty()) error("Model returned empty text")
                reply.take(60)
            }
        }
    }

    private fun parseOpenAiDelta(jsonStr: String): String? {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return null
        val choices = obj.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val delta = choices.optJSONObject(0)?.optJSONObject("delta") ?: return null
        val content = delta.opt("content")
        return when (content) {
            is String -> content
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i)
                    val txt = part?.optString("text").orEmpty()
                    if (txt.isNotEmpty()) append(txt)
                }
            }
            else -> null
        }
    }
}

/**
 * Thin SSE streaming HTTP adapter for Anthropic Messages API.
 */
class AnthropicProvider(
    private val config: ProviderRequestConfig,
    private val client: OkHttpClient
) : LlmProvider {
    override val spec: String = "anthropic:${config.modelId}"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    override fun streamTurn(
        systemPrompt: String,
        userContext: String,
        frame: ScreenFrame?,
        mode: InputMode
    ): Flow<String> = callbackFlow {
        val url = "${config.baseUrl.trimEnd('/')}/messages"
        val contentBlocks = JSONArray().apply {
            if (frame != null && frame.jpegBytes.isNotEmpty()) {
                val b64 = Base64.getEncoder().encodeToString(frame.jpegBytes)
                put(
                    JSONObject()
                        .put("type", "image")
                        .put(
                            "source",
                            JSONObject()
                                .put("type", "base64")
                                .put("media_type", "image/jpeg")
                                .put("data", b64)
                        )
                )
            }
            put(JSONObject().put("type", "text").put("text", userContext))
        }

        val bodyJson = JSONObject().apply {
            put("model", config.modelId)
            put("max_tokens", 1024)
            put("stream", true)
            put("system", systemPrompt)
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", contentBlocks)))
        }

        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("x-api-key", config.apiKey?.trim().orEmpty())
            .header("anthropic-version", "2023-06-01")
            .post(bodyJson.toString().toRequestBody(jsonMedia))
            .build()

        val call = client.newCall(req)
        val worker = Thread {
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = SecretRedactor.redact(resp.body?.string()?.take(400) ?: "HTTP ${resp.code}")
                        close(IOException("Anthropic error (${resp.code}): $err"))
                        return@use
                    }
                    val reader = resp.body?.charStream()?.let { BufferedReader(it) } ?: run {
                        close(IOException("Empty stream from Anthropic"))
                        return@use
                    }
                    readSseStream(reader) { payload ->
                        val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return@readSseStream
                        if (obj.optString("type") == "content_block_delta") {
                            val txt = obj.optJSONObject("delta")?.optString("text").orEmpty()
                            if (txt.isNotEmpty()) trySend(txt)
                        }
                    }
                }
                close()
            } catch (e: Exception) {
                if (!call.isCanceled()) close(IOException(SecretRedactor.redact(e.message ?: "Network error"), e))
                else close()
            }
        }
        worker.isDaemon = true
        worker.start()

        awaitClose { call.cancel() }
    }

    override suspend fun ping(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${config.baseUrl.trimEnd('/')}/messages"
            val bodyJson = JSONObject().apply {
                put("model", config.modelId)
                put("max_tokens", 20)
                put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with OK")))
            }
            val req = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("x-api-key", config.apiKey?.trim().orEmpty())
                .header("anthropic-version", "2023-06-01")
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${SecretRedactor.redact(txt.take(240))}")
                val reply = JSONObject(txt).optJSONArray("content")?.optJSONObject(0)?.optString("text")?.trim().orEmpty()
                if (reply.isEmpty()) error("Anthropic returned empty text")
                reply.take(60)
            }
        }
    }
}

/**
 * Thin SSE streaming HTTP adapter for Google Gemini API (`streamGenerateContent?alt=sse`),
 * fully compatible with Gemini Helium (`gemini-helium`), Gemini 4 Neon (`gemini-4-neon`),
 * Gemini 4 Carbon (`gemini-4-carbon`), Gemini 4 Hydrogen (`gemini-4-hydrogen`),
 * and Gemini 3.5+ Flash-Lite:
 * - Omits deprecated `temperature` on Gemini 4 & 3.5+ Flash models
 * - Configures `thinkingConfig` + `THINKING_HEADROOM` on `maxOutputTokens`
 * - Retries once without `thinkingConfig` if a model rejects thinking with HTTP 400
 * - Filters out `thought: true` internal reasoning parts from SSE stream
 * - Uses Gemini's native `0-1000` normalized coordinate grid
 */
class GeminiProvider(
    private val config: ProviderRequestConfig,
    private val client: OkHttpClient
) : LlmProvider {
    private val cleanModelId = config.modelId.removePrefix("models/")
    override val spec: String = "gemini:$cleanModelId"
    override val usesNorm1000Coordinates: Boolean = true
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var thinkingRejected = false

    override fun streamTurn(
        systemPrompt: String,
        userContext: String,
        frame: ScreenFrame?,
        mode: InputMode
    ): Flow<String> = callbackFlow {
        val url = "${config.baseUrl.trimEnd('/')}/models/$cleanModelId:streamGenerateContent?alt=sse"
        val initialThinking = if (thinkingRejected) null
        else GeminiModelCompat.resolveThinkingConfig(cleanModelId, config.thinkingLevel)

        fun buildRequest(thinking: JSONObject?): Request {
            val bodyJson = GeminiModelCompat.buildGenerationPayload(
                model = cleanModelId,
                systemPrompt = systemPrompt,
                userContext = userContext,
                frame = frame,
                baseMaxTokens = 1024,
                thinkingConfig = thinking
            )
            return Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", config.apiKey?.trim().orEmpty())
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()
        }

        val activeCall = AtomicReference(client.newCall(buildRequest(initialThinking)))
        val worker = Thread {
            try {
                var retried = false
                while (true) {
                    val call = activeCall.get()
                    var shouldRetryWithoutThinking = false
                    var streamError: IOException? = null
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val rawErr = resp.body?.string().orEmpty()
                            if (!retried && initialThinking != null && GeminiModelCompat.isThinkingRejection(resp.code, rawErr)) {
                                retried = true
                                thinkingRejected = true
                                shouldRetryWithoutThinking = true
                                return@use
                            }
                            val err = SecretRedactor.redact(rawErr.take(400).ifBlank { "HTTP ${resp.code}" })
                            streamError = IOException("Gemini error (${resp.code}): $err")
                            return@use
                        }
                        val reader = resp.body?.charStream()?.let { BufferedReader(it) } ?: run {
                            streamError = IOException("Empty stream from Gemini")
                            return@use
                        }
                        readSseStream(reader) { payload ->
                            val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return@readSseStream
                            obj.optJSONObject("error")?.let { errObj ->
                                val msg = SecretRedactor.redact(errObj.optString("message", errObj.toString()).take(350))
                                streamError = IOException("Gemini stream error: $msg")
                                return@readSseStream
                            }
                            val visible = GeminiModelCompat.extractVisibleText(obj)
                            if (visible.isNotEmpty()) trySend(visible)
                        }
                    }
                    if (shouldRetryWithoutThinking) {
                        activeCall.set(client.newCall(buildRequest(null)))
                        continue
                    }
                    streamError?.let {
                        close(it)
                        return@Thread
                    }
                    break
                }
                close()
            } catch (e: Exception) {
                if (!activeCall.get().isCanceled()) close(IOException(SecretRedactor.redact(e.message ?: "Network error"), e))
                else close()
            }
        }
        worker.isDaemon = true
        worker.start()

        awaitClose { activeCall.get().cancel() }
    }

    override suspend fun ping(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${config.baseUrl.trimEnd('/')}/models/$cleanModelId:generateContent"
            val thinking = GeminiModelCompat.resolveThinkingConfig(cleanModelId, config.thinkingLevel)
            val bodyJson = GeminiModelCompat.buildGenerationPayload(
                model = cleanModelId,
                systemPrompt = null,
                userContext = "Reply with OK",
                frame = null,
                baseMaxTokens = 24,
                thinkingConfig = thinking
            )
            val req = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", config.apiKey?.trim().orEmpty())
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${SecretRedactor.redact(txt.take(240))}")
                val reply = GeminiModelCompat.extractVisibleText(JSONObject(txt)).trim()
                if (reply.isEmpty()) error("Gemini returned empty text")
                reply.take(60)
            }
        }
    }
}

/**
 * Offline scripted Demo model (`fake:demo`) — needs zero API key and zero network.
 * Matches Freefall v0.4.0 rule: operates in Dry-run and Guide only, never injects real actions.
 */
class DemoProvider : LlmProvider {
    override val spec: String = "fake:demo"

    override fun streamTurn(
        systemPrompt: String,
        userContext: String,
        frame: ScreenFrame?,
        mode: InputMode
    ): Flow<String> = flow {
        val w = frame?.width ?: 1080
        val h = frame?.height ?: 2400
        val cx = w / 2
        val cy = h / 2
        if (mode == InputMode.GUIDE) {
            emit("answer \"## Freefall Demo Guide\\n1. This is an offline scripted demonstration — no data left your device.\\n2. In Guide mode, Freefall draws step badges, boxes, and arrows without tapping.\\n3. Add an API key in Settings > Models (Gemini Helium/Neon, OpenRouter, OpenAI, Anthropic, or Ollama) for live AI tasks.\"\n")
            emit("step 1 $cx ${(h * 0.35).toInt()} \"Target area\" color=orange\n")
            emit("box ${(w * 0.15).toInt()} ${(h * 0.30).toInt()} ${(w * 0.70).toInt()} ${(h * 0.12).toInt()} \"Highlighted section\" color=blue\n")
            emit("arrow $cx ${(h * 0.58).toInt()} $cx ${(h * 0.42).toInt()} \"Look here\" color=green\n")
            emit("done \"Demo guide complete\"\n")
        } else {
            emit("box ${(w * 0.2).toInt()} ${(h * 0.44).toInt()} ${(w * 0.6).toInt()} ${(h * 0.12).toInt()} \"Demo target\" color=orange\n")
            emit("click $cx $cy\n")
            emit("scroll $cx $cy 0 540\n")
            emit("say \"Demo dry-run planned a tap and scroll without touching your screen.\"\n")
            emit("done \"Offline demo dry-run finished\"\n")
        }
    }

    override suspend fun ping(): Result<String> = Result.success("Demo model ready (offline)")
}

/**
 * Structured online safety decider with bounded timeout supporting both Direct Gemini
 * (including Gemini Helium / Gemini 4 Neon) and OpenAI-compatible endpoints.
 */
class StructuredOnlineDecider(
    private val config: ProviderRequestConfig
) : OnlineRiskDecider {
    private val client = ProviderFactory.createHttpClient(connectSec = 4, readSec = 6)
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    override suspend fun evaluateRisk(
        task: String,
        commandSummary: String,
        targetDescription: String,
        screenStateText: String
    ): OnlineRiskResult = withContext(Dispatchers.IO) {
        if (config.provider == ProviderType.DEMO || (config.provider.requiresApiKey && config.apiKey.isNullOrBlank())) {
            return@withContext OnlineRiskResult.Unavailable("No decider key configured")
        }
        val prompt = """
            Assess if this Android UI action is irreversible/high-risk (sending message/email, deleting data, paying/buying/ordering, entering credentials/passwords, granting system permissions, or sharing personal data).
            Return ONLY JSON: {"score": 0..4, "reason": "short explanation"}
            Score 0-1: safe navigation/reading/typing search. Score 3-4: irreversible/risky, must confirm.
            Task: ${task.take(240)}
            Action: ${commandSummary.take(200)}
            Target: ${targetDescription.take(160)}
            Screen: ${screenStateText.take(400)}
        """.trimIndent()

        try {
            val content = if (config.provider == ProviderType.GEMINI) {
                callGeminiDecider(prompt)
            } else {
                callOpenAiCompatibleDecider(prompt)
            }
            when (content) {
                is DeciderRaw.Refused -> return@withContext OnlineRiskResult.RefusedOrNoCredit(content.msg)
                is DeciderRaw.Unavailable -> return@withContext OnlineRiskResult.Unavailable(content.msg)
                is DeciderRaw.Text -> {
                    val jsonStart = content.value.indexOf('{')
                    val jsonEnd = content.value.lastIndexOf('}')
                    if (jsonStart < 0 || jsonEnd <= jsonStart) {
                        return@withContext OnlineRiskResult.RefusedOrNoCredit("Malformed safety decision")
                    }
                    val parsed = JSONObject(content.value.substring(jsonStart, jsonEnd + 1))
                    val score = parsed.optDouble("score", 3.0).coerceIn(0.0, 4.0)
                    val reason = parsed.optString("reason", "Checked by decider")
                    OnlineRiskResult.Scored(score, reason)
                }
            }
        } catch (e: Exception) {
            OnlineRiskResult.Unavailable(SecretRedactor.redact(e.message ?: "timeout"))
        }
    }

    private sealed class DeciderRaw {
        data class Text(val value: String) : DeciderRaw()
        data class Refused(val msg: String) : DeciderRaw()
        data class Unavailable(val msg: String) : DeciderRaw()
    }

    private fun callGeminiDecider(prompt: String): DeciderRaw {
        val cleanModel = config.modelId.removePrefix("models/")
        val url = "${config.baseUrl.trimEnd('/')}/models/$cleanModel:generateContent"
        val thinking = GeminiModelCompat.resolveThinkingConfig(cleanModel, ThinkingLevel.AUTO)
        val body = GeminiModelCompat.buildGenerationPayload(
            model = cleanModel,
            systemPrompt = null,
            userContext = prompt,
            frame = null,
            baseMaxTokens = 100,
            thinkingConfig = thinking
        )
        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("x-goog-api-key", config.apiKey?.trim().orEmpty())
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code in setOf(402, 403)) return DeciderRaw.Refused("HTTP ${resp.code}")
            if (resp.code == 429 && raw.contains("quota", ignoreCase = true)) return DeciderRaw.Refused("Quota exceeded")
            if (!resp.isSuccessful) return DeciderRaw.Unavailable("HTTP ${resp.code}")
            return DeciderRaw.Text(GeminiModelCompat.extractVisibleText(JSONObject(raw)))
        }
    }

    private fun callOpenAiCompatibleDecider(prompt: String): DeciderRaw {
        val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
        val headroom = if (GeminiModelCompat.isGeminiModel(config.modelId) && GeminiModelCompat.modelVersion(config.modelId).first >= 4) {
            GeminiModelCompat.THINKING_HEADROOM
        } else 0
        val body = JSONObject().apply {
            put("model", config.modelId)
            if (!GeminiModelCompat.isGeminiModel(config.modelId) || GeminiModelCompat.supportsTemperature(config.modelId)) {
                put("temperature", 0.0)
            }
            put("max_tokens", 100 + headroom)
            if (config.provider == ProviderType.OPENROUTER && headroom > 0) {
                put("reasoning", JSONObject().put("effort", "low").put("exclude", true))
            }
            put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        }
        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .apply {
                if (!config.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${config.apiKey.trim()}")
            }
            .post(body.toString().toRequestBody(jsonMedia))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code in setOf(402, 403)) return DeciderRaw.Refused("HTTP ${resp.code}")
            if (resp.code == 429 && raw.contains("credit", ignoreCase = true)) return DeciderRaw.Refused("No credit left")
            if (!resp.isSuccessful) return DeciderRaw.Unavailable("HTTP ${resp.code}")
            val text = JSONObject(raw)
                .optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content").orEmpty()
            return DeciderRaw.Text(text)
        }
    }
}

/**
 * Shared SSE line reader supporting multi-line `data:` event blocks and JSON reassembly
 * when an SSE payload is split across lines (Freefall v0.4.0 #3462).
 */
internal fun readSseStream(reader: BufferedReader, onEvent: (String) -> Unit) {
    val eventBuf = StringBuilder()
    while (true) {
        val line = reader.readLine() ?: break
        when {
            line.isEmpty() -> {
                if (eventBuf.isNotEmpty()) {
                    onEvent(eventBuf.toString().trim())
                    eventBuf.clear()
                }
            }
            line.startsWith("data:") -> {
                val payload = line.removePrefix("data:").trimStart()
                if (payload == "[DONE]") {
                    if (eventBuf.isNotEmpty()) {
                        onEvent(eventBuf.toString().trim())
                        eventBuf.clear()
                    }
                    onEvent("[DONE]")
                    return
                }
                if (eventBuf.isNotEmpty()) eventBuf.append('\n')
                eventBuf.append(payload)
                if (payload.startsWith("{") && payload.endsWith("}")) {
                    val candidate = eventBuf.toString().trim()
                    if (runCatching { JSONObject(candidate) }.isSuccess) {
                        onEvent(candidate)
                        eventBuf.clear()
                    }
                }
            }
        }
    }
    if (eventBuf.isNotEmpty()) {
        onEvent(eventBuf.toString().trim())
    }
}
