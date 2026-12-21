package ru.transitcard.aichat.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.llm.ChatCompletionRequest
import ru.transitcard.aichat.llm.ChatResult
import ru.transitcard.aichat.llm.ChatStreamListener
import ru.transitcard.aichat.llm.GatewayModel
import ru.transitcard.aichat.llm.OpenAiGatewayClient

class InlineEditServiceTest {

    private class FakeInlineGateway(
        private val models: List<GatewayModel>,
        private val reply: String,
    ) : OpenAiGatewayClient("http://localhost:1", "test") {
        var captured: ChatCompletionRequest? = null
        override suspend fun listModelDetails(): List<GatewayModel> = models
        override suspend fun streamChat(
            baseRequest: ChatCompletionRequest,
            listener: ChatStreamListener,
        ): ChatResult {
            captured = baseRequest
            listener.onContentDelta(reply)
            return ChatResult(
                content = reply,
                reasoningContent = "",
                toolCalls = emptyList(),
                finishReason = "stop",
            )
        }
    }

    private fun request(hasSelection: Boolean = true) = InlineEditRequest(
        filePath = "src/App.kt",
        language = "kotlin",
        selection = "val a = 1",
        documentText = "fun main() {\n    val a = 1\n}",
        hasSelection = hasSelection,
        caretOffset = if (hasSelection) 24 else 13,
        instruction = "rename a to count",
    )

    @Test
    fun `buildUserPrompt includes selection and instruction`() {
        val prompt = InlineEditService.buildUserPrompt(request())
        assertTrue(prompt.contains("File: src/App.kt"))
        assertTrue(prompt.contains("Language: kotlin"))
        assertTrue(prompt.contains("rename a to count"))
        assertTrue(prompt.contains("Selected fragment:"))
        assertTrue(prompt.contains("val a = 1"))
        assertTrue(prompt.contains("File context"))
    }

    @Test
    fun `buildUserPrompt without selection marks cursor position`() {
        val prompt = InlineEditService.buildUserPrompt(request(hasSelection = false))
        assertTrue(prompt.contains("cursor"))
        assertTrue(prompt.contains("⟦CURSOR⟧"))
        assertTrue(prompt.contains("Generate a fragment to insert"))
    }

    @Test
    fun `cleanResponse strips code fences`() {
        assertEquals("val count = 1", InlineEditService.cleanResponse("```kotlin\nval count = 1\n```"))
        assertEquals("val count = 1", InlineEditService.cleanResponse("```\nval count = 1\n```\n"))
        assertEquals("val count = 1", InlineEditService.cleanResponse("Here is the code:\n```kotlin\nval count = 1\n```"))
        assertEquals("val count = 1", InlineEditService.cleanResponse("  val count = 1  "))
        assertEquals("", InlineEditService.cleanResponse("   "))
        assertEquals("plain\n\nlines", InlineEditService.cleanResponse("plain\n\nlines"))
    }

    @Test
    fun `pickModel prefers default and skips auto and embedding models`() {
        val models = listOf("auto", "embed-english", "m1", "m2")
        assertEquals("m2", InlineEditService.pickModel(models, emptySet(), "m2"))
        assertEquals("m1", InlineEditService.pickModel(models, setOf("m2"), "m2"))
        assertEquals("m1", InlineEditService.pickModel(models, emptySet(), "auto"))
        assertEquals("m1", InlineEditService.pickModel(models, emptySet(), ""))
        assertNull(InlineEditService.pickModel(listOf("auto", "embed-small"), emptySet(), "embed-small"))
        assertNull(InlineEditService.pickModel(emptyList(), emptySet(), "m1"))
    }

    @Test
    fun `targetRange handles selection and caret insertion`() {
        assertEquals(ReplacementRange(29, 34), InlineEditService.targetRange(true, 34, 29, 0, 40))
        assertEquals(ReplacementRange(5, 5), InlineEditService.targetRange(false, 0, 0, 5, 40))
        assertEquals(ReplacementRange(40, 40), InlineEditService.targetRange(false, 0, 0, 99, 40))
        assertEquals(ReplacementRange(0, 10), InlineEditService.targetRange(true, 0, 50, 0, 10))
    }

    @Test
    fun `applyReplacement replaces selected range and validates bounds`() {
        val text = "fun main() {\n    val a = 1\n}"
        val start = text.indexOf("val a = 1")
        val updated = InlineEditService.applyReplacement(text, ReplacementRange(start, start + 9), "val count = 1")
        assertEquals("fun main() {\n    val count = 1\n}", updated)
        val inserted = InlineEditService.applyReplacement("ab", ReplacementRange(1, 1), "X")
        assertEquals("aXb", inserted)
        assertFalse(updated == text)
        assertTrue(runCatching { InlineEditService.applyReplacement("abc", ReplacementRange(2, 5), "x") }.isFailure)
        assertTrue(runCatching { InlineEditService.applyReplacement("abc", ReplacementRange(-1, 2), "x") }.isFailure)
    }

    @Test
    fun `generate selects enabled chat model and cleans fenced reply`() {
        val gateway = FakeInlineGateway(
            models = listOf(GatewayModel("auto"), GatewayModel("embed-small"), GatewayModel("m1")),
            reply = "```kotlin\nval count = 1\n```",
        )
        val result = runBlocking {
            InlineEditService.generate(
                client = gateway,
                request = request(),
                disabledModels = emptySet(),
                defaultModel = "auto",
                maxTokens = 512,
            )
        }
        assertEquals("val count = 1", result)
        val sent = gateway.captured
        assertEquals("m1", sent?.model)
        assertEquals(2, sent?.messages?.size)
        assertEquals(512, sent?.maxTokens)
    }

    @Test
    fun `generate fails without available chat model`() {
        val gateway = FakeInlineGateway(models = listOf(GatewayModel("embed-small")), reply = "x")
        val error = runCatching {
            runBlocking {
                InlineEditService.generate(gateway, request(), emptySet(), "", 512)
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
    }

    @Test
    fun `languageFor maps common extensions`() {
        assertEquals("kotlin", InlineEditService.languageFor("a/b/Foo.kt"))
        assertEquals("typescript", InlineEditService.languageFor("x.tsx"))
        assertEquals("vue", InlineEditService.languageFor("App.vue"))
        assertEquals("", InlineEditService.languageFor("README"))
    }
}
