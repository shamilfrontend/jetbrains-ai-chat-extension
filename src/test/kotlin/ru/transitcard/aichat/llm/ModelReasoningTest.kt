package ru.transitcard.aichat.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelReasoningTest {
    @Test
    fun `resolves capabilities for known model families`() {
        assertEquals(listOf("low", "medium", "high"), ModelReasoning.capabilitiesFor("glm-5.3-flash")?.efforts)
        assertEquals("low", ModelReasoning.capabilitiesFor("qwen3-8B")?.default)
        assertTrue(ModelReasoning.capabilitiesFor("glm-5.3-flash")!!.canTurnOff)

        val deepseek = ModelReasoning.capabilitiesFor("deepseek-v4-pro")!!
        assertEquals(listOf("low", "high", "max"), deepseek.efforts)
        assertEquals("high", deepseek.default)
        assertTrue(deepseek.canTurnOff)
        assertEquals(listOf("low", "high", "max"), ModelReasoning.capabilitiesFor("deepseek-flash")?.efforts)

        val kimi = ModelReasoning.capabilitiesFor("kimi-k3.1-pro")!!
        assertEquals(listOf("low", "high", "max"), kimi.efforts)
        assertEquals("max", kimi.default)
        assertFalse(kimi.canTurnOff)

        val gpt = ModelReasoning.capabilitiesFor("gpt-5.5")!!
        assertEquals(listOf("low", "medium", "high"), gpt.efforts)
        assertEquals("medium", gpt.default)
        assertTrue(gpt.canTurnOff)
        assertTrue(ModelReasoning.capabilitiesFor("gpt-oss-120b-high-reasoning")?.canTurnOff == true)

        val o3 = ModelReasoning.capabilitiesFor("o3-mini")!!
        assertEquals("medium", o3.default)
        assertFalse(o3.canTurnOff)

        val grok = ModelReasoning.capabilitiesFor("grok-3-mini")!!
        assertEquals("low", grok.default)
        assertFalse(grok.canTurnOff)
    }

    @Test
    fun `unknown and legacy chat models have no reasoning capabilities`() {
        assertNull(ModelReasoning.capabilitiesFor("claude-sonnet-4"))
        assertNull(ModelReasoning.capabilitiesFor("deepseek-chat"))
        assertNull(ModelReasoning.capabilitiesFor(""))
    }
}
