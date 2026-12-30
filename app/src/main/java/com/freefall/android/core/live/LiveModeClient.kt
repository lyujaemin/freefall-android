package com.freefall.android.core.live

import com.freefall.android.core.model.LiveProviderType
import com.freefall.android.core.model.ScreenFrame
import com.freefall.android.core.security.SecretRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class LiveSessionStatus(
    val active: Boolean = false,
    val provider: LiveProviderType = LiveProviderType.GEMINI_LIVE,
    val lastUserTranscript: String = "",
    val lastAgentTranscript: String = "",
    val droppedAudioChunks: Int = 0,
    val error: String? = null
)

/**
 * Freefall v0.4.0 Live Mode (Preview) WebSocket client.
 *
 * Streams microphone PCM16 16kHz audio and change-gated JPEG screen frames (~1 fps)
 * to either Gemini Live API (`BidiGenerateContent`) or OpenAI Realtime API,
 * dispatching model tool calls (`act`, `say`, `task`) through the exact same
 * FreefallBrainEngine & SafetyGate, with dropped-audio tracking and barge-in support.
 */
class LiveModeClient(
    private val onToolAct: (String) -> Unit,
    private val onToolSay: (String) -> Unit,
    private val onToolTask: (String) -> Unit,
    private val onAudioOut: ((ByteArray) -> Unit)? = null
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow(LiveSessionStatus())
    val status: StateFlow<LiveSessionStatus> = _status.asStateFlow()

    private var webSocket: WebSocket? = null
    private var activeProvider: LiveProviderType = LiveProviderType.GEMINI_LIVE
    private var speakReplies: Boolean = false
    private val droppedChunks = AtomicInteger(0)

    fun start(
        provider: LiveProviderType,
        modelId: String,
        apiKey: String,
        speak: Boolean
    ) {
        stop()
        activeProvider = provider
        speakReplies = speak
        droppedChunks.set(0)

        val request = when (provider) {
            LiveProviderType.GEMINI_LIVE,
            LiveProviderType.GEMINI_LIVE_DUPLEX -> {
                val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${apiKey.trim()}"
                Request.Builder().url(url).build()
            }
            LiveProviderType.OPENAI_REALTIME -> {
                val url = "wss://api.openai.com/v1/realtime?model=${modelId.trim()}"
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer ${apiKey.trim()}")
                    .header("OpenAI-Beta", "realtime=v1")
                    .build()
            }
        }

        _status.value = LiveSessionStatus(active = true, provider = provider)
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                sendInitialSetup(ws, provider, modelId)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerMessage(ws, text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerMessage(ws, bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val msg = SecretRedactor.redact(t.message ?: "Live WebSocket error")
                _status.value = _status.value.copy(active = false, error = msg)
                webSocket = null
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                _status.value = _status.value.copy(active = false)
                webSocket = null
            }
        })
    }

    fun sendPcmAudioChunk(pcm16kBytes: ByteArray) {
        val ws = webSocket ?: return
        // Avoid unbounded backpressure: warn user if audio chunks must be dropped (v0.4.0 rule)
        if (ws.queueSize() > 256 * 1024) {
            val dropped = droppedChunks.incrementAndGet()
            _status.value = _status.value.copy(droppedAudioChunks = dropped)
            return
        }
        val b64 = Base64.getEncoder().encodeToString(pcm16kBytes)
        val payload = when (activeProvider) {
            LiveProviderType.GEMINI_LIVE,
            LiveProviderType.GEMINI_LIVE_DUPLEX -> JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "mediaChunks",
                    JSONArray().put(
                        JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64)
                    )
                )
            )
            LiveProviderType.OPENAI_REALTIME -> JSONObject()
                .put("type", "input_audio_buffer.append")
                .put("audio", b64)
        }
        ws.send(payload.toString())
    }

    fun sendScreenFrame(frame: ScreenFrame) {
        val ws = webSocket ?: return
        if (ws.queueSize() > 512 * 1024) return
        val b64 = Base64.getEncoder().encodeToString(frame.jpegBytes)
        val payload = when (activeProvider) {
            LiveProviderType.GEMINI_LIVE,
            LiveProviderType.GEMINI_LIVE_DUPLEX -> JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "mediaChunks",
                    JSONArray().put(
                        JSONObject().put("mimeType", "image/jpeg").put("data", b64)
                    )
                )
            )
            LiveProviderType.OPENAI_REALTIME -> JSONObject()
                .put("type", "conversation.item.create")
                .put(
                    "item",
                    JSONObject()
                        .put("type", "message")
                        .put("role", "user")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "input_image")
                                    .put("image_url", "data:image/jpeg;base64,$b64")
                            )
                        )
                )
        }
        ws.send(payload.toString())
    }

    fun stop() {
        webSocket?.close(1000, "user stopped")
        webSocket = null
        _status.value = _status.value.copy(active = false)
    }

    private fun sendInitialSetup(ws: WebSocket, provider: LiveProviderType, modelId: String) {
        val instructions =
            "You are Freefall Live on Android. Hear the user, watch their screen, and call tools: " +
                "`act` for one or more Freefall command lines, `task` to hand multi-step work to the planner, " +
                "or `say` to display a short reply. Never bypass safety confirmations."

        when (provider) {
            LiveProviderType.GEMINI_LIVE,
            LiveProviderType.GEMINI_LIVE_DUPLEX -> {
                val tools = JSONArray().put(
                    JSONObject().put(
                        "functionDeclarations",
                        JSONArray()
                            .put(toolDecl("act", "Execute Freefall command lines", "commands"))
                            .put(toolDecl("task", "Delegate a multi-step task to the Freefall planner", "text"))
                            .put(toolDecl("say", "Show a concise message in the overlay bubble", "text"))
                    )
                )
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", "models/$modelId")
                        .put(
                            "generationConfig",
                            JSONObject().put(
                                "responseModalities",
                                if (speakReplies) JSONArray().put("AUDIO") else JSONArray().put("TEXT")
                            )
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instructions)))
                        )
                        .put("tools", tools)
                )
                ws.send(setup.toString())
            }

            LiveProviderType.OPENAI_REALTIME -> {
                val sessionUpdate = JSONObject()
                    .put("type", "session.update")
                    .put(
                        "session",
                        JSONObject()
                            .put("instructions", instructions)
                            .put("modalities", if (speakReplies) JSONArray().put("text").put("audio") else JSONArray().put("text"))
                            .put("input_audio_format", "pcm16")
                            .put(
                                "tools",
                                JSONArray()
                                    .put(openAiTool("act", "Execute Freefall command lines", "commands"))
                                    .put(openAiTool("task", "Run multi-step task via planner", "text"))
                                    .put(openAiTool("say", "Show short message on screen", "text"))
                            )
                    )
                ws.send(sessionUpdate.toString())
            }
        }
    }

    private fun handleServerMessage(ws: WebSocket, text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (activeProvider) {
            LiveProviderType.GEMINI_LIVE,
            LiveProviderType.GEMINI_LIVE_DUPLEX -> {
                val toolCall = obj.optJSONObject("toolCall")
                if (toolCall != null) {
                    val calls = toolCall.optJSONArray("functionCalls") ?: return
                    val responses = JSONArray()
                    for (i in 0 until calls.length()) {
                        val fn = calls.optJSONObject(i) ?: continue
                        val id = fn.optString("id")
                        val name = fn.optString("name")
                        val args = fn.optJSONObject("args") ?: JSONObject()
                        dispatchTool(name, args)
                        responses.put(
                            JSONObject()
                                .put("id", id)
                                .put("name", name)
                                .put("response", JSONObject().put("ok", true))
                        )
                    }
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)).toString())
                }
                val serverContent = obj.optJSONObject("serverContent")
                val parts = serverContent?.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val p = parts.optJSONObject(i) ?: continue
                        val txt = p.optString("text")
                        if (txt.isNotEmpty()) {
                            _status.value = _status.value.copy(lastAgentTranscript = txt)
                            onToolSay(txt)
                        }
                        val inline = p.optJSONObject("inlineData")
                        if (inline != null && speakReplies && inline.optString("mimeType").startsWith("audio/")) {
                            runCatching { Base64.getDecoder().decode(inline.optString("data")) }
                                .getOrNull()?.let { onAudioOut?.invoke(it) }
                        }
                    }
                }
            }

            LiveProviderType.OPENAI_REALTIME -> {
                when (obj.optString("type")) {
                    "response.text.done", "response.audio_transcript.done" -> {
                        val caption = obj.optString("text").ifEmpty { obj.optString("transcript") }
                        if (caption.isNotEmpty()) {
                            _status.value = _status.value.copy(lastAgentTranscript = caption)
                            onToolSay(caption)
                        }
                    }
                    "response.function_call_arguments.done" -> {
                        val name = obj.optString("name")
                        val args = runCatching { JSONObject(obj.optString("arguments")) }.getOrNull() ?: JSONObject()
                        dispatchTool(name, args)
                    }
                }
            }
        }
    }

    private fun dispatchTool(name: String, args: JSONObject) {
        when (name) {
            "act" -> args.optString("commands").takeIf { it.isNotBlank() }?.let(onToolAct)
            "task" -> args.optString("text").takeIf { it.isNotBlank() }?.let(onToolTask)
            "say" -> args.optString("text").takeIf { it.isNotBlank() }?.let(onToolSay)
        }
    }

    private fun toolDecl(name: String, desc: String, param: String): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", desc)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", JSONObject().put(param, JSONObject().put("type", "STRING")))
                    .put("required", JSONArray().put(param))
            )

    private fun openAiTool(name: String, desc: String, param: String): JSONObject =
        JSONObject()
            .put("type", "function")
            .put("name", name)
            .put("description", desc)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put(param, JSONObject().put("type", "string")))
                    .put("required", JSONArray().put(param))
            )
}
