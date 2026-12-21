package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonObject

data class RawMcpTool(
    val serverId: String,
    val serverLabel: String,
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val annotationsReadOnly: Boolean = false,
)

data class McpTool(
    val serverId: String,
    val serverLabel: String,
    val name: String,
    val exposedName: String,
    val description: String,
    val inputSchema: JsonObject,
    val readOnly: Boolean = false,
    val annotationsReadOnly: Boolean = false,
)

data class McpCallResult(
    val text: String,
    val isError: Boolean = false,
)

class McpConnectionException(message: String, cause: Throwable? = null) : Exception(message, cause)

enum class ChatMode(val id: String, val label: String) {
    CHAT("CHAT", "Chat"),
    PLAN("PLAN", "Plan"),
    AGENT("AGENT", "Agent");

    companion object {
        fun fromId(value: String?): ChatMode =
            entries.firstOrNull { it.id.equals(value, ignoreCase = true) } ?: AGENT
    }
}
