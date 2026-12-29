package com.freefall.android.core.commands

import com.freefall.android.core.elements.ElementSanitizer
import com.freefall.android.core.elements.ElementTable
import java.text.Normalizer
import kotlin.math.roundToInt

/**
 * Instant commands matched locally in ~1 ms with ZERO model call and ZERO API key.
 * Modeled directly after Freefall v0.4.0 `instant.py`, extended with native Korean
 * and Android system navigation commands alongside English and Spanish.
 *
 * Every matched command still flows through the exact same SafetyGate and InputMode.
 */
data class InstantIntent(
    val kind: String, // open | scroll | press | type | repeat | element | stop
    val text: String = "",
    val keys: List<String> = emptyList(),
    val dx: Int = 0,
    val dy: Int = 0,
    val pages: Double = 0.0,
    val scale: Double = 1.0,
    val elementId: Int = 0
)

data class LastScroll(
    val timestampMs: Long,
    val dx: Int,
    val dy: Int
)

object InstantCommandMatcher {
    const val REPEAT_WINDOW_MS = 15_000L
    const val NOTCH_PX = 180
    const val DEFAULT_NOTCHES = 3
    const val MAX_NOTCHES = 30
    const val PAGE_FRACTION = 0.78

    private val POLITE_PREFIX = Regex(
        """^(?:please\s+|hey\s+freefall[,\s]+|freefall[,\s]+|can you\s+|could you\s+|프리폴[,\s]+|제발\s+)""",
        RegexOption.IGNORE_CASE
    )
    private val PLEASE_SUFFIX = Regex("""\s*(?:please|해줘|해주세요|해\s*줘|좀)[.!]*$""", RegexOption.IGNORE_CASE)

    private val TASKY = Regex(
        """\b(and|then|in|into|on|onto|to|with|for|from|at|about|after|before|until|so|that|which|if)\b|[,;:!?]|(?:그리고|하고|해서|다음에|찾아서|검색해|보내)""",
        RegexOption.IGNORE_CASE
    )
    private val ARTICLE = Regex("""^(a|an|the|my|some|this|that|new)\b""", RegexOption.IGNORE_CASE)
    private val OPEN_NAME_RE = Regex("""^[\p{L}\p{N} .'&+~/_-]+$""")
    private val BARE_DOMAIN_RE = Regex("""^(?:https?://)?(?:[a-zA-Z0-9-]+\.)+(?:com|org|net|io|ai|dev|app|kr|co\.kr|run|gg|tv|me|edu|gov|jp|de|uk|fr)(?:/\S*)?$""", RegexOption.IGNORE_CASE)

    private val SCROLL_EN = Regex(
        """^scroll\s+(up|down)(?:\s+(?:by\s+)?(\d{1,3})(?:\s+(?:times|notches|steps|lines))?|\s+(a\s+(?:little\s+)?bit|a\s+little|a\s+lot|more))?$"""
    )
    private val PAGE_SCROLL_EN = Regex(
        """^(?:scroll|go|move)\s+(up|down)\s+(?:by\s+)?(?:(half)\s+(?:a\s+|of\s+a\s+)?|(a|one|two|three|four|five|\d{1,2})\s+(?:full\s+|whole\s+|entire\s+)?)(?:page|screen)s?$"""
    )
    private val PAGE_KEY_EN = Regex("""^page\s+(up|down)$""")
    private val REPEAT_EN = Regex(
        """^(?:(again|once\s+more|one\s+more\s+time|keep\s+going|keep\s+scrolling|scroll\s+more|more)|((?:a\s+)?(?:little|tiny|bit)(?:\s+bit)?\s+more))$"""
    )

    // Korean instant patterns
    private val SCROLL_KO = Regex("""^(?:화면\s*)?(?:스크롤\s*)?(아래로|밑으로|내려|내려줘|내려주세요|위로|올려|올려줘|올려주세요)(?:\s*(조금|많이|한\s*페이지|반\s*페이지))?$""")
    private val PAGE_SCROLL_KO = Regex("""^(?:(한|반|두)\s*)?페이지\s*(아래로|내려|내려줘|내려주세요|위로|올려|올려줘|올려주세요)$""")
    private val REPEAT_KO = Regex("""^(다시|한\s*번\s*더|더\s*내려|더\s*올려|계속)|(조금\s*더|살짝\s*더)$""")
    private val OPEN_KO = Regex("""^(.+?)\s*(?:앱\s*)?(?:열어(?:줘|주세요)?|열기|실행해(?:줘|주세요)?|실행|켜(?:줘|주세요)?)$""")
    private val PRESS_KO = Regex("""^["']?(.+?)["']?\s*(?:버튼\s*)?(?:눌러(?:줘|주세요)?|클릭해(?:줘|주세요)?|클릭|탭해(?:줘|주세요)?|탭)$""")
    private val TYPE_KO = Regex("""^["'](.+?)["']\s*(?:라고\s*)?(?:입력해(?:줘|주세요)?|입력|쳐(?:줘|주세요)?|적어(?:줘|주세요)?)$""")

