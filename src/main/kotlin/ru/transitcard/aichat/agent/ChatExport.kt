package ru.transitcard.aichat.agent

import kotlinx.serialization.json.Json

object ChatExport {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    fun toMarkdown(session: ChatSession): String {
        val lines = mutableListOf<String>()
        lines.add("# ${session.title}")
        lines.add("")
        for (message in session.messages) {
            when (message.role) {
                "user" -> {
                    pushBlock(lines, "Пользователь", message.content)
                    val images = message.attachments.count { it.kind == "image" }
                    if (images > 0) lines.add("Изображения: $images")
                    if (images > 0) lines.add("")
                }
                "assistant" -> {
                    pushBlock(lines, "Ассистент", message.content)
                    message.toolCalls.forEach { call ->
                        lines.add("### Инструмент")
                        lines.add("")
                        lines.add(toolActionLine(call))
                        lines.add("")
                    }
                }
                "context_summary" -> pushBlock(lines, "Сводка", message.content)
                "restore_note" -> pushBlock(lines, "Восстановление", message.content)
            }
        }
        return lines.joinToString("\n").trimEnd() + "\n"
    }

    fun toJson(session: ChatSession): String =
        json.encodeToString(ChatSession.serializer(), sanitize(session))

    private fun sanitize(session: ChatSession): ChatSession {
        val messages = session.messages.map { message ->
            val attachments = message.attachments.map { attachment ->
                if (attachment.kind == "image") attachment.copy(dataUrl = null) else attachment
            }
            message.copy(attachments = attachments)
        }
        return session.copy(messages = messages)
    }

    private fun toolActionLine(call: UiToolCall): String {
        val name = call.rawName.ifBlank { call.exposedName }
        val args = call.arguments.replace(Regex("\\s+"), " ").take(200)
        val status = if (call.status.isBlank()) "" else " [${call.status}]"
        return "$name($args)$status"
    }

    private fun pushBlock(lines: MutableList<String>, title: String, body: String) {
        lines.add("### $title")
        lines.add("")
        lines.add(body.trimEnd())
        lines.add("")
    }
}
