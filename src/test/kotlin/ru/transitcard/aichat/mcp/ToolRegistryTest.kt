package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRegistryTest {
    private fun raw(
        serverId: String,
        name: String,
        description: String = name,
        schema: JsonObject = JsonObject(emptyMap()),
        annotationsReadOnly: Boolean = false,
    ) = RawMcpTool(
        serverId = serverId,
        serverLabel = if (serverId == "ide") "JetBrains IDE" else serverId,
        name = name,
        description = description,
        inputSchema = schema,
        annotationsReadOnly = annotationsReadOnly,
    )

    @Test
    fun `groups filter tools in agent and plan modes`() {
        val registry = ToolRegistry(
            ideTools = listOf(
                raw("ide", "read_file"),
                raw("ide", "apply_patch"),
            ),
            externalTools = listOf(
                raw("mcp-atlassian", "search_issues", annotationsReadOnly = true),
                raw("github", "list_issues", annotationsReadOnly = true),
            ),
        )

        assertEquals(
            listOf("read_file", "apply_patch"),
            registry.availableTools(ChatMode.AGENT, setOf("ide")).map { it.exposedName },
        )
        assertEquals(
            listOf("mcp__mcp-atlassian__search_issues"),
            registry.availableTools(ChatMode.AGENT, setOf("mcp-atlassian")).map { it.exposedName },
        )
        assertEquals(
            listOf("read_file"),
            registry.availableTools(ChatMode.PLAN, setOf("ide")).map { it.exposedName },
        )
        assertTrue(registry.availableTools(ChatMode.AGENT, emptySet()).isEmpty())
        assertEquals(4, registry.availableTools(ChatMode.AGENT, null).size)
        assertEquals(4, registry.openAiTools(ChatMode.AGENT, null).size)
    }

    @Test
    fun `long tool and schema descriptions are compressed without breaking structure`() {
        val longToolDescription = "d".repeat(5_000)
        val longParamDescription = "p".repeat(1_000)
        val schema = buildJsonObject {
            put("type", JsonPrimitive("object"))
            put(
                "properties",
                buildJsonObject {
                    put(
                        "path",
                        buildJsonObject {
                            put("type", JsonPrimitive("string"))
                            put("description", JsonPrimitive(longParamDescription))
                            put(
                                "enum",
                                buildJsonArray {
                                    add(JsonPrimitive("a"))
                                    add(JsonPrimitive("b"))
                                },
                            )
                        },
                    )
                },
            )
            put("required", buildJsonArray { add(JsonPrimitive("path")) })
        }
        val registry = ToolRegistry(
            ideTools = listOf(raw("ide", "read_file", description = longToolDescription, schema = schema)),
            externalTools = emptyList(),
        )

        val tool = registry.allTools.single()
        assertTrue(tool.description.length <= ToolRegistry.MAX_TOOL_DESCRIPTION_CHARS)
        assertTrue(tool.description.endsWith("…"))

        val properties = tool.inputSchema["properties"] as JsonObject
        val pathProperty = properties["path"] as JsonObject
        val schemaDescription = (pathProperty["description"] as JsonPrimitive).content
        assertTrue(schemaDescription.length <= ToolRegistry.MAX_SCHEMA_DESCRIPTION_CHARS)
        assertTrue(schemaDescription.endsWith("…"))
        assertEquals(2, (pathProperty["enum"] as JsonArray).size)
        assertEquals(1, (tool.inputSchema["required"] as JsonArray).size)
    }

    @Test
    fun `bounds timeout for long-running terminal commands and keeps normal ones`() {
        val terminalSchema = buildJsonObject {
            put("type", JsonPrimitive("object"))
            put(
                "properties",
                buildJsonObject {
                    put("command", buildJsonObject { put("type", JsonPrimitive("string")) })
                    put("timeout", buildJsonObject { put("type", JsonPrimitive("integer")) })
                },
            )
        }
        val registry = ToolRegistry(
            ideTools = listOf(raw("ide", "execute_terminal_command", schema = terminalSchema)),
            externalTools = emptyList(),
        )
        val terminal = registry.find("execute_terminal_command")!!

        val devWithDefault = registry.prepareArguments(
            terminal,
            buildJsonObject { put("command", "npm run dev"); put("timeout", 60_000) },
            "/project",
        )
        assertEquals(LongRunningCommand.LONG_RUNNING_TIMEOUT_MS, devWithDefault["timeout"]!!.toString().toLong())

        val devWithoutTimeout = registry.prepareArguments(
            terminal,
            buildJsonObject { put("command", "npm run dev") },
            "/project",
        )
        assertEquals(LongRunningCommand.LONG_RUNNING_TIMEOUT_MS, devWithoutTimeout["timeout"]!!.toString().toLong())

        val devShortTimeout = registry.prepareArguments(
            terminal,
            buildJsonObject { put("command", "npm run dev"); put("timeout", 5_000) },
            "/project",
        )
        assertEquals(5_000L, devShortTimeout["timeout"]!!.toString().toLong())

        val tests = registry.prepareArguments(
            terminal,
            buildJsonObject { put("command", "npm test"); put("timeout", 60_000) },
            "/project",
        )
        assertEquals(60_000L, tests["timeout"]!!.toString().toLong())
    }
}
