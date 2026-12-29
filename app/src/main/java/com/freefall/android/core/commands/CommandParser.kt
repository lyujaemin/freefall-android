package com.freefall.android.core.commands

import com.freefall.android.core.elements.ElementSanitizer
import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.elements.UiElement
import kotlin.math.roundToInt

/**
 * Parsed command from Freefall's line-by-line streaming grammar.
 */
sealed class ParseResult {
    data class Parsed(val command: Command) : ParseResult()
    data class Rejected(val raw: String, val reason: String, val index: Int) : ParseResult()
    data class Prose(val text: String) : ParseResult()
}

data class Command(
    val verb: String,
    val args: Map<String, Any?>,
    val raw: String,
    val index: Int = 0,
    val source: String? = null
) {
    val isMutating: Boolean get() = verb in CommandGrammar.MUTATING_VERBS
    val isElementCommand: Boolean get() = verb in CommandGrammar.ELEMENT_VERBS
    val isShowCommand: Boolean get() = verb in CommandGrammar.SHOW_VERBS
    val isGuideSafe: Boolean get() = verb in CommandGrammar.GUIDE_VERBS

    val element: UiElement? get() = args["element"] as? UiElement
    val elementId: Int? get() = args["el"] as? Int
    val textArg: String? get() = args["text"] as? String

    fun describe(): String {
        val el = element
        return if (el != null) "$raw (${el.describe()})" else raw
    }
}

object CommandGrammar {
    const val MAX_WAIT_MS = 10_000
    const val MAX_TYPE_CHARS = 2_000
    const val MAX_OPEN_CHARS = 200
    const val MAX_LABEL_CHARS = 120
    const val MAX_ANSWER_CHARS = 4_000
    const val MAX_CARD_CHARS = 600
    const val MAX_ELEMENT_ID = 100_000
    const val MAX_ACT_LINES = 12
    const val MAX_STROKES_PER_TURN = 6

    val DRAW_SHAPES = setOf(
        "box", "highlight", "circle", "ellipse", "line", "arrow",
        "stroke", "step", "label", "card", "text", "pen", "marker", "erase", "answer"
    )
    val DRAW_VERBS = DRAW_SHAPES + "clear"
    val ELEMENT_DRAW_VERBS = setOf("box", "highlight", "circle", "ellipse", "arrow", "step", "label", "card", "answer")
        .map { "el_$it" }.toSet()
    val ALL_DRAW_VERBS = DRAW_VERBS + ELEMENT_DRAW_VERBS

    val ELEMENT_VERBS = setOf("el_press", "el_type", "el_focus")
    const val NAMED_VERB = "el_named"
    val SHOW_VERBS = setOf("point_at", "el_point") + ALL_DRAW_VERBS
    val GUIDE_VERBS = setOf("say", "done", "note", "task", "wait", "inspect") + SHOW_VERBS
    val MUTATING_VERBS = setOf(
        "click", "double", "longpress", "drag", "scroll", "type", "press", "open", NAMED_VERB
    ) + ELEMENT_VERBS

    val VERB_ALIASES = mapOf(
        "tap" to "click",
        "doubleclick" to "double",
        "double_click" to "double",
        "dblclick" to "double",
        "long_press" to "longpress",
        "longclick" to "longpress",
        "swipe" to "drag",
        "mouse_move" to "move",
        "hover" to "move",
        "key" to "press",
        "hotkey" to "press",
        "keypress" to "press",
        "sleep" to "wait",
        "finish" to "done",
        "write" to "type",
        "rect" to "box",
        "rectangle" to "box",
        "oval" to "ellipse",
        "polyline" to "stroke",
        "highlighter" to "marker",
        "badge" to "step",
        "eraser" to "erase",
        "callout" to "card"
    )

    val KNOWN_VERBS = setOf(
        "move", "click", "double", "longpress", "drag", "scroll", "type", "press",
        "wait", "inspect", "say", "done", "task", "note", "point", "focus", "open", "ink"
    ) + DRAW_VERBS

    val ALLOWED_KEYS = setOf(
        "back", "home", "recents", "overview", "notifications", "quick_settings",
        "return", "enter", "tab", "escape", "esc", "space", "backspace", "delete", "del",
        "up", "down", "left", "right", "volume_up", "volume_down", "search", "power_dialog",
        "undo", "copy", "paste", "select_all", "reload", "find", "forward", "new_tab", "close_tab"
    )

    val NAMED_ROLE_WORDS = setOf(
        "button", "link", "tab", "checkbox", "switch", "radio", "menuitem",
        "popup", "field", "textfield", "row", "item", "icon"
    )

