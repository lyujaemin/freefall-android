package com.freefall.android.macro.engine

import com.freefall.android.core.security.SecretRedactor
import com.freefall.android.macro.ai.PopupAction
import com.freefall.android.macro.ai.PopupAiSolver
import com.freefall.android.macro.ai.PopupParseResult
import com.freefall.android.macro.ai.UsageCostTracker
import com.freefall.android.macro.data.MacroRepository
import com.freefall.android.macro.model.AnchorRegion
import com.freefall.android.macro.model.DryRunOverlayTarget
import com.freefall.android.macro.model.HybridMacroState
import com.freefall.android.macro.model.MacroAiEndpoint
import com.freefall.android.macro.model.MacroAiSettings
import com.freefall.android.macro.model.MacroExecutionLog
import com.freefall.android.macro.model.MacroTapStep
import com.freefall.android.macro.vision.AnomalyDetector
import com.freefall.android.macro.vision.AnomalyEvaluation
import com.freefall.android.macro.vision.CoordinateMapper
import com.freefall.android.macro.vision.EncodedMacroImage
import com.freefall.android.macro.vision.ImageHasher
import com.freefall.android.macro.vision.LumaRaster
import com.freefall.android.macro.vision.PopupCacheMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Pure-JVM representation of a captured frame.
 * Heavy Android Bitmaps are never held across ticks: `raster` is <= 60KB grayscale,
 * and `encodeForAi` lazily encodes a resized JPEG/WebP only when AI is actually needed.
 */
data class MacroCapturedFrame(
    val raster: LumaRaster,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val previewJpegBytes: ByteArray? = null,
    val hasAiImage: Boolean = true,
    val encodeForAi: (MacroAiSettings) -> EncodedMacroImage
)

data class PreviewSnapshot(
    val jpegBytes: ByteArray,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val raster: LumaRaster,
    val averageLuminance: Double,
    val capturedAtMs: Long
)

interface MacroDeviceBridge {
    suspend fun captureFrame(
        minIntervalMs: Long,
        includePreview: Boolean = false,
        includeAiImage: Boolean = false
    ): Result<MacroCapturedFrame>
    suspend fun tapPixel(x: Int, y: Int): Boolean
    fun isAccessibilityReady(): Boolean
    fun showDryRunTarget(target: DryRunOverlayTarget)
    fun clearDryRunTargets()
    fun sendAlertNotification(title: String, message: String)
    fun onMacroStateChanged(state: HybridMacroState, detail: String, dryRun: Boolean)
}

/**
 * 10-state Hybrid Macro + Qwen3.7 Flash Popup Exception Engine.
 *
 * - Normal operation (`RUNNING_MACRO` + `DETECTING_ANOMALY`): 100% local, 0-cost, works offline/airplane mode.
 * - Confirmed anomaly: tries self-learning local popup cache first (`RESOLVING_POPUP_CACHE`, 0-cost).
 * - On cache miss or failed recovery (auto-evicted): calls stateless single-turn `Qwen3.7 Flash`
 *   (`RESOLVING_POPUP_AI`) — Attempt 1 non-thinking, Attempt 2+ thinking, optional 1-time fallback.
 * - Verifies return to normal Anchor + luminance (`VERIFYING_RECOVERY`); learns new cache entry on success.
 * - Circuit Breaker halts (`HALTED_CIRCUIT_BREAKER`) + high-priority alert on 3 consecutive failures in 10 min,
 *   safety `ABORT`, Accessibility loss, or repeated capture errors.
 */
