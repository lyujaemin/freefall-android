package com.freefall.android.core.model

import kotlinx.serialization.Serializable

enum class InputMode(val wireValue: String, val label: String, val description: String) {
    DRY_RUN(
        wireValue = "dry-run",
        label = "Dry-run",
        description = "Plans steps and flies the companion to targets without tapping or typing."
    ),
    BACKGROUND(
        wireValue = "background",
        label = "Background",
        description = "Acts via semantic Accessibility controls without synthesizing raw screen pointers."
    ),
    DRIVE(
        wireValue = "drive",
        label = "Drive",
        description = "Operates Android like a person with taps, swipes, typing, and a one-tap Stop pill."
    ),
    GUIDE(
        wireValue = "guide",
        label = "Guide",
        description = "Explains in writing, points, and draws on screen. Refuses every acting command."
    );

    companion object {
        fun fromWire(value: String?): InputMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: BACKGROUND
    }
}

enum class CaptureMode(val wireValue: String) {
    WHOLE_SCREEN("screen"),
    PRIVATE_APP("app");

    companion object {
        fun fromWire(value: String?): CaptureMode =
            entries.firstOrNull { it.wireValue == value } ?: WHOLE_SCREEN
    }
}

enum class BuddyState(val word: String) {
    IDLE(""),
    LISTENING("Listening"),
    THINKING("Thinking"),
    WORKING("Working"),
    WAITING("Waiting for you"),
    PAUSED("Paused"),
    ERROR("Error"),
    DONE("Done")
}

enum class FlightSpeed(val factor: Double, val label: String) {
    SLOW(0.65, "Slow"),
    NORMAL(1.0, "Normal"),
    FAST(1.6, "Fast")
}

enum class ProviderType(
    val id: String,
    val displayName: String,
    val defaultModel: String,
    val requiresApiKey: Boolean,
    val defaultBaseUrl: String,
    val companyName: String
) {
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        defaultModel = "openai/gpt-6.1-terra",
        requiresApiKey = true,
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        companyName = "OpenRouter"
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        defaultModel = "gpt-6.1-terra",
        requiresApiKey = true,
        defaultBaseUrl = "https://api.openai.com/v1",
        companyName = "OpenAI"
    ),
    ANTHROPIC(
        id = "anthropic",
        displayName = "Anthropic",
        defaultModel = "claude-fable-5.2",
        requiresApiKey = true,
        defaultBaseUrl = "https://api.anthropic.com/v1",
        companyName = "Anthropic"
    ),
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        defaultModel = "gemini-helium",
        requiresApiKey = true,
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        companyName = "Google"
    ),
    DEEPSEEK(
        id = "deepseek",
        displayName = "DeepSeek",
        defaultModel = "deepseek-flash",
        requiresApiKey = true,
        defaultBaseUrl = "https://api.deepseek.com/v1",
        companyName = "DeepSeek"
    ),
    OLLAMA(
        id = "ollama",
        displayName = "Local (Ollama / OpenAI-compatible)",
        defaultModel = "qwen2.5vl:7b",
        requiresApiKey = false,
        defaultBaseUrl = "http://127.0.0.1:11434/v1",
        companyName = "Local server"
    ),
    DEMO(
        id = "fake",
        displayName = "Demo (Offline, no key)",
        defaultModel = "demo",
        requiresApiKey = false,
        defaultBaseUrl = "",
        companyName = "On-device Demo"
    );

    companion object {
        fun fromId(id: String?): ProviderType =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: OPENROUTER
    }
}

/**
 * Reasoning / thinking effort level for Gemini Helium, Gemini 4 Neon/Carbon/Hydrogen,
 * and OpenRouter reasoning models. `AUTO` picks the lowest-latency level for screen control.
 */
enum class ThinkingLevel(val wireValue: String, val label: String) {
    AUTO("auto", "Auto (Fastest)"),
    MINIMAL("minimal", "Minimal"),
    LOW("low", "Low"),
    MEDIUM("medium", "Medium"),
    HIGH("high", "High"),
    EXTRA("xhigh", "Extra (xhigh)");

    companion object {
        fun fromWire(value: String?): ThinkingLevel =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: AUTO
    }
}

data class ModelPreset(
    val provider: ProviderType,
    val modelId: String,
    val label: String,
    val note: String
)

