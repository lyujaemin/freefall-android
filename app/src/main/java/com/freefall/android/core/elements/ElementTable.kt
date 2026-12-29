package com.freefall.android.core.elements

import java.text.Normalizer
import kotlin.math.roundToInt

/**
 * Accessibility Element Table matching Freefall v0.4.0's `elements.py`.
 *
 * Each visible interactive/readable node on screen is assigned a sequential `#N` id
 * (overlay/dialog/menu controls listed first). Password and secret fields are listed
 * strictly by role and bounds — their values and text are NEVER read or forwarded.
 */
data class UiElement(
    val n: Int,
    val role: String,
    val title: String? = null,
    val label: String? = null,
    val placeholder: String? = null,
    val help: String? = null,
    val viewId: String? = null,
    val value: String? = null,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val password: Boolean = false,
    val checked: Boolean? = null,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val layer: String? = null, // menu | popover | sheet | dialog
    val dialog: String? = null,
    val ancestor: String? = null,
    val packageName: String? = null,
    val covered: Boolean = false,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int
) {
    val centerX: Int get() = x + w / 2
    val centerY: Int get() = y + h / 2

    val primaryName: String
        get() = listOfNotNull(title, label, placeholder, help, viewId)
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?: ""

    val allNames: List<String>
        get() {
            val out = listOfNotNull(title, label, placeholder, help, viewId)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (out.isEmpty() && !ancestor.isNullOrBlank()) {
                return listOf(ancestor.trim())
            }
            return out
        }

    val normalizedRole: String
        get() = role.removePrefix("AX").lowercase().ifBlank { "element" }

    val isSecure: Boolean
        get() = password || normalizedRole in ElementSanitizer.SECURE_ROLES

    val isSecretNamed: Boolean
        get() = isSecure || allNames.any { ElementSanitizer.SECRET_FIELD_NAME.containsMatchIn(it) }

    fun describe(): String {
        val name = primaryName
        if (name.isNotEmpty()) {
            return "$normalizedRole ${ElementSanitizer.quote(name.take(80))}"
        }
        val anc = ancestor?.trim()
        if (!anc.isNullOrEmpty()) {
            return "$normalizedRole in ${ElementSanitizer.quote(anc.take(80))}"
        }
        return normalizedRole
    }

    fun containsPoint(px: Int, py: Int): Boolean =
        px in x until (x + w) && py in y until (y + h)

    fun area(): Long = w.toLong() * h.toLong()
}

data class ElementTable(
    val tableId: String,
    val frameSeq: Int,
    val width: Int,
    val height: Int,
    val appName: String? = null,
    val packageName: String? = null,
    val elements: Map<Int, UiElement>,
    val truncated: Boolean = false,
    val readAtMs: Long = System.currentTimeMillis()
) {
    fun get(n: Int): UiElement? = elements[n]

    val size: Int get() = elements.size

    fun fits(w: Int, h: Int): Boolean = width == w && height == h

    fun focusedElement(): UiElement? = elements.values.firstOrNull { it.focused }

    /**
     * Find the smallest (most specific) non-covered element containing pixel `(px, py)`.
     */
    fun hitTest(px: Int, py: Int): UiElement? {
        val hits = elements.values.filter { !it.covered && it.containsPoint(px, py) }
        if (hits.isEmpty()) return null
        // Overlay layers win first, then smallest bounding box area.
        return hits.sortedWith(
            compareByDescending<UiElement> { it.layer != null }
                .thenBy { it.area() }
        ).firstOrNull()
    }

    /**
     * Render compact prompt lines identical to Freefall v0.4.0:
     * `#2 button "Search" @540,144 (in open dialog)`
     */
    fun toPromptLines(
        norm1000: Boolean = false,
        limit: Int = ElementSanitizer.MAX_ELEMENTS
    ): List<String> {
        val out = mutableListOf<String>()
        for ((n, el) in elements.entries.take(limit)) {
            val cx = if (norm1000) ((el.centerX * 1000.0) / width.coerceAtLeast(1)).roundToInt() else el.centerX
            val cy = if (norm1000) ((el.centerY * 1000.0) / height.coerceAtLeast(1)).roundToInt() else el.centerY
            val sb = StringBuilder("#$n ${el.normalizedRole}")
            val name = if (el.isSecure) "" else el.primaryName
            if (name.isNotEmpty()) {
                sb.append(' ').append(ElementSanitizer.quote(name.take(ElementSanitizer.PROMPT_VALUE_CHARS)))
            }
            val value = if (el.isSecretNamed) null else el.value
            if (!value.isNullOrBlank() && value != name) {
                sb.append(" = ").append(ElementSanitizer.quote(value.take(ElementSanitizer.PROMPT_VALUE_CHARS)))
            }
            if (el.checked != null) {
                sb.append(if (el.checked) " [on]" else " [off]")
            }
            if (!el.enabled) {
                sb.append(" (disabled)")
            }
            if (!el.layer.isNullOrBlank()) {
                sb.append(" (in open ${el.layer})")
            }
            if (el.covered) {
                sb.append(" (behind another window: press it by number)")
            }
            if (el.focused && !el.isSecure) {
                sb.append(" (keyboard focus)")
            }
            sb.append(" @$cx,$cy")
            out.add(sb.toString())
        }
        return out
    }

    /**
     * Compact state summary for decision / readback checks. Never exposes secret fields.
     */
    fun stateText(limit: Int = 40): String {
        val parts = mutableListOf<String>()
        for (el in elements.values.take(limit)) {
            val name = if (el.isSecure) "" else el.primaryName
            val value = el.value
            if (name.isEmpty() && value.isNullOrBlank() && el.checked == null) continue
            val sb = StringBuilder(
                if (name.isNotEmpty()) "${el.normalizedRole} ${ElementSanitizer.quote(name.take(40))}"
                else el.normalizedRole
            )
            if (!value.isNullOrBlank() && value != name) {
                if (el.isSecretNamed) {
                    sb.append(" = [hidden]")
                } else {
                    sb.append(" = ").append(ElementSanitizer.quote(value.take(ElementSanitizer.PROMPT_VALUE_CHARS)))
                }
            }
            if (el.checked != null) {
                sb.append(if (el.checked) " [on]" else " [off]")
            }
            parts.add(sb.toString())
        }
        return parts.joinToString("; ")
    }

    /**
     * Fingerprint used for per-step readback and repeat-guard change detection.
     */
    fun structuralFingerprint(): String = buildString {
        append(packageName ?: "")
        append('|')
        for ((_, el) in elements.entries.take(80)) {
            append(el.normalizedRole).append(':')
            if (!el.isSecure) append(el.primaryName.take(32))
            append(':')
            if (!el.isSecretNamed) append(el.value?.take(32) ?: "")
            append(':').append(el.checked).append(':').append(el.focused)
            append('@').append(el.x / 16).append(',').append(el.y / 16).append(';')
        }
    }
}

