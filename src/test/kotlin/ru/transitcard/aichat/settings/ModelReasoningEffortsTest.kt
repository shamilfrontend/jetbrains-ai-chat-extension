package ru.transitcard.aichat.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelReasoningEffortsTest {
    @Test
    fun `parses encoded efforts and ignores invalid or unsupported entries`() {
        val raw = """
            gpt-5.5=high

            glm-5.3-flash=off
            kimi-k3=off
            deepseek-v4-pro=medium
            unknown-model=high
            bad-line
            =low
        """.trimIndent()

        val parsed = ModelReasoningEfforts.parse(raw)

        assertEquals(mapOf("gpt-5.5" to "high", "glm-5.3-flash" to "off"), parsed)
    }

    @Test
    fun `withEffort adds validates and removes override`() {
        val withOne = ModelReasoningEfforts.withEffort("", "glm-5.3-flash", "high")
        assertEquals("glm-5.3-flash=high", withOne)

        val withOff = ModelReasoningEfforts.withEffort(withOne, "gpt-5.5", "off")
        val parsed = ModelReasoningEfforts.parse(withOff)
        assertEquals(2, parsed.size)
        assertEquals("off", parsed["gpt-5.5"])

        val invalid = ModelReasoningEfforts.withEffort(withOff, "kimi-k3", "off")
        assertEquals(parsed, ModelReasoningEfforts.parse(invalid))

        val removed = ModelReasoningEfforts.withEffort(withOff, "glm-5.3-flash", null)
        assertEquals(mapOf("gpt-5.5" to "off"), ModelReasoningEfforts.parse(removed))
    }

    @Test
    fun `requestEffort returns manual value or default and null for off and unknown models`() {
        assertEquals("high", ModelReasoningEfforts.requestEffort("glm-5.3-flash", mapOf("glm-5.3-flash" to "high")))
        assertEquals("low", ModelReasoningEfforts.requestEffort("glm-5.3-flash", emptyMap()))
        assertNull(ModelReasoningEfforts.requestEffort("glm-5.3-flash", mapOf("glm-5.3-flash" to "off")))
        assertEquals("max", ModelReasoningEfforts.requestEffort("kimi-k3", emptyMap()))
        assertEquals("high", ModelReasoningEfforts.requestEffort("deepseek-v4-pro", emptyMap()))
        assertNull(ModelReasoningEfforts.requestEffort("claude-sonnet-4", emptyMap()))
        assertEquals("low", ModelReasoningEfforts.requestEffort("glm-5.3-flash", mapOf("glm-5.3-flash" to "max")))
    }
}
