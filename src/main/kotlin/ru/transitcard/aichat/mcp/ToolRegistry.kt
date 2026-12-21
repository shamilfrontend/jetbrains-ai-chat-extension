package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import ru.transitcard.aichat.llm.OpenAiFunctionDef
import ru.transitcard.aichat.llm.OpenAiToolDef
import java.security.MessageDigest

class ToolRegistry(
    ideTools: List<RawMcpTool>,
    externalTools: List<RawMcpTool>,
) {
    val allTools: List<McpTool>
    private val byExposedName: Map<String, McpTool>

    init {
        val used = HashSet<String>()
        val result = mutableListOf<McpTool>()
        (ideTools + externalTools).forEach { raw ->
            val tool = McpTool(
                serverId = raw.serverId,
                serverLabel = raw.serverLabel,
                name = raw.name,
                exposedName = uniqueExposedName(raw, used),
                description = compressDescription(
                    raw.description.trim().ifBlank { raw.name },
                    MAX_TOOL_DESCRIPTION_CHARS,
                ),
                inputSchema = compressSchema(ensureObjectSchema(raw.inputSchema)),
                readOnly = ApprovalPolicy.isReadOnly(
                    raw.serverId,
                    raw.name,
                    raw.annotationsReadOnly,
                ),
                annotationsReadOnly = raw.annotationsReadOnly,
            )
            used.add(tool.exposedName)
            result.add(tool)
        }
        allTools = result
        byExposedName = result.associateBy { it.exposedName }
    }

    fun availableTools(mode: ChatMode, groups: Set<String>? = null): List<McpTool> {
        val modeFiltered = when (mode) {
            ChatMode.CHAT -> emptyList()
            ChatMode.PLAN -> allTools.filter { it.readOnly }
            ChatMode.AGENT -> allTools
        }
        if (groups == null) return modeFiltered
        return modeFiltered.filter { it.serverId in groups }
    }

    fun openAiTools(mode: ChatMode, groups: Set<String>? = null): List<OpenAiToolDef> = availableTools(mode, groups).map { tool ->
        OpenAiToolDef(
            function = OpenAiFunctionDef(
                name = tool.exposedName,
                description = tool.description,
                parameters = tool.inputSchema,
            ),
        )
    }

    fun find(exposedName: String): McpTool? = byExposedName[exposedName]

    fun prepareArguments(tool: McpTool, arguments: JsonObject, projectBasePath: String?): JsonObject {
        if (tool.serverId != "ide") return arguments
        val properties = tool.inputSchema["properties"] as? JsonObject ?: return arguments
        var prepared = arguments
        if (!projectBasePath.isNullOrBlank() &&
            properties.containsKey("projectPath") &&
            !prepared.containsKey("projectPath")
        ) {
            prepared = JsonObject(prepared + ("projectPath" to JsonPrimitive(projectBasePath)))
        }
        if (tool.name == "execute_terminal_command" && properties.containsKey("timeout")) {
            prepared = boundLongRunningTimeout(prepared)
        }
        return prepared
    }

    /** Долгоживущие команды (дев-сервер, watch) не должны ждать полный таймаут инструмента. */
    private fun boundLongRunningTimeout(arguments: JsonObject): JsonObject {
        val command = (arguments["command"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return arguments
        if (!LongRunningCommand.isLikelyLongRunning(command)) return arguments
        val requestedMs = (arguments["timeout"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        if (requestedMs != null && requestedMs <= LongRunningCommand.LONG_RUNNING_TIMEOUT_MS) return arguments
        return JsonObject(arguments + ("timeout" to JsonPrimitive(LongRunningCommand.LONG_RUNNING_TIMEOUT_MS)))
    }

    private fun uniqueExposedName(raw: RawMcpTool, used: Set<String>): String {
        val base = exposedBaseName(raw)
        if (base !in used) return base
        var counter = 2
        while (true) {
            val suffix = "_$counter"
            val candidate = base.take((64 - suffix.length).coerceAtLeast(1)) + suffix
            if (candidate !in used) return candidate
            counter++
        }
    }

    private fun exposedBaseName(raw: RawMcpTool): String {
        val base = if (raw.serverId == "ide") {
            sanitize(raw.name)
        } else {
            "mcp__${sanitize(raw.serverId)}__${sanitize(raw.name)}"
        }
        if (base.length <= 64) return base
        val digest = sha256Short(base)
        return base.take(55) + "_" + digest
    }

    private fun sanitize(value: String): String {
        val cleaned = value.map { ch ->
            if (ch.isLetterOrDigit() && ch.code < 128 || ch == '_' || ch == '-') ch else '_'
        }.joinToString("")
        return cleaned.ifBlank { "tool" }
    }

    private fun sha256Short(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    private fun ensureObjectSchema(schema: JsonObject): JsonObject {
        if (schema["type"] is JsonPrimitive && schema["properties"] is JsonObject) return schema
        return buildJsonObject {
            put("type", "object")
            (schema["properties"] as? JsonObject)?.let { put("properties", it) }
            (schema["required"] as? kotlinx.serialization.json.JsonArray)?.let { put("required", it) }
            schema.forEach { (key, value) ->
                if (key != "type" && key != "properties" && key != "required") put(key, value)
            }
            if (schema["properties"] == null) put("properties", buildJsonObject { })
        }
    }

    private fun compressDescription(text: String, limit: Int): String {
        val normalized = text.trim()
        if (normalized.length <= limit) return normalized
        return normalized.take((limit - 1).coerceAtLeast(0)).trimEnd() + "…"
    }

    private fun compressSchema(schema: JsonObject): JsonObject = compressElement(schema) as JsonObject

    private fun compressElement(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> buildJsonObject {
            element.forEach { (key, value) ->
                when {
                    key == "enum" -> put(key, value)
                    key == "description" && value is JsonPrimitive && value.isString ->
                        put(key, JsonPrimitive(compressDescription(value.content, MAX_SCHEMA_DESCRIPTION_CHARS)))
                    else -> put(key, compressElement(value))
                }
            }
        }
        is JsonArray -> JsonArray(element.map { compressElement(it) })
        else -> element
    }

    companion object {
        const val MAX_TOOL_DESCRIPTION_CHARS = 800
        const val MAX_SCHEMA_DESCRIPTION_CHARS = 300

        fun empty(): ToolRegistry = ToolRegistry(emptyList(), emptyList())
    }
}
