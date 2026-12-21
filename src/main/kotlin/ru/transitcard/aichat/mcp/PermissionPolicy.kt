package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

enum class PermissionEffect(val id: String) {
    ALLOW("allow"),
    ASK("ask"),
    DENY("deny");

    companion object {
        fun fromId(value: String): PermissionEffect? =
            entries.firstOrNull { it.id.equals(value.trim(), ignoreCase = true) }
    }
}

enum class PermissionMatcher(val id: String) {
    TOOL("tool"),
    COMMAND("command");

    companion object {
        fun fromId(value: String): PermissionMatcher? =
            entries.firstOrNull { it.id.equals(value.trim(), ignoreCase = true) }
    }
}

enum class PermissionPreset(val id: String, val label: String) {
    SAFE("safe", "Safe"),
    AUTO("auto", "Auto"),
    BRAVE("brave", "Brave"),
    CUSTOM("custom", "Пользовательский"),
}

/**
 * Правило прав: `<allow|ask|deny> <tool|command> <шаблон>`.
 * - `tool` принимает `server:toolGlob`, `*:toolGlob` (любой сервер), `external:toolGlob`
 *   (любой сервер кроме встроенного `ide`) или просто `toolGlob`;
 * - `command` принимает glob по тексту команды (аргументы `command`, `commands`, `input`, `cmd`).
 */
data class PermissionRule(
    val effect: PermissionEffect,
    val matcher: PermissionMatcher,
    val pattern: String,
) {
    fun format(): String = "${effect.id} ${matcher.id} $pattern"
}

data class PermissionDecision(
    val effect: PermissionEffect,
    val rule: PermissionRule? = null,
)

/**
 * Гранулярные правила allow/ask/deny вместо булевых категорий автоодобрения.
 * Последнее подходящее правило выигрывает; без правил read-only разрешены,
 * изменяющие инструменты спрашивают подтверждение.
 */
object PermissionPolicy {
    private val commandKeys = listOf("command", "commands", "input", "cmd")

    fun parse(raw: String): List<PermissionRule> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { parseLine(it).getOrNull() }
            .toList()

    fun parseLine(raw: String): Result<PermissionRule> = runCatching {
        val line = raw.trim()
        require(line.isNotEmpty()) { "Пустая строка" }
        require(!line.startsWith("#")) { "Комментарий" }
        val firstSpace = line.indexOfFirst { it.isWhitespace() }
        require(firstSpace > 0) { "Ожидается: <allow|ask|deny> <tool|command> <шаблон>" }
        val effectToken = line.substring(0, firstSpace)
        val rest = line.substring(firstSpace).trim()
        val secondSpace = rest.indexOfFirst { it.isWhitespace() }
        require(secondSpace > 0) { "Ожидается: <allow|ask|deny> <tool|command> <шаблон>" }
        val matcherToken = rest.substring(0, secondSpace)
        val pattern = rest.substring(secondSpace).trim()
        val effect = PermissionEffect.fromId(effectToken)
            ?: throw IllegalArgumentException("Неизвестное действие '$effectToken' (ожидается allow, ask или deny)")
        val matcher = PermissionMatcher.fromId(matcherToken)
            ?: throw IllegalArgumentException("Неизвестный тип правила '$matcherToken' (ожидается tool или command)")
        require(pattern.isNotEmpty()) { "Не указан шаблон" }
        if (matcher == PermissionMatcher.TOOL) {
            require(!pattern.any { it.isWhitespace() }) { "Шаблон инструмента не должен содержать пробелы" }
            val colon = pattern.indexOf(':')
            if (colon >= 0) {
                val server = pattern.substring(0, colon)
                val toolGlob = pattern.substring(colon + 1)
                require(server.isNotEmpty()) { "Не указан сервер инструмента перед ':'" }
                require(toolGlob.isNotEmpty()) { "Не указан шаблон имени инструмента после ':'" }
            }
        }
        PermissionRule(effect, matcher, pattern)
    }

    fun encode(rules: List<PermissionRule>): String =
        rules.joinToString("\n") { it.format() }