    val DRAW_COLORS = setOf(
        "red", "orange", "yellow", "green", "mint", "teal", "cyan", "blue",
        "indigo", "purple", "pink", "brown", "gray", "white", "black"
    )

    /**
     * Freefall v0.4.0 security rule: overlay drawings/answers must NEVER ask the user
     * to enter a password, PIN, or OTP (prevents spoofed credential-phishing prompts).
     */
    private val ASKS_FOR_SECRET = Regex(
        """\b(?:enter|type|give|send|share|tell|provide|paste|input|write|re-?enter|confirm|submit|say|read out|what(?:'s| is))\b[^.\n]{0,30}?\b(?:password|passcode|passphrase|pin|(?:verification|security|one[- ]time|2fa|login|sms|authentication) code)s?\b|""" +
            """(?:비밀번호|패스워드|핀번호|인증번호|보안코드)\s*(?:를|을)?\s*(?:입력|알려|보내|붙여)""",
        RegexOption.IGNORE_CASE
    )

    private val MD_LINK = Regex("""\[([^\]\n]*)\]\(([^)\n]*)\)""")
    private val AUTOLINK = Regex("""<([a-zA-Z][a-zA-Z0-9+.-]*:[^>\s]*)>""")

    fun asksForSecret(text: String): Boolean = ASKS_FOR_SECRET.containsMatchIn(text)

    fun stripMarkdownLinks(text: String): String =
        AUTOLINK.replace(MD_LINK.replace(text, "$1"), "$1")
}

/**
 * Incremental line-by-line parser for streaming LLM output.
 * Executes commands as soon as each newline completes, strips `<think>...</think>`
 * reasoning blocks, and validates `#N` element references against the current table.
 */
class LineParser(
    private val elements: ElementTable? = null,
    private val frameWidth: Int = 1080,
    private val frameHeight: Int = 2400,
    private val norm1000: Boolean = false,
    private val allowNamedPress: Boolean = true
) {
    private val buffer = StringBuilder()
    private var inThinkBlock = false
    private var inCodeFence = false
    private var lineIndex = 0
    val prose = mutableListOf<String>()

    fun feed(chunk: String): List<ParseResult> {
        buffer.append(chunk)
        val out = mutableListOf<ParseResult>()
        while (true) {
            val nl = buffer.indexOf('\n')
            if (nl < 0) break
            val line = buffer.substring(0, nl)
            buffer.delete(0, nl + 1)
            processLine(line)?.let { out.add(it) }
        }
        return out
    }

    fun finish(): List<ParseResult> {
        if (buffer.isEmpty()) return emptyList()
        val remaining = buffer.toString()
        buffer.clear()
        val result = processLine(remaining)
        return if (result != null) listOf(result) else emptyList()
    }

    private fun processLine(rawLine: String): ParseResult? {
        var line = rawLine.trimEnd('\r')
        // Handle inline reasoning blocks (<think> ... </think>)
        if (inThinkBlock) {
            val closeIdx = line.indexOf("</think>", ignoreCase = true)
            if (closeIdx < 0) return null
            inThinkBlock = false
            line = line.substring(closeIdx + "</think>".length)
        }
        while (true) {
            val openIdx = line.indexOf("<think>", ignoreCase = true)
            if (openIdx < 0) break
            val closeIdx = line.indexOf("</think>", openIdx + 7, ignoreCase = true)
            if (closeIdx >= 0) {
                line = line.substring(0, openIdx) + line.substring(closeIdx + "</think>".length)
            } else {
                line = line.substring(0, openIdx)
                inThinkBlock = true
                break
            }
        }

        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("```")) {
            inCodeFence = !inCodeFence
            return null
        }

        val idx = lineIndex++
        val parsed = CommandParser.parseLine(
            line = trimmed,
            index = idx,
            elements = elements,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            norm1000 = norm1000,
            allowNamedPress = allowNamedPress
        )
        if (parsed is ParseResult.Prose) {
            prose.add(parsed.text)
            return null
        }
        return parsed
    }
}

object CommandParser {
    private val PREFIX_RE = Regex("""^\s*(?:[-*•>]+\s*|\d+[.)]\s+|`+)*""")
    private val CALL_STYLE_RE = Regex("""^([A-Za-z_]+)\((.*)\)\s*;?$""")
    private val ELEMENT_RE = Regex("""^#(\d{1,6})\b(.*)$""", RegexOption.DOT_MATCHES_ALL)
    private val NAMED_RE = Regex("""^(?:([A-Za-z][A-Za-z _-]{0,20}?)\s+)?("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*')\s*$""", RegexOption.DOT_MATCHES_ALL)
    private val QUOTED_RE = Regex("""^("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*')$""", RegexOption.DOT_MATCHES_ALL)
    private val TYPE_ECHO_RE = Regex("""^("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*')\s+(on .*)$""", RegexOption.DOT_MATCHES_ALL)
    private val ECHO_STATUS_RE = Regex("""\s*\([^()\r\n]{1,300}\)$""")
    private val ECHO_RE = Regex("""^on [a-z][a-z ]{0,40}?(?: (?:in )?"(?:[^"\\]|\\.)*")?$""")
    private val NUM_RE = Regex("""^-?\d+(?:\.\d+)?$""")
    private val HEX_COLOR_RE = Regex("""^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$""")
    private val ID_RE = Regex("""^@([A-Za-z0-9_-]{1,24})$""")

