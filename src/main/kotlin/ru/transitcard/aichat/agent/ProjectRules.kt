package ru.transitcard.aichat.agent

import ru.transitcard.aichat.PluginPaths
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class ProjectRule(
    val relativePath: String,
    /** Каталог, внутри которого правило действует. Пусто — весь workspace. */
    val directory: String,
    /** rules | agents | claude | glob */
    val kind: String,
    val body: String,
    val description: String,
    val globs: List<String>,
    val alwaysApply: Boolean,
)

/**
 * Правила проекта по образцу Sapphire: .rules, AGENTS.md, CLAUDE.md (корень и вложенные),
 * .cursor/rules и .aichat/rules с frontmatter alwaysApply/globs.
 */
object ProjectRules {
    const val ROOT_RULE_NAME = ".rules"
    const val CURSOR_RULES_DIR = ".cursor/rules"
    const val AI_CHAT_RULES_DIR = PluginPaths.RULES_DIR
    const val MAX_FILE_CHARS = 8_000
    const val DEFAULT_TOTAL_CHARS = 20_000
    const val NESTED_BUDGET_CHARS = 12_000
    const val CATALOG_LIMIT = 24

    private val markdownRuleNames = setOf("agents.md", "claude.md")
    private val skipDirs = setOf(
        "node_modules", ".git", "out", "dist", "coverage", "vendor", ".next", "build",
        ".turbo", ".vscode", ".gradle", ".idea", ".kotlin", ".sapphire",
    )
    private val ruleExtensions = setOf("md", "mdc")
    private val frontmatterRegex = Regex("""^---\r?\n([\s\S]*?)\r?\n---\r?\n?([\s\S]*)$""")
    private val backtickPattern = Regex("""`([^`\n]+)`""")
    private val atMentionPattern = Regex("""(?:^|\s)@([A-Za-z0-9_./\\-]+)""")

    private const val CACHE_TTL_MS = 3_000L
    private data class CacheEntry(val at: Long, val rules: List<ProjectRule>)
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() {
        cache.clear()
    }

    fun discover(projectBasePath: String?): List<ProjectRule> {
        if (projectBasePath.isNullOrBlank()) return emptyList()
        val root = runCatching { File(projectBasePath).canonicalFile }.getOrNull() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val key = root.absolutePath
        val now = System.currentTimeMillis()
        cache[key]?.let { entry ->
            if (now - entry.at < CACHE_TTL_MS) return entry.rules
        }
        val found = mutableListOf<ProjectRule>()
        var visitedFiles = 0
        walk(root, root, "", 0, found) { visitedFiles++ }
        val result = found.take(MAX_FILES)
        cache[key] = CacheEntry(now, result)
        return result
    }

    private fun walk(
        root: File,
        dir: File,
        relativeDir: String,
        depth: Int,
        out: MutableList<ProjectRule>,
        onFile: () -> Unit,
    ) {
        if (depth > MAX_DEPTH || out.size >= MAX_FILES) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        // Файлы правил в текущем каталоге.
        children.filter { it.isFile }.forEach { file ->
            val name = file.name.lowercase()
            val relative = joinRelative(relativeDir, file.name)
            val kindKnown = name in markdownRuleNames || name == ".rules"
            if (kindKnown) {
                runCatching { file.readText() }.getOrNull()?.let { raw ->
                    parseRuleFile(relative, raw)?.let { rule ->
                        out.add(rule)
                        onFile()
                    }
                }
            }
        }
        // .cursor/rules и .aichat/rules в текущем каталоге.
        listOf(".cursor", PluginPaths.PROJECT_DIR).forEach { marker ->
            val rulesDir = File(File(dir, marker), "rules")
            if (rulesDir.isDirectory) {
                walkRulesDir(root, rulesDir, relativeDir, out, onFile)
            }
        }
        if (out.size >= MAX_FILES) return
        children.filter { it.isDirectory }.forEach { child ->
            val name = child.name
            if (name in skipDirs || name == ".cursor" || name == PluginPaths.PROJECT_DIR || name == ".git") return@forEach
            val nextRelative = joinRelative(relativeDir, name)
            walk(root, child, nextRelative, depth + 1, out, onFile)
        }
    }

