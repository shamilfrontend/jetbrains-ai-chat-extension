package ru.transitcard.aichat.agent

import ru.transitcard.aichat.mcp.ChatMode

enum class ToolNeedSource {
    HEURISTIC,
    ROUTER,
    CARRYOVER,
    FALLBACK,
}

data class ToolGroupInfo(
    val id: String,
    val label: String,
    val hint: String,
    val toolCount: Int,
)

data class ToolPolicy(
    val groups: Set<String>,
    val source: ToolNeedSource,
    val reason: String,
) {
    val isEmpty: Boolean get() = groups.isEmpty()

    companion object {
        val NONE = ToolPolicy(emptySet(), ToolNeedSource.HEURISTIC, "tools are not needed")
    }
}

sealed interface ToolNeedResult {
    data class Decided(
        val groups: Set<String>,
        val reason: String,
        val source: ToolNeedSource = ToolNeedSource.HEURISTIC,
    ) : ToolNeedResult

    data class Ambiguous(val reason: String) : ToolNeedResult
}

/**
 * Пред-анализ необходимости MCP-инструментов перед прогоном.
 *
 * Сначала дешёвые локальные эвристики (0 токенов) принимают очевидные решения,
 * спорные запросы уходят короткому LLM-роутеру через [buildRouterPrompt] / [resolveRouterReply].
 */
object ToolNeedAnalyzer {
    const val IDE_GROUP = "ide"
    private const val FOLLOW_UP_MAX_CHARS = 200
    private const val ROUTER_TEXT_LIMIT = 2_000

    private val JIRA_GROUP_HINTS = listOf("jira", "confluence", "atlassian", "wiki", "вики")
    private val FIGMA_GROUP_HINTS = listOf("figma", "фигм", "макет")

