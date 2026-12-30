package com.freefall.android.core

import com.freefall.android.core.commands.CommandParser
import com.freefall.android.core.commands.ParseResult
import com.freefall.android.core.model.LiveProviderType
import com.freefall.android.core.model.ModelCatalog
import com.freefall.android.core.model.ProviderType
import com.freefall.android.core.model.ThinkingLevel
import com.freefall.android.core.providers.GeminiModelCompat
import com.freefall.android.core.providers.OpenAiCompatibleProvider
import com.freefall.android.core.providers.ProviderFactory
import com.freefall.android.core.providers.ProviderRequestConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiModelCompatTest {

    @Test
    fun `catalog includes latest Gemini Helium, Neon, Carbon, Hydrogen, and Live Duplex models`() {
        assertEquals("gemini-helium", ProviderType.GEMINI.defaultModel)

        val directIds = ModelCatalog.presetsFor(ProviderType.GEMINI).map { it.modelId }
        assertTrue("gemini-helium" in directIds)
        assertTrue("gemini-4-neon" in directIds)
        assertTrue("gemini-4-carbon" in directIds)
        assertTrue("gemini-4-hydrogen" in directIds)
        assertTrue("gemini-3.5-flash-lite" in directIds)

        val orIds = ModelCatalog.presetsFor(ProviderType.OPENROUTER).map { it.modelId }
        assertTrue("google/gemini-helium" in orIds)
        assertTrue("google/gemini-4-neon" in orIds)
        assertTrue("google/gemini-4-carbon" in orIds)

        assertEquals("gemini-4-live", LiveProviderType.GEMINI_LIVE.defaultModel)
        assertEquals("gemini-live-duplex-1", LiveProviderType.GEMINI_LIVE_DUPLEX.defaultModel)
    }

    @Test
    fun `gemini 4 and helium omit deprecated temperature and apply thinking headroom`() {
        assertEquals(4 to 0, GeminiModelCompat.modelVersion("gemini-helium"))
        assertEquals(4 to 0, GeminiModelCompat.modelVersion("gemini-4-neon"))
        assertEquals(4 to 0, GeminiModelCompat.modelVersion("google/gemini-helium"))
        assertEquals(3 to 5, GeminiModelCompat.modelVersion("gemini-3.5-flash-lite"))

        assertFalse(GeminiModelCompat.supportsTemperature("gemini-helium"))
        assertFalse(GeminiModelCompat.supportsTemperature("gemini-4-neon"))
        assertFalse(GeminiModelCompat.supportsTemperature("gemini-4-carbon"))
        assertFalse(GeminiModelCompat.supportsTemperature("gemini-3.5-flash-lite"))
        assertTrue(GeminiModelCompat.supportsTemperature("gemini-3.1-flash-lite"))

        // Auto thinking on Helium / Neon -> low + THINKING_HEADROOM
        val heliumThinking = GeminiModelCompat.resolveThinkingConfig("gemini-helium", ThinkingLevel.AUTO)
        assertEquals("low", heliumThinking?.optString("thinkingLevel"))

        val heliumPayload = GeminiModelCompat.buildGenerationPayload(
            model = "gemini-helium",
            systemPrompt = "sys",
            userContext = "open YouTube",
            frame = null,
            baseMaxTokens = 1024,
            thinkingConfig = heliumThinking
        )
        val genCfg = heliumPayload.getJSONObject("generationConfig")
        assertFalse(genCfg.has("temperature"))
        assertEquals(1024 + GeminiModelCompat.THINKING_HEADROOM, genCfg.getInt("maxOutputTokens"))
        assertEquals("low", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))

        // Helium supports minimal, while Neon clamps minimal -> low
        assertEquals("minimal", GeminiModelCompat.resolveThinkingConfig("gemini-helium", ThinkingLevel.MINIMAL)?.optString("thinkingLevel"))
        assertEquals("low", GeminiModelCompat.resolveThinkingConfig("gemini-4-neon", ThinkingLevel.MINIMAL)?.optString("thinkingLevel"))
        assertEquals("xhigh", GeminiModelCompat.resolveThinkingConfig("gemini-4-neon", ThinkingLevel.EXTRA)?.optString("thinkingLevel"))
        assertNull(GeminiModelCompat.resolveThinkingConfig("gemini-4-live", ThinkingLevel.AUTO))
    }

    @Test
    fun `gemini response extractor ignores thought parts and keeps visible commands`() {
        val ssePayload = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", "Thinking about clicking button...").put("thought", true))
                            .put(JSONObject().put("text", "click 500 500\n"))
                    )
                )
            )
        )
        assertEquals("click 500 500\n", GeminiModelCompat.extractVisibleText(ssePayload))
    }

    @Test
    fun `gemini direct and openrouter gemini models enable norm1000 coordinate scaling`() {
        val direct = ProviderFactory.create(
            ProviderRequestConfig(ProviderType.GEMINI, "gemini-helium", "test-key", ProviderType.GEMINI.defaultBaseUrl)
        )
        assertTrue(direct.usesNorm1000Coordinates)

        val viaOpenRouter = ProviderFactory.create(
            ProviderRequestConfig(ProviderType.OPENROUTER, "google/gemini-4-neon", "test-key", ProviderType.OPENROUTER.defaultBaseUrl)
        ) as OpenAiCompatibleProvider
        assertTrue(viaOpenRouter.usesNorm1000Coordinates)

        val (reasoningObj, headroom) = viaOpenRouter.buildOpenRouterReasoning(forceMandatory = false)
        assertNotNull(reasoningObj)
        assertEquals("low", reasoningObj?.optString("effort"))
        assertEquals(true, reasoningObj?.optBoolean("exclude"))
        assertEquals(GeminiModelCompat.THINKING_HEADROOM, headroom)

        // Verify 0-1000 grid coordinates scale accurately to 1080x2400 screen pixels
        val parsed = CommandParser.parseLine("click 500 250", frameWidth = 1080, frameHeight = 2400, norm1000 = true)
        assertTrue(parsed is ParseResult.Parsed)
        val cmd = (parsed as ParseResult.Parsed).command
        assertEquals(540, cmd.args["x"])
        assertEquals(600, cmd.args["y"])
    }

    @Test
    fun `thinking rejection detector only matches HTTP 400 thinking errors`() {
        assertTrue(GeminiModelCompat.isThinkingRejection(400, """{"error":{"message":"Invalid value at thinkingConfig.thinkingLevel"}}"""))
        assertTrue(GeminiModelCompat.isThinkingRejection(400, "Request contains an invalid argument."))
        assertFalse(GeminiModelCompat.isThinkingRejection(401, "API key not valid"))
        assertFalse(GeminiModelCompat.isThinkingRejection(400, "API key not valid"))
    }
}