    private fun walkRulesDir(
        root: File,
        rulesDir: File,
        scopeRelativeDir: String,
        out: MutableList<ProjectRule>,
        onFile: () -> Unit,
    ) {
        fun visit(dir: File, rel: String) {
            if (out.size >= MAX_FILES) return
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return
            children.forEach { child ->
                if (out.size >= MAX_FILES) return@forEach
                if (child.isDirectory) {
                    val nested = joinRelative(rel, child.name)
                    visit(child, nested)
                } else if (child.extension.lowercase() in ruleExtensions) {
                    val relative = joinRelative(rel, child.name)
                    runCatching { child.readText() }.getOrNull()?.let { raw ->
                        parseRuleFile(relative, raw)?.let { rule ->
                            out.add(rule.copy(directory = scopeRelativeDir))
                            onFile()
                        }
                    }
                }
            }
        }
        visit(rulesDir, joinRelative(scopeRelativeDir, rulesDir.parentFile.name + "/rules"))
    }

    private fun parseRuleFile(relativePath: String, raw: String): ProjectRule? {
        val text = raw.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return null
        val posix = relativePath.replace('\\', '/').trimStart('/')
        val base = posix.substringAfterLast('/')
        val lowerBase = base.lowercase()
        val parent = if (posix.contains('/')) posix.substringBeforeLast('/') else ""
        val kind = when {
            globRuleScope(posix) != null -> "glob"
            lowerBase == "agents.md" -> "agents"
            lowerBase == "claude.md" -> "claude"
            lowerBase == ".rules" -> "rules"
            else -> return null
        }
        var body = text
        var description = ""
        var globs = emptyList<String>()
        var alwaysApply = kind != "glob"
        if (kind == "glob") {
            val parsed = parseRuleFrontmatter(text)
            body = parsed.body
            description = parsed.description
            globs = parsed.globs.map(::normalizeRuleGlob).filter { it.isNotEmpty() }
            alwaysApply = parsed.alwaysApply ?: globs.isEmpty()
        }
        if (body.trim().isEmpty()) return null
        if (description.isEmpty()) description = firstLine(body)
        val directory = if (kind == "glob") globRuleScope(posix) ?: "" else parent
        return ProjectRule(
            relativePath = posix,
            directory = directory,
            kind = kind,
            body = clip(body.trim(), MAX_FILE_CHARS),
            description = description.take(240),
            globs = globs,
            alwaysApply = if (kind == "glob") alwaysApply else directory.isEmpty(),
        )
    }

    /** Каталог, в котором лежит .cursor или .aichat с rules. Пустая строка — корень. */
    fun globRuleScope(relativePath: String): String? {
        val parts = relativePath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        for (i in 0 until parts.size - 2) {
            val marker = "${parts[i]}/${parts[i + 1]}"
            if (marker == ".cursor/rules" || marker == PluginPaths.RULES_DIR) {
                return parts.subList(0, i).joinToString("/")
            }
        }
        return null
    }

    /** Пути из текста сообщения: backtick и @file. */
    fun contextPathsFromText(text: String): List<String> {
        val found = LinkedHashSet<String>()
        fun push(raw: String) {
            var value = raw.trim().replace('\\', '/')
            value = value.trim('`', '\'', '"')
            if (value.isEmpty() || value.length > 240 || value.any { it.isWhitespace() }) return
            if (value.startsWith("@")) value = value.removePrefix("@")
            if (!value.contains('/') && !value.contains('.')) return
            if (value.contains("://")) return
            found.add(value.lowercase())
        }
        backtickPattern.findAll(text).forEach { push(it.groupValues[1]) }
        atMentionPattern.findAll(text).forEach { push(it.groupValues[1]) }
        return found.toList()
    }

