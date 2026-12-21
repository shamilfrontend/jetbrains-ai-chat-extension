package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ru.transitcard.aichat.mcp.ApprovalPolicy
import ru.transitcard.aichat.mcp.McpTool

data class TouchedPath(
    val path: String,
    val expandDirectory: Boolean = false,
)

object CheckpointPaths {
    private val pathKeys = listOf(
        "pathInProject",
        "relativePath",
        "filePath",
        "file_path",
        "path",
        "file",
        "uri",
    )

    fun isMutatingTool(tool: McpTool): Boolean =
        tool.serverId != PlanTools.SERVER_ID &&
            tool.serverId != "builtin" &&
            !ApprovalPolicy.isReadOnly(tool)

    fun isIgnored(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        if (normalized == PlanTools.PLANS_DIR || normalized.startsWith(PlanTools.PLANS_DIR + "/")) return true
        // Абсолютный путь внутри проекта: /.../.aichat/plans/...
        val plansSegment = "/" + PlanTools.PLANS_DIR + "/"
        return normalized.contains(plansSegment) || normalized.endsWith("/" + PlanTools.PLANS_DIR)
    }

    fun touched(toolName: String, arguments: JsonObject): List<TouchedPath> {
        val lower = toolName.lowercase()
        val result = LinkedHashMap<String, TouchedPath>()
        fun add(path: String, expandDirectory: Boolean = false) {
            val trimmed = path.trim()
            if (trimmed.isEmpty() || trimmed == "/dev/null" || trimmed == "(без пути)") return
            val slash = trimmed.replace('\\', '/')
            // Абсолютные пути сохраняем как есть, чтобы CheckpointStore мог их отнормировать к корню проекта.
            val normalized = if (slash.startsWith("/")) slash else slash.trimStart('/')
            if (isIgnored(normalized)) return
            val existing = result[normalized]
            if (existing == null || (expandDirectory && !existing.expandDirectory)) {
                result[normalized] = TouchedPath(normalized, expandDirectory)
            }
        }

        if (lower == "apply_patch" || lower == "patch" || lower == "kimi_apply_patch") {
            val patch = arguments.string("input")
                ?: arguments.string("patch")
                ?: arguments.string("text")
            if (!patch.isNullOrBlank()) {
                parsePatchPaths(patch).forEach { add(it) }
            }
        }
        val isDeleteDir = (lower.startsWith("delete_") || lower.contains("remove")) &&
            (arguments.contains("isFolder") || arguments.contains("isRecursive"))
        pathKeys.forEach { key ->
            arguments.string(key)?.let { add(it, expandDirectory = isDeleteDir) }
        }
        return result.values.toList()
    }

    fun parsePatchPaths(patch: String): List<String> {
        val paths = LinkedHashSet<String>()
        patch.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd()
            when {
                line.startsWith("*** Add File:") -> paths.add(line.removePrefix("*** Add File:").trim())
                line.startsWith("*** Update File:") -> paths.add(line.removePrefix("*** Update File:").trim())
                line.startsWith("*** Delete File:") -> paths.add(line.removePrefix("*** Delete File:").trim())
                line.startsWith("*** Move to:") -> paths.add(line.removePrefix("*** Move to:").trim())
                line.startsWith("+++ ") -> {
                    val target = line.removePrefix("+++ ").trim().substringBefore('\t')
                    paths.add(target)
                }
                line.startsWith("diff --git ") -> {
                    val parts = line.removePrefix("diff --git ").trim().split(" ")
                    if (parts.size >= 2) paths.add(parts[1])
                    if (parts.size >= 3) paths.add(parts[2])
                }
            }
        }
        return paths
            .map { raw ->
                val cleaned = raw
                    .removePrefix("a/")
                    .removePrefix("b/")
                    .trim()
                    .trim('"')
                cleaned
            }
            .filter { it.isNotBlank() && it != "/dev/null" }
            .distinct()
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
