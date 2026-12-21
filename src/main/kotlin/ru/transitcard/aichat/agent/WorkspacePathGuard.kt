package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * Проверка путей в аргументах tool-вызовов относительно корня открытого проекта.
 * По умолчанию агент не выходит за workspace, как в Sapphire.
 */
object WorkspacePathGuard {
    private val pathKeys = listOf(
        "projectPath",
        "pathInProject",
        "relativePath",
        "filePath",
        "file_path",
        "path",
        "file",
        "uri",
        "directory",
        "dir",
        "targetPath",
    )

    private val projectRelativeKeys = setOf("pathInProject", "relativePath")
    private val patchKeys = listOf("input", "patch", "text")
    private val windowsAbsolute = Regex("""^[A-Za-z]:[\\/]""")

    /** Все пары (ключ, значение пути) из аргументов вызова, включая пути из apply_patch. */
    fun pathArguments(arguments: JsonObject, toolName: String? = null): List<Pair<String, String>> {
        val result = linkedMapOf<String, String>()
        for (key in pathKeys) {
            val value = (arguments[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (value.isNotEmpty()) result[key] = value
        }
        if (isPatchTool(toolName)) {
            for (key in patchKeys) {
                val value = (arguments[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (value.isNotBlank() && value.contains("*** ")) {
                    CheckpointPaths.parsePatchPaths(value).forEach { path ->
                        result.putIfAbsent("patch:$path", path)
                    }
                }
            }
        }
        return result.entries.map { it.key to it.value }
    }

    private fun isPatchTool(toolName: String?): Boolean {
        if (toolName == null) return true
        val lower = toolName.lowercase()
        return lower == "apply_patch" || lower == "patch" || lower.endsWith("_patch") || lower.contains("apply_patch")
    }

    fun normalizePathValue(raw: String): String {
        var value = raw.trim().trim('"', '\'')
        if (value.startsWith("file://")) value = value.removePrefix("file://")
        return value
    }

    private fun resolve(targetRoot: File, key: String, raw: String, home: File): File {
        val normalized = normalizePathValue(raw)
        val file = when {
            key in projectRelativeKeys -> File(targetRoot, normalized.trimStart('/', '\\'))
            normalized == "~" -> home
            normalized.startsWith("~/") || normalized.startsWith("~\\") ->
                File(home, normalized.removePrefix("~").trimStart('/', '\\'))
            normalized.startsWith("/") || windowsAbsolute.containsMatchIn(normalized) -> File(normalized)
            else -> File(targetRoot, normalized)
        }
        return runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
    }

    fun isOutsideWorkspace(raw: String, key: String, projectBasePath: String?): Boolean {
        if (projectBasePath.isNullOrBlank()) return false
        val normalized = normalizePathValue(raw)
        if (normalized.isEmpty() || normalized == "/dev/null") return false
        if (normalized.startsWith("http://") || normalized.startsWith("https://")) return false
        val root = runCatching { File(projectBasePath).canonicalFile }.getOrNull() ?: return false
        val home = File(System.getProperty("user.home").orEmpty())
        val candidate = resolve(root, key, raw, home)
        return !candidate.toPath().startsWith(root.toPath())
    }

    /** Причина блокировки выхода за корень проекта, либо null. */
    fun blockedReason(toolName: String, arguments: JsonObject, projectBasePath: String?): String? {
        if (projectBasePath.isNullOrBlank()) return null
        for ((key, raw) in pathArguments(arguments, toolName)) {
            if (isOutsideWorkspace(raw, key, projectBasePath)) {
                return "Путь вне открытого проекта запрещён для инструментов агента: $raw. " +
                    "Включите настройку «Разрешать пути вне проекта» или используйте путь внутри проекта."
            }
        }
        return null
    }
}
