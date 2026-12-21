package ru.transitcard.aichat.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import ru.transitcard.aichat.PluginPaths
import ru.transitcard.aichat.mcp.ChatMode
import ru.transitcard.aichat.mcp.McpCallResult
import ru.transitcard.aichat.mcp.McpTool
import java.io.File

@Serializable
data class PlanTodoItem(
    val id: String,
    val content: String,
    val status: String = "pending",
)

data class PlanExecution(
    val result: McpCallResult,
    val plan: ActivePlanState? = null,
)

object PlanTools {
    const val SERVER_ID = "builtin"
    const val SERVER_LABEL = "TransitCard"
    const val CREATE_PLAN = "create_plan"
    const val UPDATE_PLAN = "update_plan"
    const val PLANS_DIR = PluginPaths.PLANS_DIR

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun toolsFor(mode: ChatMode, allowUpdatePlan: Boolean): List<McpTool> {
        val tools = mutableListOf<McpTool>()
        when (mode) {
            ChatMode.CHAT -> return emptyList()
            ChatMode.PLAN -> {
                tools.add(createPlanTool())
                tools.add(updatePlanTool())
            }
            ChatMode.AGENT -> {
                if (allowUpdatePlan) tools.add(updatePlanTool())
            }
        }
        return tools
    }

    fun find(name: String, mode: ChatMode, allowUpdatePlan: Boolean): McpTool? =
        toolsFor(mode, allowUpdatePlan).firstOrNull { it.name == name }

