package ru.transitcard.aichat.agent

data class CompactionSplit(
    val prefix: List<ChatMessageRecord>,
    val tail: List<ChatMessageRecord>,
    val tailStartIndex: Int,
)

object ContextCompactor {
    const val THRESHOLD = 0.85
    const val KEEP_RECENT = 8
    const val SUMMARY_PREFIX = "[CONTEXT SUMMARY]\n"
    private const val LINE_MAX_CHARS = 1_200
    private const val TRANSCRIPT_MAX_CHARS = 80_000

    const val SYSTEM_PROMPT = """You compress a long coding-agent chat history into a concise handoff summary.
Write in the same language the user used. Use exactly these sections, short bullets, no preamble:
## Решения
## Файлы
## Открытые вопросы
Keep decisions, touched paths, and unresolved questions. Omit filler, repeated tool dumps, full file contents, and verbatim logs."""

    fun split(
        messages: List<ChatMessageRecord>,
        keepRecent: Int = KEEP_RECENT,
    ): CompactionSplit? {
        if (messages.size <= keepRecent) return null
        var start = messages.size - keepRecent
        while (start > 0 && messages[start].role != "user") start--
        if (start <= 0) return null
        val prefix = messages.subList(0, start)
        val tail = messages.subList(start, messages.size)
        if (prefix.size < 2) return null
        return CompactionSplit(prefix.toList(), tail.toList(), start)
    }

    fun shouldCompact(
        usedTokens: Int,
        window: Int,
        messageCount: Int,
        compactedAtMessageCount: Int,
        messages: List<ChatMessageRecord>,
    ): Boolean {
        if (window <= 0) return false
        if (usedTokens < THRESHOLD * window) return false
        if (messageCount <= compactedAtMessageCount) return false
        return split(messages) != null
    }

    private fun truncate(text: String, max: Int): String {
        val trimmed = text.trim()
        if (trimmed.length <= max) return trimmed
        return trimmed.take((max - 1).coerceAtLeast(0)) + "…"
    }

    fun buildTranscript(prefix: List<ChatMessageRecord>): String {
        val lines = mutableListOf<String>()
        for (message in prefix) {
            when (message.role) {
                "user" -> {
                    val text = message.content.trim()
                    if (text.isNotEmpty()) lines.add("USER: ${truncate(text, LINE_MAX_CHARS)}")
                }
                "assistant" -> {
                    val text = message.content.trim()
                    if (text.isNotEmpty()) lines.add("ASSISTANT: ${truncate(text, LINE_MAX_CHARS)}")
                    message.toolCalls.forEach { call ->
                        val params = truncate(call.arguments, 200)
                        val body = truncate(call.result.orEmpty(), LINE_MAX_CHARS)
                        lines.add(
                            listOf("TOOL", call.rawName.ifBlank { call.exposedName }, params, body)
                                .filter { it.isNotBlank() }
                                .joinToString(" "),
                        )
                    }
                }
                "context_summary" -> {
                    val text = message.content.trim()
                    if (text.isNotEmpty()) lines.add("PRIOR_SUMMARY: ${truncate(text, LINE_MAX_CHARS)}")
                }
                "restore_note" -> {
                    val text = message.content.trim()
                    if (text.isNotEmpty()) lines.add("RESTORE: ${truncate(text, LINE_MAX_CHARS)}")
                }
            }
        }
        val joined = lines.joinToString("\n")
        if (joined.length <= TRANSCRIPT_MAX_CHARS) return joined
        return joined.take(TRANSCRIPT_MAX_CHARS - 1) + "…"
    }

    fun buildUserPrompt(transcript: String): String =
        "Summarize the following conversation so another agent can continue without the full history.\n\n---\n$transcript\n---"

    fun summaryRecord(summary: String): ChatMessageRecord = ChatMessageRecord(
        id = java.util.UUID.randomUUID().toString(),
        role = "context_summary",
        content = summary.trim(),
    )
}
