package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ru.transitcard.aichat.llm.GatewayMessage

/**
 * Provider-only trim контекста на отправке (по мотивам Sapphire trimChatContext.ts).
 * Меняет только копию списка сообщений для запроса: история сессии и UI не затрагиваются.
 * Приоритет: старые tool-результаты, потом assistant, user почти не трогаем;
 * первое и последние четыре сообщения защищены.
 */
object ProviderMessageTrimmer {
    const val TRIM_TO_LEN = 120
    private const val MAX_PASSES = 100

    fun estimateTokens(messages: List<GatewayMessage>): Int {
        var total = 0
        for (message in messages) {
            total += estimateMessageTokens(message)
        }
        return total
    }

    fun estimateMessageTokens(message: GatewayMessage): Int {
        val text = textContent(message)
        var tokens = TokenEstimator.estimateText(text)
        message.toolCalls?.forEach { call ->
            tokens += TokenEstimator.estimateText(call.function.name)
            tokens += TokenEstimator.estimateText(call.function.arguments)
        }
        message.reasoningContent?.takeIf { it.isNotBlank() }?.let { tokens += TokenEstimator.estimateText(it) }
        if (text == null) {
            // Мультимодальный content: картинка оценивается как 1000 токенов, прочее — по длине JSON.
            val array = message.content as? JsonArray
            if (array != null) {
                val hasImage = array.any { part ->
                    part is JsonObject && part["type"]?.let { (it as? JsonPrimitive)?.contentOrNull } == "image_url"
                }
                tokens += if (hasImage) TokenEstimator.IMAGE_TOKENS else TokenEstimator.estimateText(array.toString())
            }
        }
        return tokens
    }

    private fun textContent(message: GatewayMessage): String? {
        val primitive = message.content as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    /**
     * Вернуть копию сообщений, поджатую под окно модели, если оценка превышает бюджет.
     * window — окно контекста; reserve — резерв под ответ; extraOverheadTokens — определения tools/MCP.
     */
    fun trimToWindow(
        messages: List<GatewayMessage>,
        window: Int,
        reserve: Int,
        extraOverheadTokens: Int,
        calibration: Double = 1.0,
    ): List<GatewayMessage> {
        if (window <= 0 || messages.isEmpty()) return messages
        val budget = (window - reserve - extraOverheadTokens).coerceAtLeast(1)
        val cal = calibration.coerceIn(0.25, 4.0)
        val estimated = kotlin.math.round(estimateTokens(messages) * cal).toInt()
        if (estimated <= budget) return messages
        val freeEstimated = estimated - budget
        val tokensToFree = kotlin.math.ceil(freeEstimated / cal).toInt().coerceAtLeast(1)
        val copy = messages.toMutableList()
        trimMessagesToFreeTokens(copy, tokensToFree)
        return copy
    }

    fun trimMessagesToFreeTokens(messages: MutableList<GatewayMessage>, tokensToFree: Int) {
        var remaining = tokensToFree
        if (remaining <= 0 || messages.isEmpty()) return
        val alreadyTrimmed = mutableSetOf<Int>()
        val n = messages.size

        fun weight(index: Int): Double {
            val message = messages[index]
            if (message.role == "system") return 0.0
            val content = textContent(message) ?: return 0.0
            if (content.isEmpty() || index in alreadyTrimmed) return 0.0
            val base = estimateMessageTokens(message)
            var multiplier = 1.0 + (n - 1 - index).toDouble() / n.coerceAtLeast(1)
            multiplier *= when (message.role) {
                "tool" -> 12.0
                "user" -> 1.0
                else -> 10.0
            }
            if (index == 0 || index >= n - 1 - 3) multiplier *= 0.05
            return base * multiplier
        }

        var pass = 0
        while (remaining > 0 && pass < MAX_PASSES) {
            pass++
            var bestIndex = -1
            var bestWeight = -1.0
            for (i in messages.indices) {
                val w = weight(i)
                if (w > bestWeight) {
                    bestWeight = w
                    bestIndex = i
                }
            }
            if (bestIndex < 0) break
            val message = messages[bestIndex]
            val content = textContent(message) ?: break
            val beforeTokens = TokenEstimator.estimateText(content)
            val minKeep = minOf(TRIM_TO_LEN, content.length)
            if (content.length <= minKeep) {
                alreadyTrimmed.add(bestIndex)
                continue
            }
            val neededChars = (remaining * 4).coerceAtLeast(1)
            val targetLen = (content.length - neededChars).coerceAtLeast(minKeep)
            if (targetLen < content.length) {
                val cut = content.take(targetLen).trimEnd()
                val afterTokens = TokenEstimator.estimateText(cut)
                val freed = beforeTokens - afterTokens
                if (freed >= remaining) {
                    messages[bestIndex] = message.copy(content = JsonPrimitive("$cut…"))
                    return
                }
            }
            val collapsed = content.take(TRIM_TO_LEN - 1).trimEnd() + "…"
            val afterTokens = TokenEstimator.estimateText(collapsed)
            remaining -= (beforeTokens - afterTokens).coerceAtLeast(0)
            messages[bestIndex] = message.copy(content = JsonPrimitive(collapsed))
            alreadyTrimmed.add(bestIndex)
        }
    }
}