    private val continuationPattern = Regex(
        """(?<![\p{L}])(продолжи|продолжай|continue|go on|keep going)(?![\p{L}])""",
        RegexOption.IGNORE_CASE,
    )
    private val mentionPattern = Regex("""(?<![\p{L}\p{N}_])@[\p{L}\p{N}_.\-/]+""")
    private val pathPattern = Regex(
        """(?<![\p{L}\p{N}_])(?:[\w.\-]+/)*[\w.\-]+\.(?:kt|kts|java|js|jsx|ts|tsx|vue|py|rb|go|rs|php|cs|cpp|cc|c|h|hpp|json|xml|ya?ml|md|txt|html|htm|css|scss|sass|less|gradle|properties|sh|bash|zsh|sql|env|toml|ini|conf|lock)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE,
    )
    private val directoryPattern = Regex(
        """(?<![\p{L}\p{N}_])(?:src|app|lib|test|tests|webview|pages|components|stores|utils|api|server|client|resources)/[\w./\-]+""",
        RegexOption.IGNORE_CASE,
    )
    private val deicticPattern = Regex(
        """(?<![\p{L}])(этот файл|эта функция|этот класс|этот компонент|этот метод|в этом файле|в проекте|в репозитории|текущий файл|выделенн\p{L}*|this file|this function|this class|this component|this method|current file|in this project|in the project|this repo)(?![\p{L}])""",
        RegexOption.IGNORE_CASE,
    )
    private val jiraKeyPattern = Regex("""(?<![\p{L}\p{N}_])[A-Z][A-Z0-9]{1,9}-\d{1,6}(?![\p{L}\p{N}_])""")
    private val jiraUrlPattern = Regex(
        """(?<![\p{L}\p{N}_])(?:https?://[\w.\-]*(?:jira|confluence|wiki)[\w.\-]*|(?:jira|wiki|confluence)\.[\w\-]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val jiraKeywordPattern = Regex(
        """(?<![\p{L}])(jira|confluence|atlassian|тикет\p{L}*|вики)(?![\p{L}])""",
        RegexOption.IGNORE_CASE,
    )
    private val figmaUrlPattern = Regex(
        """(?<![\p{L}\p{N}_])(?:https?://)?(?:[\w.\-]+\.)?figma\.com/\S*""",
        RegexOption.IGNORE_CASE,
    )
    private val figmaStrongKeywordPattern = Regex(
        """(?<![\p{L}])(figma|фигм\p{L}*)(?![\p{L}])""",
        RegexOption.IGNORE_CASE,
    )
    private val figmaWeakKeywordPattern = Regex(
        """(?<![\p{L}])(макет\p{L}*|дизайн-систем\p{L}*|скриншот\p{L}*)(?![\p{L}])""",
        RegexOption.IGNORE_CASE,
    )
    private val generalQuestionPattern = Regex(
        """^(что такое|кто такой|что значит|объясни|расскажи|переведи|what is|what are|who is|explain|tell me about|translate|define)(?=[\s,.!?:;)]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val arithmeticPattern = Regex("""^[\s\d+\-*/^().,=%×÷]+$""")
    private val arithmeticRequestPattern = Regex(
        """^(сколько будет|посчитай|вычисли|рассчитай|calculate|compute)\s+[\d\s+\-*/^().,=%×÷]+\s*[?!.]?$""",
        RegexOption.IGNORE_CASE,
    )
    private val generalKnowledgePattern = Regex(
        """(?<![\p{L}])(столиц\p{L}*|населен\p{L}*|президент\p{L}*|валют\p{L}*|погод\p{L}*|синоним\p{L}*|антоним\p{L}*|перевод\p{L}*|определени\p{L}*|формул\p{L}*|capital|population|president|currency|weather|synonym|antonym|translation|definition|formula)(?![\p{L}])""",
        RegexOption.IGNORE_CASE,
    )
    private val greetingPattern = Regex(
        """^(привет|здравствуй|здравствуйте|хай|хеллоу|hello|hi|hey|доброе утро|добрый день|добрый вечер|спасибо|благодарю|thanks|thank you|пока|до свидания)(?=$|[\s,.!?:;)])""",
        RegexOption.IGNORE_CASE,
    )

    private val ideStems = listOf(
        "файл", "строк", "функци", "класс", "метод", "компонент", "модул",
        "ошибк", "баг", "фикс", "исправ", "поправ", "рефактор", "диагностик",
        "тест", "сборк", "собер", "билд", "компил", "импорт", "зависимост",
        "терминал", "команд", "консол", "коммит", "ветк", "дифф", "проект",
        "репозитор", "поиск", "код", "запуст",
    )
    private val ideWords = listOf(
        "file", "files", "code", "function", "functions", "class", "method",
        "component", "module", "error", "errors", "bug", "bugs", "fix", "refactor",
        "diagnostic", "diagnostics", "lint", "test", "tests", "build", "compile",
        "import", "dependency", "dependencies", "terminal", "command", "commands",
        "console", "commit", "git", "branch", "diff", "project", "repo",
        "repository", "search", "grep", "gradle", "npm", "yarn", "pnpm",
        "webpack", "vite", "гит", "гита", "гите", "гитом", "гиты", "гитов",
    )
    private val idePrefixPattern = Regex(
        "(?<![\\p{L}\\p{N}_])(?:" + ideStems.joinToString("|") + ")",
        RegexOption.IGNORE_CASE,
    )
    private val ideWordPattern = Regex(
        "(?<![\\p{L}\\p{N}_])(?:" + ideWords.joinToString("|") + ")(?![\\p{L}\\p{N}_])",
        RegexOption.IGNORE_CASE,
    )
    private val groupTokenSplit = Regex("[^\\p{L}\\p{N}]+")
    private val groupsArrayPattern = Regex("\"groups\"\\s*:\\s*\\[([^\\]]*)]")
    private val quotedPattern = Regex("\"([^\"]+)\"")

    fun heuristic(
        mode: ChatMode,
        userText: String,
        attachments: List<ChatAttachment> = emptyList(),
        previousGroups: Set<String> = emptySet(),
        availableGroups: List<ToolGroupInfo> = emptyList(),
        lastToolGroups: Set<String> = emptySet(),
        buildingPlan: Boolean = false,
    ): ToolNeedResult {
        if (mode == ChatMode.CHAT) {
            return ToolNeedResult.Decided(emptySet(), "chat mode has no tools")
        }
        val availableIds = availableGroups.mapTo(LinkedHashSet()) { it.id }
        if (availableIds.isEmpty()) {
            return ToolNeedResult.Decided(emptySet(), "no tool groups connected")
        }
        val availableIde = IDE_GROUP.takeIf { it in availableIds }
        val jiraGroups = availableGroups.filter(::isJiraGroup).map { it.id }
        val figmaGroups = availableGroups.filter(::isFigmaGroup).map { it.id }

        if (buildingPlan) {
            val carry = previousGroups.filterTo(LinkedHashSet()) { it in availableIds }
            val groups = if (carry.isNotEmpty()) carry.toSet() else availableIds.toSet()
            return ToolNeedResult.Decided(groups, "plan is being built", ToolNeedSource.CARRYOVER)
        }

        val text = userText.trim()
        if (continuationPattern.containsMatchIn(text)) {
            val carry = previousGroups.filterTo(LinkedHashSet()) { it in availableIds }
            val groups = if (carry.isNotEmpty()) carry.toSet() else availableIds.toSet()
            return ToolNeedResult.Decided(groups, "continuation of the previous step", ToolNeedSource.CARRYOVER)
        }

        // Явные сигналы проекта: вложения, @-упоминания, пути к файлам, дейктика, ключи/URL Jira.
        val strongGroups = linkedSetOf<String>()
        val strongIde = attachments.isNotEmpty() ||
            mentionPattern.containsMatchIn(text) ||
            pathPattern.containsMatchIn(text) ||
            directoryPattern.containsMatchIn(text) ||
            deicticPattern.containsMatchIn(text)
        if (strongIde && availableIde != null) strongGroups += availableIde
        if (jiraKeyPattern.containsMatchIn(text) || jiraUrlPattern.containsMatchIn(text)) {
            strongGroups += jiraGroups
        }
        if (figmaUrlPattern.containsMatchIn(text) || figmaStrongKeywordPattern.containsMatchIn(text)) {
            strongGroups += figmaGroups
        }
        strongGroups += directMentionGroups(text, availableGroups)
        if (strongGroups.isNotEmpty()) {
            return ToolNeedResult.Decided(strongGroups, "explicit project, Jira or Figma signals")
        }

        // Общие вопросы и арифметика не требуют доступа к проекту.
        if (isArithmetic(text) || arithmeticRequestPattern.containsMatchIn(text) || generalQuestionPattern.containsMatchIn(text)) {
            return ToolNeedResult.Decided(emptySet(), "general question or arithmetic")
        }

        val weakGroups = linkedSetOf<String>()
        val weakIde = idePrefixPattern.containsMatchIn(text) || ideWordPattern.containsMatchIn(text)
        if (weakIde && availableIde != null) weakGroups += availableIde
        if (jiraKeywordPattern.containsMatchIn(text)) weakGroups += jiraGroups
        if (figmaWeakKeywordPattern.containsMatchIn(text)) weakGroups += figmaGroups
        if (weakGroups.isNotEmpty()) {
            return ToolNeedResult.Decided(weakGroups, "project, Jira or Figma keywords")
        }

        if (generalKnowledgePattern.containsMatchIn(text)) {
            return ToolNeedResult.Decided(emptySet(), "general knowledge question")
        }

        if (greetingPattern.containsMatchIn(text)) {
            return ToolNeedResult.Decided(emptySet(), "greeting or thanks")
        }

        val carried = lastToolGroups.filterTo(LinkedHashSet()) { it in availableIds }
        if (carried.isNotEmpty() && text.length <= FOLLOW_UP_MAX_CHARS) {
            return ToolNeedResult.Decided(carried.toSet(), "follow-up after tool use", ToolNeedSource.CARRYOVER)
        }

        return ToolNeedResult.Ambiguous("no confident signals")
    }

    fun buildRouterPrompt(
        mode: ChatMode,
        groups: List<ToolGroupInfo>,
        userText: String,
    ): String = buildString {
        appendLine("You are a tool router for a coding assistant inside a JetBrains IDE.")
        appendLine("Decide which tool groups are needed to answer the user's request.")
        appendLine("Answer with JSON only: {\"groups\": [\"<group-id>\", ...]}.")
        appendLine("Use an empty array when no tools are needed (math, greetings, translation, general knowledge, explanations that do not need the project).")
        appendLine()
        appendLine("Available groups:")
        groups.forEach { group ->
            val hint = group.hint.ifBlank { group.label }
            appendLine("- ${group.id}: ${group.label} (${hint}); ${group.toolCount} tools")
        }
        appendLine()
        appendLine("Current mode: ${mode.label}")
        appendLine("User request:")
        appendLine(userText.take(ROUTER_TEXT_LIMIT))
    }

    /**
     * Разбирает ответ роутера. Возвращает выбранные доступные группы.
     * Пустой массив в ответе означает «инструменты не нужны» (пустое множество).
     * Возвращает null при невалидном ответе или если все запрошенные группы неизвестны.
     */
    fun parseRouterReply(reply: String, availableGroups: Set<String>): Set<String>? {
        val match = groupsArrayPattern.find(reply) ?: return null
        val requested = quotedPattern.findAll(match.groupValues[1])
            .map { it.groupValues[1].trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toList()
        if (requested.isEmpty()) return emptySet()
        val known = availableGroups.associateBy { it.lowercase() }
        val matched = requested.mapNotNull { known[it] }.toSet()
        return matched.ifEmpty { null }
    }

    fun resolveRouterReply(reply: String?, availableGroups: Set<String>): ToolPolicy {
        val parsed = reply?.let { parseRouterReply(it, availableGroups) }
        return if (parsed != null) {
            ToolPolicy(
                groups = parsed,
                source = ToolNeedSource.ROUTER,
                reason = if (parsed.isEmpty()) {
                    "router: tools are not needed"
                } else {
                    "router: ${parsed.sorted().joinToString(", ")}"
                },
            )
        } else {
            ToolPolicy(
                groups = availableGroups,
                source = ToolNeedSource.FALLBACK,
                reason = "router failed; using all available groups",
            )
        }
    }

    private fun isArithmetic(text: String): Boolean =
        text.isNotEmpty() &&
            text.length <= 80 &&
            arithmeticPattern.matches(text) &&
            text.any { it.isDigit() }

    private fun isJiraGroup(info: ToolGroupInfo): Boolean {
        val haystack = "${info.id} ${info.label} ${info.hint}".lowercase()
        return JIRA_GROUP_HINTS.any { it in haystack }
    }

    private fun isFigmaGroup(info: ToolGroupInfo): Boolean {
        val haystack = "${info.id} ${info.label} ${info.hint}".lowercase()
        return FIGMA_GROUP_HINTS.any { it in haystack }
    }

    private fun directMentionGroups(text: String, groups: List<ToolGroupInfo>): Set<String> {
        val lower = text.lowercase()
        val result = linkedSetOf<String>()
        groups.forEach { info ->
            val tokens = (info.id + " " + info.label)
                .lowercase()
                .split(groupTokenSplit)
                .filter { it.length >= 4 && it != "mcp" && it != "server" && it != "tools" }
            if (tokens.any { it in lower }) result += info.id
        }
        return result
    }
}
