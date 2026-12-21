package ru.transitcard.aichat.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class SseParserTest {
    @Test
    fun `collects single line data events`() {
        val accumulator = SseAccumulator()
        assertEquals(emptyList<String>(), accumulator.acceptLine("data: {\"a\":1}"))
        assertEquals(listOf("{\"a\":1}"), accumulator.acceptLine(""))
        assertEquals(emptyList<String>(), accumulator.acceptLine("data: {\"b\":2}"))
        assertEquals(listOf("{\"b\":2}"), accumulator.finish())
    }

    @Test
    fun `joins multiline data and ignores comments and event lines`() {
        val accumulator = SseAccumulator()
        assertEquals(emptyList<String>(), accumulator.acceptLine(": keep-alive"))
        assertEquals(emptyList<String>(), accumulator.acceptLine("event: message"))
        assertEquals(emptyList<String>(), accumulator.acceptLine("data: line1"))
        assertEquals(emptyList<String>(), accumulator.acceptLine("data:line2"))
        assertEquals(listOf("line1\nline2"), accumulator.acceptLine(""))
    }

    @Test
    fun `handles carriage returns and finish without trailing blank line`() {
        val accumulator = SseAccumulator()
        accumulator.acceptLine("data: [DONE]\r")
        assertEquals(listOf("[DONE]"), accumulator.finish())
    }

    @Test
    fun `finish is idempotent`() {
        val accumulator = SseAccumulator()
        accumulator.acceptLine("data: x")
        assertEquals(listOf("x"), accumulator.finish())
        assertEquals(emptyList<String>(), accumulator.finish())
    }
}
