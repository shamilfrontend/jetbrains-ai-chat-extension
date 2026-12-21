package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Секретные пути и значения: те же правила, что у Sapphire.
 * Блокируются и для file tools, и для команд shell.
 */
object SecretPaths {
    private val homeSecretDirs: List<List<String>> = listOf(
        listOf(".ssh"),
        listOf(".aws"),
        listOf(".gnupg"),
        listOf(".config", "gh"),
        listOf(".kube"),
        listOf(".docker"),
    )

    private val macHomeSecretDirs: List<List<String>> = listOf(
        listOf("Library", "Keychains"),
    )

    private val homeSecretFiles: List<List<String>> = listOf(
        listOf(".netrc"),
        listOf(".npmrc"),
        listOf(".pypirc"),
        listOf(".git-credentials"),
    )

    private val workspaceSecretDirs = setOf(".ssh", ".aws", ".gnupg")

    private val embeddedEnvPattern = Regex(
        """(?:^|[^A-Za-z0-9_])(\.?\.?/?(?:[\w.+@-]+/)*\.env(?:\.[\w.-]+)?)""",
    )

    private data class HomeSecretEntry(val parts: List<String>, val dir: Boolean)

    private fun slash(path: String): String = path.replace('\\', '/')

    private fun segmentsOf(path: String): List<String> {
        var norm = slash(path).trimEnd('/')
        if (norm == "~") return emptyList()
        if (norm.startsWith("~/")) norm = norm.removePrefix("~/")
        return norm.split('/').filter { it.isNotEmpty() && it != "." }
    }

    private fun sameSegments(parts: List<String>, entry: List<String>, at: Int): Boolean {
        if (at + entry.size > parts.size) return false
        for (i in entry.indices) {
            if (!parts[at + i].equals(entry[i], ignoreCase = true)) return false
        }
        return true
    }

    /** Имя файла или каталог секрета внутри проекта. Не любая подстрока пути. */
    fun isSecretPath(relPath: String): Boolean {
        val parts = segmentsOf(relPath)
        if (parts.isEmpty()) return false
        val base = parts.last()
        val lower = base.lowercase()
        if (lower == ".env" || lower.startsWith(".env.")) return true
        if (Regex("""\.(pem|key|p12)$""", RegexOption.IGNORE_CASE).containsMatchIn(base)) return true
        if (Regex("""^id_rsa""", RegexOption.IGNORE_CASE).containsMatchIn(base) ||
            Regex("""^id_ed25519""", RegexOption.IGNORE_CASE).containsMatchIn(base)
        ) {
            return true
        }
        if (lower == "credentials" || lower.startsWith("secrets.")) return true
        return parts.any { it.lowercase() in workspaceSecretDirs }
    }

    private fun homeSecretEntries(platform: String): List<HomeSecretEntry> {
        val dirs = if (platform == "darwin") homeSecretDirs + macHomeSecretDirs else homeSecretDirs
        return dirs.map { HomeSecretEntry(it, dir = true) } +
            homeSecretFiles.map { HomeSecretEntry(it, dir = false) }
    }

    /** Путь ссылается на домашний секрет: `~/.netrc`, `.kube/config`, `Library/Keychains`. */
    fun referencesHomeSecret(path: String): Boolean {
        val parts = segmentsOf(path)
        if (parts.isEmpty()) return false
        val entries = homeSecretEntries("darwin")
        for (entry in entries) {
            for (i in 0..(parts.size - entry.parts.size)) {
                if (!sameSegments(parts, entry.parts, i)) continue
                if (entry.dir || i + entry.parts.size == parts.size) return true
            }
        }
        return false
    }

    /** Абсолютный путь лежит в домашнем каталоге и попадает в список секретов этой ОС. */
    fun isUnderHomeSecret(absPath: String, home: String, platform: String): Boolean {
        val path = slash(absPath).trimEnd('/')
        val root = slash(home).trimEnd('/')
        if (root.isEmpty()) return false
        val pathCmp = path.lowercase()
        val rootCmp = root.lowercase()
        if (pathCmp == rootCmp || !pathCmp.startsWith("$rootCmp/")) return false
        val rel = path.substring(root.length + 1)
        val parts = segmentsOf(rel)
        if (parts.isEmpty()) return false
        for (entry in homeSecretEntries(platform)) {
            if (!sameSegments(parts, entry.parts, 0)) continue
            if (entry.dir || entry.parts.size == parts.size) return true
        }
        return false
    }

    /**
     * Путь в команде shell, который file tools уже считают секретом.
     * Голое слово «secret» в тексте коммита путём не считается.
     */
    fun secretPathReferencedByShellCommand(command: String): String? {
        val normalized = command.replace('\\', '/')
        val pieces = normalized.split(Regex("""[\s|&;<>()`]+"""))
        for (raw in pieces) {
            var token = raw.trim().trim('"', '\'')
            val eq = token.indexOf('=')
            if (eq > 0 && !token.startsWith("-")) {
                val value = token.substring(eq + 1).trim('"', '\'')
                secretPathToken(value)?.let { return it }
            }
            if (token.startsWith("-")) continue
            secretPathToken(token)?.let { return it }
            Regex("""['"]([^'"]+)['"]""").findAll(token).forEach { match ->
                secretPathToken(match.groupValues[1])?.let { return it }
            }
        }
        embeddedEnvPattern.find(normalized)?.groupValues?.getOrNull(1)?.let { candidate ->
            if (isSecretPath(candidate.removePrefix("./"))) return candidate
        }
        return null
    }

    private fun secretPathToken(token: String): String? {
        val path = token.trim().removePrefix("./").trimEnd(')', ',', ';')
        if (path.isEmpty() || path.startsWith("-")) return null
        if (isSecretPath(path) || referencesHomeSecret(path)) return path
        return null
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    /** Причина блокировки вызова инструмента секретным путём/командой, либо null. */
    fun blockedReason(toolName: String, arguments: JsonObject): String? {
        WorkspacePathGuard.pathArguments(arguments, toolName).forEach { (_, raw) ->
            val normalized = WorkspacePathGuard.normalizePathValue(raw)
            if (isSecretPath(normalized) || referencesHomeSecret(normalized)) {
                return "Доступ к секретному пути запрещён для инструментов агента: $normalized"
            }
        }
        val lowerTool = toolName.lowercase()
        val command = arguments.string("command")
            ?: if (lowerTool == "run_command") arguments.string("input") else null
        if (!command.isNullOrBlank()) {
            secretPathReferencedByShellCommand(command)?.let { found ->
                return "Команда ссылается на секретный путь и заблокирована: $found"
            }
        }
        return null
    }
}
