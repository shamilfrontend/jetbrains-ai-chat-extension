package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ru.transitcard.aichat.mcp.McpTool
import java.io.File

/**
 * Готовит пары «до/после» для нативного diff IDE по аргументам изменяющего tool-вызова.
 * Поддерживает `create_new_file` и `apply_patch` (формат Codex `*** Update/Add/Delete File`
 * и обычный unified diff). Если патч не удалось применить локально, возвращает пустой список -
 * тогда остаётся текстовый предпросмотр в чате.
 */
data class NativeDiffPreview(
    val filePath: String,
    val before: String,
    val after: String,
    val isNew: Boolean = false,
    val isDeleted: Boolean = false,
)

object ApprovalNativeDiff {

    fun build(tool: McpTool, arguments: JsonObject, projectBasePath: String?): List<NativeDiffPreview> {
        val name = tool.name.lowercase()
        return when {
            name == "create_new_file" -> buildCreate(arguments, projectBasePath)
            name == "apply_patch" -> buildPatch(arguments, projectBasePath)
            else -> emptyList()
        }
    }

    private fun buildCreate(arguments: JsonObject, basePath: String?): List<NativeDiffPreview> {
        val path = stringArg(arguments, "pathInProject") ?: stringArg(arguments, "path") ?: return emptyList()
        val text = stringArg(arguments, "text").orEmpty()
        val existing = readExisting(basePath, path)
        return listOf(
            NativeDiffPreview(
                filePath = path,
                before = existing.orEmpty(),
                after = text,
                isNew = existing == null,
            ),
        )
    }

    private fun buildPatch(arguments: JsonObject, basePath: String?): List<NativeDiffPreview> {
        val patch = stringArg(arguments, "input")
            ?: stringArg(arguments, "patch")
            ?: arguments["input"]?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: return emptyList()
        val sections = parseCodexPatch(patch).ifEmpty { parseUnifiedPatch(patch) }
        if (sections.isEmpty()) return emptyList()
        val out = mutableListOf<NativeDiffPreview>()
        for (section in sections) {
            val existing = readExisting(basePath, section.path)
            val before = existing.orEmpty()
            val after = when (section.kind) {
                PatchKind.DELETE -> ""
                PatchKind.ADD -> section.hunks.flatMap { it.newLines }.joinToString("\n")
                PatchKind.UPDATE -> applyHunks(before, section.hunks) ?: return emptyList()
            }
            out.add(
                NativeDiffPreview(
                    filePath = section.path,
                    before = before,
                    after = after,
                    isNew = section.kind == PatchKind.ADD || existing == null,
                    isDeleted = section.kind == PatchKind.DELETE,
                ),
            )
        }
        return out
    }

    private enum class PatchKind { UPDATE, ADD, DELETE }

    private data class Hunk(val oldLines: List<String>, val newLines: List<String>)

    private data class PatchSection(
        val path: String,
        val kind: PatchKind,
        val hunks: List<Hunk>,
    )

    private fun parseCodexPatch(patch: String): List<PatchSection> {
        val sections = mutableListOf<PatchSection>()
        var currentPath: String? = null
        var currentKind: PatchKind? = null
        val hunks = mutableListOf<Hunk>()
        var oldLines = mutableListOf<String>()
        var newLines = mutableListOf<String>()
        var chunkOpen = false

        fun flushChunk() {
            if (chunkOpen && (oldLines.isNotEmpty() || newLines.isNotEmpty())) {
                hunks.add(Hunk(oldLines, newLines))
            }
            oldLines = mutableListOf()
            newLines = mutableListOf()
            chunkOpen = false
        }

        fun flushSection() {
            flushChunk()
            val path = currentPath
            val kind = currentKind
            if (path != null && kind != null) {
                sections.add(PatchSection(path, kind, hunks.toList()))
            }
            hunks.clear()
            currentPath = null
            currentKind = null
        }

        for (raw in patch.lines()) {
            when {
                raw.startsWith("*** Begin Patch") || raw.startsWith("*** End Patch") -> flushSection()
                raw.startsWith("*** Update File:") -> {
                    flushSection()
                    currentPath = raw.substringAfter("*** Update File:").trim()
                    currentKind = PatchKind.UPDATE
                }
                raw.startsWith("*** Add File:") -> {
                    flushSection()
                    currentPath = raw.substringAfter("*** Add File:").trim()
                    currentKind = PatchKind.ADD
                }
                raw.startsWith("*** Delete File:") -> {
                    flushSection()
                    currentPath = raw.substringAfter("*** Delete File:").trim()
                    currentKind = PatchKind.DELETE
                }
                raw.startsWith("*** Move to:") -> Unit
                raw.startsWith("@@") -> flushChunk().also { chunkOpen = true }
                raw.startsWith("*** ") -> Unit
                currentKind == PatchKind.ADD -> {
                    if (raw.startsWith("+") || raw.isEmpty()) {
                        newLines.add(raw.removePrefix("+"))
                        chunkOpen = true
                    }
                }
                currentKind == PatchKind.UPDATE -> {
                    when {
                        raw.startsWith("-") -> {
                            oldLines.add(raw.substring(1))
                            chunkOpen = true
                        }
                        raw.startsWith("+") -> {
                            newLines.add(raw.substring(1))
                            chunkOpen = true
                        }
                        raw.startsWith(" ") || raw.isEmpty() -> {
                            val line = if (raw.isEmpty()) "" else raw.substring(1)
                            oldLines.add(line)
                            newLines.add(line)
                            chunkOpen = true
                        }
                        else -> Unit
                    }
                }
                else -> Unit
            }
        }
        flushSection()
        return sections
    }