    private fun createPlanTool(): McpTool = McpTool(
        serverId = SERVER_ID,
        serverLabel = SERVER_LABEL,
        name = CREATE_PLAN,
        exposedName = CREATE_PLAN,
        description = "Create an implementation plan file. Use in Plan mode before proposing code changes.",
        inputSchema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("name", buildJsonObject { put("type", "string"); put("description", "Short plan title") })
                    put("overview", buildJsonObject { put("type", "string"); put("description", "One or two sentence overview") })
                    put("plan", buildJsonObject { put("type", "string"); put("description", "Full plan in Markdown") })
                    put(
                        "todos",
                        buildJsonObject {
                            put("type", "array")
                            put(
                                "items",
                                buildJsonObject {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        buildJsonObject {
                                            put("id", buildJsonObject { put("type", "string") })
                                            put("content", buildJsonObject { put("type", "string") })
                                            put(
                                                "status",
                                                buildJsonObject {
                                                    put("type", "string")
                                                    put("enum", buildJsonArray {
                                                        add(JsonPrimitive("pending"))
                                                        add(JsonPrimitive("in_progress"))
                                                        add(JsonPrimitive("completed"))
                                                        add(JsonPrimitive("cancelled"))
                                                    })
                                                },
                                            )
                                        },
                                    )
                                    put("required", buildJsonArray { add(JsonPrimitive("content")) })
                                },
                            )
                        },
                    )
                },
            )
            put("required", buildJsonArray { add(JsonPrimitive("name")); add(JsonPrimitive("plan")) })
        },
        readOnly = true,
        annotationsReadOnly = true,
    )

    private fun updatePlanTool(): McpTool = McpTool(
        serverId = SERVER_ID,
        serverLabel = SERVER_LABEL,
        name = UPDATE_PLAN,
        exposedName = UPDATE_PLAN,
        description = "Update the current plan file and its todo progress.",
        inputSchema = buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    put("planPath", buildJsonObject { put("type", "string"); put("description", "Path returned by create_plan") })
                    put("name", buildJsonObject { put("type", "string") })
                    put("overview", buildJsonObject { put("type", "string") })
                    put("plan", buildJsonObject { put("type", "string") })
                    put(
                        "todos",
                        buildJsonObject {
                            put("type", "array")
                            put(
                                "items",
                                buildJsonObject {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        buildJsonObject {
                                            put("id", buildJsonObject { put("type", "string") })
                                            put("content", buildJsonObject { put("type", "string") })
                                            put(
                                                "status",
                                                buildJsonObject {
                                                    put("type", "string")
                                                    put(
                                                        "enum",
                                                        buildJsonArray {
                                                            add(JsonPrimitive("pending"))
                                                            add(JsonPrimitive("in_progress"))
                                                            add(JsonPrimitive("completed"))
                                                            add(JsonPrimitive("cancelled"))
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                    put("required", buildJsonArray { add(JsonPrimitive("content")) })
                                },
                            )
                        },
                    )
                },
            )
            put("required", buildJsonArray { add(JsonPrimitive("planPath")) })
        },
        readOnly = true,
        annotationsReadOnly = true,
    )

    fun execute(
        name: String,
        arguments: JsonObject,
        basePath: String?,
        current: ActivePlanState?,
    ): PlanExecution {
        if (basePath.isNullOrBlank()) {
            return PlanExecution(McpCallResult("Не открыт проект для записи плана", isError = true))
        }
        return when (name) {
            CREATE_PLAN -> createPlan(arguments, basePath, current)
            UPDATE_PLAN -> updatePlan(arguments, basePath, current)
            else -> PlanExecution(McpCallResult("Неизвестный инструмент плана: $name", isError = true))
        }
    }

    private fun createPlan(arguments: JsonObject, basePath: String, current: ActivePlanState?): PlanExecution {
        val name = arguments.string("name")?.trim()?.ifBlank { null } ?: "План"
        val overview = arguments.string("overview")?.trim().orEmpty()
        val plan = arguments.string("plan")?.trim().orEmpty()
        val todos = parseTodos(arguments["todos"] as? JsonArray)
        val relativePath = uniquePlanPath(basePath, name)
        val file = File(basePath, relativePath)
        file.parentFile?.mkdirs()
        file.writeText(renderPlanMarkdown(name, overview, plan, todos))
        val progress = progressLabel(todos)
        val state = ActivePlanState(
            planPath = relativePath,
            name = name,
            overview = overview,
            status = if (current?.planPath == relativePath && current.status == "building") "building" else "ready",
            progressLabel = progress,
            completedTodos = completedTodos(todos),
            totalTodos = todos.size,
        )
        return PlanExecution(McpCallResult(planResultJson(state, todos)), state)
    }

    private fun updatePlan(arguments: JsonObject, basePath: String, current: ActivePlanState?): PlanExecution {
        val requestedPath = arguments.string("planPath")?.trim()
        val planPath = requestedPath?.takeIf { it.isNotBlank() } ?: current?.planPath
            ?: return PlanExecution(McpCallResult("Не указан planPath", isError = true))
        val file = resolvePlanFile(basePath, planPath)
            ?: return PlanExecution(McpCallResult("Недопустимый путь плана: $planPath", isError = true))
        val samePlan = current?.planPath == normalizeRelative(basePath, file)
        val name = arguments.string("name")?.trim()?.ifBlank { null }
            ?: current?.takeIf { samePlan }?.name
            ?: file.nameWithoutExtension
        val overview = arguments.string("overview")?.trim()
            ?: current?.takeIf { samePlan }?.overview
            ?: ""
        val plan = arguments.string("plan")?.trim()
            ?: if (file.isFile) extractPlanBody(file, name, overview) else ""
        val todos = parseTodos(arguments["todos"] as? JsonArray)
        val effectiveTodos = if (arguments.containsKey("todos")) todos else emptyList()
        val relativePath = normalizeRelative(basePath, file)
        file.parentFile?.mkdirs()
        file.writeText(renderPlanMarkdown(name, overview, plan, effectiveTodos))
        val state = ActivePlanState(
            planPath = relativePath,
            name = name,
            overview = overview,
            status = if (samePlan && current?.status == "building") "building" else if (samePlan && current != null) current.status else "ready",
            progressLabel = progressLabel(effectiveTodos),
            completedTodos = completedTodos(effectiveTodos),
            totalTodos = effectiveTodos.size,
        )
        return PlanExecution(McpCallResult(planResultJson(state, effectiveTodos)), state)
    }

    private fun extractPlanBody(file: File, name: String, overview: String): String {
        var body = file.readText()
        if (body.startsWith("# ")) {
            val firstBreak = body.indexOf('\n')
            if (firstBreak >= 0) body = body.substring(firstBreak + 1).trimStart('\n')
        }
        val normalizedOverview = overview.trim()
        if (normalizedOverview.isNotEmpty() && body.startsWith(normalizedOverview)) {
            body = body.substring(normalizedOverview.length).trimStart('\n')
        }
        val todosIndex = body.lastIndexOf("\n## Todos")
        if (todosIndex >= 0) body = body.substring(0, todosIndex)
        return body.trim()
    }

    fun readPlan(basePath: String, planPath: String): String? {
        val file = resolvePlanFile(basePath, planPath) ?: return null
        return if (file.isFile) file.readText() else null
    }

    private fun completedTodos(todos: List<PlanTodoItem>): Int =
        todos.count { it.status == "completed" }

    fun progressLabel(todos: List<PlanTodoItem>): String? {
        if (todos.isEmpty()) return null
        val total = todos.size
        val inProgress = todos.indexOfFirst { it.status == "in_progress" }
        if (inProgress >= 0) return "${inProgress + 1} из $total · ${todos[inProgress].content}"
        val completed = todos.count { it.status == "completed" }
        if (completed >= total) return "Готово · $completed из $total"
        return "$completed из $total"
    }

    private fun planResultJson(state: ActivePlanState, todos: List<PlanTodoItem>): String {
        val obj = buildJsonObject {
            put("planPath", state.planPath)
            put("name", state.name)
            put("overview", state.overview)
            put("status", state.status)
            state.progressLabel?.let { put("progressLabel", it) }
            put("completedTodos", state.completedTodos)
            put("totalTodos", state.totalTodos)
            put(
                "todos",
                buildJsonArray {
                    todos.forEach { todo ->
                        add(
                            buildJsonObject {
                                put("id", todo.id)
                                put("content", todo.content)
                                put("status", todo.status)
                            },
                        )
                    }
                },
            )
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    fun renderPlanMarkdown(name: String, overview: String, plan: String, todos: List<PlanTodoItem>): String {
        val out = StringBuilder()
        out.append("# ").append(name).append("\n\n")
        if (overview.isNotBlank()) out.append(overview).append("\n\n")
        if (plan.isNotBlank()) out.append(plan.trim()).append("\n")
        if (todos.isNotEmpty()) {
            out.append("\n## Todos\n")
            todos.forEach { todo ->
                val mark = if (todo.status == "completed") "x" else " "
                val suffix = if (todo.status == "in_progress") " (in_progress)" else ""
                out.append("- [").append(mark).append("] ").append(todo.content).append(suffix).append("\n")
            }
        }
        return out.toString()
    }

    private fun parseTodos(raw: JsonArray?): List<PlanTodoItem> {
        if (raw == null) return emptyList()
        return raw.mapIndexedNotNull { index, element ->
            val obj = element as? JsonObject ?: return@mapIndexedNotNull null
            val content = obj.string("content")?.trim().orEmpty()
            if (content.isEmpty()) return@mapIndexedNotNull null
            val id = obj.string("id")?.trim()?.ifBlank { null } ?: "t${index + 1}"
            val status = obj.string("status")?.trim()?.takeIf { it in TODO_STATUSES } ?: "pending"
            PlanTodoItem(id = id, content = content, status = status)
        }
    }

    private val TODO_STATUSES = setOf("pending", "in_progress", "completed", "cancelled")

    private fun uniquePlanPath(basePath: String, name: String): String {
        val slug = slugify(name)
        val dir = File(basePath, PLANS_DIR)
        var candidate = "$PLANS_DIR/$slug.md"
        var counter = 2
        while (File(basePath, candidate).exists()) {
            candidate = "$PLANS_DIR/$slug-$counter.md"
            counter++
        }
        return candidate
    }

    private fun slugify(name: String): String {
        val mapped = buildString {
            for (ch in name.lowercase()) {
                if (ch.isLetterOrDigit() && ch.code < 128) append(ch)
                else if (ch == ' ' || ch == '_' || ch == '-' || ch == '.' || ch == '/') append('-')
            }
        }
        val cleaned = mapped.split('-').filter { it.isNotBlank() }.joinToString("-").take(50)
        return cleaned.ifBlank { "plan" }
    }

    private fun resolvePlanFile(basePath: String, path: String): File? {
        val root = File(basePath).canonicalFile
        val candidate = if (File(path).isAbsolute) File(path) else File(root, path)
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val relative = normalizeRelative(basePath, canonical)
        if (!relative.startsWith(PLANS_DIR)) return null
        return canonical
    }

    private fun normalizeRelative(basePath: String, file: File): String {
        val root = File(basePath).canonicalFile
        return runCatching { root.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\', '/') }
            .getOrDefault(file.name)
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
