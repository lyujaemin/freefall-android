package com.freefall.android.core.brain

import com.freefall.android.core.commands.Command
import com.freefall.android.core.commands.CommandGrammar
import com.freefall.android.core.commands.InstantCommandMatcher
import com.freefall.android.core.commands.LastScroll
import com.freefall.android.core.commands.LineParser
import com.freefall.android.core.commands.ParseResult
import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.elements.UiElement
import com.freefall.android.core.model.ActionClock
import com.freefall.android.core.model.AppNoteEntry
import com.freefall.android.core.model.BuddyState
import com.freefall.android.core.model.InputMode
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.model.ScreenFrame
import com.freefall.android.core.model.StepRecord
import com.freefall.android.core.model.StepStatus
import com.freefall.android.core.model.TaskRecord
import com.freefall.android.core.model.TaskStatus
import com.freefall.android.core.providers.LlmProvider
import com.freefall.android.core.safety.SafetyGate
import com.freefall.android.core.safety.VerdictKind
import com.freefall.android.core.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Overlay drawing instruction rendered by FreefallOverlayService.
 */
data class OverlayDrawing(
    val id: String = UUID.randomUUID().toString().take(8),
    val shape: String,
    val x: Int = 0,
    val y: Int = 0,
    val w: Int = 0,
    val h: Int = 0,
    val r: Int = 0,
    val x1: Int = 0,
    val y1: Int = 0,
    val x2: Int = 0,
    val y2: Int = 0,
    val stepNumber: Int = 0,
    val label: String = "",
    val text: String = "",
    val colorName: String = "orange",
    val strokeWidth: Int = 4,
    val keep: Boolean = false,
    val points: List<Pair<Int, Int>> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = System.currentTimeMillis() + 6_000L
)

