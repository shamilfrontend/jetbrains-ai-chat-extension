package ru.transitcard.aichat.agent

import ru.transitcard.aichat.PluginPaths
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class SlashCommand(
    val name: String,
    val description: String,
    val template: String = "",
    val source: String = "",
    val builtin: Boolean = false,
)

/**
 * Slash-команды: встроенные (/commit, /pr, /issue, /verify) и проектные Markdown-файлы
 * из `.cursor/commands`, `.claude/commands`, `.aichat/commands`.
 */
object SlashCommands {
    private const val CACHE_TTL_MS = 3_000L
    private const val MAX_COMMANDS = 100
    private const val MAX_TEMPLATE_CHARS = 20_000
    private const val MAX_DEPTH = 4
    private val commandRoots = listOf(".cursor/commands", ".claude/commands", PluginPaths.COMMANDS_DIR)
    private val frontmatterRegex = Regex("""^---\r?\n([\s\S]*?)\r?\n---\r?\n?([\s\S]*)$""")
    private val slashTokenRegex = Regex("""(?:^|\s)/([A-Za-z0-9][A-Za-z0-9_-]*)""")
    private val invocationRegex = Regex("""^/([A-Za-z0-9][A-Za-z0-9_-]*)(?:\s+([\s\S]*))?$""")

    private data class CacheEntry(val at: Long, val commands: List<SlashCommand>)
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    val builtin: List<SlashCommand> = listOf(
        SlashCommand(
            name = "commit",
            description = "Сгенерировать conventional commit message по git-изменениям",
            builtin = true,
        ),
        SlashCommand(
            name = "pr",
            description = "Сгенерировать title и описание pull request по изменениям ветки",
            builtin = true,
        ),
        SlashCommand(
            name = "issue",
            description = "Взять задачу Jira по ключу и запустить работу: /issue ABC-123",
            builtin = true,
        ),
        SlashCommand(
            name = "verify",
            description = "Довести изменения до зелёного (verify-until-green)",
            builtin = true,
        ),
    )

    private val builtinNames: Set<String> = builtin.mapTo(HashSet()) { it.name.lowercase() }

    fun clearCache() {
        cache.clear()
    }

    fun parseInvocation(text: String): Pair<String, String>? {
        val trimmed = text.trim()
        val match = invocationRegex.matchEntire(trimmed) ?: return null
        val name = match.groupValues[1].lowercase()
        val args = match.groupValues[2].trim()
        return name to args
    }

    fun expand(template: String, rawArguments: String): String {
        val arguments = rawArguments.trim()
        val parts = if (arguments.isEmpty()) emptyList() else arguments.split(Regex("\\s+"))
        var result = template.replace("\$ARGUMENTS", arguments)
        result = Regex("""\$(\d)""").replace(result) { match ->
            val index = match.groupValues[1].toInt()
            parts.getOrNull(index - 1) ?: ""
        }
        return result.trim()
    }

    /** Разворачивает проектную slash-команду в начале сообщения; встроенные не трогает. */
    fun expandMessage(projectBasePath: String?, text: String): String {
        val invocation = parseInvocation(text) ?: return text
        val (name, args) = invocation
        if (name in builtinNames) return text
        val command = discover(projectBasePath).firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: return text
        return expand(command.template, args).ifBlank { text }
    }

    /** Проектные команды (без встроенных). */
    fun discover(projectBasePath: String?): List<SlashCommand> {
        if (projectBasePath.isNullOrBlank()) return emptyList()
        val root = runCatching { File(projectBasePath).canonicalFile }.getOrNull() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val now = System.currentTimeMillis()
        cache[root.absolutePath]?.let { entry ->
            if (now - entry.at < CACHE_TTL_MS) return entry.commands
        }
        val byName = LinkedHashMap<String, SlashCommand>()
        for (relativeRoot in commandRoots) {
            val dir = File(root, relativeRoot)
            if (!dir.isDirectory) continue
            visit(dir, relativeRoot, 0, root, byName)
            if (byName.size >= MAX_COMMANDS) break
        }
        val result = byName.values.toList()
        cache[root.absolutePath] = CacheEntry(now, result)
        return result
    }

