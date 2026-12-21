package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.mcp.McpTool
import java.nio.file.Files

class ApprovalNativeDiffTest {
    private fun tool(name: String) = McpTool(
        serverId = "ide",
        serverLabel = "JetBrains IDE",
        name = name,
        exposedName = name,
        description = name,
        inputSchema = JsonObject(emptyMap()),
    )

    @Test
    fun `create new file builds diff against existing content`() {
        val dir = Files.createTempDirectory("approval-diff").toFile()
        val file = dir.resolve("new.txt")
        file.writeText("old")

        val previews = ApprovalNativeDiff.build(
            tool("create_new_file"),
            JsonObject(
                mapOf(
                    "pathInProject" to JsonPrimitive("new.txt"),
                    "text" to JsonPrimitive("new content"),
                ),
            ),
            dir.absolutePath,
        )

        assertEquals(1, previews.size)
        assertEquals("old", previews.single().before)
        assertEquals("new content", previews.single().after)
    }

    @Test
    fun `codex update patch replaces lines and produces after text`() {
        val dir = Files.createTempDirectory("approval-patch").toFile()
        dir.resolve("App.kt").writeText("fun main() {\n    println(\"hi\")\n}\n")
        val patch = """
            *** Begin Patch
            *** Update File: App.kt
            @@
             fun main() {
            -    println("hi")
            +    println("hello")
             }
            *** End Patch
        """.trimIndent()

        val previews = ApprovalNativeDiff.build(
            tool("apply_patch"),
            JsonObject(mapOf("input" to JsonPrimitive(patch))),
            dir.absolutePath,
        )

        assertEquals(1, previews.size)
        assertEquals("fun main() {\n    println(\"hello\")\n}\n", previews.single().after)
    }

    @Test
    fun `unparseable patch yields no preview`() {
        val previews = ApprovalNativeDiff.build(
            tool("apply_patch"),
            JsonObject(mapOf("input" to JsonPrimitive("not a patch"))),
            null,
        )
        assertTrue(previews.isEmpty())
    }
}
