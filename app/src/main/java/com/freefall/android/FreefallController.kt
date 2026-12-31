package com.freefall.android

import android.app.Application
import android.content.Context
import android.provider.Settings
import com.freefall.android.android.FreefallAccessibilityService
import com.freefall.android.android.FreefallOverlayService
import com.freefall.android.android.VoiceController
import com.freefall.android.core.brain.AndroidDeviceBridge
import com.freefall.android.core.brain.BrainRuntimeSettings
import com.freefall.android.core.brain.ExecutionOutcome
import com.freefall.android.core.brain.FreefallBrainEngine
import com.freefall.android.core.brain.OverlayDrawing
import com.freefall.android.core.brain.PendingConfirmation
import com.freefall.android.core.commands.Command
import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.live.LiveModeClient
import com.freefall.android.core.live.LiveSessionStatus
import com.freefall.android.core.model.BuddyState
import com.freefall.android.core.model.CaptureMode
import com.freefall.android.core.model.DeciderBackend
import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.LiveProviderType
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.model.ReadinessProblem
import com.freefall.android.core.model.ScreenFrame
import com.freefall.android.core.model.SttBackend
import com.freefall.android.core.model.TaskRecord
import com.freefall.android.core.model.TaskStatus
import com.freefall.android.core.protocol.RemoteBrainClient
import com.freefall.android.core.protocol.RemoteBrainState
import com.freefall.android.core.providers.ProviderFactory
import com.freefall.android.core.providers.ProviderRequestConfig
import com.freefall.android.core.providers.StructuredOnlineDecider
import com.freefall.android.core.safety.SafetyGate
import com.freefall.android.core.security.SecretRedactor
import com.freefall.android.data.FreefallPreferences
import com.freefall.android.data.FreefallSettingsState
import com.freefall.android.data.SecretKeyStore
import com.freefall.android.macro.ai.QwenPopupClient
import com.freefall.android.macro.data.MacroRepository
import com.freefall.android.macro.engine.HybridMacroEngine
import com.freefall.android.macro.engine.MacroCapturedFrame
import com.freefall.android.macro.engine.MacroDeviceBridge
import com.freefall.android.macro.model.DryRunOverlayTarget
import com.freefall.android.macro.model.HybridMacroState
import com.freefall.android.macro.model.MacroAiEndpoint
import com.freefall.android.macro.vision.BitmapImageProcessor
import com.freefall.android.macro.vision.EncodedMacroImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Central application coordinator binding Freefall's pure-Kotlin Brain, SafetyGate,
 * Providers, Live mode, Remote Brain protocol, VoiceController, AccessibilityService,
 * and OverlayService into a single reactive facade for Compose UI and system services.
 */
