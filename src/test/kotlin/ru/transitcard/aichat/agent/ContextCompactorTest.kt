package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactorTest {
    private fun message(role: String, content: String, id: String = role + content.take(4)) =
        ChatMessageRecord(id = id, role = role, content = content)

    private fun conversation(count: Int): List<ChatMessageRecord> {
        val list = mutableListOf<ChatMessageRecord>()
        for (i in 0 until count) {
            list.add(message("user", "user message $i", "u$i"))
            list.add(message("assistant", "assistant answer $i", "a$i"))
        }
        return list
    }

    @Test
    fun `split keeps recent tail starting at user message`() {
        val messages = conversation(8)
        val split = ContextCompactor.split(messages)
        assertNotNull(split)
        assertEquals(8, split!!.tail.size)
        assertEquals("user", split.tail.first().role)
        assertEquals(8, split.prefix.size)
        assertEquals(messages, split.prefix + split.tail)
    }

    @Test
    fun `split returns null when nothing to compact`() {
        assertNull(ContextCompactor.split(conversation(2)))
    }

    @Test
    fun `shouldCompact respects threshold and compacted marker`() {
        val messages = conversation(8)
        assertTrue(ContextCompactor.shouldCompact(8500, 10000, messages.size, 0, messages))
        assertTrue(!ContextCompactor.shouldCompact(5000, 10000, messages.size, 0, messages))
        assertTrue(!ContextCompactor.shouldCompact(8500, 10000, messages.size, messages.size, messages))
    }

    @Test
    fun `transcript includes user assistant and tool actions`() {
        val assistant = ChatMessageRecord(
            id = "a",
            role = "assistant",
            content = "answer",
            toolCalls = listOf(UiToolCall("1", "read_file", "read_file", "ide", "IDE", "{\"path\":\"a.ts\"}", "done", result = "file body")),
        )
        val transcript = ContextCompactor.buildTranscript(listOf(message("user", "hello"), assistant))
        assertTrue(transcript.contains("USER: hello"))
        assertTrue(transcript.contains("ASSISTANT: answer"))
        assertTrue(transcript.contains("TOOL read_file"))
        assertTrue(transcript.contains("file body"))
    }

    @Test
    fun `summary record is context_summary role`() {
        val record = ContextCompactor.summaryRecord("  summary text  ")
        assertEquals("context_summary", record.role)
        assertEquals("summary text", record.content)
    }
}
