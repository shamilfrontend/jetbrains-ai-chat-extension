package ru.transitcard.aichat.agent

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.llm.GatewayMessage

class ProviderMessageTrimmerTest {
    private fun messages(): List<GatewayMessage> = listOf(
        GatewayMessage("system", "system prompt"),
        GatewayMessage("user", "user question"),
        GatewayMessage("assistant", "assistant early"),
        GatewayMessage("tool", "x".repeat(8_000), toolCallId = "call_3"),
        GatewayMessage("assistant", "assistant after tool"),
        GatewayMessage("user", "follow up"),
        GatewayMessage("assistant", "answer"),
        GatewayMessage("user", "more"),
        GatewayMessage("assistant", "more answer"),
        GatewayMessage("user", "final question"),
    )

    @Test
    fun `no trim when messages fit window`() {
        val original = messages()
        val result = ProviderMessageTrimmer.trimToWindow(original, window = 100_000, reserve = 1_000, extraOverheadTokens = 100)
        assertSame(original, result)
    }

    @Test
    fun `trims old tool result first and keeps recent and system messages`() {
        val original = messages()
        val result = ProviderMessageTrimmer.trimToWindow(
            original,
            window = 1_500,
            reserve = 200,
            extraOverheadTokens = 50,
        )
        assertEquals(original.size, result.size)
        assertEquals("system prompt", (result[0].content as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("final question", (result.last().content as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("call_3", result[3].toolCallId)
        val trimmedTool = (result[3].content as kotlinx.serialization.json.JsonPrimitive).content
        assertTrue(trimmedTool.length < 8_000)
        assertTrue(trimmedTool.endsWith("…"))
        assertEquals("user question", (result[1].content as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test
    fun `estimates image parts as thousand tokens`() {
        val content = buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", "look") })
            add(buildJsonObject { put("type", "image_url"); put("url", "data:image/png;base64,xxx") })
        }
        val message = GatewayMessage(role = "user", content = content)
        val tokens = ProviderMessageTrimmer.estimateMessageTokens(message)
        assertTrue(tokens >= TokenEstimator.IMAGE_TOKENS)
        assertTrue(tokens < TokenEstimator.IMAGE_TOKENS + 10)
    }

    @Test
    fun `trims large assistant content after tool results are collapsed`() {
        val original = listOf(
            GatewayMessage("system", "sys"),
            GatewayMessage("user", "first"),
            GatewayMessage("assistant", "a".repeat(4_000)),
            GatewayMessage("user", "second"),
            GatewayMessage("assistant", "b"),
            GatewayMessage("user", "third"),
            GatewayMessage("assistant", "c"),
            GatewayMessage("user", "fourth"),
            GatewayMessage("assistant", "d"),
            GatewayMessage("user", "last"),
        )
        val result = ProviderMessageTrimmer.trimToWindow(original, window = 400, reserve = 50, extraOverheadTokens = 0)
        val trimmedAssistant = (result[2].content as kotlinx.serialization.json.JsonPrimitive).content
        assertTrue(trimmedAssistant.endsWith("…"))
        assertEquals("last", (result.last().content as kotlinx.serialization.json.JsonPrimitive).content)
    }
}
