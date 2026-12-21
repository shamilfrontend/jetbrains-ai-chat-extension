package ru.transitcard.aichat.llm

/** Capabilities моделей шлюза, не связанные с reasoning. */
object ModelCapabilities {
    private val visionExactPrefixes = listOf(
        "glm",
        "deepseek-v4-flash",
        "deepseek-flash",
        "kimi-k3",
        "kimi-k2.6",
        "kimi-k2.7",
        "gpt-5",
        "kimi",
        "glm-",
    )

    private val nonChatModelPattern = Regex("embed|rerank", RegexOption.IGNORE_CASE)

    /** Модель шлюза пригодна для чата, а не только для эмбеддингов или ранжирования. */
    fun isChatModel(model: String): Boolean =
        model.isNotBlank() && !nonChatModelPattern.containsMatchIn(model)

    fun supportsVision(model: String): Boolean {
        val lower = model.trim().lowercase()
        if (lower.isEmpty()) return false
        if (lower.startsWith("deepseek-v4-pro")) return false
        if (lower.startsWith("qwen")) return false
        if (lower.startsWith("gpt-oss")) return false
        if (lower.startsWith("deepseek-chat") || lower.startsWith("deepseek-reasoner")) return false
        if (lower.startsWith("grok-3-mini")) return false
        if (lower.startsWith("kimi-k2.5")) return false
        if (lower.startsWith("gpt-4o") || lower.startsWith("gpt-4.1")) return true
        if (lower.startsWith("o1") || lower.startsWith("o3") || lower.startsWith("o4")) return true
        if (lower.startsWith("grok-3")) return true
        if (lower.startsWith("anthropic/") || lower.startsWith("claude")) {
            return !lower.contains("3-5-haiku") && !lower.contains("3.5-haiku")
        }
        if (lower.startsWith("gemini")) return true
        return visionExactPrefixes.any { lower.startsWith(it) }
    }
}