    private fun visit(
        dir: File,
        relativeDir: String,
        depth: Int,
        root: File,
        out: MutableMap<String, SlashCommand>,
    ) {
        if (depth > MAX_DEPTH || out.size >= MAX_COMMANDS) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        children.filter { it.isFile && it.name.endsWith(".md", ignoreCase = true) }
            .sortedBy { it.name }
            .forEach { file ->
                if (out.size >= MAX_COMMANDS) return@forEach
                val relative = runCatching {
                    root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                }.getOrDefault("$relativeDir/${file.name}")
                val raw = runCatching { file.readText() }.getOrNull() ?: return@forEach
                val command = parseCommandMarkdown(raw, file.nameWithoutExtension, relative) ?: return@forEach
                if (command.name in builtinNames) return@forEach
                out[command.name] = command
            }
        children.filter { it.isDirectory && it.name != ".git" && it.name != "node_modules" }
            .sortedBy { it.name }
            .forEach { child ->
                if (out.size >= MAX_COMMANDS) return@forEach
                visit(child, "$relativeDir/${child.name}", depth + 1, root, out)
            }
    }

    fun parseCommandMarkdown(raw: String, fallbackName: String, source: String = "commands-md"): SlashCommand? {
        val trimmed = raw.removePrefix("\uFEFF")
        if (trimmed.trim().isEmpty()) return null
        var name = fallbackName
        var description = ""
        var body = trimmed.trim()
        val match = frontmatterRegex.find(trimmed)
        if (match != null) {
            val yaml = match.groupValues[1]
            body = match.groupValues[2].trim()
            Regex("""^\s*name\s*:\s*(.+)\s*$""", RegexOption.MULTILINE).find(yaml)?.let {
                name = stripYamlScalar(it.groupValues[1])
            }
            Regex("""^\s*description\s*:\s*(.+)\s*$""", RegexOption.MULTILINE).find(yaml)?.let {
                description = stripYamlScalar(it.groupValues[1])
            }
        }
        if (body.isEmpty()) return null
        val slug = AgentSkills.slugify(name).ifEmpty { AgentSkills.slugify(fallbackName) }.ifEmpty { "command" }
        if (description.isEmpty()) description = firstMeaningfulLine(body)
        return SlashCommand(
            name = slug,
            description = description.take(240),
            template = body.take(MAX_TEMPLATE_CHARS),
            source = source,
            builtin = false,
        )
    }

    /** Встроенные + проектные команды; встроенные имеют приоритет при совпадении имён. */
    fun allCommands(projectBasePath: String?): List<SlashCommand> {
        val result = LinkedHashMap<String, SlashCommand>()
        builtin.forEach { result[it.name] = it }
        discover(projectBasePath).forEach { command ->
            if (command.name !in result) result[command.name] = command
        }
        return result.values.toList()
    }

    fun slashTokens(userText: String): Set<String> =
        slashTokenRegex.findAll(userText).map { it.groupValues[1].lowercase() }.toSet()

    fun formatCatalog(commands: List<SlashCommand>): String {
        if (commands.isEmpty()) return ""
        return buildString {
            appendLine("Available slash commands. When the user mentions /name, follow the command instructions if provided:")
            commands.forEach { command ->
                val suffix = if (command.builtin) " (built-in)" else ""
                appendLine("- /${command.name}$suffix: ${command.description}")
            }
        }.trim()
    }

    fun resolveBodies(commands: List<SlashCommand>, userText: String): List<Pair<SlashCommand, String>> {
        val wanted = slashTokens(userText)
        if (wanted.isEmpty()) return emptyList()
        val result = mutableListOf<Pair<SlashCommand, String>>()
        val used = mutableSetOf<String>()
        for (command in commands) {
            if (command.builtin || command.name !in wanted || !used.add(command.name)) continue
            val body = expand(command.template, "").ifBlank { command.template.trim() }
            if (body.isNotBlank()) result.add(command to body)
        }
        return result
    }

    fun collectBlock(projectBasePath: String?, userText: String): String {
        val commands = allCommands(projectBasePath)
        if (commands.isEmpty()) return ""
        val parts = mutableListOf<String>()
        val catalog = formatCatalog(commands)
        if (catalog.isNotEmpty()) parts.add(catalog)
        resolveBodies(commands, userText).forEach { (command, body) ->
            parts.add("## Command /${command.name}\n$body")
        }
        return parts.joinToString("\n\n")
    }

    private fun stripYamlScalar(value: String): String {
        val t = value.trim()
        if ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'"))) {
            return t.substring(1, t.length - 1).trim()
        }
        return t
    }

    private fun firstMeaningfulLine(body: String): String {
        for (line in body.split(Regex("\\r?\\n"))) {
            val t = line.trim().replace(Regex("^#+\\s*"), "")
            if (t.isNotEmpty()) return t.take(240)
        }
        return ""
    }
}