    /** Проверяет текст правил; возвращает список ошибок с номерами строк. */
    fun validate(raw: String): List<String> {
        val errors = mutableListOf<String>()
        raw.lines().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            parseLine(line).onFailure { error ->
                errors.add("Строка ${index + 1}: ${error.message ?: "некорректное правило"}")
            }
        }
        return errors
    }

    fun matchingRule(rawRules: String, tool: McpTool, arguments: JsonObject): PermissionRule? =
        matchingRule(parse(rawRules), tool, arguments)

    fun matchingRule(rules: List<PermissionRule>, tool: McpTool, arguments: JsonObject): PermissionRule? {
        var matched: PermissionRule? = null
        for (rule in rules) {
            if (matches(rule, tool, arguments)) matched = rule
        }
        return matched
    }

    fun decide(tool: McpTool, arguments: JsonObject, rules: List<PermissionRule>): PermissionDecision {
        val matched = matchingRule(rules, tool, arguments)
        if (matched != null) return PermissionDecision(matched.effect, matched)
        val fallback = if (ApprovalPolicy.isReadOnly(tool)) PermissionEffect.ALLOW else PermissionEffect.ASK
        return PermissionDecision(fallback, null)
    }

    fun decide(tool: McpTool, arguments: JsonObject, rawRules: String): PermissionDecision =
        decide(tool, arguments, parse(rawRules))

    fun matches(rule: PermissionRule, tool: McpTool, arguments: JsonObject): Boolean = when (rule.matcher) {
        PermissionMatcher.TOOL -> toolMatches(rule.pattern, tool)
        PermissionMatcher.COMMAND -> commandsOf(arguments).any { globMatches(rule.pattern, it) }
    }

    private fun toolMatches(pattern: String, tool: McpTool): Boolean {
        val colon = pattern.indexOf(':')
        val serverPattern: String
        val toolGlob: String
        if (colon >= 0) {
            serverPattern = pattern.substring(0, colon)
            toolGlob = pattern.substring(colon + 1)
        } else {
            serverPattern = "*"
            toolGlob = pattern
        }
        val serverOk = when {
            serverPattern == "*" -> true
            serverPattern.equals("external", ignoreCase = true) -> tool.serverId != "ide"
            else -> serverPattern.equals(tool.serverId, ignoreCase = true)
        }
        if (!serverOk) return false
        return globMatches(toolGlob, tool.name) || globMatches(toolGlob, tool.exposedName)
    }

    fun commandsOf(arguments: JsonObject): List<String> {
        val out = LinkedHashSet<String>()
        for (key in commandKeys) {
            when (val value = arguments[key]) {
                is JsonPrimitive -> if (value.isString) {
                    value.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
                }
                is JsonArray -> value.forEach { element ->
                    val primitive = element as? JsonPrimitive
                    if (primitive != null && primitive.isString) {
                        primitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
                    }
                }
                else -> Unit
            }
        }
        return out.toList()
    }

    /** Glob-матчер без зависимостей: `*` - любые символы, `?` - один символ; без учёта регистра. */
    fun globMatches(pattern: String, value: String): Boolean {
        val regex = buildString {
            append('^')
            for (ch in pattern.lowercase()) {
                when (ch) {
                    '*' -> append(".*")
                    '?' -> append('.')
                    else -> append(Regex.escape(ch.toString()))
                }
            }
            append('$')
        }
        return Regex(regex, RegexOption.DOT_MATCHES_ALL).matches(value.lowercase())
    }

    fun rulesForCategory(
        category: ToolPermissionCategory,
        effect: PermissionEffect = PermissionEffect.ALLOW,
    ): List<PermissionRule> {
        val patterns = when (category) {
            ToolPermissionCategory.EDIT_FILES -> listOf(
                "ide:apply_patch",
                "ide:create_new_file",
                "ide:create_director*",
                "ide:save_file",
                "ide:replace_text*",
                "ide:*write_file*",
                "ide:*edit_file*",
                "ide:*modify_file*",
                "ide:*update_file*",
                "ide:insert_text*",
                "ide:append_to_file*",
                "ide:rename_file",
            )
            ToolPermissionCategory.DELETE_FILES -> listOf("ide:delete_*", "ide:remove_*")
            ToolPermissionCategory.TERMINAL_COMMANDS -> listOf("ide:execute_terminal_command", "ide:*terminal*")
            ToolPermissionCategory.RUN_CONFIGURATIONS -> listOf("ide:execute_run_configuration", "ide:*run_configuration*")
            ToolPermissionCategory.REFACTORINGS -> listOf("ide:*refactor*", "ide:reformat*", "ide:optimize_imports")
            ToolPermissionCategory.GIT_WRITE -> listOf("ide:git_*")
            ToolPermissionCategory.EXECUTE_TOOL -> listOf("ide:execute_tool")
            ToolPermissionCategory.EXTERNAL_MCP -> listOf("external:*")
            ToolPermissionCategory.OTHER_IDE_TOOLS -> listOf("ide:*")
        }
        return patterns.map { PermissionRule(effect, PermissionMatcher.TOOL, it) }
    }

    /** Переносит старые булевы категории автоодобрения в эквивалентные allow-правила. */
    fun migrateAutoApprove(enabled: Set<ToolPermissionCategory>): List<PermissionRule> {
        if (enabled.isEmpty()) return emptyList()
        if (ToolPermissionCategory.OTHER_IDE_TOOLS !in enabled) {
            return ToolPermissionCategory.entries
                .filter { it in enabled }
                .flatMap { rulesForCategory(it) }
        }
        // Широкий allow для IDE + ask для выключенных категорий после него: last match wins.
        val broad = PermissionRule(PermissionEffect.ALLOW, PermissionMatcher.TOOL, "ide:*")
        val disabledAsk = ToolPermissionCategory.entries
            .filter { it !in enabled && it != ToolPermissionCategory.OTHER_IDE_TOOLS }
            .flatMap { rulesForCategory(it, PermissionEffect.ASK) }
        return listOf(broad) + disabledAsk
    }

    fun presetRules(preset: PermissionPreset): List<PermissionRule> = when (preset) {
        PermissionPreset.SAFE, PermissionPreset.CUSTOM -> emptyList()
        PermissionPreset.AUTO -> rulesForCategory(ToolPermissionCategory.EDIT_FILES) +
            rulesForCategory(ToolPermissionCategory.REFACTORINGS)
        PermissionPreset.BRAVE -> listOf(
            PermissionRule(PermissionEffect.ALLOW, PermissionMatcher.TOOL, "*:*"),
        )
    }

    fun resolvePreset(raw: String): PermissionPreset {
        val normalized = encode(parse(raw))
        PermissionPreset.entries.forEach { preset ->
            if (preset == PermissionPreset.CUSTOM) return@forEach
            if (encode(presetRules(preset)) == normalized) return preset
        }
        return PermissionPreset.CUSTOM
    }
}
