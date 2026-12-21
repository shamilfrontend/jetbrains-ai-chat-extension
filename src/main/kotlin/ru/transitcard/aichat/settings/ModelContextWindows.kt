package ru.transitcard.aichat.settings

/**
 * Ручные переопределения размера контекстного окна по моделям.
 * Хранятся в настройках одной строкой в формате "model=tokens", по одной записи на строку.
 */
object ModelContextWindows {
    const val MIN_TOKENS = 1_000
    const val MAX_TOKENS = 2_000_000

    fun parse(raw: String): Map<String, Int> =
        raw.lineSequence()
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                val separator = trimmed.lastIndexOf('=')
                if (separator <= 0 || separator == trimmed.lastIndex) return@mapNotNull null
                val model = trimmed.substring(0, separator).trim()
                val tokens = trimmed.substring(separator + 1).trim().toIntOrNull() ?: return@mapNotNull null
                if (model.isEmpty() || tokens <= 0) null else model to tokens.coerceIn(MIN_TOKENS, MAX_TOKENS)
            }
            .toMap()

    fun encode(limits: Map<String, Int>): String =
        limits.entries.joinToString("\n") { (model, tokens) -> "$model=${tokens.coerceIn(MIN_TOKENS, MAX_TOKENS)}" }

    fun withLimit(raw: String, model: String, tokens: Int?): String {
        val key = model.trim()
        if (key.isEmpty()) return raw
        val limits = parse(raw).toMutableMap()
        if (tokens == null || tokens <= 0) {
            limits.remove(key)
        } else {
            limits[key] = tokens.coerceIn(MIN_TOKENS, MAX_TOKENS)
        }
        return encode(limits)
    }

    fun resolve(
        model: String,
        manual: Map<String, Int>,
        detected: Map<String, Int>,
        defaultTokens: Int,
    ): Int = manual[model] ?: detected[model] ?: defaultTokens
}