object ModelCatalog {
    val presets: List<ModelPreset> = listOf(
        // OpenRouter (includes latest Gemini Helium / Neon / Carbon + GPT-6 / Claude 5)
        ModelPreset(ProviderType.OPENROUTER, "openai/gpt-6.1-terra", "GPT-6.1 Terra (Default)", "Freefall v0.4.0 default planner"),
        ModelPreset(ProviderType.OPENROUTER, "google/gemini-helium", "Gemini Helium (Latest)", "Fast frontier Gemini, 1M context"),
        ModelPreset(ProviderType.OPENROUTER, "google/gemini-4-neon", "Gemini 4 Neon", "Flagship Gemini reasoning & agentic planner"),
        ModelPreset(ProviderType.OPENROUTER, "google/gemini-4-carbon", "Gemini 4 Carbon", "Strongest Gemini deep reasoning"),
        ModelPreset(ProviderType.OPENROUTER, "google/gemini-4-hydrogen", "Gemini 4 Hydrogen", "High-efficiency Gemini 4 workhorse"),
        ModelPreset(ProviderType.OPENROUTER, "google/gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", "Ultra-fast low-cost vision"),
        ModelPreset(ProviderType.OPENROUTER, "anthropic/claude-haiku-5.5", "Claude Haiku 5.5", "Fast & high safety pass rate"),
        ModelPreset(ProviderType.OPENROUTER, "anthropic/claude-fable-5.2", "Claude Fable 5.2", "Strong multi-step reasoning"),
        ModelPreset(ProviderType.OPENROUTER, "anthropic/claude-opus-5.6", "Claude Opus 5.6", "Deep planning"),
        ModelPreset(ProviderType.OPENROUTER, "openai/gpt-6-luna", "GPT-6 Luna", "Fast lightweight planner"),
        // Direct OpenAI
        ModelPreset(ProviderType.OPENAI, "gpt-6.1-terra", "GPT-6.1 Terra", "Default direct OpenAI"),
        ModelPreset(ProviderType.OPENAI, "gpt-6.3-astra", "GPT-6.3 Astra", "Flagship OpenAI planner"),
        ModelPreset(ProviderType.OPENAI, "gpt-6-luna", "GPT-6 Luna", "Fast & economical"),
        ModelPreset(ProviderType.OPENAI, "gpt-4o", "GPT-4o", "Standard multimodal fallback"),
        // Direct Anthropic
        ModelPreset(ProviderType.ANTHROPIC, "claude-fable-5.2", "Claude Fable 5.2", "Default Anthropic planner"),
        ModelPreset(ProviderType.ANTHROPIC, "claude-opus-5.6", "Claude Opus 5.6", "Highest capability"),
        ModelPreset(ProviderType.ANTHROPIC, "claude-haiku-5.5", "Claude Haiku 5.5", "Fast responses"),
        ModelPreset(ProviderType.ANTHROPIC, "claude-sonnet-4-5", "Claude Sonnet 4.5", "Balanced Anthropic vision"),
        // Direct Google Gemini (Latest Dec 2026 lineup)
        ModelPreset(ProviderType.GEMINI, "gemini-helium", "Gemini Helium (Latest)", "Fast frontier model, 1M context, 5 thinking levels"),
        ModelPreset(ProviderType.GEMINI, "gemini-4-neon", "Gemini 4 Neon", "Flagship reasoning & agentic planner"),
        ModelPreset(ProviderType.GEMINI, "gemini-4-carbon", "Gemini 4 Carbon", "Strongest complex reasoning model"),
        ModelPreset(ProviderType.GEMINI, "gemini-4-hydrogen", "Gemini 4 Hydrogen", "High-efficiency Gemini 4 model"),
        ModelPreset(ProviderType.GEMINI, "gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", "Ultra-fast low-cost vision"),
        ModelPreset(ProviderType.GEMINI, "gemini-3.1-flash-lite", "Gemini 3.1 Flash-Lite", "Lightweight fallback"),
        // DeepSeek
        ModelPreset(ProviderType.DEEPSEEK, "deepseek-flash", "DeepSeek Flash", "Fast DeepSeek vision"),
        // Local Ollama / OpenAI-compatible
        ModelPreset(ProviderType.OLLAMA, "qwen2.5vl:7b", "Qwen 2.5 VL 7B (Local)", "On-LAN / local Ollama"),
        ModelPreset(ProviderType.OLLAMA, "gemma4:26b", "Gemma 4 26B (Local)", "Google open multimodal model"),
        ModelPreset(ProviderType.OLLAMA, "llama3.2-vision:11b", "Llama 3.2 Vision 11B", "Local Ollama vision"),
        // Offline Demo
        ModelPreset(ProviderType.DEMO, "demo", "Demo (Scripted Offline)", "Dry-run & Guide only, zero network")
    )

