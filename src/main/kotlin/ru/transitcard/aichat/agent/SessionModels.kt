package ru.transitcard.aichat.agent

import kotlinx.serialization.Serializable
import ru.transitcard.aichat.mcp.ChatMode

@Serializable
data class UiToolCall(
    val id: String,
    val exposedName: String,
    val rawName: String,
    val serverId: String,
    val serverLabel: String = "",
    val arguments: String = "{}",
    val status: String = "pending",
    val result: String? = null,
    val approvalTitle: String? = null,
    val approvalDiff: String? = null,
    val approvalCommand: String? = null,
    val approvalState: String? = null,
)

@Serializable
data class ChatAttachment(
    val id: String,
    val kind: String = "file",
    val label: String = "",
    val path: String? = null,
    val content: String? = null,
    val preview: String? = null,
    val dataUrl: String? = null,
    val mediaType: String? = null,
    val isSelection: Boolean = false,
    val fromHeuristic: Boolean = false,
)

@Serializable
data class QueuedMessageRecord(
    val id: String,
    val text: String,
    val mode: String = ChatMode.AGENT.id,
    val model: String = "",
    val attachments: List<ChatAttachment> = emptyList(),
    val provider: String = "",
)

@Serializable
data class ActivePlanState(
    val planPath: String,
    val name: String,
    val overview: String = "",
    val status: String = "ready",
    val progressLabel: String? = null,
    val completedTodos: Int = 0,
    val totalTodos: Int = 0,
)

@Serializable
data class ChatMessageRecord(
    val id: String,
    val role: String,
    val content: String = "",
    val reasoning: String? = null,
    val toolCalls: List<UiToolCall> = emptyList(),
    val contextLabel: String? = null,
    val contextText: String? = null,
    val attachments: List<ChatAttachment> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val isError: Boolean = false,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val autoResolvedModel: String? = null,
    /** Модель, которая оказалась недоступна перед тем, как ответ пришёл от другой модели. */
    val fallbackFromModel: String? = null,
    val durationMs: Long? = null,
    val tokensPerSecond: Double? = null,
    val pauseReason: String? = null,
    val checkpointId: String? = null,
    val useful: Boolean? = null,
    val reviewComments: List<ReviewComment> = emptyList(),
)

@Serializable
data class ChatSession(
    val id: String,
    val title: String = "Новый чат",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val mode: String = ChatMode.AGENT.id,
    /** Провайдер выбранной модели (id из ProviderRegistry); пусто у старых сессий. */
    val provider: String = "",
    val model: String = "",
    val messages: List<ChatMessageRecord> = emptyList(),
    val pinned: Boolean = false,
    val folderId: String? = null,
    val queued: List<QueuedMessageRecord> = emptyList(),
    val activePlan: ActivePlanState? = null,
    val compactedAtMessageCount: Int = 0,
    /** Группы MCP-инструментов, выбранные пред-анализом для последнего запроса. null - ещё не определялись. */
    val toolGroups: List<String>? = null,
    /** Чекпоинты ходов, изменения которых пользователь принял кнопкой «Принять все». */
    val acceptedChangeCheckpoints: List<String> = emptyList(),
)

@Serializable
data class SessionSummary(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val pinned: Boolean = false,
    val folderId: String? = null,
)

@Serializable
data class ChatFolder(
    val id: String,
    val name: String,
    val order: Int = 0,
)
