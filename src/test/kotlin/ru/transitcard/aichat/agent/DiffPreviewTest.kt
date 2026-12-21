package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.mcp.McpTool

class DiffPreviewTest {
    private fun tool(name: String) = McpTool(
        serverId = "ide",
        serverLabel = "JetBrains IDE",
        name = name,
        exposedName = name,
        description = name,
        inputSchema = JsonObject(emptyMap()),
    )

    @Test
    fun `create_new_file preview marks added lines`() {
        val preview = DiffPreview.build(
            tool("create_new_file"),
            buildJsonObject {
                put("pathInProject", "src/new.ts")
                put("text", "export const x = 1\nexport const y = 2")
            },
        )
        assertEquals("Новый файл: src/new.ts", preview.title)
        assertEquals("+export const x = 1\n+export const y = 2", preview.diff)
    }

    @Test
    fun `terminal command preview returns command`() {
        val preview = DiffPreview.build(
            tool("execute_terminal_command"),
            buildJsonObject { put("command", "npm test") },
        )
        assertEquals("npm test", preview.command)
    }

    @Test
    fun `apply patch normalizes codex patch`() {
        val patch = "*** Begin Patch\n*** Add File: a.txt\n+hello\n*** End Patch"
        val preview = DiffPreview.build(
            tool("apply_patch"),
            buildJsonObject { put("input", patch) },
        )
        assertTrue(preview.title.contains("Патч"))
        assertTrue(preview.diff!!.contains("+hello"))
    }
}
