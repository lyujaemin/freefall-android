package com.freefall.android.macro

import com.freefall.android.macro.ai.PopupAction
import com.freefall.android.macro.ai.PopupParseResult
import com.freefall.android.macro.ai.PopupResponseParser
import com.freefall.android.macro.ai.QwenPopupClient
import com.freefall.android.macro.ai.QwenSystemPrompts
import com.freefall.android.macro.ai.UsageCostTracker
import com.freefall.android.macro.model.MacroAiEndpoint
import com.freefall.android.macro.model.MacroAiSettings
import com.freefall.android.macro.model.PopupSignature
import com.freefall.android.macro.vision.EncodedMacroImage
import com.freefall.android.macro.vision.PopupCacheMatcher
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupParserAndCacheTest {

    @Test
    fun parser_extractsJsonFromMarkdownCodeFenceAndProse() {
        val raw = """
            Sure! Here is the close button coordinate:
            ```json
            {"action":"tap","x":885.4,"y":141.6,"target_label":"top-right white X close button","reason":"modal close button","confidence":0.92}
            ```
            Hope that helps.
        """.trimIndent()

        val result = PopupResponseParser.parsePopupDecision(raw)
        assertTrue(result is PopupParseResult.Valid)
        val decision = (result as PopupParseResult.Valid).decision
        assertEquals(PopupAction.TAP, decision.action)
        assertEquals(885, decision.x)
        assertEquals(142, decision.y)
        assertFalse(decision.forcedAbortByLocalGuard)
        assertTrue(decision.isCacheable)
    }

    @Test
    fun parser_rejectsBrokenJsonAndOutOfRangeCoordinates() {
        // Broken JSON
        assertTrue(PopupResponseParser.parsePopupDecision("{not valid json") is PopupParseResult.Invalid)
        assertTrue(PopupResponseParser.parsePopupDecision("No braces at all") is PopupParseResult.Invalid)

        // Negative coordinate
        val neg = """{"action":"tap","x":-1,"y":500,"target_label":"X","reason":"close","confidence":0.8}"""
        assertTrue(PopupResponseParser.parsePopupDecision(neg) is PopupParseResult.Invalid)

        // > 1000 coordinate
        val over = """{"action":"tap","x":500,"y":1001,"target_label":"X","reason":"close","confidence":0.8}"""
        assertTrue(PopupResponseParser.parsePopupDecision(over) is PopupParseResult.Invalid)

        // Non-numeric / NaN string
        val nan = """{"action":"tap","x":"NaN","y":200,"target_label":"X","reason":"close","confidence":0.8}"""
        assertTrue(PopupResponseParser.parsePopupDecision(nan) is PopupParseResult.Invalid)

        // Unknown action
        val badAction = """{"action":"swipe","x":100,"y":100,"target_label":"X","reason":"close"}"""
        assertTrue(PopupResponseParser.parsePopupDecision(badAction) is PopupParseResult.Invalid)
    }

    @Test
    fun parser_localBlacklistGuardForcesAbortAndDisablesCaching() {
        val dangerousCases = listOf(
            """{"action":"tap","x":500,"y":600,"target_label":"지금 결제하기","reason":"confirm dialog","confidence":0.9}""",
            """{"action":"tap","x":500,"y":600,"target_label":"확인","reason":"계정 데이터 삭제 확인","confidence":0.9}""",
            """{"action":"tap","x":500,"y":600,"target_label":"Watch Ad for 2x","reason":"reward button","confidence":0.88}""",
            """{"action":"tap","x":500,"y":600,"target_label":"Subscribe Monthly","reason":"special offer","confidence":0.85}""",
            """{"action":"tap","x":500,"y":600,"target_label":"Reset Progress","reason":"button","confidence":0.85}""",
            """{"action":"tap","x":500,"y":600,"target_label":"Buy Starter Pack","reason":"purchase","confidence":0.91}""",
            """{"action":"tap","x":500,"y":600,"target_label":"광고 보고 보상","reason":"ad","confidence":0.91}"""
        )

        for (raw in dangerousCases) {
            val res = PopupResponseParser.parsePopupDecision(raw)
            assertTrue("Expected Valid forced ABORT for: $raw", res is PopupParseResult.Valid)
            val d = (res as PopupParseResult.Valid).decision
            assertEquals("Must force ABORT for: $raw", PopupAction.ABORT, d.action)
            assertTrue("Must flag forcedAbortByLocalGuard for: $raw", d.forcedAbortByLocalGuard)
            assertFalse("Blacklisted abort must never be cacheable: $raw", d.isCacheable)
        }
    }

    @Test
    fun popupCache_hitsWithNoisyCornerAndEvictsOnRecoveryFailure() {
        val baseSig = PopupSignature(
            centerHash = 0x1122334455667788L,
            topLeftHash = 0x0F0F0F0F0F0F0F0FL,
            topRightHash = 0x5555555555555555L,
            bottomLeftHash = 0x3333333333333333L,
            bottomRightHash = 0x7777777777777777L,
            averageLuminance = 85.0
        )

        var cache = PopupCacheMatcher.upsertLearnedEntry(
            cache = emptyList(),
            signature = baseSig,
            tapX = 885,
            tapY = 142,
            targetLabel = "top-right X"
        )
        assertEquals(1, cache.size)

        // Same popup with 1 completely noisy animated corner (bottomRight flipped) + 1 bit jitter on center
        val noisySig = baseSig.copy(
            centerHash = baseSig.centerHash xor 1L,
            bottomRightHash = baseSig.bottomRightHash.inv()
        )
        val match = PopupCacheMatcher.findMatch(noisySig, cache, maxAvgHamming = 10)
        assertNotNull("Best-4-of-5 grid matching should tolerate 1 noisy region", match)
        assertEquals(885, match!!.entry.tapX)
        assertEquals(142, match.entry.tapY)

        // Simulate recovery failure -> entry automatically invalidated (evicted)
        val (afterEvict, evicted) = PopupCacheMatcher.recordFailureAndEvict(
            cache = cache,
            entryId = match.entry.id,
            maxFailuresBeforeEvict = 1
        )
        assertTrue(evicted)
        assertTrue(afterEvict.isEmpty())
        assertNull(PopupCacheMatcher.findMatch(noisySig, afterEvict, maxAvgHamming = 10))
    }

    @Test
    fun qwenClient_buildsStatelessSingleTurnBodyWithExactPromptAndThinkingFlags() {
        val client = QwenPopupClient()
        val img = EncodedMacroImage("AAAA", "image/jpeg", 540, 960, 3)

        // OpenRouter non-thinking (1st attempt)
        val orSettings = MacroAiSettings(endpoint = MacroAiEndpoint.OPENROUTER)
        val orNonThink = client.buildPopupRequestBody(img, orSettings, enableThinking = false)
        assertEquals("qwen/qwen3.7-flash", orNonThink.getString("model"))
        assertEquals(false, orNonThink.getJSONObject("reasoning").getBoolean("enabled"))
        assertEquals("json_object", orNonThink.getJSONObject("response_format").getString("type"))
        val messages = orNonThink.getJSONArray("messages")
        assertEquals(2, messages.length()) // strictly stateless single-turn (system + 1 user)
        assertEquals(QwenSystemPrompts.POPUP_SOLVER_SYSTEM_PROMPT, messages.getJSONObject(0).getString("content"))

        // OpenRouter thinking (2nd retry)
        val orThink = client.buildPopupRequestBody(img, orSettings, enableThinking = true)
        assertEquals(true, orThink.getJSONObject("reasoning").getBoolean("enabled"))

        // DashScope non-thinking / thinking
        val dsSettings = MacroAiSettings(endpoint = MacroAiEndpoint.DASHSCOPE)
        val dsNonThink = client.buildPopupRequestBody(img, dsSettings, enableThinking = false)
        assertEquals("qwen3.7-flash", dsNonThink.getString("model"))
        assertEquals(false, dsNonThink.getBoolean("enable_thinking"))
        val dsThink = client.buildPopupRequestBody(img, dsSettings, enableThinking = true)
        assertEquals(true, dsThink.getBoolean("enable_thinking"))
    }

    @Test
    fun usageCostTracker_parsesCachedTokensAndComputesUsdAndKrw() {
        val rawResp = JSONObject(
            """
            {
              "usage": {
                "prompt_tokens": 1000000,
                "completion_tokens": 100000,
                "prompt_tokens_details": {
                  "cached_tokens": 500000
                }
              }
            }
            """.trimIndent()
        )
        val settings = MacroAiSettings(
            inputPricePerMillionUsd = 0.03,
            cachedInputPricePerMillionUsd = 0.006,
            outputPricePerMillionUsd = 0.13,
            usdToKrwRate = 1334.0
        )
        val usage = UsageCostTracker.parseUsage(rawResp)
        assertEquals(1_000_000L, usage.promptTokens)
        assertEquals(500_000L, usage.cachedTokens)
        assertEquals(100_000L, usage.completionTokens)

        // Expected: 0.5M * $0.03 ($0.015) + 0.5M * $0.006 ($0.003) + 0.1M * $0.13 ($0.013) = $0.031
        val usd = UsageCostTracker.estimateCostUsd(usage, settings)
        assertEquals(0.031, usd, 1e-9)
        assertEquals(0.031 * 1334.0, UsageCostTracker.estimateCostKrw(usd, settings), 1e-6)
    }
}
