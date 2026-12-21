package ru.transitcard.aichat.agent

/** Грубая оценка токенов контекста и EMA-калибровка по фактическому usage.prompt_tokens. */
object TokenEstimator {
    const val IMAGE_TOKENS = 1_000
    const val MAX_IMAGE_TOKENS = 8_192

    fun tokensForChars(chars: Int): Int = if (chars <= 0) 0 else (chars + 3) / 4

    fun estimateText(text: String?): Int = tokensForChars(text?.length ?: 0)

    /**
     * Оценка токенов изображения. Vision-модели считают картинку не по base64-длине,
     * но очень большие dataUrl нельзя оценивать фиксированной тысячей токенов:
     * иначе индикатор контекста и порог сжатия живут в другой реальности.
     */
    fun estimateImage(dataUrl: String?): Int {
        if (dataUrl.isNullOrBlank()) return IMAGE_TOKENS
        return maxOf(IMAGE_TOKENS, minOf(tokensForChars(dataUrl.length), MAX_IMAGE_TOKENS))
    }

    fun estimateAttachment(attachment: ChatAttachment): Int =
        if (attachment.kind == "image") {
            estimateImage(attachment.dataUrl)
        } else {
            estimateText(attachment.content ?: attachment.preview)
        }

    /** Оценка без калибровки: сумма текстов, вложений, reasoning, tool args и результатов. */
    fun estimateMessages(messages: List<ChatMessageRecord>): Int {
        var total = 0
        for (message in messages) {
            when (message.role) {
                "user" -> {
                    total += estimateText(message.content)
                    if (message.attachments.isNotEmpty()) {
                        message.attachments.forEach { total += estimateAttachment(it) }
                    } else {
                        // legacy-контекст превращается во вложение в buildUserMessage
                        total += estimateText(message.contextText)
                    }
                }
                "assistant" -> {
                    total += estimateText(message.content)
                    total += estimateText(message.reasoning)
                    message.toolCalls.forEach { call ->
                        total += estimateText(call.arguments)
                        total += estimateText(call.result)
                        total += estimateText(call.exposedName)
                    }
                }
                else -> total += estimateText(message.content)
            }
        }
        return total
    }

    data class ContextOverhead(
        val system: Int,
        val tools: Int,
        val mcp: Int,
    ) {
        val total: Int get() = system + tools + mcp
    }

    fun estimateContextOverhead(
        systemPrompt: String,
        builtinToolsJson: String,
        mcpToolsJson: String,
    ): ContextOverhead = ContextOverhead(
        system = estimateText(systemPrompt),
        tools = estimateText(builtinToolsJson),
        mcp = estimateText(mcpToolsJson),
    )

    fun estimateSystemOverhead(systemPrompt: String, toolsJson: String): Int =
        estimateText(systemPrompt) + estimateText(toolsJson)

    fun resolveContextWindow(
        model: String,
        manual: Map<String, Int>,
        detected: Map<String, Int>,
        defaultTokens: Int,
    ): Int = manual[model] ?: detected[model] ?: defaultTokens

    fun reserveOutputTokens(maxOutputTokens: Int, window: Int): Int =
        maxOutputTokens.coerceAtLeast(0).coerceAtMost(window)
}

class TokenCalibrator(initial: Double = 1.0) {
    private var smoothedEstimate = 0.0
    private var smoothedActual = 0.0
    var calibration: Double = initial
        private set

    @Synchronized
    fun record(estimatedPromptTokens: Int, actualPromptTokens: Int?) {
        if (actualPromptTokens == null || actualPromptTokens <= 0 || estimatedPromptTokens <= 0) return
        if (smoothedEstimate == 0.0) {
            smoothedEstimate = estimatedPromptTokens.toDouble()
            smoothedActual = actualPromptTokens.toDouble()
        } else {
            smoothedEstimate = smoothedEstimate * 0.7 + estimatedPromptTokens * 0.3
            smoothedActual = smoothedActual * 0.7 + actualPromptTokens * 0.3
        }
        if (smoothedEstimate > 0) {
            calibration = (smoothedActual / smoothedEstimate).coerceIn(0.25, 4.0)
        }
    }

    @Synchronized
    fun apply(estimatedTokens: Int): Int = kotlin.math.round(estimatedTokens * calibration).toInt()
}
