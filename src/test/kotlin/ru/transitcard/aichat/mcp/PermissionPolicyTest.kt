package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionPolicyTest {

    private fun tool(serverId: String, name: String): McpTool = McpTool(
        serverId = serverId,
        serverLabel = if (serverId == "ide") "JetBrains IDE" else serverId,
        name = name,
        exposedName = if (serverId == "ide") name else "mcp__${serverId}__$name",
        description = name,
        inputSchema = JsonObject(emptyMap()),
    )

    @Test
    fun `parse and encode round trip with comments and blank lines`() {
        val raw = """
            # комментарий
            allow tool *:jira_get_*
            ask tool ide:apply_patch
            deny command rm -rf *

            allow command git status*
        """.trimIndent()
        val rules = PermissionPolicy.parse(raw)
        assertEquals(4, rules.size)
        assertEquals(PermissionRule(PermissionEffect.ALLOW, PermissionMatcher.TOOL, "*:jira_get_*"), rules[0])
        assertEquals(PermissionRule(PermissionEffect.ASK, PermissionMatcher.TOOL, "ide:apply_patch"), rules[1])
        assertEquals(PermissionRule(PermissionEffect.DENY, PermissionMatcher.COMMAND, "rm -rf *"), rules[2])
        assertEquals(PermissionRule(PermissionEffect.ALLOW, PermissionMatcher.COMMAND, "git status*"), rules[3])
        assertEquals(encodeString(rules), PermissionPolicy.encode(rules))
        assertEquals(encodeString(rules), PermissionPolicy.encode(PermissionPolicy.parse(PermissionPolicy.encode(rules))))
    }

    private fun encodeString(rules: List<PermissionRule>): String =
        rules.joinToString("\n") { "${it.effect.id} ${it.matcher.id} ${it.pattern}" }

    @Test
    fun `validate reports invalid lines with line numbers`() {
        val raw = """
            allow tool ide:apply_patch
            maybe tool ide:apply_patch
            allow something x
            allow tool
            allow tool ide:apply patch
            deny command
        """.trimIndent()
        val errors = PermissionPolicy.validate(raw)
        assertEquals(5, errors.size)
        assertTrue(errors.all { it.startsWith("Строка ") })
        assertTrue(errors[0].startsWith("Строка 2:"))
        assertTrue(errors[1].startsWith("Строка 3:"))
        assertTrue(errors[2].startsWith("Строка 4:"))
        assertTrue(errors[3].startsWith("Строка 5:"))
        assertTrue(errors[4].startsWith("Строка 6:"))
        assertTrue(PermissionPolicy.validate("").isEmpty())
        assertTrue(PermissionPolicy.validate("allow tool *:*\nask command npm test*").isEmpty())
    }

    @Test
    fun `decide defaults to allow for read-only and ask for mutating`() {
        val read = tool("ide", "read_file")
        val patch = tool("ide", "apply_patch")
        assertEquals(PermissionEffect.ALLOW, PermissionPolicy.decide(read, JsonObject(emptyMap()), "").effect)
        assertEquals(PermissionEffect.ASK, PermissionPolicy.decide(patch, JsonObject(emptyMap()), "").effect)
        assertNull(PermissionPolicy.decide(read, JsonObject(emptyMap()), "").rule)
    }

    @Test
    fun `tool rule matches server wildcard external alias and bare glob`() {
        val jiraRead = tool("mcp-atlassian", "jira_get_issue")
        val jiraCreate = tool("mcp-atlassian", "jira_create_issue")
        val idePatch = tool("ide", "apply_patch")

        assertEquals(
            PermissionEffect.ALLOW,
            PermissionPolicy.decide(jiraRead, JsonObject(emptyMap()), "allow tool *:jira_get_*").effect,
        )
        assertEquals(
            PermissionEffect.ALLOW,
            PermissionPolicy.decide(jiraCreate, JsonObject(emptyMap()), "allow tool external:*").effect,
        )
        assertEquals(
            PermissionEffect.ASK,
            PermissionPolicy.decide(idePatch, JsonObject(emptyMap()), "allow tool external:*").effect,
        )
        assertEquals(
            PermissionEffect.ALLOW,
            PermissionPolicy.decide(idePatch, JsonObject(emptyMap()), "allow tool apply_*").effect,
        )
        assertEquals(
            PermissionEffect.DENY,
            PermissionPolicy.decide(jiraCreate, JsonObject(emptyMap()), "deny tool mcp-atlassian:jira_create_issue").effect,
        )
    }

    @Test
    fun `last matching rule wins`() {
        val rules = """
            allow tool ide:*
            deny tool ide:delete_*
        """.trimIndent()
        val deleteFile = tool("ide", "delete_file")
        val patch = tool("ide", "apply_patch")
        assertEquals(PermissionEffect.DENY, PermissionPolicy.decide(deleteFile, JsonObject(emptyMap()), rules).effect)
        assertEquals(PermissionEffect.ALLOW, PermissionPolicy.decide(patch, JsonObject(emptyMap()), rules).effect)

        val reversed = """
            deny tool ide:delete_*
            allow tool ide:*
        """.trimIndent()
        assertEquals(PermissionEffect.ALLOW, PermissionPolicy.decide(deleteFile, JsonObject(emptyMap()), reversed).effect)
    }

    @Test
    fun `command rule matches arguments from command commands input and cmd`() {
        val terminal = tool("ide", "execute_terminal_command")
        val rules = "deny command rm -rf*\nallow command git status*"
        val blocked = buildJsonObject { put("command", "rm -rf /tmp/build") }
        val allowed = buildJsonObject { put("command", "git status --short") }
        val fromInput = buildJsonObject { put("input", "rm -rf .") }
        val fromArray = buildJsonObject { put("commands", JsonArray(listOf(JsonPrimitive("git status -s")))) }
        val fromCmd = buildJsonObject { put("cmd", "RM -RF x") }

        assertEquals(PermissionEffect.DENY, PermissionPolicy.decide(terminal, blocked, rules).effect)
        assertEquals(PermissionEffect.ALLOW, PermissionPolicy.decide(terminal, allowed, rules).effect)
        assertEquals(PermissionEffect.DENY, PermissionPolicy.decide(terminal, fromInput, rules).effect)
        assertEquals(PermissionEffect.ALLOW, PermissionPolicy.decide(terminal, fromArray, rules).effect)
        assertEquals(PermissionEffect.DENY, PermissionPolicy.decide(terminal, fromCmd, rules).effect)
        assertTrue(PermissionPolicy.commandsOf(buildJsonObject { put("command", "a"); put("input", "b") }).containsAll(listOf("a", "b")))
    }

    @Test
    fun `presets encode safe auto brave and resolve back`() {
        assertTrue(PermissionPolicy.presetRules(PermissionPreset.SAFE).isEmpty())
        assertEquals(PermissionPreset.SAFE, PermissionPolicy.resolvePreset(""))

        val auto = PermissionPolicy.encode(PermissionPolicy.presetRules(PermissionPreset.AUTO))
        assertTrue(auto.contains("allow tool ide:apply_patch"))
        assertTrue(auto.contains("allow tool ide:reformat*"))
        assertEquals(PermissionPreset.AUTO, PermissionPolicy.resolvePreset(auto))

        val brave = PermissionPolicy.encode(PermissionPolicy.presetRules(PermissionPreset.BRAVE))
        assertEquals("allow tool *:*", brave)
        assertEquals(PermissionPreset.BRAVE, PermissionPolicy.resolvePreset(brave))
        assertEquals(
            PermissionEffect.ALLOW,
            PermissionPolicy.decide(tool("ide", "delete_file"), JsonObject(emptyMap()), brave).effect,
        )
        assertEquals(PermissionPreset.CUSTOM, PermissionPolicy.resolvePreset("allow tool ide:read_file"))
    }

    @Test
    fun `migrates old auto approve categories`() {
        val editOnly = PermissionPolicy.migrateAutoApprove(setOf(ToolPermissionCategory.EDIT_FILES))
        assertTrue(editOnly.any { it.pattern == "ide:apply_patch" && it.effect == PermissionEffect.ALLOW })
        assertTrue(editOnly.none { it.pattern == "ide:git_*" })
        val patch = tool("ide", "apply_patch")
        val terminal = tool("ide", "execute_terminal_command")
        val editRules = PermissionPolicy.encode(editOnly)
        assertEquals(PermissionEffect.ALLOW, PermissionPolicy.decide(patch, JsonObject(emptyMap()), editRules).effect)
        assertEquals(PermissionEffect.ASK, PermissionPolicy.decide(terminal, JsonObject(emptyMap()), editRules).effect)

        val external = PermissionPolicy.encode(
            PermissionPolicy.migrateAutoApprove(setOf(ToolPermissionCategory.EXTERNAL_MCP)),
        )
        assertEquals(
            PermissionEffect.ALLOW,
            PermissionPolicy.decide(tool("github", "create_issue"), JsonObject(emptyMap()), external).effect,
        )
        assertEquals(
            PermissionEffect.ASK,
            PermissionPolicy.decide(patch, JsonObject(emptyMap()), external).effect,
        )

        val withOther = PermissionPolicy.encode(
            PermissionPolicy.migrateAutoApprove(setOf(ToolPermissionCategory.OTHER_IDE_TOOLS)),
        )
        // Неизвестный изменяющий IDE-инструмент разрешён, а удаление остаётся с вопросом.
        assertEquals(
            PermissionEffect.ALLOW,
            PermissionPolicy.decide(tool("ide", "some_custom_tool"), JsonObject(emptyMap()), withOther).effect,
        )
        assertEquals(
            PermissionEffect.ASK,
            PermissionPolicy.decide(tool("ide", "delete_file"), JsonObject(emptyMap()), withOther).effect,
        )
        assertEquals(
            PermissionEffect.ASK,
            PermissionPolicy.decide(terminal, JsonObject(emptyMap()), withOther).effect,
        )
        assertNull(PermissionPolicy.matchingRule(PermissionPolicy.migrateAutoApprove(emptySet()), patch, JsonObject(emptyMap())))
    }

    @Test
    fun `matchingRule returns null without matching rules`() {
        val patch = tool("ide", "apply_patch")
        assertNull(PermissionPolicy.matchingRule("", patch, buildJsonObject { put("command", "ls") }))
        assertFalse(PermissionPolicy.globMatches("a?c", "abcd"))
        assertTrue(PermissionPolicy.globMatches("a?c", "abc"))
    }
}