    fun parseLine(
        line: String,
        index: Int = 0,
        elements: ElementTable? = null,
        frameWidth: Int = 1080,
        frameHeight: Int = 2400,
        norm1000: Boolean = false,
        allowNamedPress: Boolean = true
    ): ParseResult {
        val cleaned = cleanLine(line)
        if (cleaned.isEmpty()) return ParseResult.Prose(line)

        val parts = cleaned.split(Regex("\\s+"), limit = 2)
        val rawVerbWord = parts[0]
        var rest = parts.getOrNull(1)?.trim() ?: ""

        var verbRaw = rawVerbWord.lowercase()
        if (verbRaw == "ink" && rest.isNotEmpty()) {
            val sub = rest.split(Regex("\\s+"), limit = 2)
            verbRaw = sub[0].lowercase()
            rest = sub.getOrNull(1)?.trim() ?: ""
        }
        val verb = CommandGrammar.VERB_ALIASES[verbRaw] ?: verbRaw
        if (verb !in CommandGrammar.KNOWN_VERBS) {
            return ParseResult.Prose(line)
        }

        fun reject(reason: String) = ParseResult.Rejected(raw = cleaned, reason = reason, index = index)
        fun scaleX(v: Int): Int = if (norm1000) ((v * frameWidth) / 1000.0).roundToInt() else v
        fun scaleY(v: Int): Int = if (norm1000) ((v * frameHeight) / 1000.0).roundToInt() else v

        // Element commands: press #N, click #N, type #N "text", focus #N, point #N "label"
        if (verb in setOf("press", "click", "type", "focus", "point") && rest.startsWith("#")) {
            return parseElementLine(verb, rest, cleaned, index, elements)
        }

        // Named control press: press "Save", click button "Next"
        if (allowNamedPress && verb in setOf("press", "click")) {
            val named = parseNamedLine(rest, cleaned, index)
            if (named != null) return named
        }

        return when (verb) {
            "click", "double", "longpress", "move" -> {
                val tokens = splitTokens(rest)
                val nums = parseNums(tokens, 2) ?: return reject("$verb needs X Y coordinates")
                val x = scaleX(nums[0]).coerceIn(0, frameWidth - 1)
                val y = scaleY(nums[1]).coerceIn(0, frameHeight - 1)
                val count = if (verb == "double") 2 else tokens.drop(2).firstOrNull { it.startsWith("x") }
                    ?.removePrefix("x")?.toIntOrNull()?.coerceIn(1, 3) ?: 1
                val canonical = when (verb) {
                    "double" -> "double $x $y"
                    "longpress" -> "longpress $x $y"
                    "move" -> "move $x $y"
                    else -> if (count > 1) "click $x $y x$count" else "click $x $y"
                }
                ParseResult.Parsed(
                    Command(
                        verb = verb,
                        args = mapOf("x" to x, "y" to y, "count" to count),
                        raw = canonical,
                        index = index,
                        source = if (norm1000) cleaned else null
                    )
                )
            }

            "drag" -> {
                val tokens = splitTokens(rest)
                val nums = parseNums(tokens, 4) ?: return reject("drag needs X1 Y1 X2 Y2")
                val x1 = scaleX(nums[0]).coerceIn(0, frameWidth - 1)
                val y1 = scaleY(nums[1]).coerceIn(0, frameHeight - 1)
                val x2 = scaleX(nums[2]).coerceIn(0, frameWidth - 1)
                val y2 = scaleY(nums[3]).coerceIn(0, frameHeight - 1)
                val durationMs = tokens.getOrNull(4)?.toIntOrNull()?.coerceIn(80, 3000) ?: 350
                ParseResult.Parsed(
                    Command(
                        verb = "drag",
                        args = mapOf("x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "durationMs" to durationMs),
                        raw = "drag $x1 $y1 $x2 $y2",
                        index = index,
                        source = if (norm1000) cleaned else null
                    )
                )
            }

            "scroll" -> {
                val tokens = splitTokens(rest)
                val nums = parseNums(tokens, 4) ?: return reject("scroll needs X Y DX DY")
                val x = scaleX(nums[0]).coerceIn(0, frameWidth - 1)
                val y = scaleY(nums[1]).coerceIn(0, frameHeight - 1)
                val dx = if (norm1000) ((nums[2] * frameWidth) / 1000.0).roundToInt() else nums[2]
                val dy = if (norm1000) ((nums[3] * frameHeight) / 1000.0).roundToInt() else nums[3]
                if (dx == 0 && dy == 0) return reject("scroll needs non-zero DX or DY")
                ParseResult.Parsed(
                    Command(
                        verb = "scroll",
                        args = mapOf("x" to x, "y" to y, "dx" to dx, "dy" to dy),
                        raw = "scroll $x $y $dx $dy",
                        index = index,
                        source = if (norm1000) cleaned else null
                    )
                )
            }

            "type" -> {
                val text = extractQuotedOrPlain(rest, allowUnquoted = true)
                    ?: return reject("type needs text")
                if (text.isEmpty()) return reject("type needs text")
                if (text.length > CommandGrammar.MAX_TYPE_CHARS) {
                    return reject("type text longer than ${CommandGrammar.MAX_TYPE_CHARS} chars")
                }
                ParseResult.Parsed(
                    Command(
                        verb = "type",
                        args = mapOf("text" to text),
                        raw = "type ${ElementSanitizer.quote(text)}",
                        index = index
                    )
                )
            }

            "press" -> {
                val combo = rest.lowercase().replace(Regex("\\s+"), "+")
                val keys = combo.split('+').map { normalizeKey(it) }.filter { it.isNotEmpty() }
                if (keys.isEmpty()) return reject("press needs a key or #N")
                val canonical = keys.joinToString("+")
                ParseResult.Parsed(
                    Command(
                        verb = "press",
                        args = mapOf("keys" to keys, "combo" to canonical),
                        raw = "press $canonical",
                        index = index
                    )
                )
            }

            "wait" -> {
                val ms = rest.split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull()?.roundToInt()
                    ?: return reject("wait needs milliseconds")
                if (ms !in 1..CommandGrammar.MAX_WAIT_MS) {
                    return reject("wait must be 1..${CommandGrammar.MAX_WAIT_MS} ms")
                }
                ParseResult.Parsed(Command("wait", mapOf("ms" to ms), "wait $ms", index))
            }

            "inspect" -> {
                val nums = parseNums(splitTokens(rest), 4) ?: return reject("inspect needs X Y W H")
                val x = scaleX(nums[0]).coerceIn(0, frameWidth - 1)
                val y = scaleY(nums[1]).coerceIn(0, frameHeight - 1)
                val w = scaleX(nums[2]).coerceAtLeast(16)
                val h = scaleY(nums[3]).coerceAtLeast(16)
                ParseResult.Parsed(
                    Command("inspect", mapOf("x" to x, "y" to y, "w" to w, "h" to h), "inspect $x $y $w $h", index)
                )
            }

            "open" -> {
                val target = extractQuotedOrPlain(rest, allowUnquoted = true)?.trim()
                    ?: return reject("open needs an app name or URL")
                if (target.isEmpty() || target.length > CommandGrammar.MAX_OPEN_CHARS) {
                    return reject("invalid open target")
                }
                ParseResult.Parsed(
                    Command("open", mapOf("target" to target), "open ${ElementSanitizer.quote(target)}", index)
                )
            }

            "say" -> {
                val text = extractQuotedThenTrimProse(rest) ?: return reject("say needs text")
                if (text.isEmpty()) return reject("say needs text")
                ParseResult.Parsed(
                    Command("say", mapOf("text" to text), "say ${ElementSanitizer.quote(text)}", index)
                )
            }

            "done" -> {
                val summary = if (rest.isEmpty()) "Done." else extractQuotedThenTrimProse(rest) ?: rest
                ParseResult.Parsed(
                    Command("done", mapOf("text" to summary), "done ${ElementSanitizer.quote(summary)}", index)
                )
            }

            "note" -> {
                val text = extractQuotedOrPlain(rest, allowUnquoted = true)?.trim()
                    ?: return reject("note needs text")
                ParseResult.Parsed(
                    Command("note", mapOf("text" to text), "note ${ElementSanitizer.quote(text)}", index)
                )
            }

            "task" -> {
                val sub = rest.split(Regex("\\s+"), limit = 2)
                val action = sub.getOrNull(0)?.lowercase()
                val arg = sub.getOrNull(1)?.trim() ?: ""
                if (action !in setOf("add", "activate", "done") || arg.isEmpty()) {
                    return reject("task needs add/activate/done and an argument")
                }
                val cleanArg = unquote(arg)
                ParseResult.Parsed(
                    Command("task", mapOf("action" to action, "arg" to cleanArg), "task $action ${ElementSanitizer.quote(cleanArg)}", index)
                )
            }

            "point" -> {
                val tokens = splitTokens(rest)
                val nums = parseNums(tokens, 2) ?: return reject("point needs X Y or #N")
                val x = scaleX(nums[0]).coerceIn(0, frameWidth - 1)
                val y = scaleY(nums[1]).coerceIn(0, frameHeight - 1)
                val label = extractFirstQuoted(rest)?.take(CommandGrammar.MAX_LABEL_CHARS) ?: ""
                if (CommandGrammar.asksForSecret(label)) return reject("overlay label cannot request credentials")
                val canonical = if (label.isNotEmpty()) "point $x $y ${ElementSanitizer.quote(label)}" else "point $x $y"
                ParseResult.Parsed(
                    Command("point_at", mapOf("x" to x, "y" to y, "label" to label), canonical, index)
                )
            }

            "clear" -> ParseResult.Parsed(Command("clear", emptyMap(), "clear", index))

            "erase" -> {
                val idMatch = ID_RE.matchEntire(rest.trim())
                if (idMatch != null) {
                    ParseResult.Parsed(Command("erase", mapOf("id" to idMatch.groupValues[1]), "erase @${idMatch.groupValues[1]}", index))
                } else {
                    ParseResult.Parsed(Command("clear", emptyMap(), "clear", index))
                }
            }

            "answer" -> {
                val rawText = extractQuotedOrPlain(rest, allowUnquoted = true)
                    ?: return reject("answer needs text")
                val cleanedAnswer = CommandGrammar.stripMarkdownLinks(rawText).take(CommandGrammar.MAX_ANSWER_CHARS)
                if (CommandGrammar.asksForSecret(cleanedAnswer)) {
                    return reject("answer card cannot ask for credentials")
                }
                ParseResult.Parsed(
                    Command("answer", mapOf("text" to cleanedAnswer), "answer ${ElementSanitizer.quote(cleanedAnswer)}", index)
                )
            }

            in CommandGrammar.DRAW_SHAPES -> parseDrawShape(verb, rest, cleaned, index, elements, frameWidth, frameHeight, norm1000)

            else -> ParseResult.Prose(line)
        }
    }

    private fun parseElementLine(
        verb: String,
        rest: String,
        cleaned: String,
        index: Int,
        elements: ElementTable?
    ): ParseResult {
        fun reject(reason: String) = ParseResult.Rejected(cleaned, reason, index)
        val m = ELEMENT_RE.matchEntire(rest) ?: return reject("$verb needs #N")
        val n = m.groupValues[1].toIntOrNull() ?: return reject("invalid element number")
        if (n !in 1..CommandGrammar.MAX_ELEMENT_ID) return reject("no element #$n in the table")
        var tail = m.groupValues[2].trim()

        val el = elements?.get(n)
        // v0.4.0 safety check (#378): if the model echoed an element description or quoted name,
        // verify it actually matches #N; refuse immediately if #N is a different control!
        if (el != null && verb != "point" && tail.isNotEmpty()) {
            val typeMatch = if (verb == "type") TYPE_ECHO_RE.matchEntire(tail) else null
            val echoWords = typeMatch?.groupValues?.get(2) ?: if (verb != "type") tail else ""
            if (echoWords.isNotEmpty()) {
                val echoMatches = checkEchoMatches(echoWords, el, allowBareQuote = verb in setOf("press", "click"))
                if (echoMatches == false) {
                    val said = ECHO_STATUS_RE.replace(echoWords, "").removePrefix("on ").take(80)
                    return reject("line says #$n is $said, but #$n is ${el.describe()} now; nothing was sent")
                }
                if (echoMatches == true) {
                    tail = typeMatch?.groupValues?.get(1) ?: ""
                }
            }
        }

        if (elements == null) return reject("no element table this turn; use coordinates")
        if (el == null) return reject("no element #$n in the table")

        val kind = when (verb) {
            "point" -> "el_point"
            "press", "click" -> "el_press"
            "focus" -> "el_focus"
            "type" -> "el_type"
            else -> return reject("unsupported element verb $verb")
        }
        if (kind !in setOf("el_focus", "el_point") && !el.enabled) {
            return reject("element #$n is disabled")
        }

        val args = mutableMapOf<String, Any?>(
            "el" to n,
            "element" to el,
            "table" to elements.tableId
        )

        val canonical = when (kind) {
            "el_point" -> {
                val label = if (tail.isEmpty()) el.primaryName.take(CommandGrammar.MAX_LABEL_CHARS)
                else unquote(tail.removePrefix(":").trim()).take(CommandGrammar.MAX_LABEL_CHARS)
                if (CommandGrammar.asksForSecret(label)) return reject("overlay label cannot request credentials")
                args["label"] = label
                if (label.isNotEmpty()) "point #$n ${ElementSanitizer.quote(label)}" else "point #$n"
            }

            "el_press" -> {
                if (tail.isNotEmpty()) return reject("press #$n takes no extra options")
                "press #$n"
            }

            "el_focus" -> {
                if (tail.isNotEmpty()) return reject("focus #$n takes no extra options")
                "focus #$n"
            }

            "el_type" -> {
                val textBody = tail.removePrefix(":").trim()
                if (!QUOTED_RE.matches(textBody)) return reject("""type #$n needs quoted text: type #$n "text"""")
                val text = unquote(textBody)
                if (text.isEmpty()) return reject("type needs text")
                if (text.length > CommandGrammar.MAX_TYPE_CHARS) {
                    return reject("type text longer than ${CommandGrammar.MAX_TYPE_CHARS} chars")
                }
                args["text"] = text
                "type #$n ${ElementSanitizer.quote(text)}"
            }

            else -> cleaned
        }

        return ParseResult.Parsed(Command(kind, args, canonical, index))
    }

    private fun parseNamedLine(rest: String, cleaned: String, index: Int): ParseResult? {
        val m = NAMED_RE.matchEntire(rest) ?: return null
        val roleRaw = m.groupValues[1].trim().lowercase()
        val role = if (roleRaw.isEmpty()) null else {
            if (roleRaw !in CommandGrammar.NAMED_ROLE_WORDS) {
                return ParseResult.Rejected(cleaned, "unknown role '$roleRaw' in named press", index)
            }
            roleRaw
        }
        val name = unquote(m.groupValues[2]).trim().replace(Regex("\\s+"), " ")
        if (name.isEmpty()) return ParseResult.Rejected(cleaned, """press "Name" needs a name""", index)
        val canonical = if (role != null) "press $role ${ElementSanitizer.quote(name)}" else "press ${ElementSanitizer.quote(name)}"
        return ParseResult.Parsed(
            Command(
                verb = CommandGrammar.NAMED_VERB,
                args = mapOf("name" to name, "role" to role),
                raw = canonical,
                index = index
            )
        )
    }

    private fun parseDrawShape(
        shape: String,
        rest: String,
        cleaned: String,
        index: Int,
        elements: ElementTable?,
        frameWidth: Int,
        frameHeight: Int,
        norm1000: Boolean
    ): ParseResult {
        fun reject(reason: String) = ParseResult.Rejected(cleaned, reason, index)
        fun scaleX(v: Int): Int = if (norm1000) ((v * frameWidth) / 1000.0).roundToInt() else v
        fun scaleY(v: Int): Int = if (norm1000) ((v * frameHeight) / 1000.0).roundToInt() else v

        val options = parseDrawOptions(rest)
        val quotedText = extractFirstQuoted(rest)
        if (quotedText != null && CommandGrammar.asksForSecret(quotedText)) {
            return reject("overlay drawing cannot ask for credentials")
        }

        // Element-anchored drawing: box #N "label", circle #N, arrow #N, step 1 #N "label"
        val elemMatch = Regex("""#(\d{1,6})\b""").find(rest)
        if (elemMatch != null && shape in setOf("box", "highlight", "circle", "ellipse", "arrow", "step", "label", "card")) {
            val n = elemMatch.groupValues[1].toIntOrNull() ?: return reject("invalid element id")
            val el = elements?.get(n) ?: return reject("no element #$n in the table")
            val args = mutableMapOf<String, Any?>(
                "shape" to shape,
                "el" to n,
                "element" to el,
                "x" to el.x,
                "y" to el.y,
                "w" to el.w,
                "h" to el.h,
                "label" to (quotedText?.take(if (shape == "card") CommandGrammar.MAX_CARD_CHARS else CommandGrammar.MAX_LABEL_CHARS) ?: "")
            )
            if (shape == "step") {
                val k = splitTokens(rest).firstOrNull()?.toIntOrNull()?.coerceIn(1, 99) ?: 1
                args["step"] = k
            }
            args.putAll(options)
            return ParseResult.Parsed(Command("el_$shape", args, cleaned, index))
        }

        val numTokens = extractLeadingNumbers(rest)
        val args = mutableMapOf<String, Any?>("shape" to shape)
        args.putAll(options)

        when (shape) {
            "box", "highlight", "ellipse" -> {
                if (numTokens.size < 4) return reject("$shape needs X Y W H")
                args["x"] = scaleX(numTokens[0]).coerceIn(0, frameWidth - 1)
                args["y"] = scaleY(numTokens[1]).coerceIn(0, frameHeight - 1)
                args["w"] = scaleX(numTokens[2]).coerceAtLeast(4)
                args["h"] = scaleY(numTokens[3]).coerceAtLeast(4)
                args["label"] = quotedText?.take(CommandGrammar.MAX_LABEL_CHARS) ?: ""
            }

            "circle" -> {
                if (numTokens.size < 3) return reject("circle needs X Y R")
                args["x"] = scaleX(numTokens[0]).coerceIn(0, frameWidth - 1)
                args["y"] = scaleY(numTokens[1]).coerceIn(0, frameHeight - 1)
                args["r"] = scaleX(numTokens[2]).coerceAtLeast(6)
                args["label"] = quotedText?.take(CommandGrammar.MAX_LABEL_CHARS) ?: ""
            }

            "line", "arrow" -> {
                if (numTokens.size < 4) return reject("$shape needs X1 Y1 X2 Y2")
                val x1 = scaleX(numTokens[0]).coerceIn(0, frameWidth - 1)
                val y1 = scaleY(numTokens[1]).coerceIn(0, frameHeight - 1)
                val x2 = scaleX(numTokens[2]).coerceIn(0, frameWidth - 1)
                val y2 = scaleY(numTokens[3]).coerceIn(0, frameHeight - 1)
                if (x1 == x2 && y1 == y2) return reject("$shape start and end cannot be the same pixel")
                args["x1"] = x1
                args["y1"] = y1
                args["x2"] = x2
                args["y2"] = y2
                args["label"] = quotedText?.take(CommandGrammar.MAX_LABEL_CHARS) ?: ""
            }

            "step" -> {
                if (numTokens.size < 3) return reject("step needs K X Y")
                args["step"] = numTokens[0].coerceIn(1, 99)
                args["x"] = scaleX(numTokens[1]).coerceIn(0, frameWidth - 1)
                args["y"] = scaleY(numTokens[2]).coerceIn(0, frameHeight - 1)
                args["label"] = quotedText?.take(CommandGrammar.MAX_LABEL_CHARS) ?: ""
            }

            "label", "card", "text" -> {
                if (numTokens.size < 2) return reject("$shape needs X Y \"text\"")
                val maxLen = if (shape == "card") CommandGrammar.MAX_CARD_CHARS else CommandGrammar.MAX_LABEL_CHARS
                val txt = quotedText?.let { CommandGrammar.stripMarkdownLinks(it).take(maxLen) }
                    ?: return reject("$shape needs quoted text")
                args["x"] = scaleX(numTokens[0]).coerceIn(0, frameWidth - 1)
                args["y"] = scaleY(numTokens[1]).coerceIn(0, frameHeight - 1)
                args["text"] = txt
            }

            "stroke", "pen", "marker" -> {
                if (numTokens.size < 4 || numTokens.size % 2 != 0) {
                    return reject("$shape needs pairs of coordinates")
                }
                val pts = mutableListOf<Pair<Int, Int>>()
                if (shape == "stroke") {
                    for (i in numTokens.indices step 2) {
                        pts.add(scaleX(numTokens[i]).coerceIn(0, frameWidth - 1) to scaleY(numTokens[i + 1]).coerceIn(0, frameHeight - 1))
                    }
                } else {
                    var cx = scaleX(numTokens[0]).coerceIn(0, frameWidth - 1)
                    var cy = scaleY(numTokens[1]).coerceIn(0, frameHeight - 1)
                    pts.add(cx to cy)
                    for (i in 2 until numTokens.size step 2) {
                        cx = (cx + scaleX(numTokens[i])).coerceIn(0, frameWidth - 1)
                        cy = (cy + scaleY(numTokens[i + 1])).coerceIn(0, frameHeight - 1)
                        pts.add(cx to cy)
                    }
                }
                args["points"] = pts.take(48)
            }
        }

        return ParseResult.Parsed(Command(shape, args, cleaned, index))
    }

    private fun parseDrawOptions(rest: String): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        // Strip quoted strings before scanning trailing flags.
        val withoutQuotes = rest.replace(Regex(""""(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'"""), " ")
        for (tok in withoutQuotes.split(Regex("\\s+"))) {
            if (tok.isEmpty()) continue
            val low = tok.lowercase()
            when {
                ID_RE.matches(tok) -> out["id"] = tok.removePrefix("@")
                low.startsWith("id=") -> out["id"] = tok.substring(3).take(24)
                low.startsWith("color=") -> {
                    val c = tok.substring(6).lowercase()
                    if (c in CommandGrammar.DRAW_COLORS || HEX_COLOR_RE.matches(c)) out["color"] = c
                }
                low in CommandGrammar.DRAW_COLORS -> out["color"] = low
                low == "keep" -> out["keep"] = true
                low == "straight" -> out["straight"] = true
                low.startsWith("width=") -> tok.substring(6).toIntOrNull()?.coerceIn(1, 24)?.let { out["width"] = it }
                low.startsWith("speed=") -> out["speed"] = low.substring(6)
            }
        }
        return out
    }

    private fun checkEchoMatches(tail: String, el: UiElement, allowBareQuote: Boolean): Boolean? {
        if (allowBareQuote && QUOTED_RE.matches(tail)) {
            val expected = el.primaryName
            val said = unquote(tail)
            return expected.isNotEmpty() && (said == expected || said == expected.take(80))
        }
        val mine = "on ${el.describe()}"
        val bare = ECHO_STATUS_RE.replace(tail, "")
        if (tail == mine || bare == mine) return true
        return if (ECHO_RE.matches(bare)) false else null
    }

    private fun cleanLine(line: String): String {
        val smartFixed = line
            .replace('“', '"').replace('”', '"').replace('„', '"')
            .replace('‘', '\'').replace('’', '\'')
            .trim()
        var s = PREFIX_RE.replaceFirst(smartFixed, "").trimEnd('`').trim()
        val callMatch = CALL_STYLE_RE.matchEntire(s)
        if (callMatch != null) {
            s = "${callMatch.groupValues[1]} ${callMatch.groupValues[2]}"
        }
        return s
    }

    private fun splitTokens(s: String): List<String> =
        s.replace(',', ' ').trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun parseNums(tokens: List<String>, count: Int): List<Int>? {
        if (tokens.size < count) return null
        val out = mutableListOf<Int>()
        for (i in 0 until count) {
            if (!NUM_RE.matches(tokens[i])) return null
            val v = tokens[i].toDoubleOrNull() ?: return null
            out.add(v.roundToInt())
        }
        return out
    }

    private fun extractLeadingNumbers(s: String): List<Int> {
        val out = mutableListOf<Int>()
        for (tok in splitTokens(s)) {
            if (NUM_RE.matches(tok)) {
                tok.toDoubleOrNull()?.roundToInt()?.let { out.add(it) }
            } else {
                break
            }
        }
        return out
    }

    private fun extractFirstQuoted(s: String): String? {
        val m = Regex(""""(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'""").find(s) ?: return null
        return unquote(m.value)
    }

    private fun extractQuotedOrPlain(s: String, allowUnquoted: Boolean): String? {
        val t = s.trim()
        if (t.isEmpty()) return null
        if (t.length >= 2 && (t.first() == '"' || t.first() == '\'') && t.last() == t.first()) {
            return unquote(t)
        }
        return if (allowUnquoted) t else null
    }

    /**
     * Prevents trailing model reasoning after a closed quote (`say "Done." - checking...`)
     * from leaking to the user.
     */
    private fun extractQuotedThenTrimProse(s: String): String? {
        val t = s.trim()
        if (t.isEmpty()) return null
        if (t.first() == '"' || t.first() == '\'') {
            val q = t.first()
            var i = 1
            while (i < t.length) {
                if (t[i] == '\\') {
                    i += 2
                    continue
                }
                if (t[i] == q) {
                    return unquote(t.substring(0, i + 1))
                }
                i++
            }
            return unquote(t.substring(1))
        }
        return t
    }

    fun unquote(text: String): String {
        val s = text.trim()
        if (s.length >= 2 && s.first() == s.last() && (s.first() == '"' || s.first() == '\'')) {
            val inner = s.substring(1, s.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val ch = inner[i]
                if (ch == '\\' && i + 1 < inner.length) {
                    when (val nxt = inner[i + 1]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        '"' -> sb.append('"')
                        '\'' -> sb.append('\'')
                        '\\' -> sb.append('\\')
                        else -> sb.append('\\').append(nxt)
                    }
                    i += 2
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
        return s
    }

    private fun normalizeKey(raw: String): String = when (raw.trim().lowercase()) {
        "ret", "enter", "return" -> "return"
        "esc", "escape" -> "escape"
        "del", "delete" -> "delete"
        "bs", "backspace" -> "backspace"
        "cmd", "command", "meta", "super", "win" -> "cmd"
        "ctrl", "control" -> "control"
        "opt", "option", "alt" -> "alt"
        "back", "navigate_back" -> "back"
        "home", "navigate_home" -> "home"
        "recents", "overview", "recent" -> "recents"
        "notifications", "notif" -> "notifications"
        "quick_settings", "quicksettings" -> "quick_settings"
        else -> raw.trim().lowercase()
    }
}
