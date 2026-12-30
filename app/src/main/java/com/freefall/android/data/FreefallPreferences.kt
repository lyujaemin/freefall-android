package com.freefall.android.data

import android.content.Context
import com.freefall.android.core.model.AppNoteEntry
import com.freefall.android.core.model.BrainConnectionConfig
import com.freefall.android.core.model.CaptureMode
import com.freefall.android.core.model.DeciderBackend
import com.freefall.android.core.model.FlightSpeed
import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.LiveProviderType
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.model.SttBackend
import com.freefall.android.core.model.TaskRecord
import com.freefall.android.core.model.ThinkingLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class FreefallSettingsState(
    val onboardingCompleted: Boolean = false,
    val driveModeAllowed: Boolean = false,
    val driveOfferShown: Boolean = false,
    val mode: InputMode = InputMode.BACKGROUND,
    val captureMode: CaptureMode = CaptureMode.WHOLE_SCREEN,
    val privateAppPackage: String? = null,
    val privateAppName: String? = null,
    val provider: ProviderType = ProviderType.OPENROUTER,
    val modelPerProvider: Map<String, String> = emptyMap(),
    val thinkingLevel: ThinkingLevel = ThinkingLevel.AUTO,
    val customBaseUrl: String = ProviderType.OLLAMA.defaultBaseUrl,
    val deciderBackend: DeciderBackend = DeciderBackend.LOCAL_HEURISTIC,
    val consentedCompanies: Set<String> = emptySet(),
    val confirmationsEnabled: Boolean = true,
    val perStepVerifyEnabled: Boolean = true,
    val hidePasswordManagers: Boolean = true,
    val sttBackend: SttBackend = SttBackend.ANDROID_ON_DEVICE,
    val sttLanguage: String = "auto",
    val speakRepliesEnabled: Boolean = false, // Off by default in v0.4.0!
    val whisperLocalUrl: String = "http://127.0.0.1:8178/v1/audio/transcriptions",
    val liveProvider: LiveProviderType = LiveProviderType.GEMINI_LIVE,
    val companionVisible: Boolean = true,
    val flightSpeed: FlightSpeed = FlightSpeed.NORMAL,
    val memoryEnabled: Boolean = true,
    val userMemory: String = "",
    val appNotes: List<AppNoteEntry> = emptyList(),
    val history: List<TaskRecord> = emptyList(),
    val brainConnection: BrainConnectionConfig = BrainConnectionConfig()
) {
    val activeModelId: String
        get() = modelPerProvider[provider.id]?.takeIf { it.isNotBlank() } ?: provider.defaultModel

    val activeBaseUrl: String
        get() = if (provider == ProviderType.OLLAMA) customBaseUrl.ifBlank { provider.defaultBaseUrl }
        else provider.defaultBaseUrl

    val needsConsentForCurrentProvider: Boolean
        get() = provider != ProviderType.DEMO &&
            provider != ProviderType.OLLAMA &&
            provider.companyName !in consentedCompanies

    /**
     * Exact v0.4.0 disclosure string for status bar and consent banner.
     */
    fun sharingStatusLine(isActive: Boolean): String {
        if (provider == ProviderType.DEMO) return "Offline Demo (nothing leaves this device)"
        if (provider == ProviderType.OLLAMA) return "Local server ($activeModelId)"
        val target = if (provider == ProviderType.OPENROUTER) {
            "OpenRouter ($activeModelId)"
        } else {
            "${provider.companyName} ($activeModelId)"
        }
        val scope = if (captureMode == CaptureMode.PRIVATE_APP && !privateAppName.isNullOrBlank()) {
            "Private: $privateAppName"
        } else {
            "Full screen"
        }
        return if (isActive) "$scope → $target" else "Shared with $target when you ask"
    }
}

class FreefallPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _state = MutableStateFlow(load())
    val state: StateFlow<FreefallSettingsState> = _state.asStateFlow()

    fun update(transform: (FreefallSettingsState) -> FreefallSettingsState) {
        val updated = transform(_state.value)
        _state.value = updated
        save(updated)
    }

    /**
     * Freefall v0.4.0 #805: remembers the chosen model per provider across switches and relaunches.
     */
    fun selectProvider(provider: ProviderType) {
        update { it.copy(provider = provider) }
    }

    fun setModelForCurrentProvider(modelId: String) {
        val clean = modelId.trim()
        if (clean.isEmpty()) return
        update { s ->
            val nextMap = s.modelPerProvider.toMutableMap()
            nextMap[s.provider.id] = clean
            s.copy(modelPerProvider = nextMap)
        }
    }

    fun grantConsentForCompany(company: String) {
        update { s -> s.copy(consentedCompanies = s.consentedCompanies + company) }
    }

    fun revokeAllConsents() {
        update { s -> s.copy(consentedCompanies = emptySet()) }
    }

    fun allowDriveMode(enableNow: Boolean = true) {
        update { s ->
            s.copy(
                driveModeAllowed = true,
                driveOfferShown = true,
                mode = if (enableNow) InputMode.DRIVE else s.mode
            )
        }
    }

    fun setMode(mode: InputMode) {
        update { s ->
            val allowed = if (mode == InputMode.DRIVE && !s.driveModeAllowed) InputMode.BACKGROUND else mode
            s.copy(mode = allowed)
        }
    }

    fun addAppNote(appName: String, packageName: String, note: String) {
        val cleanNote = note.trim()
        if (cleanNote.isEmpty()) return
        update { s ->
            val list = s.appNotes.toMutableList()
            val idx = list.indexOfFirst { it.packageName.equals(packageName, ignoreCase = true) }
            if (idx >= 0) {
                val existing = list[idx]
                if (existing.notes.size < 5) {
                    list[idx] = existing.copy(notes = existing.notes + cleanNote)
                }
            } else if (list.size < 10) {
                list.add(AppNoteEntry(appName, packageName, listOf(cleanNote)))
            }
            s.copy(appNotes = list)
        }
    }

    fun removeAppNote(packageName: String, noteIndex: Int) {
        update { s ->
            val list = s.appNotes.mapNotNull { entry ->
                if (!entry.packageName.equals(packageName, ignoreCase = true)) entry
                else {
                    val remaining = entry.notes.filterIndexed { i, _ -> i != noteIndex }
                    if (remaining.isEmpty()) null else entry.copy(notes = remaining)
                }
            }
            s.copy(appNotes = list)
        }
    }

    fun appendHistory(task: TaskRecord) {
        update { s ->
            val updated = (listOf(task) + s.history.filterNot { it.id == task.id }).take(50)
            s.copy(history = updated)
        }
    }

    fun clearHistory() {
        update { it.copy(history = emptyList()) }
    }

    private fun load(): FreefallSettingsState {
        val modelsJson = prefs.getString("models_per_provider", null)
        val modelsMap: Map<String, String> = modelsJson?.let {
            runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
        } ?: emptyMap()

        val notesJson = prefs.getString("app_notes", null)
        val notes: List<AppNoteEntry> = notesJson?.let {
            runCatching { json.decodeFromString<List<AppNoteEntry>>(it) }.getOrNull()
        } ?: emptyList()

        val historyJson = prefs.getString("task_history", null)
        val history: List<TaskRecord> = historyJson?.let {
            runCatching { json.decodeFromString<List<TaskRecord>>(it) }.getOrNull()
        } ?: emptyList()

        val brainJson = prefs.getString("brain_conn", null)
        val brainConn: BrainConnectionConfig = brainJson?.let {
            runCatching { json.decodeFromString<BrainConnectionConfig>(it) }.getOrNull()
        } ?: BrainConnectionConfig()

        return FreefallSettingsState(
            onboardingCompleted = prefs.getBoolean("onboarding_completed", false),
            driveModeAllowed = prefs.getBoolean("drive_allowed", false),
            driveOfferShown = prefs.getBoolean("drive_offer_shown", false),
            mode = InputMode.fromWire(prefs.getString("mode", InputMode.BACKGROUND.wireValue)),
            captureMode = CaptureMode.fromWire(prefs.getString("capture_mode", CaptureMode.WHOLE_SCREEN.wireValue)),
            privateAppPackage = prefs.getString("private_pkg", null),
            privateAppName = prefs.getString("private_app", null),
            provider = ProviderType.fromId(prefs.getString("provider", ProviderType.OPENROUTER.id)),
            modelPerProvider = modelsMap,
            thinkingLevel = ThinkingLevel.fromWire(prefs.getString("thinking_level", ThinkingLevel.AUTO.wireValue)),
            customBaseUrl = prefs.getString("custom_base_url", ProviderType.OLLAMA.defaultBaseUrl) ?: ProviderType.OLLAMA.defaultBaseUrl,
            deciderBackend = DeciderBackend.entries.firstOrNull { it.id == prefs.getString("decider", DeciderBackend.LOCAL_HEURISTIC.id) }
                ?: DeciderBackend.LOCAL_HEURISTIC,
            consentedCompanies = prefs.getStringSet("consented_companies", emptySet()) ?: emptySet(),
            confirmationsEnabled = prefs.getBoolean("confirmations", true),
            perStepVerifyEnabled = prefs.getBoolean("per_step_verify", true),
            hidePasswordManagers = prefs.getBoolean("hide_pw_managers", true),
            sttBackend = SttBackend.entries.firstOrNull { it.id == prefs.getString("stt_backend", SttBackend.ANDROID_ON_DEVICE.id) }
                ?: SttBackend.ANDROID_ON_DEVICE,
            sttLanguage = prefs.getString("stt_language", "auto") ?: "auto",
            speakRepliesEnabled = prefs.getBoolean("speak_replies", false),
            whisperLocalUrl = prefs.getString("whisper_local_url", "http://127.0.0.1:8178/v1/audio/transcriptions")
                ?: "http://127.0.0.1:8178/v1/audio/transcriptions",
            liveProvider = LiveProviderType.entries.firstOrNull { it.id == prefs.getString("live_provider", LiveProviderType.GEMINI_LIVE.id) }
                ?: LiveProviderType.GEMINI_LIVE,
            companionVisible = prefs.getBoolean("companion_visible", true),
            flightSpeed = FlightSpeed.entries.firstOrNull { it.name == prefs.getString("flight_speed", FlightSpeed.NORMAL.name) }
                ?: FlightSpeed.NORMAL,
            memoryEnabled = prefs.getBoolean("memory_enabled", true),
            userMemory = prefs.getString("user_memory", "") ?: "",
            appNotes = notes,
            history = history,
            brainConnection = brainConn
        )
    }

    private fun save(s: FreefallSettingsState) {
        prefs.edit()
            .putBoolean("onboarding_completed", s.onboardingCompleted)
            .putBoolean("drive_allowed", s.driveModeAllowed)
            .putBoolean("drive_offer_shown", s.driveOfferShown)
            .putString("mode", s.mode.wireValue)
            .putString("capture_mode", s.captureMode.wireValue)
            .putString("private_pkg", s.privateAppPackage)
            .putString("private_app", s.privateAppName)
            .putString("provider", s.provider.id)
            .putString("models_per_provider", json.encodeToString(s.modelPerProvider))
            .putString("thinking_level", s.thinkingLevel.wireValue)
            .putString("custom_base_url", s.customBaseUrl)
            .putString("decider", s.deciderBackend.id)
            .putStringSet("consented_companies", s.consentedCompanies)
            .putBoolean("confirmations", s.confirmationsEnabled)
            .putBoolean("per_step_verify", s.perStepVerifyEnabled)
            .putBoolean("hide_pw_managers", s.hidePasswordManagers)
            .putString("stt_backend", s.sttBackend.id)
            .putString("stt_language", s.sttLanguage)
            .putBoolean("speak_replies", s.speakRepliesEnabled)
            .putString("whisper_local_url", s.whisperLocalUrl)
            .putString("live_provider", s.liveProvider.id)
            .putBoolean("companion_visible", s.companionVisible)
            .putString("flight_speed", s.flightSpeed.name)
            .putBoolean("memory_enabled", s.memoryEnabled)
            .putString("user_memory", s.userMemory)
            .putString("app_notes", json.encodeToString(s.appNotes))
            .putString("task_history", json.encodeToString(s.history))
            .putString("brain_conn", json.encodeToString(s.brainConnection))
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "freefall_settings_v1"
    }
}