    fun select(
        rules: List<ProjectRule>,
        contextPaths: List<String>,
        maxTotalChars: Int = DEFAULT_TOTAL_CHARS,
    ): Pair<List<ProjectRule>, List<ProjectRule>> {
        val context = contextPaths.map { it.replace('\\', '/').trimStart('/') }
        val included = mutableListOf<ProjectRule>()
        val catalog = mutableListOf<ProjectRule>()
        var used = 0

        fun pushIncluded(rule: ProjectRule) {
            if (used >= maxTotalChars) {
                catalog.add(rule)
                return
            }
            val room = maxTotalChars - used
            if (rule.body.length <= room) {
                included.add(rule)
                used += rule.body.length
                return
            }
            if (room < 200) {
                catalog.add(rule)
                return
            }
            included.add(rule.copy(body = clip(rule.body, room)))
            used += room
        }

        val always = rules.filter { it.alwaysApply && it.directory.isEmpty() }
        val nested = rules.filter { it.kind != "glob" && it.directory.isNotEmpty() }
        val scopedAlways = rules.filter { it.kind == "glob" && it.alwaysApply && it.directory.isNotEmpty() }
        val globs = rules.filter { it.kind == "glob" && !it.alwaysApply && it.globs.isNotEmpty() }
        val requestable = rules.filter { it.kind == "glob" && !it.alwaysApply && it.globs.isEmpty() }

        always.forEach(::pushIncluded)

        val nestedMatched = if (context.isNotEmpty()) {
            nested.filter { rule -> context.any { isInsideDir(rule.directory, it) } }
        } else {
            nested.sortedBy { it.relativePath.length }
        }
        var nestedUsed = 0
        nestedMatched.forEach { rule ->
            if (nestedUsed >= NESTED_BUDGET_CHARS) {
                catalog.add(rule)
                return@forEach
            }
            val before = used
            pushIncluded(rule)
            nestedUsed += rule.body.length
            if (used > before) nestedUsed = nestedUsed.coerceAtLeast(0)
        }
        if (context.isNotEmpty()) {
            nested.filter { it !in nestedMatched }.forEach { catalog.add(it) }
        }

        val scopedMatched = if (context.isNotEmpty()) {
            scopedAlways.filter { rule -> context.any { isInsideDir(rule.directory, it) } }
        } else {
            emptyList()
        }
        scopedMatched.forEach { rule ->
            if (nestedUsed >= NESTED_BUDGET_CHARS) {
                catalog.add(rule)
                return@forEach
            }
            pushIncluded(rule)
            nestedUsed += rule.body.length
        }
        scopedAlways.filter { it !in scopedMatched }.forEach { catalog.add(it) }

        globs.forEach { rule ->
            if (context.any { ruleGlobMatches(rule, it) }) {
                pushIncluded(rule)
            } else {
                catalog.add(rule)
            }
        }
        catalog.addAll(requestable)
        return included to catalog
    }

    fun format(
        included: List<ProjectRule>,
        catalog: List<ProjectRule>,
        personalRules: String = "",
    ): String {
        val parts = mutableListOf<String>()
        val personal = personalRules.trim()
        if (personal.isNotEmpty()) {
            parts.add("## Personal rules (Settings)\n$personal")
        }
        included.forEach { rule ->
            val bits = mutableListOf<String>()
            if (rule.directory.isNotEmpty()) bits.add("applies inside ${rule.directory}/")
            if (rule.globs.isNotEmpty()) bits.add("globs: ${rule.globs.joinToString(", ")}")
            if (bits.isEmpty()) bits.add("always")
            parts.add("## ${rule.relativePath} (${bits.joinToString(", ")})\n${rule.body}")
        }
        if (catalog.isNotEmpty()) {
            val lines = catalog.take(CATALOG_LIMIT).map { rule ->
                val globs = if (rule.globs.isNotEmpty()) " globs: ${rule.globs.joinToString(", ")}" else ""
                val where = if (rule.directory.isNotEmpty()) " dir: ${rule.directory}/" else ""
                "- ${rule.relativePath}$where$globs — ${rule.description}"
            }
            parts.add(
                (listOf("Other project rules were not inlined. Read the file if the task touches it:") + lines)
                    .joinToString("\n"),
            )
        }
        return parts.joinToString("\n\n").trim()
    }

    /** Готовый блок GUIDELINES для system prompt. Пустая строка, если правил нет. */
    fun collectBlock(projectBasePath: String?, userText: String, personalRules: String): String {
        val rules = discover(projectBasePath)
        if (rules.isEmpty()) return personalRules.trim()
        val contextPaths = contextPathsFromText(userText)
        val (included, catalog) = select(rules, contextPaths)
        return format(included, catalog, personalRules)
    }

    fun ruleGlobMatches(rule: ProjectRule, file: String): Boolean {
        val target = scopedRulePath(rule.directory, file) ?: return false
        return rule.globs.any { globMatches(it, target) }
    }

    private fun scopedRulePath(directory: String, file: String): String? {
        if (directory.isEmpty()) return file
        if (!file.startsWith("$directory/")) return null
        return file.substring(directory.length + 1)
    }

    private fun isInsideDir(directory: String, file: String): Boolean {
        if (directory.isEmpty()) return true
        return file == directory || file.startsWith("$directory/")
    }

    private data class Frontmatter(
        val body: String,
        val description: String,
        val globs: List<String>,
        val alwaysApply: Boolean?,
    )

