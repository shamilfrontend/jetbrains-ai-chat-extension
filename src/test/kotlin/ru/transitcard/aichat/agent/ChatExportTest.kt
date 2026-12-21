package ru.transitcard.aichat.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.llm.ModelCapabilities

class ChatExportTest {
    @Test
    fun `markdown export includes tool actions and omits image data`() {
        val session = ChatSession(
            id = "s1",
            title = "Тест",
            messages = listOf(
                ChatMessageRecord(
                    id = "u1",
                    role = "user",
                    content = "Посмотри скриншот",
                    attachments = listOf(
                        ChatAttachment(
                            id = "a1",
                            kind = "image",
                            label = "pic.png",
                            dataUrl = "data:image/png;base64,AAAA",
                        ),
                    ),
                ),
                ChatMessageRecord(
                    id = "a1",
                    role = "assistant",
                    content = "Готово",
                    toolCalls = listOf(UiToolCall("c1", "read_file", "read_file", "ide", "IDE", "{\"pathInProject\":\"a.ts\"}", "done")),
                ),
            ),
        )
        val md = ChatExport.toMarkdown(session)
        assertTrue(md.contains("# Тест"))
        assertTrue(md.contains("### Пользователь"))
        assertTrue(md.contains("Изображения: 1"))
        assertTrue(md.contains("read_file("))
        assertFalse(md.contains("base64"))
    }

    @Test
    fun `json export strips image data urls`() {
        val session = ChatSession(
            id = "s1",
            title = "Тест",
            messages = listOf(
                ChatMessageRecord(
                    id = "u1",
                    role = "user",
                    content = "hi",
                    attachments = listOf(ChatAttachment(id = "a1", kind = "image", label = "pic.png", dataUrl = "data:image/png;base64,AAAA")),
                ),
            ),
        )
        val json = ChatExport.toJson(session)
        assertFalse(json.contains("base64"))
        assertTrue(json.contains("\"label\": \"pic.png\""))
    }

    @Test
    fun `vision capabilities resolved by family`() {
        assertTrue(ModelCapabilities.supportsVision("glm-5.3-flash"))
        assertTrue(ModelCapabilities.supportsVision("kimi-k3"))
        assertTrue(ModelCapabilities.supportsVision("gpt-5.5"))
        assertFalse(ModelCapabilities.supportsVision("deepseek-v4-pro"))
        assertFalse(ModelCapabilities.supportsVision("qwen3-8B"))
        assertFalse(ModelCapabilities.supportsVision("gpt-oss-120b-high-reasoning"))
        assertFalse(ModelCapabilities.supportsVision(""))
        assertTrue(ModelCapabilities.supportsVision("deepseek-v4-flash"))
    }
}
