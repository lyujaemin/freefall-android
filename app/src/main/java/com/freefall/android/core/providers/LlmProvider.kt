package com.freefall.android.core.providers

import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.model.ScreenFrame
import com.freefall.android.core.safety.OnlineRiskDecider
import com.freefall.android.core.safety.OnlineRiskResult
import com.freefall.android.core.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.Call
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

data class ProviderRequestConfig(
    val provider: ProviderType,
    val modelId: String,
    val apiKey: String?,
    val baseUrl: String
)

interface LlmProvider {
    val spec: String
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
 * Thin SSE streaming HTTP adapter for OpenRouter, OpenAI, DeepSeek, Ollama, LM Studio, vLLM,
 * and any OpenAI-compatible server — zero vendor SDKs, instant cancellation on Stop,
 * and multi-line SSE JSON reassembly (v0.4.0 #3462).
 */
class OpenAiCompatibleProvider(
    private val config: ProviderRequestConfig,
    private val client: OkHttpClient
) : LlmProvider {
    override val spec: String = "${config.provider.id}:${config.modelId}"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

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

        val bodyJson = JSONObject().apply {
            put("model", config.modelId)
            put("stream", true)
            put("temperature", 0.1)
            put("max_tokens", 1024)
            put(
                "messages",
                JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", systemPrompt))
                    put(JSONObject().put("role", "user").put("content", userContent))
                }
            )
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(bodyJson.toString().toRequestBody(jsonMedia))

        if (!config.apiKey.isNullOrBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }
        if (config.provider == ProviderType.OPENROUTER) {
            reqBuilder.header("HTTP-Referer", "https://freefall.run")
            reqBuilder.header("X-Title", "Freefall Android")
        }

        val call = client.newCall(reqBuilder.build())
        val worker = Thread {
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = SecretRedactor.redact(resp.body?.string()?.take(400) ?: "HTTP ${resp.code}")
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
                close()
            } catch (e: Exception) {
                if (!call.isCanceled()) {
                    close(IOException(SecretRedactor.redact(e.message ?: "Network error"), e))
                } else {
                    close()
                }
            }
        }
        worker.isDaemon = true
        worker.start()

        awaitClose {
            call.cancel()
        }
    }

    override suspend fun ping(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
            val bodyJson = JSONObject().apply {
                put("model", config.modelId)
                put("max_tokens", 20)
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
                if (reply.isEmpty()) error("Model returned empty text within 20 tokens")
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
 * Thin SSE streaming HTTP adapter for Google Gemini API (`streamGenerateContent?alt=sse`).
 */
class GeminiProvider(
    private val config: ProviderRequestConfig,
    private val client: OkHttpClient
) : LlmProvider {
    override val spec: String = "gemini:${config.modelId}"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    override fun streamTurn(
        systemPrompt: String,
        userContext: String,
        frame: ScreenFrame?,
        mode: InputMode
    ): Flow<String> = callbackFlow {
        val url = "${config.baseUrl.trimEnd('/')}/models/${config.modelId}:streamGenerateContent?alt=sse"
        val parts = JSONArray().apply {
            put(JSONObject().put("text", userContext))
            if (frame != null && frame.jpegBytes.isNotEmpty()) {
                val b64 = Base64.getEncoder().encodeToString(frame.jpegBytes)
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject().put("mimeType", "image/jpeg").put("data", b64)
                    )
                )
            }
        }
        val bodyJson = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 1024))
        }

        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("x-goog-api-key", config.apiKey?.trim().orEmpty())
            .post(bodyJson.toString().toRequestBody(jsonMedia))
            .build()

        val call = client.newCall(req)
        val worker = Thread {
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = SecretRedactor.redact(resp.body?.string()?.take(400) ?: "HTTP ${resp.code}")
                        close(IOException("Gemini error (${resp.code}): $err"))
                        return@use
                    }
                    val reader = resp.body?.charStream()?.let { BufferedReader(it) } ?: run {
                        close(IOException("Empty stream from Gemini"))
                        return@use
                    }
                    readSseStream(reader) { payload ->
                        val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return@readSseStream
                        val cands = obj.optJSONArray("candidates") ?: return@readSseStream
                        val partArr = cands.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return@readSseStream
                        for (i in 0 until partArr.length()) {
                            val txt = partArr.optJSONObject(i)?.optString("text").orEmpty()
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
            val url = "${config.baseUrl.trimEnd('/')}/models/${config.modelId}:generateContent"
            val bodyJson = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))
                    )
                )
                put("generationConfig", JSONObject().put("maxOutputTokens", 20))
            }
            val req = Request.Builder()
                .url(url)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", config.apiKey?.trim().orEmpty())
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${SecretRedactor.redact(txt.take(240))}")
                val reply = JSONObject(txt).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                    ?.optJSONObject(0)?.optString("text")?.trim().orEmpty()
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
            emit("answer \"## Freefall Demo Guide\\n1. This is an offline scripted demonstration — no data left your device.\\n2. In Guide mode, Freefall draws step badges, boxes, and arrows without tapping.\\n3. Add an API key in Settings > Models (or connect local Ollama) for live AI tasks.\"\n")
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
 * Structured online safety decider with bounded timeout.
 * Distinguishes credit/refusal errors (fail-closed -> ask user) from transient outages (offline fallback).
 */
class StructuredOnlineDecider(
    private val config: ProviderRequestConfig
) : OnlineRiskDecider {
    private val client = ProviderFactory.createHttpClient(connectSec = 4, readSec = 5)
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
            val url = "${config.baseUrl.trimEnd('/')}/chat/completions"
            val body = JSONObject().apply {
                put("model", config.modelId)
                put("temperature", 0.0)
                put("max_tokens", 80)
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
                if (resp.code in setOf(402, 403)) {
                    return@withContext OnlineRiskResult.RefusedOrNoCredit("HTTP ${resp.code}")
                }
                if (resp.code == 429 && raw.contains("credit", ignoreCase = true)) {
                    return@withContext OnlineRiskResult.RefusedOrNoCredit("No credit left")
                }
                if (!resp.isSuccessful) {
                    return@withContext OnlineRiskResult.Unavailable("HTTP ${resp.code}")
                }
                val content = JSONObject(raw)
                    .optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty()
                val jsonStart = content.indexOf('{')
                val jsonEnd = content.lastIndexOf('}')
                if (jsonStart < 0 || jsonEnd <= jsonStart) {
                    return@withContext OnlineRiskResult.RefusedOrNoCredit("Malformed safety decision")
                }
                val parsed = JSONObject(content.substring(jsonStart, jsonEnd + 1))
                val score = parsed.optDouble("score", 3.0).coerceIn(0.0, 4.0)
                val reason = parsed.optString("reason", "Checked by decider")
                OnlineRiskResult.Scored(score, reason)
            }
        } catch (e: Exception) {
            OnlineRiskResult.Unavailable(SecretRedactor.redact(e.message ?: "timeout"))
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
                // Fast dispatch when a single data line already holds complete JSON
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