data class PendingConfirmation(
    val id: String,
    val commandSummary: String,
    val reason: String,
    val alwaysAsk: Boolean,
    val timeoutSec: Int = 30,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class ExecutionOutcome(
    val ok: Boolean,
    val detail: String = "",
    val staleTarget: Boolean = false,
    val dispatchMs: Long = 0L
)

/**
 * Bridge between the pure-Kotlin Freefall Brain and Android platform services
 * (AccessibilityService, ScreenCaptureManager, OverlayService, TTS).
 */
interface AndroidDeviceBridge {
    suspend fun captureScreen(privatePackage: String?): ScreenFrame?
    suspend fun readElementTable(frameSeq: Int, width: Int, height: Int, privatePackage: String?): ElementTable?
    suspend fun executeCommand(command: Command, mode: InputMode, privatePackage: String?): ExecutionOutcome
    fun flyCompanionTo(x: Int, y: Int, label: String, state: BuddyState)
    fun updateCompanionState(state: BuddyState, label: String)
    fun showSayBubble(text: String, speakIfEnabled: Boolean)
    fun showAnswerCard(markdown: String, isStreaming: Boolean)
    fun addDrawing(drawing: OverlayDrawing)
    fun eraseDrawing(id: String)
    fun clearDrawings()
    suspend fun requestConfirmation(confirmation: PendingConfirmation): Boolean
}

data class BrainRuntimeSettings(
    val mode: InputMode,
    val confirmationsEnabled: Boolean,
    val perStepVerifyEnabled: Boolean,
    val privateModePackage: String?,
    val sttLanguage: String,
    val providerType: ProviderType,
    val appNotes: List<AppNoteEntry>,
    val userMemory: String?
)

/**
 * Core Freefall v0.4.0 On-Device Brain Engine.
 *
 * Features:
 * - Task queuing while another task runs (v0.4.0) + multi-line / numbered / Markdown checklist splitting
 * - Instant command zero-model fast path (~1 ms)
 * - Streaming line-by-line command execution overlapping LLM generation
 * - Four-stage SafetyGate + always-visible Confirmation Pill (fail-closed)
 * - Per-step readback verification, done verification, and repeat/stuck guard
 * - Six-clock timing telemetry and scrubbed history logging
 * - Immediate cancellation (`stopAll()`) that never reports `DONE`
 */
class FreefallBrainEngine(
    private val scope: CoroutineScope,
    private val bridge: AndroidDeviceBridge,
    private val safetyGateProvider: () -> SafetyGate,
    private val llmProviderFactory: () -> LlmProvider,
    private val settingsProvider: () -> BrainRuntimeSettings,
    private val onTaskFinished: (TaskRecord) -> Unit
) {
    companion object {
        const val MAX_TURNS_PER_TASK = 18
        private val NUMBERED_ITEM_RE = Regex("""^\s*(?:\d+[.)]|[①-⑳])\s+(.+)$""")
        private val CHECKBOX_OPEN_RE = Regex("""^\s*[-*]\s*\[\s*\]\s+(.+)$""")
        private val CHECKBOX_DONE_RE = Regex("""^\s*[-*]\s*\[[xX]\]\s+(.+)$""")
    }

    private val _buddyState = MutableStateFlow(BuddyState.IDLE)
    val buddyState: StateFlow<BuddyState> = _buddyState.asStateFlow()

    private val _statusLabel = MutableStateFlow("")
    val statusLabel: StateFlow<String> = _statusLabel.asStateFlow()

    private val _activeTask = MutableStateFlow<TaskRecord?>(null)
    val activeTask: StateFlow<TaskRecord?> = _activeTask.asStateFlow()

    private val _queuedTasks = MutableStateFlow<List<TaskRecord>>(emptyList())
    val queuedTasks: StateFlow<List<TaskRecord>> = _queuedTasks.asStateFlow()

    private val _answerText = MutableStateFlow<String?>(null)
    val answerText: StateFlow<String?> = _answerText.asStateFlow()

    private val _noticeBanner = MutableStateFlow<String?>(null)
    val noticeBanner: StateFlow<String?> = _noticeBanner.asStateFlow()

    private val queue = ConcurrentLinkedQueue<TaskRecord>()
    private var runnerJob: Job? = null
    private var lastScroll: LastScroll? = null
    private var offlineFallbackNotified = false
    private val verifier = StepVerifier()

    @Volatile
    private var stopRequested = false

    /**
     * Split multi-line numbered lists (including Korean/Chinese/Japanese task lists) and
     * Markdown checklists (running only unchecked items, matching v0.4.0 #3058/#3234).
     */
    fun splitTasks(rawInput: String): List<String> {
        val lines = rawInput.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size <= 1) return lines

        val hasCheckboxes = lines.any { CHECKBOX_OPEN_RE.matches(it) || CHECKBOX_DONE_RE.matches(it) }
        if (hasCheckboxes) {
            return lines.mapNotNull { CHECKBOX_OPEN_RE.matchEntire(it)?.groupValues?.get(1)?.trim() }
        }

        val numbered = lines.mapNotNull { NUMBERED_ITEM_RE.matchEntire(it)?.groupValues?.get(1)?.trim() }
        if (numbered.size >= 2) {
            return numbered
        }

        return listOf(rawInput.trim())
    }

    /**
     * Submit a spoken or typed request. If a task is already running, queues it
     * automatically after the current task (v0.4.0 behavior), unless it is a Stop command.
     */
    fun submitRequest(rawText: String) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return

        // Immediate voice/text stop check
        val instant = InstantCommandMatcher.match(trimmed, lastScroll = lastScroll)
        if (instant?.kind == "stop") {
            stopAll("Stopped by user")
            return
        }

        val settings = settingsProvider()
        val providerSpec = "${settings.providerType.id}"
        val items = splitTasks(trimmed)
        for (item in items) {
            val task = TaskRecord(
                id = UUID.randomUUID().toString().take(8),
                title = SecretRedactor.redact(item),
                mode = settings.mode.wireValue,
                providerSpec = providerSpec,
                status = TaskStatus.QUEUED
            )
            queue.add(task)
        }
        publishQueueSnapshot()

        if (runnerJob == null || runnerJob?.isActive != true) {
            stopRequested = false
            runnerJob = scope.launch { drainQueue() }
        }
    }

    /**
     * Immediate emergency stop (Volume Down x2, Esc x2, or Stop pill).
     * Cancels active model streaming and pending confirmations; never marks a stopped run as DONE.
     */
    fun stopAll(reason: String = "Stopped") {
        stopRequested = true
        queue.clear()
        publishQueueSnapshot()
        runnerJob?.cancel(CancellationException(reason))
        runnerJob = null

        _activeTask.value?.let { current ->
            if (current.status == TaskStatus.RUNNING || current.status == TaskStatus.QUEUED) {
                val stopped = current.copy(
                    status = TaskStatus.STOPPED,
                    summary = reason,
                    finishedAtMs = System.currentTimeMillis()
                )
                _activeTask.value = stopped
                onTaskFinished(stopped)
            }
        }
        setBuddy(BuddyState.PAUSED, reason)
        scope.launch {
            delay(1_500)
            if (_buddyState.value == BuddyState.PAUSED) {
                setBuddy(BuddyState.IDLE, "")
            }
        }
    }

    fun clearAnswerCard() {
        _answerText.value = null
    }

    fun dismissNotice() {
        _noticeBanner.value = null
    }

    private suspend fun drainQueue() {
        while (!stopRequested) {
            val next = queue.poll() ?: break
            publishQueueSnapshot()
            runSingleTask(next)
        }
        if (!stopRequested && _buddyState.value != BuddyState.ERROR && _buddyState.value != BuddyState.DONE) {
            setBuddy(BuddyState.IDLE, "")
        }
    }

    private suspend fun runSingleTask(initialTask: TaskRecord) {
        val settings = settingsProvider()
        val provider = llmProviderFactory()
        val safetyGate = safetyGateProvider()

        // v0.4.0 policy: Demo model runs in Dry-run and Guide only; refused in Background and Drive.
        if (settings.providerType == ProviderType.DEMO &&
            settings.mode in setOf(InputMode.BACKGROUND, InputMode.DRIVE)
        ) {
            val refused = initialTask.copy(
                status = TaskStatus.FAILED,
                summary = "Demo model only runs in Dry-run or Guide mode. Switch mode or configure a real model in Settings.",
                finishedAtMs = System.currentTimeMillis()
            )
            _activeTask.value = refused
            onTaskFinished(refused)
            setBuddy(BuddyState.ERROR, "Demo: Dry-run/Guide only")
            bridge.showSayBubble(refused.summary!!, speakIfEnabled = false)
            return
        }

        var task = initialTask.copy(
            status = TaskStatus.RUNNING,
            providerSpec = provider.spec,
            mode = settings.mode.wireValue,
            startedAtMs = System.currentTimeMillis()
        )
        _activeTask.value = task
        verifier.reset()
        val recentHistory = mutableListOf<String>()
        var previousTable: ElementTable? = null
        var lastSwitchToggled: UiElement? = null
        var verifierFeedback: String? = null
        var frameSeq = 1

        try {
            // 1. Initial observation
            setBuddy(BuddyState.THINKING, "Observing screen")
            val obsStart = System.currentTimeMillis()
            var currentFrame = bridge.captureScreen(settings.privateModePackage)
            var currentTable = bridge.readElementTable(
                frameSeq = frameSeq++,
                width = currentFrame?.width ?: 1080,
                height = currentFrame?.height ?: 2400,
                privatePackage = settings.privateModePackage
            )
            val obsMs = System.currentTimeMillis() - obsStart
            verifier.onNewObservation()

            // 2. Instant command fast-path (~1 ms, ZERO model call!)
            val instant = InstantCommandMatcher.match(
                text = task.title,
                lastScroll = lastScroll,
                elements = currentTable
            )
            if (instant != null && instant.kind != "stop") {
                val cmds = InstantCommandMatcher.toCommands(
                    intent = instant,
                    frameWidth = currentFrame?.width ?: 1080,
                    frameHeight = currentFrame?.height ?: 2400,
                    elements = currentTable
                )
                if (cmds.isNotEmpty()) {
                    var allOk = true
                    var failMsg: String? = null
                    for (cmd in cmds) {
                        val stepRes = dispatchSingleCommand(
                            cmd = cmd,
                            taskTitle = task.title,
                            settings = settings,
                            safetyGate = safetyGate,
                            currentFrame = currentFrame,
                            currentTable = currentTable,
                            previousTable = previousTable,
                            obsMs = obsMs,
                            inferenceMs = 0L,
                            onStepRecorded = { rec ->
                                task = task.copy(steps = task.steps + rec)
                                _activeTask.value = task
                            }
                        )
                        if (!stepRes.ok) {
                            allOk = false
                            failMsg = stepRes.detail
                            break
                        }
                    }
                    val finalTask = task.copy(
                        status = if (allOk) TaskStatus.DONE else TaskStatus.FAILED,
                        summary = if (allOk) "Instant command executed (${cmds.first().raw})" else failMsg,
                        finishedAtMs = System.currentTimeMillis()
                    )
                    _activeTask.value = finalTask
                    onTaskFinished(finalTask)
                    setBuddy(if (allOk) BuddyState.DONE else BuddyState.ERROR, finalTask.summary ?: "")
                    return
                }
            }

            // 3. Planner turn loop
            for (turn in 1..MAX_TURNS_PER_TASK) {
                if (stopRequested) throw CancellationException("Stopped")

                if (turn > 1) {
                    setBuddy(BuddyState.THINKING, "Turn $turn")
                    previousTable = currentTable
                    currentFrame = bridge.captureScreen(settings.privateModePackage)
                    currentTable = bridge.readElementTable(
                        frameSeq = frameSeq++,
                        width = currentFrame?.width ?: 1080,
                        height = currentFrame?.height ?: 2400,
                        privatePackage = settings.privateModePackage
                    )
                    verifier.onNewObservation()
                }

                val activePkg = currentTable?.packageName ?: currentFrame?.activePackage
                val activeAppNotes = settings.appNotes.filter {
                    it.packageName.equals(activePkg, ignoreCase = true) ||
                        it.appName.equals(currentTable?.appName, ignoreCase = true)
                }

                val useNorm1000 = provider.usesNorm1000Coordinates
                val sysPrompt = PromptBuilder.systemPrompt(
                    mode = settings.mode,
                    hasElementTable = (currentTable?.size ?: 0) > 0,
                    languageCode = settings.sttLanguage,
                    norm1000 = useNorm1000
                )
                val userContext = PromptBuilder.buildTurnContext(
                    task = task.title,
                    frameWidth = currentFrame?.width ?: 1080,
                    frameHeight = currentFrame?.height ?: 2400,
                    elements = currentTable,
                    recentHistory = recentHistory,
                    notesForActiveApp = activeAppNotes,
                    userMemory = settings.userMemory,
                    pendingTasks = listOf(task) + queue.toList(),
                    verifierFeedback = verifierFeedback,
                    norm1000 = useNorm1000
                )
                verifierFeedback = null

                val parser = LineParser(
                    elements = currentTable,
                    frameWidth = currentFrame?.width ?: 1080,
                    frameHeight = currentFrame?.height ?: 2400,
                    norm1000 = useNorm1000
                )

                val turnExecuted = mutableListOf<Command>()
                var turnHadChange = false
                var sawOnlySay = false
                var sayMessage: String? = null
                var doneSummary: String? = null
                var abortTurnEarly = false
                var abortTaskReason: String? = null
                val inferStart = System.currentTimeMillis()
                var firstLineLatencyMs = 0L

                val beforeTurnHash = currentFrame?.contentHash ?: 0L
                val beforeTurnFp = currentTable?.structuralFingerprint()

                suspend fun handleParsed(res: ParseResult) {
                    if (stopRequested || abortTurnEarly) return
                    when (res) {
                        is ParseResult.Rejected -> {
                            recentHistory.add("${res.raw} (refused: ${res.reason})")
                            task = task.copy(
                                steps = task.steps + StepRecord(
                                    id = UUID.randomUUID().toString().take(8),
                                    commandSummary = SecretRedactor.scrubTypedCommand(res.raw),
                                    status = StepStatus.REFUSED,
                                    reason = res.reason
                                )
                            )
                            _activeTask.value = task
                            verifierFeedback = "Line refused: ${res.reason}"
                            abortTurnEarly = true
                        }
                        is ParseResult.Parsed -> {
                            if (firstLineLatencyMs == 0L) {
                                firstLineLatencyMs = System.currentTimeMillis() - inferStart
                            }
                            var cmd = res.command

                            // Resolve `press "Name"` dynamically against current/fresh element table
                            if (cmd.verb == CommandGrammar.NAMED_VERB) {
                                val targetName = cmd.args["name"] as? String ?: ""
                                val resolved = resolveNamedControl(targetName, settings.privateModePackage, currentFrame)
                                if (resolved == null) {
                                    val msg = "Named control \"$targetName\" did not match a unique element."
                                    recentHistory.add("${cmd.raw} (refused: $msg)")
                                    task = task.copy(
                                        steps = task.steps + StepRecord(
                                            id = UUID.randomUUID().toString().take(8),
                                            commandSummary = cmd.raw,
                                            status = StepStatus.REFUSED,
                                            reason = msg
                                        )
                                    )
                                    _activeTask.value = task
                                    verifierFeedback = msg
                                    abortTurnEarly = true
                                    return
                                }
                                currentTable = resolved.first
                                cmd = Command(
                                    verb = "el_press",
                                    args = mapOf("el" to resolved.second.n, "element" to resolved.second, "table" to resolved.first.tableId),
                                    raw = "press #${resolved.second.n}"
                                )
                            }

                            when (cmd.verb) {
                                "done" -> {
                                    doneSummary = cmd.textArg ?: "Done."
                                    return
                                }
                                "say" -> {
                                    val msg = SecretRedactor.redact(cmd.textArg.orEmpty())
                                    sayMessage = msg
                                    bridge.showSayBubble(msg, speakIfEnabled = true)
                                    recentHistory.add("say \"${msg.take(80)}\"")
                                    if (turnExecuted.isEmpty()) sawOnlySay = true
                                    return
                                }
                                "answer" -> {
                                    val md = SecretRedactor.redact(cmd.textArg.orEmpty())
                                    _answerText.value = md
                                    bridge.showAnswerCard(md, isStreaming = false)
                                    recentHistory.add("answer (${md.length} chars)")
                                    return
                                }
                                "note" -> {
                                    recentHistory.add("note: ${cmd.textArg?.take(100).orEmpty()}")
                                    return
                                }
                                "wait" -> {
                                    val ms = (cmd.args["ms"] as? Int ?: 500).coerceIn(50, CommandGrammar.MAX_WAIT_MS)
                                    delay(ms.toLong())
                                    recentHistory.add("wait $ms (ok)")
                                    return
                                }
                                "clear" -> {
                                    bridge.clearDrawings()
                                    return
                                }
                                "erase" -> {
                                    (cmd.args["id"] as? String)?.let { bridge.eraseDrawing(it) }
                                    return
                                }
                                in CommandGrammar.SHOW_VERBS -> {
                                    handleShowCommand(cmd)
                                    recentHistory.add("${cmd.raw} (shown)")
                                    return
                                }
                            }

                            // Mutating action
                            val beforeStepHash = currentFrame?.contentHash ?: 0L
                            val beforeStepTable = currentTable
                            if (cmd.element?.checked != null) {
                                lastSwitchToggled = cmd.element
                            }

                            val outcome = dispatchSingleCommand(
                                cmd = cmd,
                                taskTitle = task.title,
                                settings = settings,
                                safetyGate = safetyGate,
                                currentFrame = currentFrame,
                                currentTable = currentTable,
                                previousTable = previousTable,
                                obsMs = obsMs,
                                inferenceMs = firstLineLatencyMs,
                                onStepRecorded = { rec ->
                                    task = task.copy(steps = task.steps + rec)
                                    _activeTask.value = task
                                }
                            )
                            turnExecuted.add(cmd)
                            if (!outcome.ok) {
                                recentHistory.add("${SecretRedactor.scrubTypedCommand(cmd.describe())} (refused: ${outcome.detail})")
                                verifierFeedback = outcome.detail
                                abortTurnEarly = true
                                return
                            }

                            if (settings.mode != InputMode.DRY_RUN && settings.mode != InputMode.GUIDE) {
                                verifier.onMutatingActionExecuted()
                            }

                            // Per-step readback check (v0.4.0 flagship)
                            if (settings.perStepVerifyEnabled &&
                                settings.mode in setOf(InputMode.DRIVE, InputMode.BACKGROUND) &&
                                cmd.isMutating
                            ) {
                                delay(220)
                                val postFrame = bridge.captureScreen(settings.privateModePackage)
                                val postTable = bridge.readElementTable(
                                    frameSeq = frameSeq++,
                                    width = postFrame?.width ?: 1080,
                                    height = postFrame?.height ?: 2400,
                                    privatePackage = settings.privateModePackage
                                )
                                val check = verifier.verifyStep(
                                    command = cmd,
                                    beforeHash = beforeStepHash,
                                    afterHash = postFrame?.contentHash ?: 0L,
                                    beforeTable = beforeStepTable,
                                    afterTable = postTable
                                )
                                currentFrame = postFrame
                                currentTable = postTable
                                verifier.onNewObservation()

                                when (check) {
                                    is StepCheckResult.Verified -> {
                                        turnHadChange = true
                                        recentHistory.add("${SecretRedactor.scrubTypedCommand(cmd.describe())} (ok, verified)")
                                    }
                                    is StepCheckResult.Failed -> {
                                        recentHistory.add("${SecretRedactor.scrubTypedCommand(cmd.describe())} (no effect: ${check.feedbackForModel})")
                                        verifierFeedback = check.feedbackForModel
                                        abortTurnEarly = true
                                    }
                                }
                            } else {
                                recentHistory.add("${SecretRedactor.scrubTypedCommand(cmd.describe())} (ok)")
                            }
                        }
                        is ParseResult.Prose -> Unit
                    }
                }

                // Stream LLM turn and dispatch each line the instant its newline arrives!
                provider.streamTurn(sysPrompt, userContext, currentFrame, settings.mode).collect { chunk ->
                    if (stopRequested) throw CancellationException("Stopped")
                    for (parsed in parser.feed(chunk)) {
                        handleParsed(parsed)
                    }
                }
                for (parsed in parser.finish()) {
                    handleParsed(parsed)
                }

                if (stopRequested) throw CancellationException("Stopped")

                // Guide mode stops after one complete answer + visual drawings
                if (settings.mode == InputMode.GUIDE) {
                    val finished = task.copy(
                        status = TaskStatus.DONE,
                        summary = doneSummary ?: "Guide ready on screen.",
                        finishedAtMs = System.currentTimeMillis()
                    )
                    _activeTask.value = finished
                    onTaskFinished(finished)
                    setBuddy(BuddyState.DONE, "Guide shown")
                    return
                }

                // Dry-run completes cleanly after planned turn
                if (settings.mode == InputMode.DRY_RUN && (doneSummary != null || turnExecuted.isNotEmpty())) {
                    val finished = task.copy(
                        status = TaskStatus.DONE,
                        summary = doneSummary ?: "Dry-run previewed ${turnExecuted.size} step(s) without touching your screen.",
                        finishedAtMs = System.currentTimeMillis()
                    )
                    _activeTask.value = finished
                    onTaskFinished(finished)
                    setBuddy(BuddyState.DONE, "Dry-run complete")
                    return
                }

                // If model only spoke (`say "..."`) with no acting command, pause & wait for user
                if (sawOnlySay && turnExecuted.isEmpty() && doneSummary == null) {
                    val waiting = task.copy(
                        status = TaskStatus.WAITING_USER,
                        summary = sayMessage ?: "Waiting for your reply.",
                        finishedAtMs = System.currentTimeMillis()
                    )
                    _activeTask.value = waiting
                    onTaskFinished(waiting)
                    setBuddy(BuddyState.WAITING, "Waiting for you")
                    return
                }

                // Check post-turn change for Repeat / Stuck Guard
                if (!turnHadChange && turnExecuted.any { it.isMutating }) {
                    delay(280)
                    val afterFrame = bridge.captureScreen(settings.privateModePackage)
                    val afterTable = bridge.readElementTable(
                        frameSeq = frameSeq++,
                        width = afterFrame?.width ?: 1080,
                        height = afterFrame?.height ?: 2400,
                        privatePackage = settings.privateModePackage
                    )
                    turnHadChange = (afterFrame?.contentHash != beforeTurnHash) ||
                        (afterTable?.structuralFingerprint() != beforeTurnFp)
                    currentFrame = afterFrame
                    currentTable = afterTable
                    verifier.onNewObservation()
                }

                val stuckMsg = verifier.recordTurnProgress(turnExecuted, turnHadChange)
                if (stuckMsg != null) {
                    abortTaskReason = stuckMsg
                }

                if (abortTaskReason != null) {
                    val stuck = task.copy(
                        status = TaskStatus.STUCK,
                        summary = abortTaskReason,
                        finishedAtMs = System.currentTimeMillis()
                    )
                    _activeTask.value = stuck
                    onTaskFinished(stuck)
                    setBuddy(BuddyState.ERROR, "Stopped (stuck)")
                    bridge.showSayBubble(abortTaskReason, speakIfEnabled = false)
                    return
                }

                // Verify `done "..."` before reporting completion!
                if (doneSummary != null) {
                    when (val doneCheck = verifier.verifyDone(task.title, doneSummary!!, currentTable, lastSwitchToggled)) {
                        is DoneCheckResult.Accepted -> {
                            val finished = task.copy(
                                status = TaskStatus.DONE,
                                summary = SecretRedactor.redact(doneSummary!!),
                                finishedAtMs = System.currentTimeMillis()
                            )
                            _activeTask.value = finished
                            onTaskFinished(finished)
                            setBuddy(BuddyState.DONE, "Done")
                            bridge.showSayBubble(finished.summary ?: "Done", speakIfEnabled = true)
                            return
                        }
                        is DoneCheckResult.Retry -> {
                            if (verifier.isRepeatedDoneRejection(doneCheck.reasonKey)) {
                                val unfinished = task.copy(
                                    status = TaskStatus.STUCK,
                                    summary = "Could not verify completion: ${doneCheck.feedbackForModel}",
                                    finishedAtMs = System.currentTimeMillis()
                                )
                                _activeTask.value = unfinished
                                onTaskFinished(unfinished)
                                setBuddy(BuddyState.ERROR, "Not finished")
                                bridge.showSayBubble(unfinished.summary!!, speakIfEnabled = false)
                                return
                            }
                            verifierFeedback = doneCheck.feedbackForModel
                            recentHistory.add("done rejected: ${doneCheck.feedbackForModel}")
                        }
                    }
                }
            }

            // Reached max turns without verified done
            val capped = task.copy(
                status = TaskStatus.STUCK,
                summary = "Reached $MAX_TURNS_PER_TASK turns without confirming completion.",
                finishedAtMs = System.currentTimeMillis()
            )
            _activeTask.value = capped
            onTaskFinished(capped)
            setBuddy(BuddyState.ERROR, "Turn limit reached")
        } catch (ce: CancellationException) {
            val stopped = task.copy(
                status = TaskStatus.STOPPED,
                summary = ce.message ?: "Stopped",
                finishedAtMs = System.currentTimeMillis()
            )
            _activeTask.value = stopped
            onTaskFinished(stopped)
            throw ce
        } catch (e: Exception) {
            val cleanErr = SecretRedactor.redact(e.message ?: "Unexpected error")
            val failed = task.copy(
                status = TaskStatus.FAILED,
                summary = cleanErr,
                finishedAtMs = System.currentTimeMillis()
            )
            _activeTask.value = failed
            onTaskFinished(failed)
            setBuddy(BuddyState.ERROR, cleanErr.take(48))
            bridge.showSayBubble(cleanErr, speakIfEnabled = false)
        }
    }

    private suspend fun dispatchSingleCommand(
        cmd: Command,
        taskTitle: String,
        settings: BrainRuntimeSettings,
        safetyGate: SafetyGate,
        currentFrame: ScreenFrame?,
        currentTable: ElementTable?,
        previousTable: ElementTable?,
        obsMs: Long,
        inferenceMs: Long,
        onStepRecorded: (StepRecord) -> Unit
    ): ExecutionOutcome {
        val scrubbedSummary = SecretRedactor.scrubTypedCommand(
            cmd.describe(),
            isPassword = cmd.element?.isSecure == true || currentTable?.focusedElement()?.isSecure == true
        )

        // Fly companion to target
        val targetX = (cmd.args["x"] as? Int) ?: cmd.element?.centerX ?: (currentFrame?.width ?: 1080) / 2
        val targetY = (cmd.args["y"] as? Int) ?: cmd.element?.centerY ?: (currentFrame?.height ?: 2400) / 2
        bridge.flyCompanionTo(targetX, targetY, scrubbedSummary.take(40), BuddyState.WORKING)

        // Safety gate evaluation
        val verdict = safetyGate.evaluate(
            command = cmd,
            task = taskTitle,
            mode = settings.mode,
            confirmationsEnabled = settings.confirmationsEnabled,
            elements = currentTable,
            activePackage = currentTable?.packageName ?: currentFrame?.activePackage,
            previousTable = previousTable,
            onOfflineFallbackNotice = { notice ->
                if (!offlineFallbackNotified) {
                    offlineFallbackNotified = true
                    _noticeBanner.value = notice
                }
            }
        )

        when (verdict.kind) {
            VerdictKind.DENY -> {
                onStepRecorded(
                    StepRecord(
                        id = UUID.randomUUID().toString().take(8),
                        commandSummary = scrubbedSummary,
                        status = StepStatus.DENIED,
                        reason = verdict.reason
                    )
                )
                return ExecutionOutcome(ok = false, detail = verdict.reason)
            }

            VerdictKind.CONFIRM -> {
                if (settings.mode == InputMode.DRY_RUN) {
                    onStepRecorded(
                        StepRecord(
                            id = UUID.randomUUID().toString().take(8),
                            commandSummary = scrubbedSummary,
                            status = StepStatus.DRY_RUN,
                            reason = "Dry-run (would ask: ${verdict.reason})"
                        )
                    )
                    return ExecutionOutcome(ok = true, detail = "dry-run would ask")
                }

                setBuddy(BuddyState.WAITING, "Confirm action")
                val approved = bridge.requestConfirmation(
                    PendingConfirmation(
                        id = UUID.randomUUID().toString().take(8),
                        commandSummary = scrubbedSummary,
                        reason = verdict.reason,
                        alwaysAsk = verdict.alwaysAsk
                    )
                )
                if (!approved || stopRequested) {
                    onStepRecorded(
                        StepRecord(
                            id = UUID.randomUUID().toString().take(8),
                            commandSummary = scrubbedSummary,
                            status = StepStatus.REFUSED,
                            reason = "User declined or timed out (${verdict.reason})"
                        )
                    )
                    return ExecutionOutcome(ok = false, detail = "User declined confirmation")
                }
                setBuddy(BuddyState.WORKING, scrubbedSummary.take(36))
            }

            VerdictKind.ALLOW -> Unit
        }

        if (settings.mode == InputMode.DRY_RUN) {
            bridge.addDrawing(
                OverlayDrawing(
                    shape = "circle",
                    x = targetX,
                    y = targetY,
                    r = 44,
                    label = scrubbedSummary.take(28),
                    colorName = "orange"
                )
            )
            onStepRecorded(
                StepRecord(
                    id = UUID.randomUUID().toString().take(8),
                    commandSummary = scrubbedSummary,
                    status = StepStatus.DRY_RUN,
                    reason = "Dry-run preview (no input injected)"
                )
            )
            return ExecutionOutcome(ok = true, detail = "dry-run")
        }

        val dispatchStart = System.currentTimeMillis()
        val outcome = bridge.executeCommand(cmd, settings.mode, settings.privateModePackage)
        val dispatchMs = System.currentTimeMillis() - dispatchStart

        if (outcome.ok && cmd.verb == "scroll") {
            val dx = cmd.args["dx"] as? Int ?: 0
            val dy = cmd.args["dy"] as? Int ?: 0
            lastScroll = LastScroll(System.currentTimeMillis(), dx, dy)
        }

        val clock = ActionClock(
            actionSummary = scrubbedSummary,
            observationMs = obsMs,
            inferenceMs = inferenceMs,
            dispatchMs = dispatchMs
        )

        onStepRecorded(
            StepRecord(
                id = UUID.randomUUID().toString().take(8),
                commandSummary = scrubbedSummary,
                status = if (outcome.ok) StepStatus.SUCCEEDED else StepStatus.REFUSED,
                reason = outcome.detail.ifBlank { null },
                clock = clock
            )
        )
        return outcome
    }

    private suspend fun resolveNamedControl(
        name: String,
        privatePackage: String?,
        frame: ScreenFrame?
    ): Pair<ElementTable, UiElement>? {
        val deadline = System.currentTimeMillis() + 4_000L
        var seq = 9000
        while (System.currentTimeMillis() < deadline && !stopRequested) {
            val table = bridge.readElementTable(seq++, frame?.width ?: 1080, frame?.height ?: 2400, privatePackage)
            val id = InstantCommandMatcher.findUniqueElement(table, name)
            if (table != null && id != null) {
                table.get(id)?.let { return table to it }
            }
            delay(350)
        }
        return null
    }

    private fun handleShowCommand(cmd: Command) {
        val el = cmd.element
        if (cmd.verb == "point_at" || cmd.verb == "el_point") {
            val x = (cmd.args["x"] as? Int) ?: el?.centerX ?: return
            val y = (cmd.args["y"] as? Int) ?: el?.centerY ?: return
            val label = (cmd.args["label"] as? String) ?: ""
            bridge.flyCompanionTo(x, y, label, BuddyState.WORKING)
            return
        }
        val shape = (cmd.args["shape"] as? String) ?: cmd.verb.removePrefix("el_")
        val keep = cmd.args["keep"] as? Boolean ?: false
        val ttl = if (keep) 300_000L else 6_500L
        val now = System.currentTimeMillis()
        @Suppress("UNCHECKED_CAST")
        val pts = (cmd.args["points"] as? List<Pair<Int, Int>>) ?: emptyList()

        bridge.addDrawing(
            OverlayDrawing(
                id = (cmd.args["id"] as? String) ?: UUID.randomUUID().toString().take(8),
                shape = shape,
                x = (cmd.args["x"] as? Int) ?: el?.x ?: 0,
                y = (cmd.args["y"] as? Int) ?: el?.y ?: 0,
                w = (cmd.args["w"] as? Int) ?: el?.w ?: 0,
                h = (cmd.args["h"] as? Int) ?: el?.h ?: 0,
                r = (cmd.args["r"] as? Int) ?: ((el?.w ?: 80) / 2),
                x1 = (cmd.args["x1"] as? Int) ?: (el?.centerX ?: 0),
                y1 = (cmd.args["y1"] as? Int) ?: (el?.centerY ?: 0),
                x2 = (cmd.args["x2"] as? Int) ?: (el?.centerX ?: 0),
                y2 = (cmd.args["y2"] as? Int) ?: (el?.centerY ?: 0),
                stepNumber = (cmd.args["step"] as? Int) ?: 0,
                label = (cmd.args["label"] as? String) ?: "",
                text = (cmd.args["text"] as? String) ?: "",
                colorName = (cmd.args["color"] as? String) ?: "orange",
                strokeWidth = (cmd.args["width"] as? Int) ?: 5,
                keep = keep,
                points = pts,
                createdAtMs = now,
                expiresAtMs = now + ttl
            )
        )
    }

    private fun setBuddy(state: BuddyState, label: String) {
        _buddyState.value = state
        _statusLabel.value = label
        bridge.updateCompanionState(state, label)
    }

    private fun publishQueueSnapshot() {
        _queuedTasks.value = queue.toList()
    }
}
