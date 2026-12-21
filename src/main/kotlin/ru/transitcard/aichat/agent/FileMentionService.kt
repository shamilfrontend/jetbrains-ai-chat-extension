package ru.transitcard.aichat.agent

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vcs.changes.ChangeListManager
import java.io.File

object FileMentionRanker {
    private val skipDirs = setOf(".git", "node_modules", "build", "dist", ".idea", ".gradle", "out", ".next", "target", "vendor")

    fun isSkippedDir(name: String): Boolean = name.startsWith(".") || name in skipDirs

    fun isSubsequence(text: String, pattern: String): Boolean {
        var i = 0
        for (ch in text) {
            if (i < pattern.length && ch == pattern[i]) i++
        }
        return i == pattern.length
    }

    fun score(path: String, query: String): Int? {
        val p = path.lowercase()
        val q = query.lowercase()
        if (q.isEmpty()) return 0
        val nameIndex = p.lastIndexOf('/') + 1
        val name = p.substring(nameIndex)
        return when {
            name == q -> 1000
            name.startsWith(q) -> 800 - name.length
            name.contains(q) -> 600 - name.length
            p.contains(q) -> 400 - p.length / 10
            p.startsWith(q) -> 700 - p.length
            isSubsequence(p, q) -> 200 - p.length / 10
            else -> null
        }
    }

    fun rank(paths: List<String>, query: String, limit: Int = 20): List<String> =
        paths
            .mapNotNull { path -> score(path, query)?.let { path to it } }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.length }.thenBy { it.first })
            .map { it.first }
            .take(limit)
}

/**
 * Поиск файлов для `@`-упоминаний. При наличии [project] использует индекс IDE
 * (ProjectFileIndex + ChangeListManager), иначе (юнит-тесты, нет проекта) - обход диска.
 */
class FileMentionService(
    private val basePath: String?,
    private val project: Project? = null,
) {
    fun search(query: String, limit: Int = 20): List<String> {
        val base = basePath ?: return emptyList()
        val root = File(base)
        if (!root.isDirectory) return emptyList()
        val fromIndex = if (project != null && !project.isDisposed) searchViaIndex(project, base) else null
        val all = fromIndex ?: walkDisk(root, base)
        return FileMentionRanker.rank(all, query.trim(), limit)
    }

    /** Возвращает null, если индекс недоступен (тогда вызывающий делает fallback на обход диска). */
    private fun searchViaIndex(project: Project, base: String): List<String>? = runCatching {
        val root = runCatching { File(base).canonicalFile }.getOrNull() ?: return@runCatching emptyList()
        val all = mutableListOf<String>()
        runReadAction {
            val fileIndex = ProjectRootManager.getInstance(project).fileIndex
            val changeList = runCatching { ChangeListManager.getInstance(project) }.getOrNull()
            fileIndex.iterateContent { vf ->
                if (vf.isDirectory) return@iterateContent true
                if (all.size >= MAX_INDEX_FILES) return@iterateContent false
                val file = runCatching { File(vf.path) }.getOrNull() ?: return@iterateContent true
                val canonical = runCatching { file.canonicalFile }.getOrDefault(file)
                val relative = runCatching {
                    root.toPath().relativize(canonical.toPath()).toString().replace('\\', '/')
                }.getOrNull() ?: return@iterateContent true
                if (relative.isEmpty()) return@iterateContent true
                if (IgnoreRules.isIgnored(base, relative, isDir = false)) return@iterateContent true
                if (changeList != null && runCatching { changeList.isIgnoredFile(vf) }.getOrDefault(false)) {
                    return@iterateContent true
                }
                all.add(relative)
                true
            }
        }
        all
    }.getOrNull()

    private fun walkDisk(root: File, base: String): List<String> {
        val all = mutableListOf<String>()
        root.walkTopDown()
            .onEnter { dir ->
                if (dir == root) return@onEnter true
                if (FileMentionRanker.isSkippedDir(dir.name)) return@onEnter false
                val relDir = runCatching {
                    root.toPath().relativize(dir.toPath()).toString().replace('\\', '/')
                }.getOrNull() ?: return@onEnter true
                relDir.isEmpty() || !IgnoreRules.isIgnored(base, relDir, isDir = true)
            }
            .onLeave { dir -> dir != root }
            .forEach { file ->
                if (all.size >= MAX_INDEX_FILES) return@forEach
                if (!file.isFile) return@forEach
                val relative = runCatching {
                    root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                }.getOrNull() ?: return@forEach
                if (IgnoreRules.isIgnored(base, relative, isDir = false)) return@forEach
                all.add(relative)
            }
        return all
    }

    private companion object {
        const val MAX_INDEX_FILES = 5000
    }
}
