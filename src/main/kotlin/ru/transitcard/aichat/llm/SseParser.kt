package ru.transitcard.aichat.llm

/**
 * Minimal SSE accumulator for OpenAI-compatible streaming.
 * Accepts raw lines (without line terminators) and returns complete event data payloads.
 */
class SseAccumulator {
    private val data = StringBuilder()

    fun acceptLine(rawLine: String): List<String> {
        val line = rawLine.trimEnd('\r')
        if (line.isEmpty()) return flush()
        if (line.startsWith(":")) return emptyList()
        if (line.startsWith("data:")) {
            val value = line.removePrefix("data:").removePrefix(" ")
            if (data.isNotEmpty()) data.append('\n')
            data.append(value)
        }
        return emptyList()
    }

    fun finish(): List<String> = flush()

    private fun flush(): List<String> {
        if (data.isEmpty()) return emptyList()
        val payload = data.toString()
        data.setLength(0)
        if (payload.isBlank()) return emptyList()
        return listOf(payload)
    }
}
