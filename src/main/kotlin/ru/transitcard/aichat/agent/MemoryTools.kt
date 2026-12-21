package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import ru.transitcard.aichat.mcp.ChatMode
import ru.transitcard.aichat.mcp.McpCallResult
import ru.transitcard.aichat.mcp.McpTool

/**
 * Builtin-инструмент save_memory: долгоживущие факты о пользователе (scope user)
 * и о репозитории (scope workspace). Read-only для approval-политики, как create_plan.
 */
object MemoryTools {
    const val SERVER_ID = PlanTools.SERVER_ID
    const val SERVER_LABEL = PlanTools.SERVER_LABEL
    const val SAVE_MEMORY = "save_memory"

    fun tool(): McpTool = McpTool(
        serverId = SERVER_ID,
        serverLabel = SERVER_LABEL,
        name = SAVE_MEMORY,
        exposedName = SAVE_MEMORY,
        description = "Persist a short durable fact, or forget one. scope \"user\" is for the person and habits that hold in every project (language, review style, tools). scope \"workspace\" (default) is for this repository. Do not store temporary task notes or secrets. To forget, set forget true and pass the same key and scope.",
        inputSchema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put(
                        "type",
                        buildJsonObject {
                            put("type", "string")
                            put("description", "decision | preference | context")
                            put("enum", buildJsonArray {
                                add(JsonPrimitive("decision"))
                                add(JsonPrimitive("preference"))
                                add(JsonPrimitive("context"))
                            })
                        },
                    )
                    put("key", buildJsonObject { put("type", "string"); put("description", "Short stable key, e.g. package-manager or language") })
                    put("value", buildJsonObject { put("type", "string"); put("description", "Short fact value") })
                    put(
                        "tags",
                        buildJsonObject {
                            put("type", "array")
                            put("description", "Optional tags")
                            put("items", buildJsonObject { put("type", "string") })
                        },
                    )
                    put(
                        "scope",
                        buildJsonObject {
                            put("type", "string")
                            put("description", "user | workspace")
                            put("enum", buildJsonArray {
                                add(JsonPrimitive("user"))
                                add(JsonPrimitive("workspace"))
                            })
                        },
                    )
                    put("forget", buildJsonObject { put("type", "boolean"); put("description", "Delete the memory with this key and scope") })
                },
            )
            put("required", buildJsonArray { add(JsonPrimitive("key")) })
        },
        readOnly = true,
        annotationsReadOnly = true,
    )

    fun find(name: String, mode: ChatMode): McpTool? =
        if (mode == ChatMode.AGENT && name == SAVE_MEMORY) tool() else null

    fun execute(arguments: JsonObject, repository: MemoryRepository): McpCallResult {
        val scope = arguments.string("scope")?.trim()?.lowercase()?.takeIf { it == "user" } ?: "workspace"
        val key = arguments.string("key")?.trim().orEmpty()
        val forget = arguments.boolean("forget") == true
        val state = if (scope == "user") repository.loadUser() else repository.loadWorkspace()
        val mutation = if (forget) {
            MemoryStore.forget(state, key, scope)
        } else {
            val value = arguments.string("value").orEmpty()
            val tags = (arguments["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            val limits = if (scope == "user") MemoryStore.USER_LIMITS else MemoryStore.WORKSPACE_LIMITS
            MemoryStore.add(state, limits, arguments.string("type"), key, value, tags)
        }
        return when (mutation) {
            is MemoryMutation.Error -> McpCallResult(mutation.message, isError = true)
            is MemoryMutation.Ok -> {
                if (scope == "user") repository.saveUser(mutation.state) else repository.saveWorkspace(mutation.state)
                if (forget) {
                    McpCallResult("Memory forgotten: $scope/$key")
                } else {
                    val saved = MemoryStore.all(mutation.state).firstOrNull { it.key.equals(key, ignoreCase = true) }
                    val rendered = saved?.let { "${it.type}/${it.key}: ${it.value}" } ?: "$key"
                    McpCallResult("Memory saved ($scope): $rendered")
                }
            }
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
