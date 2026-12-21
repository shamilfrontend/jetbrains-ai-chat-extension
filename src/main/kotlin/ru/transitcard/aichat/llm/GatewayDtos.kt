package ru.transitcard.aichat.llm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class GatewayModel(
    val id: String,
    val contextWindow: Int? = null,
)

@Serializable
data class GatewayMessage(
    val role: String,
    val content: JsonElement? = null,
    @SerialName("tool_calls") val toolCalls: List<GatewayToolCall>? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
) {
    constructor(
        role: String,
        content: String?,
        toolCalls: List<GatewayToolCall>? = null,
        toolCallId: String? = null,
        reasoningContent: String? = null,
    ) : this(
        role = role,
        content = content?.let { JsonPrimitive(it) },
        toolCalls = toolCalls,
        toolCallId = toolCallId,
        reasoningContent = reasoningContent,
    )
}

@Serializable
data class GatewayToolCall(
    val id: String,
    val type: String = "function",
    val function: GatewayFunctionCall,
)

@Serializable
data class GatewayFunctionCall(
    val name: String,
    val arguments: String,
)

@Serializable
data class GatewayTool(
    val serverId: String,
    val serverLabel: String,
    val name: String,
    val exposedName: String,
    val description: String,
    val inputSchema: JsonObject,
    val readOnly: Boolean = false,
    val annotationsReadOnly: Boolean = false,
)

@Serializable
data class OpenAiToolDef(
    val type: String = "function",
    val function: OpenAiFunctionDef,
)

@Serializable
data class OpenAiFunctionDef(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

@Serializable
data class StreamOptions(
    @SerialName("include_usage") val includeUsage: Boolean = true,
)

@Serializable
data class ChatCompletionRequest(
    val model: String,
    val messages: List<GatewayMessage>,
    val stream: Boolean,
    @SerialName("stream_options") val streamOptions: StreamOptions? = null,
    val tools: List<OpenAiToolDef>? = null,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
)

data class StreamedToolCall(
    val index: Int,
    val id: String,
    val name: String,
    val arguments: String,
)

data class ChatResult(
    val content: String,
    val reasoningContent: String,
    val toolCalls: List<StreamedToolCall>,
    val finishReason: String?,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
)

interface ChatStreamListener {
    fun onContentDelta(text: String) {}
    fun onReasoningDelta(text: String) {}
    fun onToolCallDelta(toolCall: StreamedToolCall) {}
}

class GatewayException(
    message: String,
    val status: Int? = null,
    cause: Throwable? = null,
    /** Шлюз не смог подключиться к бэкенду конкретной модели (Hosted_vllmException и т.п.). */
    val modelUnavailable: Boolean = false,
    /** Имя группы/модели из тела ошибки шлюза (`Received Model Group=...`), если удалось извлечь. */
    val modelGroup: String? = null,
    /** Модели, которые уже не сработали в этом прогоне (для итоговой ошибки «нет доступных моделей»). */
    val failedModels: List<String> = emptyList(),
) : java.io.IOException(message, cause)