    private val STOP_WORDS = setOf(
        "stop", "cancel", "never mind", "halt", "abort",
        "멈춰", "중지", "정지", "그만", "취소"
    )

    private val NUM_WORDS = mapOf("a" to 1, "one" to 1, "1" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5)

    fun match(
        text: String,
        lastScroll: LastScroll? = null,
        nowMs: Long = System.currentTimeMillis(),
        elements: ElementTable? = null
    ): InstantIntent? {
        if (text.isBlank() || '\n' in text.trim() || text.length > CommandGrammar.MAX_TYPE_CHARS + 16) {
            return null
        }

        var request = POLITE_PREFIX.replace(text.trim(), "").trim()
        request = PLEASE_SUFFIX.replace(request, "").trim().removeSuffix(",")
        if (request.isEmpty()) return null

        val normalizedLower = Normalizer.normalize(request, Normalizer.Form.NFC)
            .replace('’', '\'')
            .trim()
            .lowercase()

        // Immediate stop command
        if (normalizedLower.trimEnd('.', '!') in STOP_WORDS) {
            return InstantIntent("stop")
        }

        // Direct open URL or mailto (check before stripping trailing period)
        Regex("""^open\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(request)?.let { m ->
            val rest = m.groupValues[1].trim()
            val quoted = extractQuoted(rest)
            val candidate = quoted ?: rest
            if (quoted != null || candidate.none { it.isWhitespace() }) {
                resolveLink(candidate, hadQuotes = quoted != null)?.let { link ->
                    return InstantIntent("open", text = link)
                }
            }
        }

        val s = request.replace('’', '\'').trimEnd(' ', '.', '!').trim()
        if (s.isEmpty()) return null
        val low = Normalizer.normalize(s, Normalizer.Form.NFC).lowercase()

        // Android system navigation shortcuts (English + Korean + Spanish)
        when (low) {
            "back", "go back", "뒤로", "뒤로 가기", "뒤로가기", "atrás", "atras", "volver" ->
                return InstantIntent("press", keys = listOf("back"))
            "home", "go home", "홈", "홈으로", "홈 화면", "홈화면" ->
                return InstantIntent("press", keys = listOf("home"))
            "recents", "recent apps", "app switcher", "최근 앱", "최근앱" ->
                return InstantIntent("press", keys = listOf("recents"))
            "notifications", "open notifications", "알림창", "알림", "상단바 내려" ->
                return InstantIntent("press", keys = listOf("notifications"))
            "quick settings", "빠른 설정", "제어 센터" ->
                return InstantIntent("press", keys = listOf("quick_settings"))
            "reload", "refresh", "새로고침" ->
                return InstantIntent("press", keys = listOf("reload"))
            "undo", "실행 취소", "되돌리기", "deshacer" ->
                return InstantIntent("press", keys = listOf("undo"))
        }

        // Korean scroll / page / repeat / open / type / press
        SCROLL_KO.matchEntire(s)?.let { m ->
            val dir = m.groupValues[1]
            val amt = m.groupValues[2]
            val sign = if (dir in setOf("아래로", "밑으로", "내려", "내려줘")) 1 else -1
            return when (amt) {
                "한 페이지" -> InstantIntent("scroll", pages = sign * 1.0)
                "반 페이지" -> InstantIntent("scroll", pages = sign * 0.5)
                "조금" -> InstantIntent("scroll", dy = sign * NOTCH_PX)
                "많이" -> InstantIntent("scroll", dy = sign * 6 * NOTCH_PX)
                else -> InstantIntent("scroll", dy = sign * DEFAULT_NOTCHES * NOTCH_PX)
            }
        }
        PAGE_SCROLL_KO.matchEntire(s)?.let { m ->
            val mult = when (m.groupValues[1]) {
                "반" -> 0.5
                "두" -> 2.0
                else -> 1.0
            }
            val sign = if (m.groupValues[2] in setOf("아래로", "내려", "내려줘")) 1.0 else -1.0
            return InstantIntent("scroll", pages = sign * mult)
        }
        REPEAT_KO.matchEntire(s)?.let { m ->
            if (lastScroll != null && nowMs - lastScroll.timestampMs in 0..REPEAT_WINDOW_MS) {
                val scale = if (m.groupValues[2].isNotEmpty()) 0.5 else 1.0
                return InstantIntent("repeat", dx = lastScroll.dx, dy = lastScroll.dy, scale = scale)
            }
        }
        TYPE_KO.matchEntire(s)?.let { m ->
            val body = m.groupValues[1]
            if (body.isNotEmpty() && body.length <= CommandGrammar.MAX_TYPE_CHARS) {
                return InstantIntent("type", text = body)
            }
        }
        OPEN_KO.matchEntire(s)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotEmpty() && !TASKY.containsMatchIn(target)) {
                resolveLink(target, hadQuotes = false)?.let { return InstantIntent("open", text = it) }
                if (target.length <= 60 && target.split(Regex("\\s+")).size <= 3) {
                    return InstantIntent("open", text = target)
                }
            }
        }
        PRESS_KO.matchEntire(s)?.let { m ->
            val controlName = m.groupValues[1].trim()
            findUniqueElement(elements, controlName)?.let { id ->
                return InstantIntent("element", text = controlName, elementId = id)
            }
        }

        // English scroll / page / repeat
        SCROLL_EN.matchEntire(low)?.let { m ->
            val sign = if (m.groupValues[1] == "down") 1 else -1
            val numStr = m.groupValues[2]
            val word = m.groupValues[3]
            val notches = when {
                numStr.isNotEmpty() -> numStr.toIntOrNull()?.takeIf { it in 1..MAX_NOTCHES } ?: return null
                word.contains("lot") -> 8
                word == "more" -> DEFAULT_NOTCHES
                word.isNotEmpty() -> 1
                else -> DEFAULT_NOTCHES
            }
            return InstantIntent("scroll", dy = sign * notches * NOTCH_PX)
        }

        PAGE_SCROLL_EN.matchEntire(low)?.let { m ->
            val sign = if (m.groupValues[1] == "down") 1.0 else -1.0
            if (m.groupValues[2].isNotEmpty()) {
                return InstantIntent("scroll", pages = sign * 0.5)
            }
            val nWord = m.groupValues[3]
            val n = NUM_WORDS[nWord] ?: nWord.toIntOrNull()?.takeIf { it in 1..10 } ?: return null
            return InstantIntent("scroll", pages = sign * n)
        }

        PAGE_KEY_EN.matchEntire(low)?.let { m ->
            return InstantIntent("scroll", pages = if (m.groupValues[1] == "down") 1.0 else -1.0)
        }

        REPEAT_EN.matchEntire(low)?.let { m ->
            if (lastScroll != null && nowMs - lastScroll.timestampMs in 0..REPEAT_WINDOW_MS) {
                val scale = if (m.groupValues[2].isNotEmpty()) 0.5 else 1.0
                return InstantIntent("repeat", dx = lastScroll.dx, dy = lastScroll.dy, scale = scale)
            }
        }

        // Verb-prefixed English commands: open, type, press
        val split = s.split(Regex("\\s+"), limit = 2)
        val verb = split[0].lowercase()
        val rest = split.getOrNull(1)?.trim() ?: ""

        if (verb == "type" && rest.isNotEmpty()) {
            val quoted = extractQuoted(rest)
            val body = if (quoted != null) quoted else {
                if (ARTICLE.containsMatchIn(rest) || TASKY.containsMatchIn(rest)) return null
                rest
            }
            if (body.isNotEmpty() && body.length <= CommandGrammar.MAX_TYPE_CHARS) {
                return InstantIntent("type", text = body)
            }
        }

        if (verb == "open" && rest.isNotEmpty()) {
            val name = cleanOpenName(rest) ?: return null
            return InstantIntent("open", text = name)
        }

        // Direct named control press: "Press Save", "Tap Search" — only when a single unique control matches
        if (verb in setOf("press", "click", "tap") && rest.isNotEmpty()) {
            val cleanedControl = extractQuoted(rest) ?: rest
                .removePrefix("the ").removeSuffix(" button").trim()
            if (cleanedControl.isNotEmpty() && !TASKY.containsMatchIn(cleanedControl)) {
                findUniqueElement(elements, cleanedControl)?.let { id ->
                    return InstantIntent("element", text = cleanedControl, elementId = id)
                }
            }
        }

        return null
    }

    /**
     * Convert an InstantIntent into concrete Freefall Command lines ready for SafetyGate & execution.
     */
    fun toCommands(
        intent: InstantIntent,
        frameWidth: Int = 1080,
        frameHeight: Int = 2400,
        elements: ElementTable? = null
    ): List<Command> {
        val cx = frameWidth / 2
        val cy = frameHeight / 2
        return when (intent.kind) {
            "open" -> listOf(
                Command("open", mapOf("target" to intent.text), "open ${ElementSanitizer.quote(intent.text)}")
            )
            "type" -> listOf(
                Command("type", mapOf("text" to intent.text), "type ${ElementSanitizer.quote(intent.text)}")
            )
            "press" -> {
                val combo = intent.keys.joinToString("+")
                listOf(Command("press", mapOf("keys" to intent.keys, "combo" to combo), "press $combo"))
            }
            "scroll" -> {
                val dy = if (intent.pages != 0.0) {
                    (intent.pages * frameHeight * PAGE_FRACTION).roundToInt()
                } else {
                    intent.dy
                }
                listOf(Command("scroll", mapOf("x" to cx, "y" to cy, "dx" to intent.dx, "dy" to dy), "scroll $cx $cy ${intent.dx} $dy"))
            }
            "repeat" -> {
                val dx = (intent.dx * intent.scale).roundToInt()
                val dy = (intent.dy * intent.scale).roundToInt()
                listOf(Command("scroll", mapOf("x" to cx, "y" to cy, "dx" to dx, "dy" to dy), "scroll $cx $cy $dx $dy"))
            }
            "element" -> {
                val el = elements?.get(intent.elementId) ?: return emptyList()
                listOf(
                    Command(
                        verb = "el_press",
                        args = mapOf("el" to intent.elementId, "element" to el, "table" to elements.tableId),
                        raw = "press #${intent.elementId}"
                    )
                )
            }
            else -> emptyList()
        }
    }

    /**
     * Exact case-insensitive single-control resolution in the current element table.
     * Matches v0.4.0's zero-model `"Press Save"` feature (never guesses if ambiguous).
     */
    fun findUniqueElement(elements: ElementTable?, name: String): Int? {
        if (elements == null || name.isBlank()) return null
        val target = Normalizer.normalize(name.trim(), Normalizer.Form.NFKC).lowercase()
        val matches = elements.elements.values.filter { el ->
            el.enabled && !el.isSecure && el.allNames.any {
                Normalizer.normalize(it, Normalizer.Form.NFKC).lowercase() == target
            }
        }
        return if (matches.size == 1) matches.first().n else null
    }

    private fun resolveLink(raw: String, hadQuotes: Boolean): String? {
        val candidate = if (!hadQuotes && raw.endsWith(".") && !raw.contains('/') && !raw.contains('?')) {
            raw.dropLast(1)
        } else {
            raw
        }
        if (candidate.startsWith("https://", ignoreCase = true) || candidate.startsWith("http://", ignoreCase = true)) {
            return candidate
        }
        if (candidate.startsWith("mailto:", ignoreCase = true)) {
            return candidate
        }
        if (BARE_DOMAIN_RE.matches(candidate)) {
            return "https://$candidate"
        }
        return null
    }

    private fun cleanOpenName(rest: String): String? {
        var name = rest.replace(Regex("^(the|my)\\s+", RegexOption.IGNORE_CASE), "").trim()
        name = name.replace(Regex("\\s+(app|application)$", RegexOption.IGNORE_CASE), "").trim()
        if (name.isEmpty() || name.length > 60 || name.split(Regex("\\s+")).size > 4) return null
        if (!OPEN_NAME_RE.matches(name) || ARTICLE.containsMatchIn(name) || TASKY.containsMatchIn(name)) return null
        if (name.lowercase() in setOf("tab", "window", "it", "this", "that", "up", "new tab")) return null
        return name
    }

    private fun extractQuoted(s: String): String? {
        val t = s.trim()
        if (t.length >= 2 && ((t.first() == '"' && t.last() == '"') || (t.first() == '\'' && t.last() == '\'') || (t.first() == '“' && t.last() == '”'))) {
            return t.substring(1, t.length - 1)
        }
        return null
    }
}
