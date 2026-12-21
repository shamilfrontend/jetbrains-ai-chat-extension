package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalPolicyTest {
    private fun tool(
        serverId: String,
        name: String,
        schema: JsonObject = JsonObject(emptyMap()),
        annotationsReadOnly: Boolean = false,
    ) = McpTool(
        serverId = serverId,
        serverLabel = if (serverId == "ide") "JetBrains IDE" else serverId,
        name = name,
        exposedName = if (serverId == "ide") name else "mcp__${serverId}__$name",
        description = name,
        inputSchema = schema,
        annotationsReadOnly = annotationsReadOnly,
    )

    @Test
    fun `ide read-only tools are auto-approved`() {
        assertTrue(ApprovalPolicy.isReadOnly(tool("ide", "read_file")))
        assertTrue(ApprovalPolicy.isReadOnly(tool("ide", "search_text")))
        assertTrue(ApprovalPolicy.isReadOnly(tool("ide", "git_status")))
        assertFalse(ApprovalPolicy.requiresApproval(tool("ide", "read_file")))
    }

    @Test
    fun `mutating ide tools require approval`() {
        listOf(
            "create_new_file",
            "apply_patch",
            "execute_terminal_command",
            "execute_run_configuration",
            "execute_tool",
            "rename_refactoring",
            "reformat_file",
        ).forEach { name ->
            assertFalse(name, ApprovalPolicy.isReadOnly(tool("ide", name)))
            assertTrue(name, ApprovalPolicy.requiresApproval(tool("ide", name)))
        }
    }

    @Test
    fun `external mcp read-like tools are auto-approved and available in plan`() {
        listOf(
            "read_file",
            "list_issues",
            "jira_get_issue",
            "jira_search",
            "confluence_get_page",
            "get_design_context",
            "get_metadata",
            "get_screenshot",
            "get_variable_defs",
            "whoami",
            "jira_get_issue_transitions",
            "get_link_types",
            "get_issue_link_types",
        ).forEach { name ->
            assertTrue(name, ApprovalPolicy.isReadOnly(tool("external", name)))
            assertFalse(name, ApprovalPolicy.requiresApproval(tool("external", name)))
        }
    }

    @Test
    fun `external mcp mutating tools require approval`() {
        listOf(
            "jira_create_issue",
            "jira_update_issue",
            "confluence_update_page",
            "use_figma",
            "send_code_to_figma",
            "add_code_connect_map",
            "upload_assets",
            "create_new_file",
            "set_comment_resolved_state",
        ).forEach { name ->
            assertFalse(name, ApprovalPolicy.isReadOnly(tool("external", name)))
            assertTrue(name, ApprovalPolicy.requiresApproval(tool("external", name)))
        }
    }

    @Test
    fun `external mcp tool with readOnlyHint is auto-approved and available in plan`() {
        val external = tool("github", "list_issues", annotationsReadOnly = true)
        assertTrue(ApprovalPolicy.isReadOnly(external))
        assertFalse(ApprovalPolicy.requiresApproval(external))

        val registry = ToolRegistry(
            emptyList(),
            listOf(
                RawMcpTool(
                    "github",
                    "github",
                    "list_issues",
                    "List issues",
                    JsonObject(emptyMap()),
                    annotationsReadOnly = true,
                ),
            ),
        )
        val registered = registry.allTools.single()
        assertTrue(registered.readOnly)
        assertTrue(registered.annotationsReadOnly)
        assertEquals(
            listOf("mcp__github__list_issues"),
            registry.availableTools(ChatMode.PLAN).map { it.exposedName },
        )
    }

    @Test
    fun `ide tools ignore readOnlyHint annotations`() {
        val patch = tool("ide", "apply_patch", annotationsReadOnly = true)
        assertFalse(ApprovalPolicy.isReadOnly(patch))
        assertTrue(ApprovalPolicy.requiresApproval(patch))

        val registry = ToolRegistry(
            listOf(
                RawMcpTool(
                    "ide",
                    "JetBrains IDE",
                    "apply_patch",
                    "Patch",
                    JsonObject(emptyMap()),
                    annotationsReadOnly = true,
                ),
            ),
            emptyList(),
        )
        val registered = registry.allTools.single()
        assertFalse(registered.readOnly)
        assertTrue(registered.annotationsReadOnly)
        assertEquals(emptyList<McpTool>(), registry.availableTools(ChatMode.PLAN))
    }

    @Test
    fun `auto-approved category skips approval only for matching mutating tools`() {
        val edit = tool("ide", "apply_patch")
        val delete = tool("ide", "delete_file")
        val terminal = tool("ide", "execute_terminal_command")
        val gitWrite = tool("ide", "git_commit")
        val refactor = tool("ide", "rename_refactoring")
        val external = tool("github", "create_issue")
        val readOnly = tool("ide", "read_file")

        assertEquals(ToolPermissionCategory.EDIT_FILES, ApprovalPolicy.category(edit))
        assertEquals(ToolPermissionCategory.DELETE_FILES, ApprovalPolicy.category(delete))
        assertEquals(ToolPermissionCategory.TERMINAL_COMMANDS, ApprovalPolicy.category(terminal))
        assertEquals(ToolPermissionCategory.GIT_WRITE, ApprovalPolicy.category(gitWrite))
        assertEquals(ToolPermissionCategory.REFACTORINGS, ApprovalPolicy.category(refactor))
        assertEquals(ToolPermissionCategory.EXTERNAL_MCP, ApprovalPolicy.category(external))
        assertEquals(null, ApprovalPolicy.category(readOnly))

        assertFalse(ApprovalPolicy.requiresApproval(edit, setOf(ToolPermissionCategory.EDIT_FILES)))
        assertTrue(ApprovalPolicy.requiresApproval(edit, setOf(ToolPermissionCategory.TERMINAL_COMMANDS)))
        assertFalse(ApprovalPolicy.requiresApproval(delete, setOf(ToolPermissionCategory.DELETE_FILES)))
        assertFalse(ApprovalPolicy.requiresApproval(terminal, setOf(ToolPermissionCategory.TERMINAL_COMMANDS)))
        assertFalse(ApprovalPolicy.requiresApproval(gitWrite, setOf(ToolPermissionCategory.GIT_WRITE)))
        assertFalse(ApprovalPolicy.requiresApproval(refactor, setOf(ToolPermissionCategory.REFACTORINGS)))
        assertTrue(ApprovalPolicy.requiresApproval(external, setOf(ToolPermissionCategory.EDIT_FILES)))
        assertFalse(ApprovalPolicy.requiresApproval(external, setOf(ToolPermissionCategory.EXTERNAL_MCP)))
        assertFalse(ApprovalPolicy.requiresApproval(readOnly, emptySet()))
        assertFalse(ApprovalPolicy.requiresApproval(readOnly, setOf(ToolPermissionCategory.OTHER_IDE_TOOLS)))
    }

    @Test
    fun `unknown ide tool falls into other ide tools category`() {
        val unknown = tool("ide", "some_future_ide_tool")
        assertEquals(ToolPermissionCategory.OTHER_IDE_TOOLS, ApprovalPolicy.category(unknown))
        assertFalse(ApprovalPolicy.requiresApproval(unknown, setOf(ToolPermissionCategory.OTHER_IDE_TOOLS)))
        assertTrue(ApprovalPolicy.requiresApproval(unknown, setOf(ToolPermissionCategory.EDIT_FILES)))
    }

    @Test
    fun `build project is a read-only verification tool`() {
        val build = tool("ide", "build_project")
        assertEquals(null, ApprovalPolicy.category(build))
        assertTrue(ApprovalPolicy.isReadOnly(build))
        assertFalse(ApprovalPolicy.requiresApproval(build, emptySet()))
    }

    @Test
    fun `plan mode exposes only read-only tools and chat exposes none`() {
        val ideTools = listOf(
            RawMcpTool("ide", "JetBrains IDE", "read_file", "Read", JsonObject(emptyMap())),
            RawMcpTool("ide", "JetBrains IDE", "apply_patch", "Patch", JsonObject(emptyMap())),
        )
        val external = listOf(
            RawMcpTool("github", "github", "list_issues", "List", JsonObject(emptyMap())),
        )
        val registry = ToolRegistry(ideTools, external)

        assertEquals(emptyList<McpTool>(), registry.availableTools(ChatMode.CHAT))
        assertEquals(
            listOf("read_file", "mcp__github__list_issues"),
            registry.availableTools(ChatMode.PLAN).map { it.exposedName },
        )
        assertEquals(3, registry.availableTools(ChatMode.AGENT).size)
        assertNotNull(registry.find("read_file"))
        assertNotNull(registry.find("mcp__github__list_issues"))
    }

    @Test
    fun `tool registry sanitizes and truncates long exposed names`() {
        val longName = "very_long_tool_name_" + "x".repeat(120)
        val registry = ToolRegistry(
            emptyList(),
            listOf(RawMcpTool("my server!", "My Server", longName, "desc", JsonObject(emptyMap()))),
        )
        val exposed = registry.allTools.single().exposedName
        assertTrue(exposed.length <= 64)
        assertTrue(exposed.all { it.isLetterOrDigit() || it == '_' || it == '-' })
        assertNotNull(registry.find(exposed))
    }

    @Test
    fun `tool registry injects projectPath only when schema supports it`() {
        val schema = buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", buildJsonObject { put("projectPath", buildJsonObject { put("type", JsonPrimitive("string")) }) })
        }
        val registry = ToolRegistry(
            listOf(RawMcpTool("ide", "IDE", "read_file", "Read", schema)),
            emptyList(),
        )
        val tool = registry.allTools.single()
        val prepared = registry.prepareArguments(tool, buildJsonObject { put("pathInProject", "a.ts") }, "/project")
        assertEquals("/project", prepared["projectPath"]?.let { (it as JsonPrimitive).content })
        val withExisting = registry.prepareArguments(
            tool,
            buildJsonObject { put("projectPath", "/other") },
            "/project",
        )
        assertEquals("/other", withExisting["projectPath"]?.let { (it as JsonPrimitive).content })
    }
}