class FreefallController(private val appContext: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val keyStore = SecretKeyStore(appContext)
    val prefs = FreefallPreferences(appContext)
    val settings: StateFlow<FreefallSettingsState> = prefs.state

    private val _pendingInAppConfirm = MutableStateFlow<PendingConfirmation?>(null)
    val pendingInAppConfirm: StateFlow<PendingConfirmation?> = _pendingInAppConfirm.asStateFlow()
    private var inAppConfirmDeferred: CompletableDeferred<Boolean>? = null

    private val _pendingConsentCompany = MutableStateFlow<String?>(null)
    val pendingConsentCompany: StateFlow<String?> = _pendingConsentCompany.asStateFlow()
    private var queuedRequestAfterConsent: String? = null

    private val _pingStatus = MutableStateFlow<String?>(null)
    val pingStatus: StateFlow<String?> = _pingStatus.asStateFlow()

    val voiceController = VoiceController(
        context = appContext,
        scope = scope,
        onFinalTranscript = { transcript ->
            submitRequest(transcript)
        }
    )

    private val deviceBridge = object : AndroidDeviceBridge {
        override suspend fun captureScreen(privatePackage: String?): ScreenFrame? {
            val ax = FreefallAccessibilityService.instance
            val s = settings.value
            return ax?.captureScreenFrame(
                privatePackage = privatePackage,
                hidePasswordManagers = s.hidePasswordManagers
            ) ?: ScreenFrame(
                jpegBytes = ByteArray(0),
                width = appContext.resources.displayMetrics.widthPixels,
                height = appContext.resources.displayMetrics.heightPixels,
                seq = 1,
                capturedAtMs = System.currentTimeMillis(),
                contentHash = 0L
            )
        }

        override suspend fun readElementTable(
            frameSeq: Int,
            width: Int,
            height: Int,
            privatePackage: String?
        ): ElementTable? {
            val ax = FreefallAccessibilityService.instance ?: return null
            return ax.buildElementTable(
                frameSeq = frameSeq,
                frameWidth = width,
                frameHeight = height,
                privatePackage = privatePackage,
                hidePasswordManagers = settings.value.hidePasswordManagers
            )
        }

        override suspend fun executeCommand(
            command: Command,
            mode: InputMode,
            privatePackage: String?
        ): ExecutionOutcome {
            val ax = FreefallAccessibilityService.instance
                ?: return ExecutionOutcome(false, "Freefall Accessibility Service is not enabled.")
            return ax.executeCommand(command, mode, privatePackage)
        }

        override fun flyCompanionTo(x: Int, y: Int, label: String, state: BuddyState) {
            FreefallOverlayService.instance?.flyCompanionTo(x, y, label, state)
        }

        override fun updateCompanionState(state: BuddyState, label: String) {
            FreefallOverlayService.instance?.updateCompanionState(state, label)
        }

        override fun showSayBubble(text: String, speakIfEnabled: Boolean) {
            FreefallOverlayService.instance?.showSayBubble(text)
            if (speakIfEnabled) {
                voiceController.speak(text, settings.value.speakRepliesEnabled, settings.value.sttLanguage)
            }
        }

        override fun showAnswerCard(markdown: String, isStreaming: Boolean) {
            FreefallOverlayService.instance?.showAnswerCard(markdown)
        }

        override fun addDrawing(drawing: OverlayDrawing) {
            FreefallOverlayService.instance?.addDrawing(drawing)
        }

        override fun eraseDrawing(id: String) {
            FreefallOverlayService.instance?.eraseDrawing(id)
        }

        override fun clearDrawings() {
            FreefallOverlayService.instance?.clearDrawings()
        }

        override suspend fun requestConfirmation(confirmation: PendingConfirmation): Boolean {
            val overlay = FreefallOverlayService.instance
            if (overlay != null && Settings.canDrawOverlays(appContext)) {
                return overlay.showConfirmationPill(confirmation)
            }
            // Fallback: in-app confirmation dialog when overlay is not running
            val deferred = CompletableDeferred<Boolean>()
            inAppConfirmDeferred?.complete(false)
            inAppConfirmDeferred = deferred
            _pendingInAppConfirm.value = confirmation
            val result = deferred.await()
            _pendingInAppConfirm.value = null
            return result
        }
    }

    val brainEngine = FreefallBrainEngine(
        scope = scope,
        bridge = deviceBridge,
        safetyGateProvider = { buildSafetyGate() },
        llmProviderFactory = { buildActiveProvider() },
        settingsProvider = { buildRuntimeSettings() },
        onTaskFinished = { task -> prefs.appendHistory(task) }
    )

    val liveClient = LiveModeClient(
        onToolAct = { lines -> submitRequest(lines) },
        onToolSay = { msg -> deviceBridge.showSayBubble(msg, speakIfEnabled = true) },
        onToolTask = { taskText -> submitRequest(taskText) }
    )

    val remoteBrainClient: RemoteBrainClient = RemoteBrainClient(
        onCommandsReceived = { lines ->
            scope.launch {
                val ax = FreefallAccessibilityService.instance ?: return@launch
                val s = settings.value
                val table = ax.buildElementTable(1, 1080, 2400, s.privateAppPackage, s.hidePasswordManagers)
                for (line in lines) {
                    val parsed = com.freefall.android.core.commands.CommandParser.parseLine(line, elements = table)
                    if (parsed is com.freefall.android.core.commands.ParseResult.Parsed) {
                        ax.executeCommand(parsed.command, s.mode, s.privateAppPackage)
                    }
                }
            }
        },
        onSayReceived = { text, _ -> deviceBridge.showSayBubble(text, speakIfEnabled = true) },
        onConfirmRequest = { id, summary, reason ->
            scope.launch {
                val ok = deviceBridge.requestConfirmation(
                    PendingConfirmation(id = id, commandSummary = summary, reason = reason, alwaysAsk = false)
                )
                remoteBrainClient.sendConfirmReply(id, ok)
            }
        },
        onLabelUpdated = { label ->
            val st = when (label) {
                "Listening" -> BuddyState.LISTENING
                "Thinking" -> BuddyState.THINKING
                "Working" -> BuddyState.WORKING
                "Paused" -> BuddyState.PAUSED
                "Waiting for you" -> BuddyState.WAITING
                else -> BuddyState.IDLE
            }
            deviceBridge.updateCompanionState(st, label)
        }
    )

    val macroRepository = MacroRepository(appContext)
    val qwenPopupClient = QwenPopupClient()

    private val macroDeviceBridge = object : MacroDeviceBridge {
        override suspend fun captureFrame(
            minIntervalMs: Long,
            includePreview: Boolean,
            includeAiImage: Boolean
        ): Result<MacroCapturedFrame> {
            val ax = FreefallAccessibilityService.instance
                ?: return Result.failure(IllegalStateException("Accessibility Service is not enabled."))
            val bmp = ax.captureMacroBitmap(minIntervalMs).getOrElse { return Result.failure(it) }
            return try {
                val width = bmp.width.coerceAtLeast(1)
                val height = bmp.height.coerceAtLeast(1)
                val raster = BitmapImageProcessor.toLumaRaster(bmp)
                val previewBytes = if (includePreview) BitmapImageProcessor.encodePreviewJpeg(bmp) else null
                val aiSettings = macroRepository.snapshot.value.aiSettings
                val preEncoded = if (includeAiImage) {
                    BitmapImageProcessor.encodeForAi(
                        source = bmp,
                        maxLongSidePx = aiSettings.maxImageLongSidePx,
                        format = aiSettings.imageFormat,
                        quality = aiSettings.imageQuality
                    )
                } else {
                    null
                }
                Result.success(
                    MacroCapturedFrame(
                        raster = raster,
                        bitmapWidth = width,
                        bitmapHeight = height,
                        capturedAtMs = System.currentTimeMillis(),
                        previewJpegBytes = previewBytes,
                        hasAiImage = preEncoded != null,
                        encodeForAi = {
                            preEncoded ?: EncodedMacroImage(
                                base64 = "",
                                mimeType = aiSettings.imageFormat.mimeType,
                                encodedWidth = 0,
                                encodedHeight = 0,
                                byteCount = 0
                            )
                        }
                    )
                )
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }

        override suspend fun tapPixel(x: Int, y: Int): Boolean {
            return FreefallAccessibilityService.instance?.dispatchMacroTap(x, y) ?: false
        }

        override fun isAccessibilityReady(): Boolean =
            FreefallAccessibilityService.isConnected.value && FreefallAccessibilityService.instance != null

        override fun showDryRunTarget(target: DryRunOverlayTarget) {
            FreefallOverlayService.instance?.showDryRunTarget(target)
        }

        override fun clearDryRunTargets() {
            FreefallOverlayService.instance?.clearDryRunTargets()
        }

        override fun sendAlertNotification(title: String, message: String) {
            FreefallOverlayService.postHighPriorityAlert(appContext, title, message)
        }

        override fun onMacroStateChanged(state: HybridMacroState, detail: String, dryRun: Boolean) {
            FreefallOverlayService.instance?.updateMacroStatus(state, detail, dryRun)
        }
    }

    val macroEngine = HybridMacroEngine(
        scope = scope,
        repository = macroRepository,
        bridge = macroDeviceBridge,
        aiSolver = qwenPopupClient,
        apiKeyProvider = { endpoint ->
            when (endpoint) {
                MacroAiEndpoint.OPENROUTER -> keyStore.getApiKey(ProviderType.OPENROUTER)
                MacroAiEndpoint.DASHSCOPE -> keyStore.getDashScopeApiKey()
            }
        }
    )

    private var liveFrameLoopJob: Job? = null

    init {
        scope.launch {
            prefs.state.collect { s ->
                FreefallOverlayService.instance?.updateSettings(s.companionVisible, s.flightSpeed)
            }
        }
        scope.launch {
            voiceController.state.collect { v ->
                FreefallOverlayService.instance?.updateMicLevel(v.micLevel)
                if (v.isListening) {
                    deviceBridge.updateCompanionState(BuddyState.LISTENING, v.partialTranscript.ifBlank { "Listening..." })
                }
            }
        }
    }

    fun isWorkingOrConfirming(): Boolean {
        val st = brainEngine.activeTask.value?.status
        return st == TaskStatus.RUNNING ||
            _pendingInAppConfirm.value != null ||
            liveClient.status.value.active ||
            macroEngine.isActive()
    }

    fun onAccessibilityDisconnected() {
        macroEngine.onAccessibilityDisconnected()
    }

    fun captureAnchorFromFloatingBar() {
        scope.launch {
            macroEngine.captureReferenceScreen(registerDefaultAnchorsIfEmpty = true)
        }
    }

    fun setFloatingMacroControlsVisible(visible: Boolean) {
        if (visible) {
            FreefallOverlayService.startWithMacroControls(appContext)
        } else {
            FreefallOverlayService.instance?.setMacroControlsVisible(false)
        }
    }

    fun submitRequest(text: String) {
        val s = settings.value
        // v0.4.0 privacy consent gate: prompt immediately if switching to a company not yet consented!
        if (s.needsConsentForCurrentProvider) {
            queuedRequestAfterConsent = text
            _pendingConsentCompany.value = s.provider.companyName
            return
        }
        if (s.brainConnection.useRemoteBrain && remoteBrainClient.state.value.connected) {
            remoteBrainClient.sendTextRequest(text)
            return
        }
        brainEngine.submitRequest(text)
    }

    fun acceptConsentAndContinue(company: String) {
        prefs.grantConsentForCompany(company)
        _pendingConsentCompany.value = null
        val pending = queuedRequestAfterConsent
        queuedRequestAfterConsent = null
        if (!pending.isNullOrBlank()) {
            brainEngine.submitRequest(pending)
        }
    }

    fun declineConsent() {
        _pendingConsentCompany.value = null
        queuedRequestAfterConsent = null
    }

    fun answerInAppConfirm(allow: Boolean) {
        inAppConfirmDeferred?.complete(allow)
        inAppConfirmDeferred = null
        _pendingInAppConfirm.value = null
    }

    /**
     * First-run "See it work first" zero-key, zero-permission dry run ("scroll down").
     */
    fun runFirstDryDemo() {
        val prevMode = settings.value.mode
        val prevProvider = settings.value.provider
        prefs.update { it.copy(mode = InputMode.DRY_RUN, provider = ProviderType.DEMO) }
        brainEngine.submitRequest("scroll down")
        scope.launch {
            delay(2500)
            prefs.update { it.copy(mode = prevMode, provider = prevProvider) }
        }
    }

    fun togglePushToTalk() {
        val s = settings.value
        if (voiceController.state.value.isListening) {
            voiceController.stopListening(
                backend = s.sttBackend,
                languageCode = s.sttLanguage,
                whisperLocalUrl = s.whisperLocalUrl,
                openAiKey = keyStore.getApiKey(ProviderType.OPENAI),
                geminiKey = keyStore.getApiKey(ProviderType.GEMINI)
            )
        } else {
            voiceController.startListening(
                backend = s.sttBackend,
                languageCode = s.sttLanguage,
                whisperLocalUrl = s.whisperLocalUrl,
                openAiKey = keyStore.getApiKey(ProviderType.OPENAI),
                geminiKey = keyStore.getApiKey(ProviderType.GEMINI)
            )
        }
    }

    fun toggleLiveMode(): String? {
        if (liveClient.status.value.active) {
            stopLiveMode()
            return null
        }
        val s = settings.value
        // v0.4.0 privacy rule: Live mode is refused while local-only whisper is active!
        if (s.sttBackend == SttBackend.WHISPER_LOCAL) {
            return "Live mode is disabled while 'Local Whisper Server' is selected because Live streams audio to the cloud."
        }
        val lp = s.liveProvider
        val key = when (lp) {
            LiveProviderType.GEMINI_LIVE,
            LiveProviderType.GEMINI_LIVE_DUPLEX -> keyStore.getApiKey(ProviderType.GEMINI)
            LiveProviderType.OPENAI_REALTIME -> keyStore.getApiKey(ProviderType.OPENAI)
        }
        if (key.isNullOrBlank()) {
            return "Save a ${lp.label} API key in Settings > Models first."
        }
        liveClient.start(lp, lp.defaultModel, key, speak = s.speakRepliesEnabled)
        voiceController.startLivePcmStream { chunk -> liveClient.sendPcmAudioChunk(chunk) }
        liveFrameLoopJob?.cancel()
        liveFrameLoopJob = scope.launch {
            var lastHash = 0L
            while (isActive && liveClient.status.value.active) {
                val frame = deviceBridge.captureScreen(
                    if (settings.value.captureMode == CaptureMode.PRIVATE_APP) settings.value.privateAppPackage else null
                )
                if (frame != null && frame.jpegBytes.isNotEmpty() && frame.contentHash != lastHash) {
                    lastHash = frame.contentHash
                    liveClient.sendScreenFrame(frame)
                }
                delay(1_100L)
            }
        }
        return null
    }

    fun stopLiveMode() {
        liveFrameLoopJob?.cancel()
        liveFrameLoopJob = null
        voiceController.stopLivePcmStream()
        liveClient.stop()
    }

    fun stopAll(reason: String = "Stopped") {
        stopLiveMode()
        if (macroEngine.isActive()) {
            macroEngine.stopMacro(reason)
        }
        voiceController.cancelListening()
        voiceController.stopSpeaking()
        FreefallOverlayService.instance?.cancelConfirmation()
        answerInAppConfirm(false)
        brainEngine.stopAll(reason)
    }

    fun connectRemoteBrain(): Result<Unit> {
        val s = settings.value
        val dm = appContext.resources.displayMetrics
        return remoteBrainClient.connect(
            wsUrl = s.brainConnection.remoteWsUrl,
            bearerToken = keyStore.getRemoteBrainToken(),
            allowRemoteNonLoopback = s.brainConnection.allowRemoteNonLoopback,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
            density = dm.density,
            mode = s.mode,
            captureMode = s.captureMode,
            confirmations = s.confirmationsEnabled
        )
    }

    fun pingActiveProvider() {
        _pingStatus.value = "Pinging ${settings.value.provider.displayName} (${settings.value.activeModelId})..."
        scope.launch {
            val res = buildActiveProvider().ping()
            _pingStatus.value = res.fold(
                onSuccess = { "OK: $it" },
                onFailure = { "Failed: ${SecretRedactor.redact(it.message ?: "unknown error")}" }
            )
        }
    }

    /**
     * Equivalent of Freefall's `readiness.json` / `freefall doctor`:
     * inspects exact Android permissions, API key presence, and configuration problems.
     */
    fun computeReadinessProblems(): List<ReadinessProblem> {
        val problems = mutableListOf<ReadinessProblem>()
        val s = settings.value
        if (!FreefallAccessibilityService.isConnected.value) {
            problems.add(
                ReadinessProblem(
                    id = "accessibility",
                    title = "Accessibility Service is off",
                    detail = "Enable Freefall under Android Settings > Accessibility to read UI elements, capture frames, act in Drive/Background mode, and enable the Volume-Down x2 kill switch.",
                    actionLabel = "Open Accessibility"
                )
            )
        }
        if (!Settings.canDrawOverlays(appContext)) {
            problems.add(
                ReadinessProblem(
                    id = "overlay",
                    title = "Display over other apps is off",
                    detail = "Allow Freefall to draw the floating Companion pill, Guide ink drawings, Answer card, and Confirmation pill over any app.",
                    actionLabel = "Allow Overlay"
                )
            )
        }
        if (!voiceController.hasMicPermission()) {
            problems.add(
                ReadinessProblem(
                    id = "mic",
                    title = "Microphone permission not granted",
                    detail = "Needed for Push-to-Talk and Live voice commands.",
                    actionLabel = "Grant Mic"
                )
            )
        }
        if (s.provider.requiresApiKey && !keyStore.hasApiKey(s.provider)) {
            problems.add(
                ReadinessProblem(
                    id = "api_key",
                    title = "${s.provider.displayName} API key is missing",
                    detail = "Paste your key in Settings > Models (stored encrypted in Android KeyStore), or pick Demo / Local Ollama.",
                    actionLabel = "Open Models"
                )
            )
        }
        if (s.captureMode == CaptureMode.PRIVATE_APP && s.privateAppPackage.isNullOrBlank()) {
            problems.add(
                ReadinessProblem(
                    id = "private_app",
                    title = "Private mode has no app selected",
                    detail = "Pick the one app Freefall may view in Settings > Privacy, or switch back to Whole Screen.",
                    actionLabel = "Pick App"
                )
            )
        }
        return problems
    }

    /**
     * Build scrubbed diagnostic Copy Log for sharing/debugging (never leaks API keys or typed text).
     */
    fun exportScrubbedLog(task: TaskRecord): String = buildString {
        appendLine("Freefall Android v0.4.0 Task Log")
        appendLine("Task: ${SecretRedactor.redact(task.title)}")
        appendLine("Status: ${task.status} | Mode: ${task.mode} | Model: ${task.providerSpec}")
        task.summary?.let { appendLine("Summary: ${SecretRedactor.redact(it)}") }
        appendLine("Steps (${task.steps.size}):")
        task.steps.forEachIndexed { idx, step ->
            val clockPart = step.clock?.let {
                " [obs=${it.observationMs}ms inf=${it.inferenceMs}ms disp=${it.dispatchMs}ms]"
            }.orEmpty()
            val reasonPart = step.reason?.let { " — ${SecretRedactor.redact(it)}" }.orEmpty()
            appendLine("${idx + 1}. [${step.status}] ${SecretRedactor.scrubTypedCommand(step.commandSummary)}$clockPart$reasonPart")
        }
    }

    private fun buildActiveProvider() = ProviderFactory.create(
        ProviderRequestConfig(
            provider = settings.value.provider,
            modelId = settings.value.activeModelId,
            apiKey = keyStore.getApiKey(settings.value.provider),
            baseUrl = settings.value.activeBaseUrl,
            thinkingLevel = settings.value.thinkingLevel
        )
    )

    private fun buildSafetyGate(): SafetyGate {
        val s = settings.value
        val online = when (s.deciderBackend) {
            DeciderBackend.LOCAL_HEURISTIC -> null
            DeciderBackend.OPENAI_DECISIONS -> StructuredOnlineDecider(
                ProviderRequestConfig(
                    provider = ProviderType.OPENAI,
                    modelId = "gpt-6-luna",
                    apiKey = keyStore.getApiKey(ProviderType.OPENAI),
                    baseUrl = ProviderType.OPENAI.defaultBaseUrl
                )
            )
            DeciderBackend.STRUCTURED_PROVIDER -> StructuredOnlineDecider(
                ProviderRequestConfig(
                    provider = s.provider,
                    modelId = s.activeModelId,
                    apiKey = keyStore.getApiKey(s.provider),
                    baseUrl = s.activeBaseUrl
                )
            )
        }
        return SafetyGate(onlineDecider = online)
    }

    private fun buildRuntimeSettings(): BrainRuntimeSettings {
        val s = settings.value
        return BrainRuntimeSettings(
            mode = s.mode,
            confirmationsEnabled = s.confirmationsEnabled,
            perStepVerifyEnabled = s.perStepVerifyEnabled,
            privateModePackage = if (s.captureMode == CaptureMode.PRIVATE_APP) s.privateAppPackage else null,
            sttLanguage = s.sttLanguage,
            providerType = s.provider,
            appNotes = s.appNotes,
            userMemory = if (s.memoryEnabled) s.userMemory.ifBlank { null } else null
        )
    }

    companion object {
        @Volatile
        private var INSTANCE: FreefallController? = null

        fun init(context: Context): FreefallController {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: FreefallController(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun get(): FreefallController =
            checkNotNull(INSTANCE) { "FreefallController not initialized" }

        fun instanceOrNull(): FreefallController? = INSTANCE
    }
}

class FreefallApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        FreefallController.init(this)
    }
}