    private fun parseUnifiedPatch(patch: String): List<PatchSection> {
        val sections = mutableListOf<PatchSection>()
        var currentPath: String? = null
        val hunks = mutableListOf<Hunk>()
        var oldLines = mutableListOf<String>()
        var newLines = mutableListOf<String>()
        var inHunk = false

        fun flushHunk() {
            if (inHunk && (oldLines.isNotEmpty() || newLines.isNotEmpty())) {
                hunks.add(Hunk(oldLines, newLines))
            }
            oldLines = mutableListOf()
            newLines = mutableListOf()
            inHunk = false
        }

        fun flushSection() {
            flushHunk()
            val path = currentPath
            if (path != null) sections.add(PatchSection(path, PatchKind.UPDATE, hunks.toList()))
            hunks.clear()
            currentPath = null
        }

        for (raw in patch.lines()) {
            when {
                raw.startsWith("+++ ") -> {
                    val path = raw.removePrefix("+++ ").substringBefore('\t').trim()
                    if (currentPath == null && path.isNotEmpty()) {
                        currentPath = path.removePrefix("b/")
                    }
                }
                raw.startsWith("--- ") -> {
                    if (inHunk || oldLines.isNotEmpty() || newLines.isNotEmpty()) {
                        flushSection()
                    }
                }
                raw.startsWith("@@") -> {
                    flushHunk()
                    inHunk = true
                    if (currentPath == null) {
                        val candidate = patch.lines().firstOrNull { it.startsWith("+++ ") }
                            ?.removePrefix("+++ ")?.substringBefore('\t')?.trim()?.removePrefix("b/")
                        currentPath = candidate
                    }
                }
                inHunk && raw.startsWith("+") -> {
                    newLines.add(raw.substring(1))
                }
                inHunk && raw.startsWith("-") -> {
                    oldLines.add(raw.substring(1))
                }
                inHunk && (raw.startsWith(" ") || raw.isEmpty()) -> {
                    val line = if (raw.isEmpty()) "" else raw.substring(1)
                    oldLines.add(line)
                    newLines.add(line)
                }
                inHunk && raw.startsWith("\\") -> Unit
                else -> Unit
            }
        }
        flushSection()
        return sections
    }

    /** Применяет hunk-и к тексту; null, если не нашёл нужный контекст. */
    private fun applyHunks(before: String, hunks: List<Hunk>): String? {
        if (hunks.isEmpty()) return null
        val lines = before.split("\n").toMutableList()
        var searchFrom = 0
        for (hunk in hunks) {
            if (hunk.oldLines.isEmpty()) {
                val insertAt = (searchFrom + hunk.newLines.size).coerceIn(0, lines.size)
                lines.addAll(insertAt, hunk.newLines)
                searchFrom = insertAt + hunk.newLines.size
                continue
            }
            val index = findHunk(lines, hunk.oldLines, searchFrom) ?: return null
            repeat(hunk.oldLines.size) { lines.removeAt(index) }
            lines.addAll(index, hunk.newLines)
            searchFrom = index + hunk.newLines.size
        }
        return lines.joinToString("\n")
    }

    private fun findHunk(lines: List<String>, oldLines: List<String>, from: Int): Int? {
        if (oldLines.size > lines.size) return null
        for (start in from..(lines.size - oldLines.size)) {
            var matches = true
            for (i in oldLines.indices) {
                if (lines[start + i].trimEnd() != oldLines[i].trimEnd()) {
                    matches = false
                    break
                }
            }
            if (matches) return start
        }
        return null
    }

    private fun readExisting(basePath: String?, path: String): String? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return null
        val file = when {
            File(trimmed).isAbsolute -> File(trimmed)
            basePath != null -> File(basePath, trimmed)
            else -> return null
        }
        if (!file.isFile || file.length() > 5_000_000L) return null
        return runCatching { file.readText() }.getOrNull()
    }

    private fun stringArg(arguments: JsonObject, key: String): String? {
        val value = arguments[key] as? JsonPrimitive ?: return null
        return value.contentOrNull
    }
}
