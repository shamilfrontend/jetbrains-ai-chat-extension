package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.mcp.ChatMode

class ToolNeedAnalyzerTest {
    private val ide = ToolGroupInfo(
        id = "ide",
        label = "JetBrains IDE",
        hint = "чтение и поиск файлов, диагностика, редактирование, терминал, git",
        toolCount = 40,
    )
    private val atlassian = ToolGroupInfo(
        id = "mcp-atlassian",
        label = "mcp-atlassian",
        hint = "Jira и Confluence",
        toolCount = 35,
    )
    private val figma = ToolGroupInfo(
        id = "plugin-figma-figma",
        label = "Figma",
        hint = "Figma: макеты, дизайн-система, скриншоты, комментарии",
        toolCount = 20,
    )
    private val groups = listOf(ide, atlassian, figma)

    private fun heuristic(
        text: String,
        mode: ChatMode = ChatMode.AGENT,
        attachments: List<ChatAttachment> = emptyList(),
        previousGroups: Set<String> = emptySet(),
        lastToolGroups: Set<String> = emptySet(),
        buildingPlan: Boolean = false,
    ) = ToolNeedAnalyzer.heuristic(
        mode = mode,
        userText = text,
        attachments = attachments,
        previousGroups = previousGroups,
        availableGroups = groups,
        lastToolGroups = lastToolGroups,
        buildingPlan = buildingPlan,
    )

    private fun decided(result: ToolNeedResult): ToolNeedResult.Decided {
        assertTrue("expected Decided, got $result", result is ToolNeedResult.Decided)
        return result as ToolNeedResult.Decided
    }

    @Test
    fun `arithmetic request needs no tools`() {
        val result = decided(heuristic("1+1"))
        assertTrue(result.groups.isEmpty())
        assertEquals(ToolNeedSource.HEURISTIC, result.source)
    }

    @Test
    fun `greeting and thanks need no tools`() {
        assertTrue(decided(heuristic("Привет!")).groups.isEmpty())
        assertTrue(decided(heuristic("Спасибо")).groups.isEmpty())
    }

    @Test
    fun `general explanation does not trigger weak code keywords`() {
        assertTrue(decided(heuristic("Что такое класс в ООП?")).groups.isEmpty())
        assertTrue(decided(heuristic("Explain how a dependency works")).groups.isEmpty())
    }

    @Test
    fun `general knowledge questions and math requests need no tools`() {
        assertTrue(decided(heuristic("Какая столица США?")).groups.isEmpty())
        assertTrue(decided(heuristic("Столица США")).groups.isEmpty())
        assertTrue(decided(heuristic("What is the capital of the USA?")).groups.isEmpty())
        assertTrue(decided(heuristic("Сколько будет 2 + 2?")).groups.isEmpty())
    }

    @Test
    fun `project keywords win over general knowledge words`() {
        assertEquals(setOf("ide"), decided(heuristic("Какой язык используется в этом проекте?")).groups)
        assertEquals(setOf("ide"), decided(heuristic("Исправь перевод строки в Foo.kt")).groups)
    }

    @Test
    fun `file path or @mention selects ide group`() {
        assertEquals(setOf("ide"), decided(heuristic("Поправь ошибку в Foo.kt")).groups)
        assertEquals(setOf("ide"), decided(heuristic("Посмотри @src/main/app.ts")).groups)
        assertEquals(setOf("ide"), decided(heuristic("Объясни, что делает этот файл")).groups)
    }

    @Test
    fun `attachments select ide group`() {
        val attachment = ChatAttachment(id = "a", kind = "file", label = "Foo.kt")
        assertEquals(setOf("ide"), decided(heuristic("Что здесь не так?", attachments = listOf(attachment))).groups)
    }

    @Test
    fun `jira key and url select atlassian group`() {
        assertEquals(setOf("mcp-atlassian"), decided(heuristic("Покажи задачу ABC-123")).groups)
        assertEquals(
            setOf("mcp-atlassian"),
            decided(heuristic("Открой https://jira.transitcard.ru/browse/ABC-1")).groups,
        )
    }

    @Test
    fun `figma url and keywords select figma group`() {
        assertEquals(
            setOf("plugin-figma-figma"),
            decided(heuristic("Проанализируй макет https://www.figma.com/design/abc/App")).groups,
        )
        assertEquals(setOf("plugin-figma-figma"), decided(heuristic("Посмотри макет в Figma")).groups)
        assertEquals(setOf("plugin-figma-figma"), decided(heuristic("Посмотри макет экрана")).groups)
    }

