package com.freefall.android.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.core.content.ContextCompat
import com.freefall.android.core.model.SttBackend
import com.freefall.android.core.security.SecretRedactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class VoiceUiState(
    val isListening: Boolean = false,
    val partialTranscript: String = "",
    val micLevel: Float = 0f,
    val error: String? = null
)

/**
 * Push-to-talk STT, Live mode 16kHz PCM streaming, and optional on-device TTS.
 *
 * Security invariants from Freefall v0.4.0:
 * - Local Whisper (`WHISPER_LOCAL`) ONLY connects to literal loopback (`127.0.0.1` / `::1`),
 *   refuses redirects, ignores system proxies, and sends no API key.
 * - Spoken replies (`TextToSpeech`) are opt-in (off by default) and stop immediately on cancel.
 */
class VoiceController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onFinalTranscript: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var recordJob: Job? = null
    private var liveAudioJob: Job? = null
    private var capturedPcm = ByteArrayOutputStream()

    // Strict loopback HTTP client for whisper-local (no redirects, no proxy!)
    private val localWhisperClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val cloudHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    init {
        tts = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
        }
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun startListening(
        backend: SttBackend,
        languageCode: String,
        whisperLocalUrl: String,
        openAiKey: String?,
        geminiKey: String?
    ) {
        stopSpeaking()
        if (!hasMicPermission()) {
            _state.value = VoiceUiState(isListening = false, error = "Microphone permission is required for voice commands.")
            return
        }
        when (backend) {
            SttBackend.ANDROID_ON_DEVICE -> startAndroidSpeechRecognizer(languageCode)
            SttBackend.WHISPER_LOCAL,
            SttBackend.OPENAI_CLOUD,
            SttBackend.GEMINI_CLOUD -> startPcmRecording(backend, languageCode, whisperLocalUrl, openAiKey, geminiKey)
        }
    }

    fun stopListening(
        backend: SttBackend,
        languageCode: String,
        whisperLocalUrl: String,
        openAiKey: String?,
        geminiKey: String?
    ) {
        when (backend) {
            SttBackend.ANDROID_ON_DEVICE -> {
                mainHandler.post {
                    speechRecognizer?.stopListening()
                }
            }
            SttBackend.WHISPER_LOCAL,
            SttBackend.OPENAI_CLOUD,
            SttBackend.GEMINI_CLOUD -> {
                stopRecordingAndTranscribe(backend, languageCode, whisperLocalUrl, openAiKey, geminiKey)
            }
        }
    }

    fun cancelListening() {
        recordJob?.cancel()
        recordJob = null
        mainHandler.post {
            speechRecognizer?.cancel()
        }
        _state.value = VoiceUiState(isListening = false)
    }

    @SuppressLint("MissingPermission")
    fun startLivePcmStream(onChunk: (ByteArray) -> Unit) {
        stopLivePcmStream()
        if (!hasMicPermission()) return
        liveAudioJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            val buf = ByteArray(3200) // ~100ms chunks
            try {
                recorder.startRecording()
                while (isActive) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val copy = buf.copyOf(read)
                        _state.value = _state.value.copy(isListening = true, micLevel = computeRms(copy))
                        onChunk(copy)
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                _state.value = _state.value.copy(isListening = false, micLevel = 0f)
            }
        }
    }

    fun stopLivePcmStream() {
        liveAudioJob?.cancel()
        liveAudioJob = null
    }

    fun speak(text: String, enabled: Boolean, languageCode: String) {
        if (!enabled || !ttsReady || text.isBlank()) return
        mainHandler.post {
            if (languageCode != "auto" && languageCode.isNotBlank()) {
                tts?.language = Locale.forLanguageTag(languageCode)
            }
            tts?.speak(text.take(400), TextToSpeech.QUEUE_FLUSH, null, "freefall_say")
        }
    }

    fun stopSpeaking() {
        mainHandler.post {
            tts?.stop()
        }
    }

    fun release() {
        cancelListening()
        stopLivePcmStream()
        stopSpeaking()
        mainHandler.post {
            speechRecognizer?.destroy()
            speechRecognizer = null
            tts?.shutdown()
            tts = null
        }
    }

    private fun startAndroidSpeechRecognizer(languageCode: String) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                _state.value = VoiceUiState(error = "On-device SpeechRecognizer is unavailable on this device.")
                return@post
            }
            speechRecognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            speechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _state.value = VoiceUiState(isListening = true)
                }

                override fun onBeginningOfSpeech() {}

                override fun onRmsChanged(rmsdB: Float) {
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _state.value = _state.value.copy(micLevel = norm)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    _state.value = _state.value.copy(isListening = false, micLevel = 0f)
                }

                override fun onError(error: Int) {
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "No speech recognized"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening timed out"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
                        else -> "Speech recognition error ($error)"
                    }
                    _state.value = VoiceUiState(isListening = false, error = msg)
                }

                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    _state.value = VoiceUiState(isListening = false, partialTranscript = text)
                    if (text.isNotEmpty()) onFinalTranscript(text)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        _state.value = _state.value.copy(partialTranscript = text)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                if (languageCode != "auto" && languageCode.isNotBlank()) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
                }
            }
            sr.startListening(intent)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPcmRecording(
        backend: SttBackend,
        languageCode: String,
        whisperLocalUrl: String,
        openAiKey: String?,
        geminiKey: String?
    ) {
        if (backend == SttBackend.WHISPER_LOCAL && !isLoopbackUrl(whisperLocalUrl)) {
            _state.value = VoiceUiState(error = "Refused non-loopback local Whisper URL. Voice must stay on 127.0.0.1.")
            return
        }
        recordJob?.cancel()
        capturedPcm = ByteArrayOutputStream()
        _state.value = VoiceUiState(isListening = true, partialTranscript = "Listening...")

        recordJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            val buf = ByteArray(2048)
            try {
                recorder.startRecording()
                while (isActive) {
                    val n = recorder.read(buf, 0, buf.size)
                    if (n > 0) {
                        synchronized(capturedPcm) { capturedPcm.write(buf, 0, n) }
                        _state.value = _state.value.copy(micLevel = computeRms(buf.copyOf(n)))
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }
    }

    private fun stopRecordingAndTranscribe(
        backend: SttBackend,
        languageCode: String,
        whisperLocalUrl: String,
        openAiKey: String?,
        geminiKey: String?
    ) {
        recordJob?.cancel()
        recordJob = null
        val pcm = synchronized(capturedPcm) { capturedPcm.toByteArray() }
        _state.value = _state.value.copy(isListening = false, micLevel = 0f, partialTranscript = "Transcribing...")
        if (pcm.size < 1600) {
            _state.value = VoiceUiState(isListening = false)
            return
        }
        scope.launch {
            val wav = wrapPcmAsWav(pcm, sampleRate = 16_000)
            val result = withContext(Dispatchers.IO) {
                when (backend) {
                    SttBackend.WHISPER_LOCAL -> transcribeWhisperLocal(wav, whisperLocalUrl, languageCode)
                    SttBackend.OPENAI_CLOUD -> transcribeOpenAi(wav, openAiKey.orEmpty(), languageCode)
                    else -> Result.failure(IllegalStateException("Unsupported STT backend"))
                }
            }
            result.onSuccess { transcript ->
                val clean = transcript.trim()
                _state.value = VoiceUiState(isListening = false, partialTranscript = clean)
                if (clean.isNotEmpty()) onFinalTranscript(clean)
            }.onFailure { err ->
                _state.value = VoiceUiState(isListening = false, error = SecretRedactor.redact(err.message ?: "STT failed"))
            }
        }
    }

    private fun transcribeWhisperLocal(wav: ByteArray, url: String, language: String): Result<String> = runCatching {
        require(isLoopbackUrl(url)) { "whisper-local only accepts literal 127.0.0.1 or ::1" }
        val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("response_format", "json")
        if (language != "auto" && language.isNotBlank()) {
            bodyBuilder.addFormDataPart("language", language)
        }
        val req = Request.Builder().url(url).post(bodyBuilder.build()).build()
        localWhisperClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Local Whisper HTTP ${resp.code}")
            JSONObject(resp.body?.string().orEmpty()).optString("text")
        }
    }

    private fun transcribeOpenAi(wav: ByteArray, apiKey: String, language: String): Result<String> = runCatching {
        require(apiKey.isNotBlank()) { "OpenAI API key is required for OpenAI STT" }
        val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", "gpt-4o-mini-transcribe")
        if (language != "auto" && language.isNotBlank()) {
            bodyBuilder.addFormDataPart("language", language)
        }
        val req = Request.Builder()
            .url("https://api.openai.com/v1/audio/transcriptions")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .post(bodyBuilder.build())
            .build()
        cloudHttpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("OpenAI STT HTTP ${resp.code}: ${SecretRedactor.redact(raw.take(200))}")
            JSONObject(raw).optString("text")
        }
    }

    private fun isLoopbackUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "127.0.0.1" || host == "::1" || host == "[::1]"
    }

    private fun computeRms(pcm: ByteArray): Float {
        if (pcm.size < 2) return 0f
        var sum = 0.0
        val count = pcm.size / 2
        for (i in 0 until count) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            sum += sample.toDouble() * sample.toDouble()
        }
        val rms = kotlin.math.sqrt(sum / count)
        return (rms / 8000.0).toFloat().coerceIn(0f, 1f)
    }

    private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(totalDataLen)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(1) // Mono
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray())
            putInt(pcm.size)
        }.array()
        return header + pcm
    }
}