    private fun parseRuleFrontmatter(raw: String): Frontmatter {
        val match = frontmatterRegex.find(raw)
            ?: return Frontmatter(raw.trim(), "", emptyList(), null)
        val yaml = match.groupValues[1]
        val body = match.groupValues[2].trim()
        val description = scalar(yaml, "description")
        val alwaysRaw = scalar(yaml, "alwaysApply")
        val alwaysApply = when (alwaysRaw.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        return Frontmatter(body, description, globsFromYaml(yaml), alwaysApply)
    }

    private fun globsFromYaml(yaml: String): List<String> {
        val out = mutableListOf<String>()
        val lines = yaml.split(Regex("\\r?\\n"))
        var i = 0
        while (i < lines.size) {
            val inline = Regex("""^\s*globs\s*:\s*(.*)\s*$""").find(lines[i])
            if (inline == null) {
                i++
                continue
            }
            val value = inline.groupValues[1].trim()
            if (value.startsWith("[")) {
                val inner = if (value.endsWith("]")) value.substring(1, value.length - 1) else value.substring(1)
                inner.split(',').forEach { part ->
                    stripYamlScalar(part).takeIf { it.isNotEmpty() }?.let { out.add(it) }
                }
                i++
                continue
            }
            if (value.isNotEmpty() && value != "|" && value != ">") {
                value.split(',').forEach { part ->
                    stripYamlScalar(part).takeIf { it.isNotEmpty() }?.let { out.add(it) }
                }
                i++
                continue
            }
            var j = i + 1
            while (j < lines.size) {
                val item = Regex("""^\s*-\s+(.+)\s*$""").find(lines[j]) ?: break
                val scalarValue = stripYamlScalar(item.groupValues[1])
                if (scalarValue.isNotEmpty()) out.add(scalarValue)
                j++
            }
            i = j
        }
        return out
    }

    private fun scalar(yaml: String, key: String): String {
        val match = Regex("""^\s*$key\s*:\s*(.+)\s*$""", RegexOption.MULTILINE).find(yaml) ?: return ""
        return stripYamlScalar(match.groupValues[1])
    }

    private fun stripYamlScalar(value: String): String {
        val trimmed = value.trim().trimEnd(',').trim()
        if ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) ||
            (trimmed.startsWith("'") && trimmed.endsWith("'"))
        ) {
            return trimmed.substring(1, trimmed.length - 1).trim()
        }
        return trimmed
    }

    private fun normalizeRuleGlob(pattern: String): String {
        val trimmed = pattern.trim().removePrefix("./").trimStart('/')
        if (trimmed.isEmpty() || trimmed.contains("**") || trimmed.contains('/')) return trimmed
        return "**/$trimmed"
    }

    /** Простой matcher для glob: **, *, ?, {a,b}; без внешних зависимостей. */
    fun globMatches(pattern: String, path: String): Boolean {
        val normalized = normalizeRuleGlob(pattern)
        val regex = globToRegex(normalized)
        return Regex(regex).matches(path)
    }

    private fun globToRegex(pattern: String): String {
        val expansions = expandBraces(pattern)
        return expansions.joinToString("|", prefix = "^(?:", postfix = ")$") { single ->
            singleGlobToRegex(single)
        }
    }

    private fun expandBraces(pattern: String): List<String> {
        val open = pattern.indexOf('{')
        if (open < 0) return listOf(pattern)
        val close = pattern.indexOf('}', open)
        if (close < 0) return listOf(pattern)
        val prefix = pattern.substring(0, open)
        val body = pattern.substring(open + 1, close)
        val suffix = pattern.substring(close + 1)
        val parts = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (i in body.indices) {
            when (body[i]) {
                '{' -> depth++
                '}' -> depth--
                ',' -> if (depth == 0) {
                    parts.add(body.substring(start, i))
                    start = i + 1
                }
            }
        }
        parts.add(body.substring(start))
        return parts.flatMap { part -> expandBraces(prefix + part + suffix) }
    }

    private fun singleGlobToRegex(pattern: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            when {
                pattern.startsWith("**/", i) -> {
                    sb.append("(?:.*/)?")
                    i += 3
                }
                pattern.startsWith("**", i) -> {
                    sb.append(".*")
                    i += 2
                }
                ch == '*' -> {
                    sb.append("[^/]*")
                    i++
                }
                ch == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                else -> {
                    sb.append(Regex.escape(ch.toString()))
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun firstLine(body: String): String {
        for (line in body.split(Regex("\\r?\\n"))) {
            val trimmed = line.trim().replace(Regex("^#+\\s*"), "")
            if (trimmed.isNotEmpty()) return trimmed.take(240)
        }
        return ""
    }

    private fun clip(text: String, max: Int): String {
        if (text.length <= max) return text
        return text.take(max) + "\n…(truncated)"
    }

    private fun joinRelative(dir: String, name: String): String =
        if (dir.isEmpty()) name else "$dir/$name"

    private const val MAX_DEPTH = 12
    private const val MAX_FILES = 200
}
