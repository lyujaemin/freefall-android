package com.freefall.android.core.brain

import com.freefall.android.core.commands.Command
import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.elements.UiElement

sealed class StepCheckResult {
    data object Verified : StepCheckResult()
    data class Failed(val feedbackForModel: String) : StepCheckResult()
}

sealed class DoneCheckResult {
    data object Accepted : DoneCheckResult()
    data class Retry(val feedbackForModel: String, val reasonKey: String) : DoneCheckResult()
}

/**
 * Freefall v0.4.0 Per-Step Readback Verification, Done Verification & Repeat/Stuck Guard.
 *
 * Prevents false "done" reports:
 * - Typed text must actually appear in the target field (and not be duplicated in a single-line field).
 * - Clicks/presses/scrolls must change either the screen hash OR the accessibility table (`#3394/#3409`).
 * - A `done` claim that admits failure, precedes a post-action screenshot, or contradicts a requested
 *   switch/checkbox state is sent back to the planner once; repeating the same flaw stops without false done.
 * - 3 consecutive no-change turns or repeated identical actions trigger an early stuck stop.
 */
class StepVerifier {
    private var consecutiveNoChangeTurns = 0
    private var lastDoneRejectionKey: String? = null
    private val failedAppOpens = mutableMapOf<String, Int>()
    private var mutatingActionsSinceLastObservation = 0

    private val failureAdmissionRe = Regex(
        """\b(couldn['’]?t|could not|unable to|cannot|can['’]?t|failed to|not found|doesn['’]?t exist|didn['’]?t work|blocked|stuck|impossible)\b|""" +
            """(할 수 없|찾을 수 없|실패|완료하지 못|작동하지 않|열 수 없)""",
        RegexOption.IGNORE_CASE
    )

    private val wantsTurnOnRe = Regex(
        """\b(turn on|enable|switch on|activate|check)\b|(켜줘|켜|활성화)""",
        RegexOption.IGNORE_CASE
    )
    private val wantsTurnOffRe = Regex(
        """\b(turn off|disable|switch off|deactivate|uncheck)\b|(꺼줘|꺼|비활성화)""",
        RegexOption.IGNORE_CASE
    )

    fun reset() {
        consecutiveNoChangeTurns = 0
        lastDoneRejectionKey = null
        failedAppOpens.clear()
        mutatingActionsSinceLastObservation = 0
    }

    fun onNewObservation() {
        mutatingActionsSinceLastObservation = 0
    }

    fun onMutatingActionExecuted() {
        mutatingActionsSinceLastObservation++
    }

    /**
     * Per-step readback check immediately after executing a single mutating command.
     */
    fun verifyStep(
        command: Command,
        beforeHash: Long,
        afterHash: Long,
        beforeTable: ElementTable?,
        afterTable: ElementTable?
    ): StepCheckResult {
        val pixelsChanged = beforeHash != 0L && afterHash != 0L && beforeHash != afterHash
        val tableChanged = beforeTable?.structuralFingerprint() != afterTable?.structuralFingerprint()

        when (command.verb) {
            "el_type", "type" -> {
                val expected = command.textArg ?: return StepCheckResult.Verified
                val targetEl = command.element
                // Never inspect password field contents!
                if (targetEl?.isSecure == true || afterTable?.focusedElement()?.isSecure == true) {
                    return StepCheckResult.Verified
                }
                val afterField = findMatchingField(targetEl, afterTable)
                val actualValue = afterField?.value
                if (actualValue != null) {
                    val trimmedExp = expected.trim()
                    if (trimmedExp.length >= 2) {
                        val doubled = "$trimmedExp$trimmedExp"
                        if (actualValue.contains(doubled) && !expected.contains(doubled)) {
                            return StepCheckResult.Failed(
                                "Per-step check: field now contains the typed text twice (${actualValue.take(40)}). Select all and replace cleanly."
                            )
                        }
                        if (!actualValue.contains(trimmedExp, ignoreCase = true) && !pixelsChanged && !tableChanged) {
                            return StepCheckResult.Failed(
                                "Per-step check: typed text did not appear in the field (current value: \"${actualValue.take(40)}\"). Focus the field first."
                            )
                        }
                    }
                } else if (!pixelsChanged && !tableChanged) {
                    return StepCheckResult.Failed(
                        "Per-step check: typing caused no visible or accessibility change. Make sure a text field is focused."
                    )
                }
                return StepCheckResult.Verified
            }

            "el_press", "click", "double", "longpress", "scroll", "drag" -> {
                if (!pixelsChanged && !tableChanged) {
                    return StepCheckResult.Failed(
                        "Per-step check: `${command.describe()}` produced no screen or UI tree change. Try a different control or scroll first."
                    )
                }
                return StepCheckResult.Verified
            }

            "open" -> {
                val target = (command.args["target"] as? String)?.lowercase() ?: ""
                if (!pixelsChanged && !tableChanged) {
                    val count = (failedAppOpens[target] ?: 0) + 1
                    failedAppOpens[target] = count
                    return StepCheckResult.Failed(
                        "Per-step check: opening \"$target\" did not change the foreground app (attempt $count)."
                    )
                }
                failedAppOpens.remove(target)
                return StepCheckResult.Verified
            }

            else -> return StepCheckResult.Verified
        }
    }