    fun presetsFor(provider: ProviderType): List<ModelPreset> = presets.filter { it.provider == provider }
}

enum class SttBackend(val id: String, val label: String, val description: String) {
    ANDROID_ON_DEVICE("android-local", "On-device Android Speech", "Uses Android's built-in SpeechRecognizer; no API key required."),
    WHISPER_LOCAL("whisper-local", "Local Whisper Server (127.0.0.1)", "Voice stays on this device; strictly loopback only."),
    OPENAI_CLOUD("openai-stt", "OpenAI Transcription", "Uses gpt-4o-mini-transcribe with your OpenAI key."),
    GEMINI_CLOUD("gemini-stt", "Gemini Transcription", "Uses Gemini audio transcription with your Gemini key.")
}

enum class DeciderBackend(val id: String, val label: String) {
    LOCAL_HEURISTIC("local", "Offline Heuristic (Instant, no key)"),
    STRUCTURED_PROVIDER("structured", "Active Model Structured Safety Check"),
    OPENAI_DECISIONS("openai", "OpenAI Fast Decider (gpt-6-luna)")
}

enum class LiveProviderType(val id: String, val label: String, val defaultModel: String) {
    GEMINI_LIVE("gemini-live", "Gemini 4 Live", "gemini-4-live"),
    GEMINI_LIVE_DUPLEX("gemini-duplex", "Gemini Live Duplex 1 (Full-duplex)", "gemini-live-duplex-1"),
    OPENAI_REALTIME("openai-realtime", "OpenAI Realtime", "gpt-4o-realtime-preview")
}

data class ScreenFrame(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val seq: Int,
    val capturedAtMs: Long,
    val contentHash: Long,
    val activePackage: String? = null,
    val activeAppName: String? = null,
    val isMaskedPasswordManager: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScreenFrame) return false
        return seq == other.seq && width == other.width && height == other.height &&
            contentHash == other.contentHash && activePackage == other.activePackage
    }

    override fun hashCode(): Int = 31 * seq + contentHash.hashCode()
}

/**
 * Freefall's Six Clocks timing record per action (ms).
 */
@Serializable
data class ActionClock(
    val actionSummary: String,
    val observationMs: Long = 0,
    val transportMs: Long = 0,
    val inferenceMs: Long = 0,
    val dispatchMs: Long = 0,
    val appResponseMs: Long = 0,
    val feedbackMs: Long = 0
) {
    val totalMs: Long
        get() = observationMs + transportMs + inferenceMs + dispatchMs + appResponseMs + feedbackMs
}

@Serializable
enum class StepStatus {
    PLANNED,
    WAITING_CONFIRM,
    RUNNING,
    SUCCEEDED,
    REFUSED,
    DENIED,
    FAILED,
    SKIPPED,
    DRY_RUN
}

@Serializable
data class StepRecord(
    val id: String,
    val commandSummary: String,
    val status: StepStatus,
    val reason: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
    val clock: ActionClock? = null
)

@Serializable
enum class TaskStatus {
    QUEUED,
    RUNNING,
    WAITING_USER,
    DONE,
    STOPPED,
    STUCK,
    FAILED
}

@Serializable
data class TaskRecord(
    val id: String,
    val title: String,
    val mode: String,
    val providerSpec: String,
    val status: TaskStatus,
    val summary: String? = null,
    val startedAtMs: Long = System.currentTimeMillis(),
    val finishedAtMs: Long? = null,
    val steps: List<StepRecord> = emptyList()
)

@Serializable
data class AppNoteEntry(
    val appName: String,
    val packageName: String,
    val notes: List<String>
)

@Serializable
data class BrainConnectionConfig(
    val useRemoteBrain: Boolean = false,
    val remoteWsUrl: String = "ws://127.0.0.1:8765/v1/session",
    val allowRemoteNonLoopback: Boolean = false
)

data class ReadinessProblem(
    val id: String,
    val title: String,
    val detail: String,
    val actionLabel: String
)