class HybridMacroEngine(
    private val scope: CoroutineScope,
    private val repository: MacroRepository,
    private val bridge: MacroDeviceBridge,
    private val aiSolver: PopupAiSolver,
    private val apiKeyProvider: (MacroAiEndpoint) -> String?,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val randomSource: Random = Random.Default,
    val circuitBreaker: CircuitBreaker = CircuitBreaker(),
    val anomalyDetector: AnomalyDetector = AnomalyDetector()
) {
    private val _state = MutableStateFlow(HybridMacroState.IDLE)
    val state: StateFlow<HybridMacroState> = _state.asStateFlow()

    private val _statusDetail = MutableStateFlow("Idle")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private val _lastEvaluation = MutableStateFlow<AnomalyEvaluation?>(null)
    val lastEvaluation: StateFlow<AnomalyEvaluation?> = _lastEvaluation.asStateFlow()

    private val _lastDryRunTarget = MutableStateFlow<DryRunOverlayTarget?>(null)
    val lastDryRunTarget: StateFlow<DryRunOverlayTarget?> = _lastDryRunTarget.asStateFlow()

    private val _previewSnapshot = MutableStateFlow<PreviewSnapshot?>(null)
    val previewSnapshot: StateFlow<PreviewSnapshot?> = _previewSnapshot.asStateFlow()

    private val _consecutiveCaptureErrors = MutableStateFlow(0)
    val consecutiveCaptureErrors: StateFlow<Int> = _consecutiveCaptureErrors.asStateFlow()

    private val _totalLocalLoops = MutableStateFlow(0L)
    val totalLocalLoops: StateFlow<Long> = _totalLocalLoops.asStateFlow()

    private var loopJob: Job? = null

    @Volatile
    private var paused: Boolean = false

    @Volatile
    private var stopRequested: Boolean = false

    fun isActive(): Boolean = _state.value !in setOf(
        HybridMacroState.IDLE,
        HybridMacroState.HALTED_CIRCUIT_BREAKER
    )

    fun setDryRunMode(enabled: Boolean) {
        repository.updateAiSettings { it.copy(dryRunMode = enabled) }
        if (!enabled) {
            bridge.clearDryRunTargets()
            _lastDryRunTarget.value = null
        }
        bridge.onMacroStateChanged(_state.value, _statusDetail.value, enabled)
    }

    /**
     * Stage 1: Capture multiple screenshots and ask Qwen3.7 Flash to propose a repeating
     * normalized (0..1000) tap sequence, saved locally to the active profile.
     */
    suspend fun learnMacroSequence(
        captureCount: Int = 2,
        userHint: String = ""
    ): Result<List<MacroTapStep>> {
        if (!bridge.isAccessibilityReady()) {
            return Result.failure(IllegalStateException("Accessibility Service is not enabled."))
        }
        val settings = repository.snapshot.value.aiSettings
        val apiKey = apiKeyProvider(settings.endpoint)?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return Result.failure(IllegalStateException("${settings.endpoint.label} API key is missing."))
        }

        val prevState = _state.value
        transition(HybridMacroState.LEARNING_MACRO, "Capturing screenshots for AI sequence learning...")
        return try {
            val minGap = repository.activeProfile.detection.minScreenshotIntervalMs.coerceAtLeast(1_500L)
            val count = captureCount.coerceIn(1, 3)
            val encodedList = mutableListOf<EncodedMacroImage>()
            var lastPreview: PreviewSnapshot? = null

            for (i in 0 until count) {
                if (i > 0) delayFn(minGap)
                val frame = bridge.captureFrame(
                    minIntervalMs = minGap,
                    includePreview = (i == count - 1),
                    includeAiImage = true
                ).getOrThrow()
                encodedList.add(frame.encodeForAi(settings))
                val previewBytes = frame.previewJpegBytes
                if (previewBytes != null) {
                    lastPreview = PreviewSnapshot(
                        jpegBytes = previewBytes,
                        bitmapWidth = frame.bitmapWidth,
                        bitmapHeight = frame.bitmapHeight,
                        raster = frame.raster,
                        averageLuminance = ImageHasher.averageLuminance(frame.raster),
                        capturedAtMs = frame.capturedAtMs
                    )
                }
            }
            lastPreview?.let { _previewSnapshot.value = it }

            transition(HybridMacroState.LEARNING_MACRO, "Asking Qwen3.7 Flash for tap sequence...")
            val startMs = clockMs()
            val (steps, usage) = aiSolver.learnMacroSequence(encodedList, settings, apiKey, userHint).getOrThrow()
            val latency = (clockMs() - startMs).coerceAtLeast(0L)
            val costUsd = UsageCostTracker.estimateCostUsd(usage, settings)
            repository.recordAiUsage(usage, costUsd)
            repository.replaceSteps(steps)
            repository.appendLog(
                MacroExecutionLog(
                    timestampMs = clockMs(),
                    state = HybridMacroState.LEARNING_MACRO,
                    message = "Learned ${steps.size} tap steps via AI",
                    modelUsed = if (settings.endpoint == MacroAiEndpoint.OPENROUTER) settings.openRouterModel else settings.dashScopeModel,
                    thinkingEnabled = false,
                    latencyMs = latency,
                    usage = usage
                )
            )
            Result.success(steps)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = SecretRedactor.redact(t.message ?: "Sequence learning failed")
            repository.appendLog(
                MacroExecutionLog(
                    timestampMs = clockMs(),
                    state = HybridMacroState.LEARNING_MACRO,
                    message = "Sequence learning failed: $msg"
                )
            )
            Result.failure(t)
        } finally {
            val restore = if (prevState == HybridMacroState.LEARNING_MACRO) HybridMacroState.IDLE else prevState
            transition(restore, if (restore == HybridMacroState.IDLE) "Ready" else _statusDetail.value)
        }
    }

    /**
     * Stage 2: Capture the current normal game screen to update baseline luminance and
     * store an in-memory preview snapshot for manual tap calibration & multi-region Anchor boxes.
     */
    suspend fun captureReferenceScreen(registerDefaultAnchorsIfEmpty: Boolean = false): Result<PreviewSnapshot> {
        if (!bridge.isAccessibilityReady()) {
            return Result.failure(IllegalStateException("Accessibility Service is not enabled."))
        }
        val prevState = _state.value
        transition(HybridMacroState.CAPTURING_ANCHOR, "Capturing normal reference screen...")
        return try {
            val minGap = repository.activeProfile.detection.minScreenshotIntervalMs.coerceAtLeast(1_500L)
            val frame = bridge.captureFrame(minGap, includePreview = true).getOrThrow()
            val avgLum = ImageHasher.averageLuminance(frame.raster)
            val snap = PreviewSnapshot(
                jpegBytes = frame.previewJpegBytes ?: ByteArray(0),
                bitmapWidth = frame.bitmapWidth,
                bitmapHeight = frame.bitmapHeight,
                raster = frame.raster,
                averageLuminance = avgLum,
                capturedAtMs = frame.capturedAtMs
            )
            _previewSnapshot.value = snap

            val profile = repository.activeProfile
            if (profile.anchors.isEmpty() && registerDefaultAnchorsIfEmpty) {
                val defaults = listOf(
                    ImageHasher.buildAnchorFromRaster(frame.raster, "Top Bar", 40, 15, 960, 105),
                    ImageHasher.buildAnchorFromRaster(frame.raster, "Bottom Bar", 40, 885, 960, 985)
                )
                repository.setAnchors(defaults, avgLum)
            } else if (profile.anchors.isNotEmpty() && registerDefaultAnchorsIfEmpty) {
                // Re-hash existing anchor boxes on the freshly captured normal screen
                val refreshed = profile.anchors.map { a ->
                    ImageHasher.buildAnchorFromRaster(
                        raster = frame.raster,
                        label = a.label,
                        left = a.left,
                        top = a.top,
                        right = a.right,
                        bottom = a.bottom,
                        maxHammingDistance = a.maxHammingDistance,
                        minSimilarity = a.minSimilarity
                    ).copy(id = a.id)
                }
                repository.setAnchors(refreshed, avgLum)
            } else {
                repository.updateActiveProfile { it.copy(baselineLuminance = avgLum) }
            }

            repository.appendLog(
                MacroExecutionLog(
                    timestampMs = clockMs(),
                    state = HybridMacroState.CAPTURING_ANCHOR,
                    message = "Captured reference screen (${frame.bitmapWidth}x${frame.bitmapHeight}, lum=${"%.1f".format(avgLum)}, anchors=${repository.activeProfile.anchors.size})"
                )
            )
            Result.success(snap)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            repository.appendLog(
                MacroExecutionLog(
                    timestampMs = clockMs(),
                    state = HybridMacroState.CAPTURING_ANCHOR,
                    message = "Anchor capture failed: ${t.message}"
                )
            )
            Result.failure(t)
        } finally {
            val restore = if (prevState == HybridMacroState.CAPTURING_ANCHOR) HybridMacroState.IDLE else prevState
            transition(restore, if (restore == HybridMacroState.IDLE) "Reference captured" else _statusDetail.value)
        }
    }

    /**
     * Add a user-drawn normalized box `[left, top, right, bottom]` (0..1000) as a fixed UI Anchor
     * computed from the latest captured reference preview.
     */
    fun registerAnchorBoxFromPreview(
        label: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        maxHammingDistance: Int = 12,
        minSimilarity: Double = 0.80
    ): Result<AnchorRegion> {
        val snap = _previewSnapshot.value
            ?: return Result.failure(IllegalStateException("Capture a reference screen first."))
        val anchor = ImageHasher.buildAnchorFromRaster(
            raster = snap.raster,
            label = label,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            maxHammingDistance = maxHammingDistance,
            minSimilarity = minSimilarity
        )
        repository.addAnchor(anchor, baselineLuminance = snap.averageLuminance)
        repository.appendLog(
            MacroExecutionLog(
                timestampMs = clockMs(),
                state = HybridMacroState.CAPTURING_ANCHOR,
                message = "Registered Anchor '${anchor.label}' [${anchor.left},${anchor.top}-${anchor.right},${anchor.bottom}]"
            )
        )
        return Result.success(anchor)
    }

    /**
     * Stage 3: Start the 0-cost repeating local macro + 3-factor anomaly monitoring loop.
     */
    fun startMacro() {
        if (!bridge.isAccessibilityReady()) {
            val msg = "접근성 서비스가 꺼져 있어 매크로를 시작할 수 없습니다."
            repository.appendLog(MacroExecutionLog(timestampMs = clockMs(), state = HybridMacroState.IDLE, message = msg))
            bridge.sendAlertNotification("Freefall 매크로 시작 불가", msg)
            return
        }
        if (loopJob?.isActive == true) {
            resumeMacro()
            return
        }
        paused = false
        stopRequested = false
        anomalyDetector.reset()
        circuitBreaker.reset()
        _consecutiveCaptureErrors.value = 0
        bridge.clearDryRunTargets()
        _lastDryRunTarget.value = null

        val profile = repository.activeProfile
        repository.appendLog(
            MacroExecutionLog(
                timestampMs = clockMs(),
                state = HybridMacroState.RUNNING_MACRO,
                message = "Started macro '${profile.name}' (steps=${profile.steps.count { it.enabled }}, anchors=${profile.anchors.size}, dryRun=${repository.snapshot.value.aiSettings.dryRunMode})"
            )
        )
        transition(HybridMacroState.RUNNING_MACRO, "Running '${profile.name}'")

        loopJob = scope.launch(workerDispatcher) {
            runMacroLoop()
        }
    }

    fun pauseMacro(reason: String = "Paused by user") {
        if (loopJob?.isActive != true) return
        paused = true
        transition(HybridMacroState.PAUSED, reason)
        repository.appendLog(MacroExecutionLog(timestampMs = clockMs(), state = HybridMacroState.PAUSED, message = reason))
    }

    fun resumeMacro() {
        if (loopJob?.isActive != true) {
            startMacro()
            return
        }
        paused = false
        anomalyDetector.reset()
        transition(HybridMacroState.RUNNING_MACRO, "Resumed '${repository.activeProfile.name}'")
        repository.appendLog(MacroExecutionLog(timestampMs = clockMs(), state = HybridMacroState.RUNNING_MACRO, message = "Resumed macro loop"))
    }

    fun stopMacro(reason: String = "Stopped by user") {
        paused = false
        stopRequested = true
        loopJob?.cancel()
        loopJob = null
        bridge.clearDryRunTargets()
        _lastDryRunTarget.value = null
        transition(HybridMacroState.IDLE, reason)
        repository.appendLog(MacroExecutionLog(timestampMs = clockMs(), state = HybridMacroState.IDLE, message = reason))
    }

    fun onAccessibilityDisconnected() {
        if (isActive()) {
            haltSafely(
                title = "접근성 서비스 해제됨",
                reason = "접근성 서비스가 강제 해제되어 하이브리드 매크로를 즉시 중단했습니다."
            )
        }
    }

    private suspend fun CoroutineScope.runMacroLoop() {
        var stepIndex = 0
        var lastCaptureAtMs = 0L
        var lastScreenW = 0
        var lastScreenH = 0

        try {
            while (isActive && !stopRequested) {
                if (paused) {
                    if (_state.value != HybridMacroState.PAUSED) {
                        transition(HybridMacroState.PAUSED, "Paused")
                    }
                    delayFn(250L)
                    continue
                }

                if (!bridge.isAccessibilityReady()) {
                    haltSafely(
                        title = "접근성 서비스 중단",
                        reason = "접근성 연결이 끊어져 자동화를 안전하게 중지했습니다."
                    )
                    return
                }

                val profile = repository.activeProfile
                val aiSettings = repository.snapshot.value.aiSettings
                val cfg = profile.detection
                val minGuardMs = cfg.minScreenshotIntervalMs.coerceIn(1_000L, 10_000L)
                val captureIntervalMs = cfg.captureIntervalMs.coerceAtLeast(minGuardMs)
                val enabledSteps = profile.steps.filter { it.enabled }

                // Ensure we have initial actual screenshot pixel dimensions before dispatching any tap
                val needsInitialFrame = lastScreenW <= 0 || lastScreenH <= 0
                val dueForCheck = needsInitialFrame || (clockMs() - lastCaptureAtMs) >= captureIntervalMs

                if (!dueForCheck && enabledSteps.isNotEmpty()) {
                    transition(HybridMacroState.RUNNING_MACRO, "Running '${profile.name}'")
                    val step = enabledSteps[stepIndex % enabledSteps.size]
                    stepIndex++
                    executeLocalTapStep(step, lastScreenW, lastScreenH, aiSettings.dryRunMode)

                    // Wait either post-tap verify delay (if capture is soon) or step delay
                    val stepDelay = step.delayMs.coerceIn(250L, 60_000L)
                    val remainingToCapture = (captureIntervalMs - (clockMs() - lastCaptureAtMs)).coerceAtLeast(0L)
                    if (remainingToCapture <= stepDelay) {
                        val verifyWait = maxOf(cfg.postTapVerifyDelayMs.coerceIn(150L, 3_000L), remainingToCapture)
                        delayFn(verifyWait)
                    } else {
                        delayFn(stepDelay)
                    }
                    continue
                }

                // Periodic or initial capture + 3-factor anomaly evaluation (0-cost, fully offline)
                transition(HybridMacroState.DETECTING_ANOMALY, "Checking anchors & luminance...")
                val frameResult = bridge.captureFrame(minGuardMs, includePreview = false)
                val frame = frameResult.getOrNull()
                if (frame == null) {
                    val err = frameResult.exceptionOrNull()?.message ?: "unknown capture error"
                    val errCount = _consecutiveCaptureErrors.value + 1
                    _consecutiveCaptureErrors.value = errCount
                    repository.appendLog(
                        MacroExecutionLog(
                            timestampMs = clockMs(),
                            state = HybridMacroState.DETECTING_ANOMALY,
                            message = "Screenshot capture error ($errCount/$MAX_CONSECUTIVE_CAPTURE_ERRORS): $err"
                        )
                    )
                    if (errCount >= MAX_CONSECUTIVE_CAPTURE_ERRORS) {
                        haltSafely(
                            title = "화면 캡처 반복 오류",
                            reason = "화면 캡처가 $errCount 회 연속 실패하여 자동화를 안전하게 중지했습니다 ($err)."
                        )
                        return
                    }
                    delayFn(minGuardMs)
                    continue
                }

                _consecutiveCaptureErrors.value = 0
                lastCaptureAtMs = frame.capturedAtMs
                lastScreenW = frame.bitmapWidth
                lastScreenH = frame.bitmapHeight

                val evaluation = anomalyDetector.evaluate(frame.raster, profile, frame.capturedAtMs)
                _lastEvaluation.value = evaluation

                if (evaluation.confirmedAnomaly) {
                    val reasonsText = evaluation.reasons.joinToString(",") { it.name }
                    repository.appendLog(
                        MacroExecutionLog(
                            timestampMs = clockMs(),
                            state = HybridMacroState.DETECTING_ANOMALY,
                            message = "Anomaly confirmed ($reasonsText, streak=${evaluation.consecutiveAnomalyCount}); pausing local taps",
                            anchorHammingSummary = evaluation.anchorSummary(),
                            luminanceDeltaPct = -evaluation.luminanceDropRatio * 100.0
                        )
                    )
                    val shouldContinue = resolveConfirmedAnomaly(frame, evaluation)
                    if (!shouldContinue) return
                    anomalyDetector.reset()
                    lastCaptureAtMs = clockMs()
                    continue
                }

                // No anomaly confirmed: execute next local step immediately if steps exist, otherwise wait
                if (enabledSteps.isNotEmpty()) {
                    transition(HybridMacroState.RUNNING_MACRO, "Running '${profile.name}'")
                    val step = enabledSteps[stepIndex % enabledSteps.size]
                    stepIndex++
                    executeLocalTapStep(step, lastScreenW, lastScreenH, aiSettings.dryRunMode)
                    delayFn(step.delayMs.coerceIn(250L, 60_000L))
                } else {
                    transition(HybridMacroState.RUNNING_MACRO, "Monitoring anomalies (no tap steps)")
                    delayFn(captureIntervalMs)
                }
            }
        } catch (_: CancellationException) {
            // Normal stop
        } catch (t: Throwable) {
            haltSafely(
                title = "매크로 실행 예외",
                reason = "예상치 못한 오류로 중지되었습니다: ${SecretRedactor.redact(t.message ?: t.javaClass.simpleName)}"
            )
        }
    }

    private suspend fun executeLocalTapStep(
        step: MacroTapStep,
        screenW: Int,
        screenH: Int,
        dryRun: Boolean
    ) {
        val cfg = repository.activeProfile.detection
        val (baseX, baseY) = CoordinateMapper.normalizedToPixel(
            step.x.toDouble(),
            step.y.toDouble(),
            screenW,
            screenH
        )
        val (tapX, tapY) = if (cfg.enableRandomJitter && cfg.jitterRadiusPx > 0) {
            val r = cfg.jitterRadiusPx.coerceIn(1, 20)
            val dx = randomSource.nextInt(-r, r + 1)
            val dy = randomSource.nextInt(-r, r + 1)
            (baseX + dx).coerceIn(0, screenW - 1) to (baseY + dy).coerceIn(0, screenH - 1)
        } else {
            baseX to baseY
        }

        if (dryRun) {
            val target = DryRunOverlayTarget(
                normalizedX = step.x,
                normalizedY = step.y,
                pixelX = tapX,
                pixelY = tapY,
                label = step.label,
                source = "macro",
                timestampMs = clockMs()
            )
            _lastDryRunTarget.value = target
            bridge.showDryRunTarget(target)
            repository.appendLog(
                MacroExecutionLog(
                    timestampMs = clockMs(),
                    state = HybridMacroState.RUNNING_MACRO,
                    message = "[DRY-RUN] Macro tap '${step.label}' norm=(${step.x},${step.y}) px=($tapX,$tapY)"
                )
            )
        } else {
            bridge.tapPixel(tapX, tapY)
        }
        _totalLocalLoops.value = _totalLocalLoops.value + 1L
    }

    /**
     * Stage 4: Local popup cache lookup first (0-cost) -> auto-evict stale cache on failure ->
     * Stateless single-turn Qwen3.7 Flash AI call (1st non-thinking -> 2nd thinking -> optional fallback) ->
     * Recovery verification & cache self-learning -> Circuit Breaker on 3 consecutive failures within 10 min.
     *
     * Exposed `internal` so deterministic JVM unit tests can exercise Stage 4 transitions directly.
     * Returns `true` if macro loop may continue, `false` if halted.
     */
    internal suspend fun resolveConfirmedAnomaly(
        initialFrame: MacroCapturedFrame,
        initialEval: AnomalyEvaluation
    ): Boolean {
        val profile = repository.activeProfile
        val aiSettings = repository.snapshot.value.aiSettings
        val cfg = profile.detection
        val minGuardMs = cfg.minScreenshotIntervalMs.coerceIn(1_000L, 10_000L)
        val settleMs = cfg.recoverySettleDelayMs.coerceIn(400L, 10_000L)
        val popupSignature = ImageHasher.computePopupSignature(initialFrame.raster)

        var workingFrame = initialFrame

        // 4.1 Self-learning local popup cache lookup first (0-cost)
        transition(HybridMacroState.RESOLVING_POPUP_CACHE, "Checking local popup cache (0원)...")
        val cacheMatch = PopupCacheMatcher.findMatch(
            signature = popupSignature,
            cache = profile.popupCache,
            maxAvgHamming = cfg.popupCacheMaxAvgHamming
        )
        if (cacheMatch != null) {
            val entry = cacheMatch.entry
            val (px, py) = CoordinateMapper.normalizedToPixel(
                entry.tapX.toDouble(),
                entry.tapY.toDouble(),
                workingFrame.bitmapWidth,
                workingFrame.bitmapHeight
            )
            if (aiSettings.dryRunMode) {
                val target = DryRunOverlayTarget(
                    normalizedX = entry.tapX,
                    normalizedY = entry.tapY,
                    pixelX = px,
                    pixelY = py,
                    label = "CACHE: ${entry.targetLabel}",
                    source = "cache",
                    timestampMs = clockMs()
                )
                _lastDryRunTarget.value = target
                bridge.showDryRunTarget(target)
                repository.appendLog(
                    MacroExecutionLog(
                        timestampMs = clockMs(),
                        state = HybridMacroState.RESOLVING_POPUP_CACHE,
                        message = "[DRY-RUN] Cache hit '${entry.targetLabel}' dist=${"%.1f".format(cacheMatch.averageHammingDistance)} norm=(${entry.tapX},${entry.tapY})",
                        anchorHammingSummary = initialEval.anchorSummary(),
                        luminanceDeltaPct = -initialEval.luminanceDropRatio * 100.0,
                        cacheHit = true
                    )
                )
                paused = true
                transition(HybridMacroState.PAUSED, "Dry-Run cache target displayed")
                return true
            }

            bridge.tapPixel(px, py)
            delayFn(settleMs)
            transition(HybridMacroState.VERIFYING_RECOVERY, "Verifying recovery after cache tap...")
            val verifyFrame = bridge.captureFrame(minGuardMs, includePreview = false).getOrNull()
            val recovered = verifyFrame != null && anomalyDetector.isRecoveredToNormal(verifyFrame.raster, repository.activeProfile)
            if (recovered) {
                val updatedCache = PopupCacheMatcher.recordHit(repository.activeProfile.popupCache, entry.id, clockMs())
                repository.updatePopupCacheList(updatedCache)
                repository.recordCacheHit()
                circuitBreaker.recordSuccess()
                repository.appendLog(
                    MacroExecutionLog(
                        timestampMs = clockMs(),
                        state = HybridMacroState.VERIFYING_RECOVERY,
                        message = "Popup dismissed via local cache (0원): '${entry.targetLabel}'",
                        anchorHammingSummary = initialEval.anchorSummary(),
                        luminanceDeltaPct = -initialEval.luminanceDropRatio * 100.0,
                        cacheHit = true,
                        recoverySucceeded = true
                    )
                )
                transition(HybridMacroState.RUNNING_MACRO, "Recovered via cache (0원)")
                return true
            } else {
                // Auto-invalidate stale cache entry before escalating to AI
                val (prunedCache, evicted) = PopupCacheMatcher.recordFailureAndEvict(
                    cache = repository.activeProfile.popupCache,
                    entryId = entry.id,
                    maxFailuresBeforeEvict = cfg.maxPopupCacheFailuresBeforeEvict
                )
                repository.updatePopupCacheList(prunedCache)
                repository.appendLog(
                    MacroExecutionLog(
                        timestampMs = clockMs(),
                        state = HybridMacroState.RESOLVING_POPUP_CACHE,
                        message = "Cache tap '${entry.targetLabel}' did not recover (evicted=$evicted); escalating to Qwen3.7 Flash",
                        anchorHammingSummary = initialEval.anchorSummary(),
                        luminanceDeltaPct = -initialEval.luminanceDropRatio * 100.0,
                        cacheHit = true,
                        recoverySucceeded = false
                    )
                )
                if (verifyFrame != null) {
                    workingFrame = verifyFrame
                }
            }
        }

        // 4.2 Stateless single-turn AI popup resolution:
        // Attempt 1 = non-thinking, Attempt 2+ = thinking, optional final 1-time fallback model
        data class AiAttemptPlan(val enableThinking: Boolean, val overrideModelId: String?)

        val primaryRetries = cfg.maxAiRetryAttempts.coerceIn(1, 3)
        val attemptPlans = buildList {
            for (attemptIdx in 0 until primaryRetries) {
                add(AiAttemptPlan(enableThinking = attemptIdx > 0, overrideModelId = null))
            }
            if (aiSettings.fallbackEnabled && aiSettings.fallbackModel.isNotBlank()) {
                add(AiAttemptPlan(enableThinking = false, overrideModelId = aiSettings.fallbackModel.trim()))
            }
        }

        for ((index, plan) in attemptPlans.withIndex()) {
            val attemptLabel = when {
                plan.overrideModelId != null -> "Fallback (${plan.overrideModelId})"
                plan.enableThinking -> "Qwen3.7 Flash retry #${index + 1} (thinking)"
                else -> "Qwen3.7 Flash #${index + 1} (non-thinking)"
            }
            transition(HybridMacroState.RESOLVING_POPUP_AI, "Calling $attemptLabel...")

            val requiredEndpoint = if (plan.overrideModelId != null) MacroAiEndpoint.OPENROUTER else aiSettings.endpoint
            val apiKey = apiKeyProvider(requiredEndpoint)?.trim().orEmpty()
            if (apiKey.isEmpty()) {
                repository.appendLog(
                    MacroExecutionLog(
                        timestampMs = clockMs(),
                        state = HybridMacroState.RESOLVING_POPUP_AI,
                        message = "Missing API key for ${requiredEndpoint.label}; cannot invoke AI",
                        recoverySucceeded = false
                    )
                )
                break
            }

            if (!workingFrame.hasAiImage) {
                val aiFrame = bridge.captureFrame(
                    minIntervalMs = minGuardMs,
                    includePreview = false,
                    includeAiImage = true
                ).getOrNull()
                if (aiFrame != null) {
                    workingFrame = aiFrame
                } else {
                    repository.appendLog(
                        MacroExecutionLog(
                            timestampMs = clockMs(),
                            state = HybridMacroState.RESOLVING_POPUP_AI,
                            message = "$attemptLabel skipped: failed to capture AI image frame",
                            thinkingEnabled = plan.enableThinking,
                            recoverySucceeded = false
                        )
                    )
                    continue
                }
            }

            val encoded = workingFrame.encodeForAi(aiSettings)
            val callResult = aiSolver.resolvePopupSingleTurn(
                image = encoded,
                settings = aiSettings,
                apiKey = apiKey,
                enableThinking = plan.enableThinking,
                overrideModelId = plan.overrideModelId
            )

            val outcome = callResult.getOrNull()
            if (outcome == null) {
                val err = SecretRedactor.redact(callResult.exceptionOrNull()?.message ?: "API error")
                repository.appendLog(
                    MacroExecutionLog(
                        timestampMs = clockMs(),
                        state = HybridMacroState.RESOLVING_POPUP_AI,
                        message = "$attemptLabel failed: $err",
                        thinkingEnabled = plan.enableThinking,
                        recoverySucceeded = false
                    )
                )
                continue
            }

            // Record token usage & cost for every API response
            repository.recordAiUsage(outcome.usage, outcome.costUsd)

            when (val parsed = outcome.parseResult) {
                is PopupParseResult.Invalid -> {
                    repository.appendLog(
                        MacroExecutionLog(
                            timestampMs = clockMs(),
                            state = HybridMacroState.RESOLVING_POPUP_AI,
                            message = "$attemptLabel rejected response: ${parsed.error}",
                            anchorHammingSummary = initialEval.anchorSummary(),
                            luminanceDeltaPct = -initialEval.luminanceDropRatio * 100.0,
                            modelUsed = outcome.modelUsed,
                            thinkingEnabled = outcome.thinkingEnabled,
                            latencyMs = outcome.latencyMs,
                            usage = outcome.usage,
                            rawOrParsedJson = parsed.rawText.take(300),
                            recoverySucceeded = false
                        )
                    )
                }

                is PopupParseResult.Valid -> {
                    val decision = parsed.decision
                    if (decision.action == PopupAction.ABORT) {
                        val guardTag = if (decision.forcedAbortByLocalGuard) "[LOCAL GUARD] " else ""
                        repository.appendLog(
                            MacroExecutionLog(
                                timestampMs = clockMs(),
                                state = HybridMacroState.HALTED_CIRCUIT_BREAKER,
                                message = "${guardTag}ABORT: ${decision.reason} (${decision.targetLabel})",
                                anchorHammingSummary = initialEval.anchorSummary(),
                                luminanceDeltaPct = -initialEval.luminanceDropRatio * 100.0,
                                modelUsed = outcome.modelUsed,
                                thinkingEnabled = outcome.thinkingEnabled,
                                latencyMs = outcome.latencyMs,
                                usage = outcome.usage,
                                rawOrParsedJson = decision.extractedJson,
                                recoverySucceeded = false
                            )
                        )
                        haltSafely(
                            title = "안전 ABORT 감지 — 매크로 중지",
                            reason = "${guardTag}${decision.reason} (${decision.targetLabel})"
                        )
                        return false
                    }

                    val (px, py) = CoordinateMapper.normalizedToPixel(
                        decision.x.toDouble(),
                        decision.y.toDouble(),
                        workingFrame.bitmapWidth,
                        workingFrame.bitmapHeight
                    )

                    if (aiSettings.dryRunMode) {
                        val target = DryRunOverlayTarget(
                            normalizedX = decision.x,
                            normalizedY = decision.y,
                            pixelX = px,
                            pixelY = py,
                            label = "AI: ${decision.targetLabel}",
                            source = "ai",
                            confidence = decision.confidence,
                            timestampMs = clockMs()
                        )
                        _lastDryRunTarget.value = target
                        bridge.showDryRunTarget(target)
                        repository.appendLog(
                            MacroExecutionLog(
                                timestampMs = clockMs(),
                                state = HybridMacroState.RESOLVING_POPUP_AI,
                                message = "[DRY-RUN] AI suggested tap '${decision.targetLabel}' norm=(${decision.x},${decision.y}) px=($px,$py)",
                                anchorHammingSummary = initialEval.anchorSummary(),
                                luminanceDeltaPct = -initialEval.luminanceDropRatio * 100.0,
                                modelUsed = outcome.modelUsed,
                                thinkingEnabled = outcome.thinkingEnabled,
                                latencyMs = outcome.latencyMs,
                                usage = outcome.usage,
                                rawOrParsedJson = decision.extractedJson
                            )
                        )
                        paused = true
                        transition(HybridMacroState.PAUSED, "Dry-Run AI target: ${decision.targetLabel}")
                        return true
                    }

                    bridge.tapPixel(px, py)
                    delayFn(settleMs)
                    transition(HybridMacroState.VERIFYING_RECOVERY, "Verifying Anchor recovery after AI tap...")
                    val postFrame = bridge.captureFrame(minGuardMs, includePreview = false).getOrNull()
                    val recovered = postFrame != null && anomalyDetector.isRecoveredToNormal(postFrame.raster, repository.activeProfile)

                    repository.appendLog(
                        MacroExecutionLog(
                            timestampMs = clockMs(),
                            state = HybridMacroState.VERIFYING_RECOVERY,
                            message = if (recovered) {
                                "Recovered via $attemptLabel: tapped '${decision.targetLabel}' (${decision.x},${decision.y})"
                            } else {
                                "Tap '${decision.targetLabel}' (${decision.x},${decision.y}) did not recover normal screen"
                            },
                            anchorHammingSummary = initialEval.anchorSummary(),
                            luminanceDeltaPct = -initialEval.luminanceDropRatio * 100.0,
                            modelUsed = outcome.modelUsed,
                            thinkingEnabled = outcome.thinkingEnabled,
                            latencyMs = outcome.latencyMs,
                            usage = outcome.usage,
                            rawOrParsedJson = decision.extractedJson,
                            recoverySucceeded = recovered
                        )
                    )

                    if (recovered) {
                        // Self-learn into local popup cache ONLY when safe & cacheable
                        if (decision.isCacheable) {
                            val updatedCache = PopupCacheMatcher.upsertLearnedEntry(
                                cache = repository.activeProfile.popupCache,
                                signature = popupSignature,
                                tapX = decision.x,
                                tapY = decision.y,
                                targetLabel = decision.targetLabel,
                                maxAvgHamming = cfg.popupCacheMaxAvgHamming,
                                nowMs = clockMs()
                            )
                            repository.updatePopupCacheList(updatedCache)
                        }
                        circuitBreaker.recordSuccess()
                        transition(HybridMacroState.RUNNING_MACRO, "Recovered & cached popup")
                        return true
                    } else if (postFrame != null) {
                        workingFrame = postFrame
                    }
                }
            }
        }

        // All AI attempts failed -> record consecutive failure in 10-minute Circuit Breaker
        val tripped = circuitBreaker.recordFailure(clockMs())
        val failCount = circuitBreaker.recentFailureCount(clockMs())
        if (tripped) {
            haltSafely(
                title = "서킷 브레이커 발동 — 매크로 중단",
                reason = "최근 10분 이내에 팝업 해결이 ${failCount}회 연속 실패하여 자동화를 즉시 중단했습니다."
            )
            return false
        }
        repository.appendLog(
            MacroExecutionLog(
                timestampMs = clockMs(),
                state = HybridMacroState.DETECTING_ANOMALY,
                message = "Popup resolution attempt failed ($failCount/${circuitBreaker.maxConsecutiveFailures} in 10m window)",
                recoverySucceeded = false
            )
        )
        return true
    }

    private fun haltSafely(title: String, reason: String) {
        paused = false
        stopRequested = true
        val current = loopJob
        loopJob = null
        transition(HybridMacroState.HALTED_CIRCUIT_BREAKER, reason)
        repository.appendLog(
            MacroExecutionLog(
                timestampMs = clockMs(),
                state = HybridMacroState.HALTED_CIRCUIT_BREAKER,
                message = "$title: $reason",
                recoverySucceeded = false
            )
        )
        bridge.sendAlertNotification(title, reason)
        current?.cancel()
    }

    private fun transition(next: HybridMacroState, detail: String) {
        _state.value = next
        _statusDetail.value = detail
        bridge.onMacroStateChanged(next, detail, repository.snapshot.value.aiSettings.dryRunMode)
    }

    companion object {
        const val MAX_CONSECUTIVE_CAPTURE_ERRORS = 5
    }
}