    /**
     * Track turn-level progress and detect stuck loops (3 no-change turns or repeated duplicate clicks).
     */
    fun recordTurnProgress(
        commandsExecuted: List<Command>,
        turnHadChange: Boolean
    ): String? {
        // Detect repeated identical click in one reply
        val clickLines = commandsExecuted
            .filter { it.verb in setOf("click", "el_press") }
            .map { it.raw }
        if (clickLines.size >= 3 && clickLines.distinct().size == 1) {
            return "Stopped early: repeated the exact same click (${clickLines.first()}) ${clickLines.size} times in one reply."
        }

        // Detect repeated failed app launch
        val repeatedOpen = failedAppOpens.entries.firstOrNull { it.value >= 3 }
        if (repeatedOpen != null) {
            return "Stopped early: tried to open \"${repeatedOpen.key}\" ${repeatedOpen.value} times without effect."
        }

        if (commandsExecuted.any { it.isMutating }) {
            if (turnHadChange) {
                consecutiveNoChangeTurns = 0
            } else {
                consecutiveNoChangeTurns++
                if (consecutiveNoChangeTurns >= 3) {
                    return "Stopped early: 3 consecutive turns produced no change on screen."
                }
            }
        }
        return null
    }

    /**
     * Verify a planner `done "..."` claim before reporting success to the user.
     */
    fun verifyDone(
        task: String,
        summary: String,
        latestTable: ElementTable?,
        lastSwitchToggled: UiElement?
    ): DoneCheckResult {
        // 1. Summary itself admits the task did not complete
        if (failureAdmissionRe.containsMatchIn(summary)) {
            return rejectOrStop(
                reasonKey = "admits_failure",
                feedback = "Your done summary admits the task is unfinished (\"${summary.take(80)}\"). Complete the remaining step or explain with say \"...\"."
            )
        }

        // 2. Mutating actions ran in this turn without a fresh post-action screenshot/readback yet
        if (mutatingActionsSinceLastObservation > 0) {
            return DoneCheckResult.Retry(
                feedbackForModel = "Cannot accept done in the same turn as unverified actions. Observe the updated screen first, then confirm completion.",
                reasonKey = "unobserved_action"
            )
        }

        // 3. Switch / checkbox state check when the task explicitly asks to toggle a setting
        val switchEl = lastSwitchToggled?.let { prev ->
            latestTable?.elements?.values?.firstOrNull {
                it.checked != null && it.primaryName.equals(prev.primaryName, ignoreCase = true)
            }
        }
        if (switchEl?.checked != null) {
            if (wantsTurnOnRe.containsMatchIn(task) && !wantsTurnOffRe.containsMatchIn(task) && switchEl.checked == false) {
                return rejectOrStop(
                    reasonKey = "switch_still_off",
                    feedback = "Setting \"${switchEl.primaryName}\" still reads [off], but the task asked to turn it on."
                )
            }
            if (wantsTurnOffRe.containsMatchIn(task) && !wantsTurnOnRe.containsMatchIn(task) && switchEl.checked == true) {
                return rejectOrStop(
                    reasonKey = "switch_still_on",
                    feedback = "Setting \"${switchEl.primaryName}\" still reads [on], but the task asked to turn it off."
                )
            }
        }

        lastDoneRejectionKey = null
        return DoneCheckResult.Accepted
    }

    fun isRepeatedDoneRejection(reasonKey: String): Boolean =
        lastDoneRejectionKey == reasonKey && reasonKey != "unobserved_action"

    private fun rejectOrStop(reasonKey: String, feedback: String): DoneCheckResult {
        val result = DoneCheckResult.Retry(feedback, reasonKey)
        lastDoneRejectionKey = reasonKey
        return result
    }

    private fun findMatchingField(target: UiElement?, afterTable: ElementTable?): UiElement? {
        if (afterTable == null) return null
        if (target != null) {
            afterTable.elements.values.firstOrNull {
                it.primaryName.isNotEmpty() && it.primaryName == target.primaryName && it.normalizedRole == target.normalizedRole
            }?.let { return it }
            afterTable.hitTest(target.centerX, target.centerY)?.let { return it }
        }
        return afterTable.focusedElement()
    }
}
