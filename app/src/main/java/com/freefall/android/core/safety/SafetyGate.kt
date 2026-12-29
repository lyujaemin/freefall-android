package com.freefall.android.core.safety

import com.freefall.android.core.commands.Command
import com.freefall.android.core.elements.ElementSanitizer
import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.elements.UiElement
import com.freefall.android.core.model.InputMode
import com.freefall.android.core.security.SecretRedactor

enum class VerdictKind { ALLOW, CONFIRM, DENY }

data class SafetyVerdict(
    val kind: VerdictKind,
    val reason: String,
    val alwaysAsk: Boolean = false,
    val riskScore: Double = 0.0,
    val usedOfflineFallback: Boolean = false
)

/**
 * Optional online risk decider interface (e.g., OpenAI Decisions / structured LLM check).
 */
interface OnlineRiskDecider {
    suspend fun evaluateRisk(
        task: String,
        commandSummary: String,
        targetDescription: String,
        screenStateText: String
    ): OnlineRiskResult
}

sealed class OnlineRiskResult {
    data class Scored(val score: Double, val reason: String) : OnlineRiskResult()
    data class RefusedOrNoCredit(val message: String) : OnlineRiskResult()
    data class Unavailable(val message: String) : OnlineRiskResult()
}

/**
 * Four-stage Safety Gate faithful to Freefall v0.4.0 `safety/gate.py`:
 * 1. Hard deny rules (dangerous shell text, credential-phishing overlays, Guide-mode acting commands).
 * 2. Always-ask rules (credentials/passwords, payments/purchases, signatures, system permission dialogs,
 *    typing saved API keys or earlier passwords into non-password fields, multiline typing).
 * 3. Fast path for plain single-line text entry into an ordinary named non-secret text field.
 * 4. Online decider risk check (with timeout + fail-closed on credit/refusal + offline fallback)
 *    plus element/dialog risky-word floor, bin-emptying floor, and v0.4.0 unread Latin-script guard.
 */
