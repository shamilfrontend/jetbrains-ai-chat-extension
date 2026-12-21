package ru.transitcard.aichat.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import ru.transitcard.aichat.mcp.ApprovalPolicy
import ru.transitcard.aichat.mcp.McpTool
import ru.transitcard.aichat.mcp.ToolPermissionCategory

/**
 * Какие результаты инструментов считаются недоверенными и какие одобрения
 * требуют повторного вопроса после недоверенного текста (как в Sapphire).
 */
object UntrustedPolicy {
    private val json = Json { isLenient = true }

    fun sourceFor(
        serverId: String,
        toolName: String,
        arguments: JsonObject,
        projectBasePath: String?,
    ): UntrustedSource? {
        if (serverId != "ide" && serverId != "builtin" && serverId != PlanTools.SERVER_ID) {
            return UntrustedSource.MCP
        }
        if (serverId == "builtin" || serverId == PlanTools.SERVER_ID) return null
        val lower = toolName.lowercase()
        if (lower.contains("terminal") || lower == "run_command") return UntrustedSource.COMMAND
        if (lower == "execute_run_configuration" || lower == "execute_tool") return UntrustedSource.COMMAND
        if (!projectBasePath.isNullOrBlank()) {
            val outside = WorkspacePathGuard.pathArguments(arguments, toolName).any { (key, raw) ->
                WorkspacePathGuard.isOutsideWorkspace(raw, key, projectBasePath)
            }
            if (outside) return UntrustedSource.FILE
        }
        return null
    }

    fun sourceFor(
        serverId: String,
        toolName: String,
        argumentsJson: String,
        projectBasePath: String?,
    ): UntrustedSource? {
        val arguments = runCatching {
            json.parseToJsonElement(argumentsJson) as? JsonObject
        }.getOrNull() ?: JsonObject(emptyMap())
        return sourceFor(serverId, toolName, arguments, projectBasePath)
    }

    /** Правки и терминал после недоверенного текста спрашивают подтверждение заново. */
    fun isEscalationCategory(tool: McpTool): Boolean {
        val category = ApprovalPolicy.category(tool) ?: return false
        return category == ToolPermissionCategory.EDIT_FILES ||
            category == ToolPermissionCategory.DELETE_FILES ||
            category == ToolPermissionCategory.TERMINAL_COMMANDS
    }

    fun isDeleteTool(tool: McpTool): Boolean = ApprovalPolicy.isDeleteTool(tool)
}
