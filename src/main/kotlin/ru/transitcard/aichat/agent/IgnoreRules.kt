package ru.transitcard.aichat.agent

import ru.transitcard.aichat.PluginPaths
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Подмножество gitignore для `.aiignore` и `.aichatignore`:
 * комментарии `#`, отрицание `!`, якорь `/`, каталог с `/` на конце, `*`, `**`, `?`.
 * Правила из вложенных файлов дополняют родительские и применяются после них.
 *
 * Это фильтр контекста и файловых инструментов агента, а не sandbox для shell-команд.
 */
object IgnoreRules {
    private const val CACHE_TTL_MS = 3_000L
    private val ignoreFileNames = listOf(".aiignore", PluginPaths.IGNORE_FILE)
    private val projectRelativeKeys = setOf("pathInProject", "relativePath")

    data class IgnoreRule(
        val baseDir: String,
        val negated: Boolean,
        val dirOnly: Boolean,
        val rawPattern: String,
        val regex: Regex,
    )

    private data class CacheEntry(val at: Long, val rules: List<IgnoreRule>)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() {
        cache.clear()
    }

    fun isIgnored(projectBasePath: String?, relativePath: String, isDir: Boolean = false): Boolean {
        if (projectBasePath.isNullOrBlank()) return false
        val root = runCatching { File(projectBasePath).canonicalFile }.getOrNull() ?: return false
        if (!root.isDirectory) return false
        val normalized = normalizeRelative(relativePath) ?: return false
        val ancestorDirs = mutableListOf("")
        val parts = normalized.split('/')
        var prefix = ""
        for (i in 0 until parts.size - 1) {
            prefix = if (prefix.isEmpty()) parts[i] else "$prefix/${parts[i]}"
            ancestorDirs.add(prefix)
        }
        val rules = ancestorDirs.flatMap { rulesForDir(root, it) }
        if (rules.isEmpty()) return false
        return evaluate(rules, normalized, isDir)
    }

    /** Правила только из корневых ignore-файлов (для диагностики и тестов). */
    fun discover(projectBasePath: String?): List<IgnoreRule> {
        if (projectBasePath.isNullOrBlank()) return emptyList()
        val root = runCatching { File(projectBasePath).canonicalFile }.getOrNull() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        return rulesForDir(root, "")
    }

    /** Путь из аргументов tool-вызова относительно корня проекта; null, если вне проекта/не путь. */
    fun relativePathFor(projectBasePath: String, raw: String, key: String? = null): String? {
        val normalized = WorkspacePathGuard.normalizePathValue(raw)
        if (normalized.isEmpty() || normalized == "/dev/null") return null
        if (normalized.startsWith("http://") || normalized.startsWith("https://")) return null
        val root = runCatching { File(projectBasePath).canonicalFile }.getOrNull() ?: return null
        val projectRelative = key != null && key in projectRelativeKeys
        val candidate = when {
            !projectRelative && File(normalized).isAbsolute -> File(normalized)
            else -> File(root, normalized.trimStart('/', '\\'))
        }
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (!canonical.toPath().startsWith(root.toPath())) return null
        val relative = root.toPath().relativize(canonical.toPath()).toString().replace('\\', '/')
        return relative.takeIf { it.isNotEmpty() && it != "." }
    }

    private fun normalizeRelative(raw: String): String? {
        var path = raw.trim().replace('\\', '/')
        if (path.isEmpty()) return null
        while (path.startsWith("./")) path = path.removePrefix("./")
        path = path.trimStart('/')
        if (path.isEmpty() || path.startsWith("../")) return null
        val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) return null
        return segments.joinToString("/")
    }

    private fun rulesForDir(root: File, dirRelative: String): List<IgnoreRule> {
        val dir = if (dirRelative.isEmpty()) root else File(root, dirRelative)
        val key = dir.absolutePath
        val now = System.currentTimeMillis()
        cache[key]?.let { entry ->
            if (now - entry.at < CACHE_TTL_MS) return entry.rules
        }
        val rules = mutableListOf<IgnoreRule>()
        for (name in ignoreFileNames) {
            val file = File(dir, name)
            if (file.isFile) {
                runCatching { file.readText() }.getOrNull()?.let { raw ->
                    rules.addAll(parse(raw, dirRelative))
                }
            }
        }
        cache[key] = CacheEntry(now, rules)
        return rules
    }

    fun parse(raw: String, baseDir: String): List<IgnoreRule> {
        val result = mutableListOf<IgnoreRule>()
        raw.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            var pattern = line
            var negated = false
            if (pattern.startsWith("!")) {
                negated = true
                pattern = pattern.substring(1).trim()
            }
            if (pattern.isEmpty()) return@forEach
            var dirOnly = false
            if (pattern.endsWith("/")) {
                dirOnly = true
                pattern = pattern.dropLast(1)
            }
            if (pattern.isEmpty()) return@forEach
            var anchored = pattern.startsWith("/")
            pattern = pattern.removePrefix("/")
            if (pattern.contains('/')) anchored = true
            if (pattern.isEmpty()) return@forEach
            val regex = toRegex(pattern, anchored)
            result.add(IgnoreRule(baseDir, negated, dirOnly, line, regex))
        }
        return result
    }

    private fun toRegex(pattern: String, anchored: Boolean): Regex {
        val sb = StringBuilder()
        if (!anchored) sb.append("(?:.*/)?")
        var i = 0
        while (i < pattern.length) {
            when {
                pattern.startsWith("**/", i) -> {
                    sb.append("(?:.*/)?")
                    i += 3
                }
                pattern.startsWith("/**", i) && i + 3 == pattern.length -> {
                    sb.append("/.*")
                    i += 3
                }
                pattern.startsWith("**", i) -> {
                    sb.append(".*")
                    i += 2
                }
                pattern[i] == '*' -> {
                    sb.append("[^/]*")
                    i++
                }
                pattern[i] == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                else -> {
                    sb.append(Regex.escape(pattern[i].toString()))
                    i++
                }
            }
        }
        return Regex("^$sb$")
    }

    private fun evaluate(rules: List<IgnoreRule>, path: String, isDir: Boolean): Boolean {
        var ignored = false
        for (rule in rules) {
            if (matches(rule, path, isDir)) {
                ignored = !rule.negated
            }
        }
        return ignored
    }

    private fun matches(rule: IgnoreRule, path: String, isDir: Boolean): Boolean {
        val base = rule.baseDir
        val relative = when {
            base.isEmpty() -> path
            path.startsWith("$base/") -> path.substring(base.length + 1)
            else -> return false
        }
        if (relative.isEmpty()) return false
        val parts = relative.split('/')
        var prefix = ""
        for (i in parts.indices) {
            val isLast = i == parts.lastIndex
            prefix = if (prefix.isEmpty()) parts[i] else "$prefix/${parts[i]}"
            val candidateIsDir = !isLast || isDir
            if (rule.dirOnly && !candidateIsDir) continue
            if (rule.regex.matches(prefix)) return true
        }
        return false
    }
}