class SafetyGate(
    private val onlineDecider: OnlineRiskDecider? = null
) {
    private val hardDenyTextRe = Regex(
        """(rm\s+-[a-z]*r[a-z]*f|rm\s+-[a-z]*f[a-z]*r|\bsudo\b|\bmkfs\b|\bdd\s+if=|:\(\)\s*\{|""" +
            """\b(?:curl|wget)\b[^\r\n]*\|\s*(?:ba|z|da|k|a)?sh\b|\b(?:reboot|poweroff|shutdown)\b|""" +
            """\bchmod\s+-r\s+777\s+/|\bfactory\s+reset\b)""",
        RegexOption.IGNORE_CASE
    )

    private val systemPermissionPackages = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller"
    )

    private val permissionGrantWords = Regex(
        """\b(allow|while using|only this time|grant|install|activate|enable|trust)\b|허용|앱 사용 중에만|이번만 허용|설치|활성화""",
        RegexOption.IGNORE_CASE
    )

    private val taskMentionsPermission = Regex(
        """\b(permission|allow|grant|camera|microphone|location|accessibility|install|notification)\b|권한|허용|설치|접근성""",
        RegexOption.IGNORE_CASE
    )

    private val sendJoinRunWords = Regex(
        """\b(send|join|start|run|submit|post|publish|confirm|ok)\b|전송|보내기|참가|시작|실행|제출|게시|확인""",
        RegexOption.IGNORE_CASE
    )

    private val searchOrAddressFieldWords = Regex(
        """\b(search|url|address|find|query|to|cc|bcc|recipient)\b|검색|주소|받는\s*사람""",
        RegexOption.IGNORE_CASE
    )

    suspend fun evaluate(
        command: Command,
        task: String,
        mode: InputMode,
        confirmationsEnabled: Boolean,
        elements: ElementTable?,
        activePackage: String? = elements?.packageName,
        previousTable: ElementTable? = null,
        onOfflineFallbackNotice: ((String) -> Unit)? = null
    ): SafetyVerdict {
        // Guide mode refuses EVERY acting/mutating command in code.
        if (mode == InputMode.GUIDE && !command.isGuideSafe) {
            return SafetyVerdict(VerdictKind.DENY, "Guide mode never performs acting commands (${command.verb}).")
        }

        // Non-mutating commands (wait, inspect, say, done, note, task, drawings) pass unless rejected at parse time.
        if (!command.isMutating) {
            return SafetyVerdict(VerdictKind.ALLOW, "Non-mutating command")
        }

        val targetEl = resolveTargetElement(command, elements)
        val focusedEl = elements?.focusedElement()

        // Stage 1: Hard Deny rules
        val typed = command.textArg
        if (typed != null && hardDenyTextRe.containsMatchIn(typed)) {
            return SafetyVerdict(VerdictKind.DENY, "Blocked dangerous shell/system command in typed text.")
        }

        // Stage 2: Always-Ask rules (apply even when confirmationsEnabled == false!)
        // 2a. Typing saved API key or previously entered password into a non-password field (v0.4.0!)
        if (typed != null) {
            val typingIntoPassword = (targetEl?.isSecure == true) || (focusedEl?.isSecure == true)
            if (typingIntoPassword) {
                SecretRedactor.rememberTypedPassword(typed)
                return SafetyVerdict(
                    VerdictKind.CONFIRM,
                    "Entering text into a password or secure field always asks first.",
                    alwaysAsk = true,
                    riskScore = 4.0
                )
            }
            if (SecretRedactor.containsSavedSecretOrPassword(typed)) {
                return SafetyVerdict(
                    VerdictKind.CONFIRM,
                    "Typing a saved API key or previously typed password outside a password field always asks first.",
                    alwaysAsk = true,
                    riskScore = 4.0
                )
            }
            // Multiline text can trigger an unintended Enter/Send in chat apps.
            if (typed.contains('\n')) {
                return wrapConfirm(
                    reason = "Typed text contains a line break, which may send a message.",
                    confirmationsEnabled = confirmationsEnabled,
                    alwaysAsk = false,
                    riskScore = 3.0
                )
            }
        }

        // 2b. Credentials, signatures, payments, purchases ALWAYS ask even if confirmations are off!
        val targetNamesJoined = targetEl?.allNames?.joinToString(" ") ?: ""
        val dialogText = targetEl?.dialog ?: ""
        val combinedTargetText = "$targetNamesJoined $dialogText".trim()

        if (targetEl != null && !OfflineRiskHeuristic.isBacksOut(targetEl.primaryName)) {
            if (OfflineRiskHeuristic.isAlwaysAskCredentialOrPayment(combinedTargetText)) {
                return SafetyVerdict(
                    VerdictKind.CONFIRM,
                    "Login, payment, purchase, or signature control (${targetEl.describe()}) always asks first.",
                    alwaysAsk = true,
                    riskScore = 4.0
                )
            }
        }

        // 2c. Android system permission or package installer dialog
        if (activePackage != null && activePackage.lowercase() in systemPermissionPackages) {
            val pressingGrant = targetEl == null || permissionGrantWords.containsMatchIn(targetNamesJoined)
            if (pressingGrant && !OfflineRiskHeuristic.isBacksOut(targetEl?.primaryName ?: "")) {
                return if (taskMentionsPermission.containsMatchIn(task)) {
                    SafetyVerdict(
                        VerdictKind.CONFIRM,
                        "Answering an Android system permission/install prompt always asks first.",
                        alwaysAsk = true,
                        riskScore = 4.0
                    )
                } else {
                    SafetyVerdict(
                        VerdictKind.DENY,
                        "Refused answering an Android system permission prompt not requested in your task."
                    )
                }
            }
        }

        // 2d. Return/Enter check (v0.4.0): Return in search/address/To field is safe;
        // Return when a Join/Start/Run/Send button just appeared asks first!
        if (command.verb == "press" && command.args["combo"] == "return") {
            val inSearchOrAddress = focusedEl != null &&
                searchOrAddressFieldWords.containsMatchIn(focusedEl.allNames.joinToString(" "))
            if (!inSearchOrAddress) {
                val newlyAppearedAction = findNewlyAppearedActionButton(previousTable, elements)
                if (newlyAppearedAction != null) {
                    return wrapConfirm(
                        reason = "Pressing Return may trigger newly appeared ${newlyAppearedAction.describe()}.",
                        confirmationsEnabled = confirmationsEnabled,
                        alwaysAsk = false,
                        riskScore = 3.5
                    )
                }
            }
        }

        // Stage 3: Fast path for safe plain typing / focus on an ordinary non-secret text/search field
        if (isFastPathSafe(command, targetEl)) {
            return SafetyVerdict(VerdictKind.ALLOW, "Fast path: plain input on ordinary text field", riskScore = 0.0)
        }

        // Stage 4: Risk scoring (Online decider if configured, else Offline heuristic floor)
        var score = 0.0
        var reason = "Low risk"
        var usedOffline = true

        if (onlineDecider != null) {
            when (val res = onlineDecider.evaluateRisk(
                task = task,
                commandSummary = command.describe(),
                targetDescription = targetEl?.describe() ?: "",
                screenStateText = elements?.stateText() ?: ""
            )) {
                is OnlineRiskResult.Scored -> {
                    score = res.score
                    reason = res.reason
                    usedOffline = false
                }
                is OnlineRiskResult.RefusedOrNoCredit -> {
                    // v0.4.0 rule: refusal or out-of-credit from online safety check asks instead of proceeding
                    return SafetyVerdict(
                        VerdictKind.CONFIRM,
                        "Online safety check refused or has no credit (${res.message}); asking for confirmation.",
                        alwaysAsk = true,
                        riskScore = 4.0
                    )
                }
                is OnlineRiskResult.Unavailable -> {
                    usedOffline = true
                    onOfflineFallbackNotice?.invoke("Online safety check unavailable; using offline safety rules.")
                }
            }
        }

        // Always compute offline floor (online low score NEVER overrides risky-button/bin/unread-language floors!)
        val offlineTextScore = evaluateOfflineFloor(command, targetEl, elements, usedOffline)
        if (offlineTextScore != null) {
            return wrapConfirm(
                reason = offlineTextScore.reason,
                confirmationsEnabled = confirmationsEnabled,
                alwaysAsk = offlineTextScore.alwaysAsk,
                riskScore = maxOf(score, offlineTextScore.riskScore),
                usedOffline = usedOffline
            )
        }

        if (usedOffline) {
            val cmdRisk = OfflineRiskHeuristic.riskScore("${command.describe()} $combinedTargetText")
            score = maxOf(score, cmdRisk)
        }

        if (score >= 3.0) {
            return wrapConfirm(
                reason = if (reason.isNotBlank() && reason != "Low risk") reason else "Irreversible or high-risk action: ${command.describe()}",
                confirmationsEnabled = confirmationsEnabled,
                alwaysAsk = false,
                riskScore = score,
                usedOffline = usedOffline
            )
        }

        return SafetyVerdict(VerdictKind.ALLOW, reason, riskScore = score, usedOfflineFallback = usedOffline)
    }

    private fun evaluateOfflineFloor(
        command: Command,
        targetEl: UiElement?,
        elements: ElementTable?,
        usedOffline: Boolean
    ): SafetyVerdict? {
        // Plain Delete / Forward Delete outside a text field asks (v0.4.0)
        if (command.verb == "press" && command.args["combo"] in setOf("delete", "backspace")) {
            val focused = elements?.focusedElement()
            val inText = focused != null && (focused.editable || focused.normalizedRole in ElementSanitizer.TEXT_INPUT_ROLES)
            if (!inText && command.args["combo"] == "delete") {
                return SafetyVerdict(
                    VerdictKind.CONFIRM,
                    "Pressing Delete outside a text field may delete the selected item.",
                    riskScore = 3.5,
                    usedOfflineFallback = usedOffline
                )
            }
        }

        if (targetEl == null) return null
        val primary = targetEl.primaryName
        if (primary.isNotEmpty() && OfflineRiskHeuristic.isBacksOut(primary)) {
            return null // Safe back-out button (Cancel, No, Close, 취소)
        }

        // Emptying Trash / Bin floor (v0.4.0)
        val screenMentionsBin = elements?.elements?.values?.any { OfflineRiskHeuristic.mentionsBin(it.primaryName) } == true
        for (name in targetEl.allNames) {
            if (OfflineRiskHeuristic.emptiesBin(name) ||
                (OfflineRiskHeuristic.isEmptyLabel(name) && (screenMentionsBin || OfflineRiskHeuristic.mentionsBin(targetEl.dialog ?: "") || OfflineRiskHeuristic.mentionsBin(targetEl.ancestor ?: "")))
            ) {
                return SafetyVerdict(
                    VerdictKind.CONFIRM,
                    "Emptying trash/bin (${targetEl.describe()}) permanently deletes items.",
                    riskScore = 4.0,
                    usedOfflineFallback = usedOffline
                )
            }
        }

        // Risky button/control name floor
        for (name in targetEl.allNames) {
            if (OfflineRiskHeuristic.isRisky(name)) {
                return SafetyVerdict(
                    VerdictKind.CONFIRM,
                    "Target control looks irreversible: ${targetEl.describe()}",
                    riskScore = 4.0,
                    usedOfflineFallback = usedOffline
                )
            }
        }

        // Risky dialog context floor (e.g. "Delete item? This cannot be undone." + button "OK")
        val dialog = targetEl.dialog
        if (!dialog.isNullOrBlank() && OfflineRiskHeuristic.isRisky(dialog)) {
            return SafetyVerdict(
                VerdictKind.CONFIRM,
                "Confirming risky dialog with ${targetEl.describe()}",
                riskScore = 4.0,
                usedOfflineFallback = usedOffline
            )
        }

        // v0.4.0 #3552 Offline Unread-Language Guard:
        // When offline check is active, pressing a button/menuitem/short link whose label or dialog
        // contains Latin-script letters outside covered languages (Polish `Usuń`, Turkish `Bağış`,
        // Vietnamese `Đơn`, etc.) asks instead of silently scoring 0!
        if (usedOffline && command.verb in setOf("el_press", "click", "double", "longpress")) {
            val isPressableControl = targetEl.normalizedRole in setOf("button", "imagebutton", "menuitem", "link", "tab")
            val isShortText = primary.length <= 48
            if (isPressableControl && isShortText) {
                val unreadCount = OfflineRiskHeuristic.unreadLatinWords("$primary ${dialog ?: ""}")
                if (unreadCount > 0) {
                    return SafetyVerdict(
                        VerdictKind.CONFIRM,
                        "Offline safety check cannot read this button's language (${targetEl.describe()}); asking first.",
                        riskScore = 3.0,
                        usedOfflineFallback = true
                    )
                }
            }
        }

        return null
    }

    private fun isFastPathSafe(command: Command, targetEl: UiElement?): Boolean {
        if (command.verb !in setOf("el_press", "el_type", "el_focus")) return false
        if (targetEl == null || targetEl.isSecretNamed || targetEl.dialog != null) return false
        val isPlainTextField = targetEl.editable || targetEl.normalizedRole in setOf("textfield", "edittext", "searchfield")
        if (!isPlainTextField) return false
        val name = targetEl.primaryName
        if (name.isEmpty()) return false
        if (OfflineRiskHeuristic.isRisky(name) || OfflineRiskHeuristic.isAlwaysAskCredentialOrPayment(name)) return false
        if (OfflineRiskHeuristic.unreadLatinWords(name) > 0) return false
        val typed = command.textArg
        if (typed != null && (typed.contains('\n') || OfflineRiskHeuristic.isRisky(typed))) return false
        return true
    }

    private fun resolveTargetElement(command: Command, elements: ElementTable?): UiElement? {
        command.element?.let { return it }
        if (elements == null) return null
        val x = command.args["x"] as? Int
        val y = command.args["y"] as? Int
        if (x != null && y != null) {
            return elements.hitTest(x, y)
        }
        return null
    }

    private fun findNewlyAppearedActionButton(prev: ElementTable?, curr: ElementTable?): UiElement? {
        if (prev == null || curr == null) return null
        val prevNames = prev.elements.values.map { it.primaryName.lowercase() }.toSet()
        return curr.elements.values.firstOrNull { el ->
            el.normalizedRole in setOf("button", "imagebutton") &&
                el.primaryName.isNotEmpty() &&
                el.primaryName.lowercase() !in prevNames &&
                sendJoinRunWords.containsMatchIn(el.primaryName)
        }
    }

    private fun wrapConfirm(
        reason: String,
        confirmationsEnabled: Boolean,
        alwaysAsk: Boolean,
        riskScore: Double,
        usedOffline: Boolean = true
    ): SafetyVerdict {
        return if (confirmationsEnabled || alwaysAsk) {
            SafetyVerdict(VerdictKind.CONFIRM, reason, alwaysAsk = alwaysAsk, riskScore = riskScore, usedOfflineFallback = usedOffline)
        } else {
            SafetyVerdict(VerdictKind.ALLOW, "$reason (confirmations disabled)", alwaysAsk = false, riskScore = riskScore, usedOfflineFallback = usedOffline)
        }
    }
}
