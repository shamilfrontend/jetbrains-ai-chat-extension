package ru.transitcard.aichat.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ru.transitcard.aichat.mcp.McpTool

data class ApprovalPreview(
    val title: String,
    val diff: String? = null,
    val command: String? = null,
)

object DiffPreview {
    private val json = Json { prettyPrint = true; isLenient = true }

    fun build(tool: McpTool, arguments: JsonObject): ApprovalPreview {
        val toolName = tool.name.lowercase()
        return when {
            toolName == "apply_patch" -> {
                val patch = arguments.string("input")
                    ?: arguments.string("patch")
                    ?: arguments.toString()
                ApprovalPreview(title = "Патч изменений", diff = normalizePatch(patch))
            }
            toolName == "create_new_file" -> {
                val path = arguments.string("pathInProject") ?: arguments.string("path") ?: "(без пути)"
                val text = arguments.string("text").orEmpty()
                val diff = if (text.isEmpty()) "" else text.lines().joinToString("\n") { "+$it" }
                ApprovalPreview(title = "Новый файл: $path", diff = diff)
            }
            toolName == "execute_terminal_command" -> {
                val command = arguments.string("command") ?: arguments.toString()
                ApprovalPreview(title = "Команда в терминале", command = command)
            }
            toolName == "reformat_file" -> {
                ApprovalPreview(title = "Форматирование файлов", diff = arguments.toString())
            }
            toolName == "rename_refactoring" -> {
                val oldName = arguments.string("oldName") ?: arguments.string("symbol") ?: ""
                val newName = arguments.string("newName") ?: ""
                ApprovalPreview(title = "Переименование $oldName -> $newName", diff = arguments.toString())
            }
            toolName == "execute_tool" -> {
                ApprovalPreview(title = "Универсальный вызов IDE-инструмента", command = arguments.string("command"))
            }
            else -> ApprovalPreview(
                title = "Вызов ${tool.name}${if (tool.serverId != "ide") " (${tool.serverLabel})" else ""}",
                diff = json.encodeToString(JsonObject.serializer(), arguments),
            )
        }
    }

    private fun normalizePatch(patch: String): String {
        val lines = patch.lines()
        if (lines.any { it.startsWith("@@") || it.startsWith("+++") || it.startsWith("---") }) {
            return patch
        }
        return lines.joinToString("\n") { line ->
            when {
                line.startsWith("*** Add File:") || line.startsWith("*** Update File:") ||
                    line.startsWith("*** Delete File:") || line.startsWith("*** Move to:") -> line
                line.startsWith("+") || line.startsWith("-") || line.startsWith("@@") || line.startsWith(" ") -> line
                line.isBlank() -> line
                else -> " $line"
            }
        }
    }

    private fun JsonObject.string(key: String): String? {
        val value = this[key] as? JsonPrimitive ?: return null
        return value.contentOrNull
    }
}
