package com.freefall.android.core.protocol

import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.model.CaptureMode
import com.freefall.android.core.model.InputMode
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
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

data class RemoteBrainState(
    val connected: Boolean = false,
    val sessionId: String? = null,
    val url: String = "",
    val error: String? = null
)

/**
 * Optional Freefall Protocol v1 WebSocket client (`ws://host:8765/v1/session`).
 * Lets the Android app pair with a desktop/LAN `freefall serve` brain using Bearer token auth,
 * while refusing non-loopback cleartext addresses unless explicitly opted in (v0.4.0 security rule).
 */
class RemoteBrainClient(
    private val onCommandsReceived: (List<String>) -> Unit,
    private val onSayReceived: (String, Boolean) -> Unit,
    private val onConfirmRequest: (id: String, summary: String, reason: String) -> Unit,
    private val onLabelUpdated: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(RemoteBrainState())
    val state: StateFlow<RemoteBrainState> = _state.asStateFlow()

    private var webSocket: WebSocket? = null
    private var sessionId: String? = null

    fun connect(
        wsUrl: String,
        bearerToken: String?,
        allowRemoteNonLoopback: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        density: Float,
        mode: InputMode,
        captureMode: CaptureMode,
        confirmations: Boolean
    ): Result<Unit> {
        val uri = runCatching { URI(wsUrl) }.getOrElse { return Result.failure(it) }
        val host = uri.host?.lowercase().orEmpty()
        val isLoopback = host in setOf("127.0.0.1", "localhost", "::1", "10.0.2.2")
        if (!isLoopback && !allowRemoteNonLoopback) {
            val err = "Refused non-loopback brain URL ($host). Enable 'Allow remote brain' in Settings first."
            _state.value = RemoteBrainState(connected = false, url = wsUrl, error = err)
            return Result.failure(IllegalArgumentException(err))
        }
        if (!isLoopback && bearerToken.isNullOrBlank()) {
            val err = "Remote Freefall brain requires a Bearer token."
            _state.value = RemoteBrainState(connected = false, url = wsUrl, error = err)
            return Result.failure(IllegalArgumentException(err))
        }

        disconnect()
        val reqBuilder = Request.Builder().url(wsUrl)
        if (!bearerToken.isNullOrBlank()) {
            reqBuilder.header("Authorization", "Bearer ${bearerToken.trim()}")
        }

        webSocket = client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                _state.value = RemoteBrainState(connected = true, url = wsUrl)
                sendEnvelope(
                    ws,
                    "session.create",
                    JSONObject().apply {
                        put("client", "freefall-android/0.4.0")
                        put("platform", "android")
                        put("mode", mode.wireValue)
                        put("modes", JSONArray().put("dry-run").put(mode.wireValue))
                        put("input_backend", "accessibility")
                        put("capture", captureMode.wireValue)
                        if (!confirmations) put("confirmations", false)
                        put("capabilities", JSONArray().put("ax.query").put("live").put("voice.out").put("draw"))
                        put(
                            "displays",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", 0)
                                    .put("width_pt", screenWidth.toDouble())
                                    .put("height_pt", screenHeight.toDouble())
                                    .put("scale", density.toDouble())
                                    .put("origin", JSONArray().put(0.0).put(0.0))
                            )
                        )
                    }
                )
            }

            override fun onMessage(ws: WebSocket, text: String) {
                val env = runCatching { JSONObject(text) }.getOrNull() ?: return
                val data = env.optJSONObject("data") ?: JSONObject()
                when (env.optString("type")) {
                    "session.created" -> {
                        sessionId = env.optString("session").ifEmpty { data.optString("session") }
                        _state.value = _state.value.copy(sessionId = sessionId)
                    }
                    "computer.commands" -> {
                        val arr = data.optJSONArray("lines") ?: return
                        val lines = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                        if (lines.isNotEmpty()) onCommandsReceived(lines)
                    }
                    "say" -> onSayReceived(data.optString("text"), false)
                    "say.partial" -> onSayReceived(data.optString("text"), true)
                    "confirm.request" -> onConfirmRequest(
                        data.optString("id"),
                        data.optString("summary"),
                        data.optString("reason")
                    )
                    "computer.label.updated" -> onLabelUpdated(data.optString("label"))
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                _state.value = RemoteBrainState(
                    connected = false,
                    url = wsUrl,
                    error = SecretRedactor.redact(t.message ?: "Connection failed")
                )
                webSocket = null
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                _state.value = RemoteBrainState(connected = false, url = wsUrl)
                webSocket = null
            }
        })
        return Result.success(Unit)
    }

    fun sendTextRequest(text: String) {
        val ws = webSocket ?: return
        sendEnvelope(ws, "input.text.append", JSONObject().put("text", text))
    }

    fun sendConfirmReply(confirmId: String, allow: Boolean) {
        val ws = webSocket ?: return
        sendEnvelope(ws, "confirm.reply", JSONObject().put("id", confirmId).put("allow", allow))
    }

    fun sendFrame(frame: ScreenFrame) {
        val ws = webSocket ?: return
        sendEnvelope(
            ws,
            "media.frame.meta",
            JSONObject()
                .put("seq", frame.seq)
                .put("width", frame.width)
                .put("height", frame.height)
                .put("captured", frame.capturedAtMs / 1000.0)
                .put("format", "jpeg")
        )
        ws.send(frame.jpegBytes.toByteString())
    }

    fun sendElementTable(table: ElementTable) {
        val ws = webSocket ?: return
        val els = JSONArray()
        for ((n, el) in table.elements) {
            els.put(
                JSONObject()
                    .put("n", n)
                    .put("role", el.role)
                    .put("x", el.x).put("y", el.y).put("w", el.w).put("h", el.h)
                    .apply {
                        if (!el.isSecure) {
                            el.title?.let { put("title", it) }
                            el.label?.let { put("label", it) }
                            el.placeholder?.let { put("placeholder", it) }
                            if (!el.isSecretNamed) el.value?.let { put("value", it) }
                        }
                        if (!el.enabled) put("enabled", false)
                        el.layer?.let { put("layer", it) }
                    }
            )
        }
        sendEnvelope(
            ws,
            "ax.elements",
            JSONObject()
                .put("table", table.tableId)
                .put("frame_seq", table.frameSeq)
                .put("frame", JSONArray().put(table.width).put(table.height))
                .put("app", table.appName)
                .put("elements", els)
        )
    }

    fun disconnect() {
        webSocket?.close(1000, "disconnect")
        webSocket = null
        sessionId = null
        _state.value = _state.value.copy(connected = false)
    }

    private fun sendEnvelope(ws: WebSocket, type: String, data: JSONObject) {
        val env = JSONObject()
            .put("type", type)
            .put("id", "evt_" + UUID.randomUUID().toString().replace("-", "").take(16))
            .put("ts", System.currentTimeMillis() / 1000.0)
            .put("data", data)
        sessionId?.let { env.put("session", it) }
        ws.send(env.toString())
    }
}