    @Test
    fun `explicit project keywords select ide group`() {
        assertEquals(setOf("ide"), decided(heuristic("Запусти тесты и посмотри ошибку сборки")).groups)
    }

    @Test
    fun `continuation keeps previous groups`() {
        val result = decided(heuristic("Продолжи с того же места.", previousGroups = setOf("ide", "mcp-atlassian")))
        assertEquals(setOf("ide", "mcp-atlassian"), result.groups)
        assertEquals(ToolNeedSource.CARRYOVER, result.source)
    }

    @Test
    fun `continuation without previous groups uses all available groups`() {
        val result = decided(heuristic("Продолжи с того же места."))
        assertEquals(setOf("ide", "mcp-atlassian", "plugin-figma-figma"), result.groups)
    }

    @Test
    fun `building plan always gets tools`() {
        val result = decided(heuristic("Выполни план шаг за шагом", buildingPlan = true))
        assertEquals(setOf("ide", "mcp-atlassian", "plugin-figma-figma"), result.groups)
        assertEquals(ToolNeedSource.CARRYOVER, result.source)
    }

    @Test
    fun `short follow-up after tool calls carries last tool groups`() {
        val result = decided(heuristic("а дальше?", lastToolGroups = setOf("ide")))
        assertEquals(setOf("ide"), result.groups)
        assertEquals(ToolNeedSource.CARRYOVER, result.source)
    }

    @Test
    fun `chat mode and empty registry need no tools`() {
        assertTrue(decided(heuristic("Поправь Foo.kt", mode = ChatMode.CHAT)).groups.isEmpty())
        val noGroups = ToolNeedAnalyzer.heuristic(
            mode = ChatMode.AGENT,
            userText = "Поправь Foo.kt",
            availableGroups = emptyList(),
        )
        assertTrue(decided(noGroups).groups.isEmpty())
    }

    @Test
    fun `ambiguous request is sent to router`() {
        assertTrue(heuristic("сделай красиво") is ToolNeedResult.Ambiguous)
    }

    @Test
    fun `router prompt lists available groups and request`() {
        val prompt = ToolNeedAnalyzer.buildRouterPrompt(ChatMode.AGENT, groups, "Покажи задачу ABC-123")
        assertTrue(prompt.contains("- ide:"))
        assertTrue(prompt.contains("- mcp-atlassian:"))
        assertTrue(prompt.contains("Покажи задачу ABC-123"))
    }

    @Test
    fun `parseRouterReply keeps only known groups`() {
        val available = setOf("ide", "mcp-atlassian")
        assertEquals(setOf("ide"), ToolNeedAnalyzer.parseRouterReply("{\"groups\": [\"ide\"]}", available))
        assertEquals(
            setOf("mcp-atlassian"),
            ToolNeedAnalyzer.parseRouterReply("prefix {\"groups\": [\"mcp-atlassian\", \"unknown\"]} suffix", available),
        )
        assertEquals(emptySet<String>(), ToolNeedAnalyzer.parseRouterReply("{\"groups\": []}", available))
        assertEquals(null, ToolNeedAnalyzer.parseRouterReply("no json", available))
        assertEquals(null, ToolNeedAnalyzer.parseRouterReply("{\"groups\": [\"unknown\"]}", available))
    }

    @Test
    fun `router failure falls back to all groups and empty answer disables tools`() {
        val available = setOf("ide", "mcp-atlassian")
        val fallback = ToolNeedAnalyzer.resolveRouterReply(null, available)
        assertEquals("router failed; using all available groups", fallback.reason)
        assertEquals(available, fallback.groups)
        assertEquals(ToolNeedSource.FALLBACK, fallback.source)

        val none = ToolNeedAnalyzer.resolveRouterReply("{\"groups\": []}", available)
        assertTrue(none.groups.isEmpty())
        assertEquals(ToolNeedSource.ROUTER, none.source)

        val selected = ToolNeedAnalyzer.resolveRouterReply("{\"groups\": [\"ide\"]}", available)
        assertEquals(setOf("ide"), selected.groups)
        assertEquals(ToolNeedSource.ROUTER, selected.source)
    }
}
