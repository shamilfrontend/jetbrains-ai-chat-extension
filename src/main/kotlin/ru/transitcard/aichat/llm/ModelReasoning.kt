package ru.transitcard.aichat.llm

data class ModelReasoningCapabilities(
    val canTurnOff: Boolean,
    val efforts: List<String>,
    val default: String?,
)

/**
 * Capabilities reasoning-режима по id модели, как в таблице Sapphire modelCapabilities.ts.
 * Если модель не распознана, возвращается null: строка «Усилие» не показывается,
 * reasoning_effort в запрос не отправляется.
 */
object ModelReasoning {
    private val EFFORTS_LOW_MEDIUM_HIGH = listOf("low", "medium", "high")
    private val EFFORTS_LOW_HIGH_MAX = listOf("low", "high", "max")

    private val qwenGlm = ModelReasoningCapabilities(
        canTurnOff = true,
        efforts = EFFORTS_LOW_MEDIUM_HIGH,
        default = "low",
    )
    private val deepseekV4 = ModelReasoningCapabilities(
        canTurnOff = true,
        efforts = EFFORTS_LOW_HIGH_MAX,
        default = "high",
    )
    private val kimiK3 = ModelReasoningCapabilities(
        canTurnOff = false,
        efforts = EFFORTS_LOW_HIGH_MAX,
        default = "max",
    )
    private val openAiReasoning = ModelReasoningCapabilities(
        canTurnOff = false,
        efforts = EFFORTS_LOW_MEDIUM_HIGH,
        default = "medium",
    )
    private val grokMini = ModelReasoningCapabilities(
        canTurnOff = false,
        efforts = EFFORTS_LOW_MEDIUM_HIGH,
        default = "low",
    )
    private val gptReasoning = ModelReasoningCapabilities(
        canTurnOff = true,
        efforts = EFFORTS_LOW_MEDIUM_HIGH,
        default = "medium",
    )

    fun capabilitiesFor(model: String): ModelReasoningCapabilities? {
        val lower = model.trim().lowercase()
        if (lower.isEmpty()) return null
        return when {
            lower.startsWith("glm") || lower.startsWith("qwen") -> qwenGlm
            lower.startsWith("deepseek-v4") || lower.startsWith("deepseek-flash") -> deepseekV4
            lower.startsWith("kimi-k3") -> kimiK3
            lower.startsWith("o1") || lower.startsWith("o3") || lower.startsWith("o4") -> openAiReasoning
            lower.startsWith("grok-3-mini") -> grokMini
            lower.startsWith("gpt-5") || lower.startsWith("gpt-oss") -> gptReasoning
            else -> null
        }
    }
}
