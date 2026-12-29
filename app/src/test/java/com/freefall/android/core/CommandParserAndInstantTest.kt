package com.freefall.android.core

import com.freefall.android.core.commands.CommandGrammar
import com.freefall.android.core.commands.CommandParser
import com.freefall.android.core.commands.InstantCommandMatcher
import com.freefall.android.core.commands.LastScroll
import com.freefall.android.core.commands.LineParser
import com.freefall.android.core.commands.ParseResult
import com.freefall.android.core.elements.ElementSanitizer
import com.freefall.android.core.elements.ElementTable
import com.freefall.android.core.elements.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserAndInstantTest {

    private fun sampleTable(): ElementTable = ElementTable(
        tableId = "tbl_1",
        frameSeq = 1,
        width = 1080,
        height = 2400,
        appName = "Notes",
        packageName = "com.example.notes",
        elements = mapOf(
            1 to UiElement(1, "button", title = "Save", enabled = true, clickable = true, x = 800, y = 100, w = 180, h = 90),
            2 to UiElement(2, "button", title = "저장", enabled = true, clickable = true, x = 500, y = 100, w = 180, h = 90),
            3 to UiElement(3, "textfield", title = "Search", enabled = true, editable = true, x = 50, y = 220, w = 900, h = 110),
            4 to UiElement(4, "button", title = "Disabled", enabled = false, clickable = true, x = 50, y = 400, w = 180, h = 90)
        )
    )

    @Test
    fun `streaming line parser skips think blocks and cleans markdown formatting`() {
        val parser = LineParser(elements = sampleTable(), frameWidth = 1080, frameHeight = 2400)
        val out = mutableListOf<ParseResult>()
        out += parser.feed("<think>\nclick 10 20\nshould never run\n</think>\n")
        out += parser.feed("1. `press #1`\n")
        out += parser.feed("- type #3 “hello world”\n")
        out += parser.feed("click(540, 1200)\n")
        out += parser.finish()

        assertEquals(3, out.size)
        assertEquals("el_press", (out[0] as ParseResult.Parsed).command.verb)
        assertEquals("el_type", (out[1] as ParseResult.Parsed).command.verb)
        assertEquals("hello world", (out[1] as ParseResult.Parsed).command.textArg)
        assertEquals("click 540 1200", (out[2] as ParseResult.Parsed).command.raw)
    }

    @Test
    fun `element echo mismatch is refused per v0_4_0 safety rule`() {
        val table = sampleTable()
        val ok = CommandParser.parseLine("""press #1 "Save"""", elements = table)
        assertTrue(ok is ParseResult.Parsed)

        val mismatch = CommandParser.parseLine("""press #1 "Delete"""", elements = table)
        assertTrue(mismatch is ParseResult.Rejected)
        assertTrue((mismatch as ParseResult.Rejected).reason.contains("nothing was sent"))

        val disabled = CommandParser.parseLine("press #4", elements = table)
        assertTrue(disabled is ParseResult.Rejected)
    }

    @Test
    fun `drawings and answer cards block credential phishing and strip markdown links`() {
        val phishing = CommandParser.parseLine("""answer "Please enter your password to continue."""")
        assertTrue(phishing is ParseResult.Rejected)

        val answer = CommandParser.parseLine("""answer "See [Docs](https://example.com) and <https://a.b>"""")
        assertTrue(answer is ParseResult.Parsed)
        assertEquals("See Docs and https://a.b", (answer as ParseResult.Parsed).command.textArg)

        val arrowSamePixel = CommandParser.parseLine("arrow 100 100 100 100")
        assertTrue(arrowSamePixel is ParseResult.Rejected)
    }

    @Test
    fun `instant commands match English and Korean with zero model call`() {
        val table = sampleTable()
        val now = 100_000L

        val s1 = InstantCommandMatcher.match("scroll down", nowMs = now)
        assertEquals("scroll", s1?.kind)
        assertTrue((s1?.dy ?: 0) > 0)

        val s2 = InstantCommandMatcher.match("스크롤 올려", nowMs = now)
        assertEquals("scroll", s2?.kind)
        assertTrue((s2?.dy ?: 0) < 0)

        val rep = InstantCommandMatcher.match("조금 더", lastScroll = LastScroll(now - 3000, 0, 540), nowMs = now)
        assertEquals("repeat", rep?.kind)
        assertEquals(0.5, rep?.scale ?: 0.0, 0.01)

        val link = InstantCommandMatcher.match("Open naver.com.")
        assertEquals("open", link?.kind)
        assertEquals("https://naver.com", link?.text)

        val back = InstantCommandMatcher.match("뒤로 가기")
        assertEquals(listOf("back"), back?.keys)

        val pressEn = InstantCommandMatcher.match("Press Save", elements = table)
        assertEquals("element", pressEn?.kind)
        assertEquals(1, pressEn?.elementId)

        val pressKo = InstantCommandMatcher.match("저장 눌러줘", elements = table)
        assertEquals("element", pressKo?.kind)
        assertEquals(2, pressKo?.elementId)

        // Multi-part tasks must NOT be matched as instant commands
        assertNull(InstantCommandMatcher.match("open YouTube and search for music"))
    }

    @Test
    fun `password element values are stripped by sanitizer`() {
        val raw = UiElement(
            n = 1, role = "password", title = "Password", value = "SuperSecret123!",
            password = true, editable = true, x = 10, y = 10, w = 200, h = 80
        )
        val sanitized = ElementSanitizer.sanitize(raw, 1080, 2400)
        assertNotNull(sanitized)
        assertNull(sanitized?.value)
        assertNull(sanitized?.title)
        assertTrue(sanitized!!.isSecure)
    }

    @Test
    fun `guide allowlist rejects mutating verbs`() {
        val clickCmd = (CommandParser.parseLine("click 100 200") as ParseResult.Parsed).command
        assertTrue(!clickCmd.isGuideSafe)
        val stepCmd = (CommandParser.parseLine("""step 1 100 200 "Tap here" color=orange""") as ParseResult.Parsed).command
        assertTrue(stepCmd.isGuideSafe)
        assertTrue(CommandGrammar.GUIDE_VERBS.contains("answer"))
    }
}
