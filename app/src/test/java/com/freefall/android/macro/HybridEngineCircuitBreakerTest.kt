package com.freefall.android.macro

import com.freefall.android.macro.ai.PopupAiCallOutcome
import com.freefall.android.macro.ai.PopupAiSolver
import com.freefall.android.macro.ai.PopupResponseParser
import com.freefall.android.macro.data.MacroRepository
import com.freefall.android.macro.engine.CircuitBreaker
import com.freefall.android.macro.engine.HybridMacroEngine
import com.freefall.android.macro.engine.MacroCapturedFrame
import com.freefall.android.macro.engine.MacroDeviceBridge
import com.freefall.android.macro.model.DetectionConfig
import com.freefall.android.macro.model.DryRunOverlayTarget
import com.freefall.android.macro.model.HybridMacroState
import com.freefall.android.macro.model.MacroAiSettings
import com.freefall.android.macro.model.MacroTapStep
import com.freefall.android.macro.model.TokenUsage
import com.freefall.android.macro.vision.EncodedMacroImage
import com.freefall.android.macro.vision.ImageHasher
import com.freefall.android.macro.vision.LumaRaster
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class HybridEngineCircuitBreakerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeRaster(seed: Int, baseLuma: Int): LumaRaster {
        val w = 180
        val h = 320
        val data = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val pattern = if (seed == 0) {
                    baseLuma - 40 + ((x * 80) / w) + if ((y / 20) % 2 == 0) 20 else -20
                } else {
                    baseLuma + 40 - ((x * 80) / w) + if ((x / 16) % 2 == 0) 30 else -30
                }
                data[y * w + x] = pattern.coerceIn(0, 255).toByte()
            }
        }
        return LumaRaster(w, h, data)
    }

    private fun makeFrame(raster: LumaRaster, nowMs: Long = 10_000L): MacroCapturedFrame =
        MacroCapturedFrame(
            raster = raster,
            bitmapWidth = 1080,
            bitmapHeight = 2400,
            capturedAtMs = nowMs,
            hasAiImage = true,
            encodeForAi = { EncodedMacroImage("FAKE_B64", "image/jpeg", 540, 960, 128) }
        )

    private class FakeBridge(
        private val frameQueue: ArrayDeque<MacroCapturedFrame>
    ) : MacroDeviceBridge {
        val taps = mutableListOf<Pair<Int, Int>>()
        val dryRunTargets = mutableListOf<DryRunOverlayTarget>()
        val alerts = mutableListOf<Pair<String, String>>()
        val stateTransitions = mutableListOf<HybridMacroState>()
        var accessibilityReady: Boolean = true

        override suspend fun captureFrame(
            minIntervalMs: Long,
            includePreview: Boolean,
            includeAiImage: Boolean
        ): Result<MacroCapturedFrame> {
            val next = frameQueue.removeFirstOrNull()
                ?: return Result.failure(IllegalStateException("No frame queued"))
            return Result.success(next)
        }

        override suspend fun tapPixel(x: Int, y: Int): Boolean {
            taps.add(x to y)
            return true
        }

        override fun isAccessibilityReady(): Boolean = accessibilityReady

        override fun showDryRunTarget(target: DryRunOverlayTarget) {
            dryRunTargets.add(target)
        }

        override fun clearDryRunTargets() {}

        override fun sendAlertNotification(title: String, message: String) {
            alerts.add(title to message)
        }

        override fun onMacroStateChanged(state: HybridMacroState, detail: String, dryRun: Boolean) {
            stateTransitions.add(state)
        }
    }

    private class FakeAiSolver(
        private val scriptedJsonResponses: ArrayDeque<String>
    ) : PopupAiSolver {
        val thinkingFlagsSeen = mutableListOf<Boolean>()
        val overrideModelsSeen = mutableListOf<String?>()

        override suspend fun resolvePopupSingleTurn(
            image: EncodedMacroImage,
            settings: MacroAiSettings,
            apiKey: String,
            enableThinking: Boolean,
            overrideModelId: String?
        ): Result<PopupAiCallOutcome> {
            thinkingFlagsSeen.add(enableThinking)
            overrideModelsSeen.add(overrideModelId)
            val raw = scriptedJsonResponses.removeFirstOrNull()
                ?: return Result.failure(IllegalStateException("No AI response queued"))
            return Result.success(
                PopupAiCallOutcome(
                    parseResult = PopupResponseParser.parsePopupDecision(raw),
                    modelUsed = overrideModelId ?: settings.openRouterModel,
                    thinkingEnabled = enableThinking,
                    usage = TokenUsage(promptTokens = 1200, cachedTokens = 400, completionTokens = 40),
                    costUsd = 0.000031,
                    latencyMs = 210L,
                    rawContent = raw
                )
            )
        }

        override suspend fun learnMacroSequence(
            images: List<EncodedMacroImage>,
            settings: MacroAiSettings,
            apiKey: String,
            userHint: String
        ): Result<Pair<List<MacroTapStep>, TokenUsage>> {
            return Result.success(emptyList<MacroTapStep>() to TokenUsage())
        }
    }

    @Test
    fun circuitBreaker_tripsOnThreeConsecutiveFailuresIn10MinAndRespectsWindowAndReset() {
        val cb = CircuitBreaker(maxConsecutiveFailures = 3, windowMs = 600_000L)

        // 2 failures -> not tripped; success resets streak
        assertFalse(cb.recordFailure(nowMs = 1_000L))
        assertFalse(cb.recordFailure(nowMs = 2_000L))
        cb.recordSuccess()
        assertEquals(0, cb.recentFailureCount(nowMs = 3_000L))

        // Failure 1 at t=0, failure 2 at t=540s, failure 3 at t=601s -> t=0 expired (> 600s), so only 2 in window
        assertFalse(cb.recordFailure(nowMs = 0L))
        assertFalse(cb.recordFailure(nowMs = 540_000L))
        assertFalse(cb.recordFailure(nowMs = 601_000L))
        assertEquals(2, cb.recentFailureCount(nowMs = 601_000L))

        // Failure 4 at t=605s -> 3 consecutive failures within last 10 min -> TRIPPED!
        assertTrue(cb.recordFailure(nowMs = 605_000L))
        assertTrue(cb.isTripped(nowMs = 605_000L))
    }

    @Test
    fun hybridRetry_nonThinkingFailsRecoveryThenThinkingSucceedsAndLearnsCache() = runTest {
        val repo = MacroRepository(File(tempFolder.root, "macro_retry.json"))
        val normalRaster = makeRaster(seed = 0, baseLuma = 180)
        val popupRaster = makeRaster(seed = 1, baseLuma = 95)

        val anchor = ImageHasher.buildAnchorFromRaster(normalRaster, "TopBar", 40, 20, 960, 140)
        repo.setAnchors(listOf(anchor), baselineLuminance = ImageHasher.averageLuminance(normalRaster))
        repo.updateDetection {
            it.copy(maxAiRetryAttempts = 2, anomalyDebounceCount = 1)
        }

        // After 1st AI tap (non-thinking), screen is STILL popup; after 2nd AI tap (thinking), screen RECOVERS!
        val bridge = FakeBridge(
            ArrayDeque(
                listOf(
                    makeFrame(popupRaster, nowMs = 12_000L),
                    makeFrame(normalRaster, nowMs = 14_000L)
                )
            )
        )
        val solver = FakeAiSolver(
            ArrayDeque(
                listOf(
                    """{"action":"tap","x":120,"y":120,"target_label":"wrong icon","reason":"guess","confidence":0.6}""",
                    """{"action":"tap","x":885,"y":142,"target_label":"top-right white X","reason":"modal close","confidence":0.95}"""
                )
            )
        )

        val engine = HybridMacroEngine(
            scope = this,
            repository = repo,
            bridge = bridge,
            aiSolver = solver,
            apiKeyProvider = { "test-key" },
            workerDispatcher = UnconfinedTestDispatcher(testScheduler),
            delayFn = {}
        )

        val eval = engine.anomalyDetector.evaluate(popupRaster, repo.activeProfile, nowMs = 10_000L)
        assertTrue(eval.confirmedAnomaly)

        val keepRunning = engine.resolveConfirmedAnomaly(makeFrame(popupRaster, nowMs = 10_000L), eval)
        assertTrue(keepRunning)
        assertEquals(HybridMacroState.RUNNING_MACRO, engine.state.value)

        // Verify exact Non-Thinking -> Thinking sequence!
        assertEquals(listOf(false, true), solver.thinkingFlagsSeen)
        assertEquals(2, bridge.taps.size)

        // Verify popup was self-learned into local cache for 0-cost future hits!
        assertEquals(1, repo.activeProfile.popupCache.size)
        assertEquals(885, repo.activeProfile.popupCache.first().tapX)
        assertEquals(142, repo.activeProfile.popupCache.first().tapY)

        // Verify 2nd occurrence resolves at 0-cost via local cache WITHOUT calling AI!
        val bridge2 = FakeBridge(ArrayDeque(listOf(makeFrame(normalRaster, nowMs = 22_000L))))
        val solver2 = FakeAiSolver(ArrayDeque()) // empty -> would fail if AI were called!
        val engine2 = HybridMacroEngine(
            scope = this,
            repository = repo,
            bridge = bridge2,
            aiSolver = solver2,
            apiKeyProvider = { "test-key" },
            workerDispatcher = UnconfinedTestDispatcher(testScheduler),
            delayFn = {}
        )
        val eval2 = engine2.anomalyDetector.evaluate(popupRaster, repo.activeProfile, nowMs = 20_000L)
        assertTrue(engine2.resolveConfirmedAnomaly(makeFrame(popupRaster, nowMs = 20_000L), eval2))
        assertTrue("AI must NOT be called on popup cache hit", solver2.thinkingFlagsSeen.isEmpty())
        assertEquals(1L, repo.snapshot.value.usage.today.cacheHits)
    }

    @Test
    fun staleCacheFailureEvictsEntryAndThreeConsecutiveFailuresTripCircuitBreaker() = runTest {
        val repo = MacroRepository(File(tempFolder.root, "macro_cb.json"))
        val normalRaster = makeRaster(seed = 0, baseLuma = 180)
        val popupRaster = makeRaster(seed = 1, baseLuma = 95)
        val anchor = ImageHasher.buildAnchorFromRaster(normalRaster, "TopBar", 40, 20, 960, 140)
        repo.setAnchors(listOf(anchor), baselineLuminance = ImageHasher.averageLuminance(normalRaster))
        repo.updateDetection { it.copy(maxAiRetryAttempts = 1, anomalyDebounceCount = 1) }

        // Seed stale cache entry that will fail recovery
        val sig = ImageHasher.computePopupSignature(popupRaster)
        repo.updatePopupCacheList(
            com.freefall.android.macro.vision.PopupCacheMatcher.upsertLearnedEntry(
                emptyList(), sig, tapX = 50, tapY = 50, targetLabel = "stale button"
            )
        )

        // All captures stay stuck on popupRaster so cache & AI both fail recovery across 3 consecutive episodes
        val stuckFrames = ArrayDeque<MacroCapturedFrame>()
        repeat(10) { idx -> stuckFrames.add(makeFrame(popupRaster, nowMs = 10_000L + idx * 5_000L)) }
        val bridge = FakeBridge(stuckFrames)

        val responses = ArrayDeque<String>()
        repeat(3) {
            responses.add("""{"action":"tap","x":500,"y":500,"target_label":"close","reason":"try","confidence":0.7}""")
        }
        val solver = FakeAiSolver(responses)

        var virtualTime = 10_000L
        val engine = HybridMacroEngine(
            scope = this,
            repository = repo,
            bridge = bridge,
            aiSolver = solver,
            apiKeyProvider = { "test-key" },
            workerDispatcher = UnconfinedTestDispatcher(testScheduler),
            clockMs = { virtualTime },
            delayFn = { virtualTime += 1_000L }
        )

        val eval = engine.anomalyDetector.evaluate(popupRaster, repo.activeProfile, nowMs = virtualTime)
        // Episode 1: stale cache fails -> EVICTED -> AI attempt fails -> failure 1/3
        assertTrue(engine.resolveConfirmedAnomaly(makeFrame(popupRaster, virtualTime), eval))
        assertTrue("Stale cache entry must be evicted after recovery failure", repo.activeProfile.popupCache.isEmpty())
        assertEquals(1, engine.circuitBreaker.recentFailureCount(virtualTime))

        // Episode 2: failure 2/3
        virtualTime += 30_000L
        assertTrue(engine.resolveConfirmedAnomaly(makeFrame(popupRaster, virtualTime), eval))
        assertEquals(2, engine.circuitBreaker.recentFailureCount(virtualTime))

        // Episode 3 (within 10 min): failure 3/3 -> CIRCUIT BREAKER TRIPS!
        virtualTime += 30_000L
        val keepRunning = engine.resolveConfirmedAnomaly(makeFrame(popupRaster, virtualTime), eval)
        assertFalse(keepRunning)
        assertEquals(HybridMacroState.HALTED_CIRCUIT_BREAKER, engine.state.value)
        assertTrue("High-priority alert notification must be sent", bridge.alerts.isNotEmpty())
    }

    @Test
    fun abortResponseAndDryRunMode_enforceSafetyAndZeroRealTaps() = runTest {
        val repo = MacroRepository(File(tempFolder.root, "macro_safety.json"))
        val normalRaster = makeRaster(seed = 0, baseLuma = 180)
        val popupRaster = makeRaster(seed = 1, baseLuma = 95)
        val anchor = ImageHasher.buildAnchorFromRaster(normalRaster, "TopBar", 40, 20, 960, 140)
        repo.setAnchors(listOf(anchor), baselineLuminance = ImageHasher.averageLuminance(normalRaster))
        repo.updateDetection { it.copy(anomalyDebounceCount = 1) }

        // 1. Dry-Run mode: AI returns tap, engine displays DryRunOverlayTarget & performs ZERO real taps!
        repo.updateAiSettings { it.copy(dryRunMode = true) }
        val dryBridge = FakeBridge(ArrayDeque())
        val drySolver = FakeAiSolver(
            ArrayDeque(
                listOf("""{"action":"tap","x":885,"y":142,"target_label":"X button","reason":"close","confidence":0.95}""")
            )
        )
        val dryEngine = HybridMacroEngine(
            scope = this,
            repository = repo,
            bridge = dryBridge,
            aiSolver = drySolver,
            apiKeyProvider = { "test-key" },
            workerDispatcher = UnconfinedTestDispatcher(testScheduler),
            delayFn = {}
        )
        val eval = dryEngine.anomalyDetector.evaluate(popupRaster, repo.activeProfile, nowMs = 1_000L)
        assertTrue(dryEngine.resolveConfirmedAnomaly(makeFrame(popupRaster), eval))
        assertTrue("Dry-Run must NEVER dispatch real taps", dryBridge.taps.isEmpty())
        assertEquals(1, dryBridge.dryRunTargets.size)
        assertEquals(885, dryBridge.dryRunTargets.first().normalizedX)
        assertEquals(HybridMacroState.PAUSED, dryEngine.state.value)

        // 2. Payment/Delete ABORT: immediately halts, alerts user, never caches, never taps!
        repo.updateAiSettings { it.copy(dryRunMode = false) }
        val abortBridge = FakeBridge(ArrayDeque())
        val abortSolver = FakeAiSolver(
            ArrayDeque(
                listOf("""{"action":"tap","x":500,"y":600,"target_label":"유료 결제 확인","reason":"buy gems","confidence":0.9}""")
            )
        )
        val abortEngine = HybridMacroEngine(
            scope = this,
            repository = repo,
            bridge = abortBridge,
            aiSolver = abortSolver,
            apiKeyProvider = { "test-key" },
            workerDispatcher = UnconfinedTestDispatcher(testScheduler),
            delayFn = {}
        )
        val keepGoing = abortEngine.resolveConfirmedAnomaly(makeFrame(popupRaster), eval)
        assertFalse(keepGoing)
        assertTrue(abortBridge.taps.isEmpty())
        assertTrue(repo.activeProfile.popupCache.isEmpty())
        assertEquals(HybridMacroState.HALTED_CIRCUIT_BREAKER, abortEngine.state.value)
        assertTrue(abortBridge.alerts.isNotEmpty())
    }

    @Test
    fun offlineLocalMacroLoop_playsRepeatingStepsWithZeroAiCalls() = runTest {
        val repo = MacroRepository(File(tempFolder.root, "macro_offline.json"))
        val normalRaster = makeRaster(seed = 0, baseLuma = 180)
        val anchor = ImageHasher.buildAnchorFromRaster(normalRaster, "TopBar", 40, 20, 960, 140)
        repo.setAnchors(listOf(anchor), baselineLuminance = ImageHasher.averageLuminance(normalRaster))
        repo.replaceSteps(
            listOf(
                MacroTapStep(label = "Upgrade", x = 500, y = 800, delayMs = 500L),
                MacroTapStep(label = "Claim", x = 200, y = 800, delayMs = 500L)
            )
        )
        repo.updateDetection {
            it.copy(
                captureIntervalMs = 3_000L,
                minScreenshotIntervalMs = 1_500L,
                enableRandomJitter = false,
                freezeDurationMs = 600_000L
            )
        }

        val frames = ArrayDeque<MacroCapturedFrame>()
        repeat(6) { idx -> frames.add(makeFrame(normalRaster, nowMs = 1_000L + idx * 3_500L)) }
        val bridge = FakeBridge(frames)
        val solver = FakeAiSolver(ArrayDeque()) // No network / no AI responses!

        var virtualNow = 1_000L
        lateinit var engine: HybridMacroEngine
        engine = HybridMacroEngine(
            scope = this,
            repository = repo,
            bridge = bridge,
            aiSolver = solver,
            apiKeyProvider = { null }, // No API key (offline airplane mode)
            workerDispatcher = UnconfinedTestDispatcher(testScheduler),
            clockMs = { virtualNow },
            delayFn = { ms ->
                virtualNow += ms
                if (bridge.taps.size >= 3) {
                    engine.stopMacro("Test finished")
                }
            }
        )

        engine.startMacro()
        testScheduler.advanceUntilIdle()

        assertTrue("Offline local loop must dispatch repeating taps, got ${bridge.taps.size}", bridge.taps.size >= 3)
        assertTrue("Offline normal loop must make ZERO AI calls", solver.thinkingFlagsSeen.isEmpty())
        assertEquals(540 to 1919, bridge.taps[0])
        assertEquals(216 to 1919, bridge.taps[1])
        assertEquals(540 to 1919, bridge.taps[2])
    }

    @Test
    fun optionalFallbackModel_escalatesOnceAfterPrimaryRetriesFail() = runTest {
        val repo = MacroRepository(File(tempFolder.root, "macro_fallback.json"))
        val normalRaster = makeRaster(seed = 0, baseLuma = 180)
        val popupRaster = makeRaster(seed = 1, baseLuma = 95)
        val anchor = ImageHasher.buildAnchorFromRaster(normalRaster, "TopBar", 40, 20, 960, 140)
        repo.setAnchors(listOf(anchor), baselineLuminance = ImageHasher.averageLuminance(normalRaster))
        repo.updateDetection { it.copy(maxAiRetryAttempts = 2, anomalyDebounceCount = 1) }
        repo.updateAiSettings { it.copy(fallbackEnabled = true, fallbackModel = "openai/gpt-6-luna") }

        val bridge = FakeBridge(
            ArrayDeque(
                listOf(
                    makeFrame(popupRaster, nowMs = 11_000L), // after primary #1 (non-thinking)
                    makeFrame(popupRaster, nowMs = 13_000L), // after primary #2 (thinking)
                    makeFrame(normalRaster, nowMs = 15_000L) // after fallback -> recovered!
                )
            )
        )
        val solver = FakeAiSolver(
            ArrayDeque(
                listOf(
                    """{"action":"tap","x":100,"y":100,"target_label":"miss1","reason":"try1","confidence":0.5}""",
                    """{"action":"tap","x":200,"y":200,"target_label":"miss2","reason":"try2","confidence":0.6}""",
                    """{"action":"tap","x":885,"y":142,"target_label":"fallback X","reason":"modal close","confidence":0.97}"""
                )
            )
        )

        val engine = HybridMacroEngine(
            scope = this,
            repository = repo,
            bridge = bridge,
            aiSolver = solver,
            apiKeyProvider = { "test-key" },
            workerDispatcher = UnconfinedTestDispatcher(testScheduler),
            delayFn = {}
        )

        val eval = engine.anomalyDetector.evaluate(popupRaster, repo.activeProfile, nowMs = 10_000L)
        assertTrue(engine.resolveConfirmedAnomaly(makeFrame(popupRaster, nowMs = 10_000L), eval))
        assertEquals(listOf(false, true, false), solver.thinkingFlagsSeen)
        assertEquals(listOf(null, null, "openai/gpt-6-luna"), solver.overrideModelsSeen)
        assertEquals(HybridMacroState.RUNNING_MACRO, engine.state.value)
    }
}