object ElementSanitizer {
    const val MAX_ELEMENTS = 150
    const val MAX_TEXT = 200
    const val PROMPT_VALUE_CHARS = 60

    val SECURE_ROLES = setOf("axsecuretextfield", "securetextfield", "password text", "password")

    val SECRET_FIELD_NAME = Regex(
        """pass ?(?:word|code|phrase|wort)|passwd|\bpwd\b|\bpin\b|kennw|wachtw|mot de passe|contrase|\bsenha|""" +
            """\bcvv|\bcvc|\bcsc\b|security code|card ?(?:number|no\b|holder|details|code)|(?:credit|debit|bank) card|""" +
            """kartennummer|\biban\b|one[- ]time|\botp\b|verification code|\b2fa\b|密码|密碼|パスワード|비밀번호|인증번호|парол""",
        RegexOption.IGNORE_CASE
    )

    val TEXT_INPUT_ROLES = setOf(
        "textfield", "edittext", "textarea", "searchfield", "combobox", "password", "securetextfield"
    )

    val NON_TEXT_ROLES = setOf(
        "button", "imagebutton", "checkbox", "switch", "radiobutton", "menuitem",
        "link", "tab", "slider", "seekbar", "progressbar", "row", "cell"
    )

    /**
     * Clean invisible format marks (zero-width space, soft hyphen, bidi overrides) without
     * turning them into spaces so "Se\u200bnd" reads as "Send" for the safety gate.
     */
    fun cleanText(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            val type = Character.getType(ch)
            when {
                type == Character.FORMAT.toInt() -> continue
                ch.isISOControl() -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        val collapsed = sb.toString().trim().replace(Regex("\\s+"), " ").take(MAX_TEXT)
        return collapsed.ifEmpty { null }
    }

    fun quote(text: String): String {
        val escaped = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\t", "\\t")
        return "\"$escaped\""
    }

    /**
     * Sanitize an element before putting it in the table:
     * drops values/text on password fields and clips out-of-frame elements.
     */
    fun sanitize(el: UiElement, frameWidth: Int, frameHeight: Int): UiElement? {
        if (el.w <= 0 || el.h <= 0) return null
        if (el.centerX !in 0 until frameWidth || el.centerY !in 0 until frameHeight) return null
        if (el.isSecure) {
            return el.copy(
                title = null,
                label = null,
                placeholder = null,
                help = null,
                viewId = null,
                value = null,
                password = true
            )
        }
        val cleaned = el.copy(
            title = cleanText(el.title),
            label = cleanText(el.label),
            placeholder = cleanText(el.placeholder),
            help = cleanText(el.help),
            viewId = cleanText(el.viewId),
            value = cleanText(el.value),
            dialog = cleanText(el.dialog),
            ancestor = cleanText(el.ancestor)
        )
        return if (cleaned.isSecretNamed) cleaned.copy(value = null) else cleaned
    }

    fun normalizeNfkc(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)
}
