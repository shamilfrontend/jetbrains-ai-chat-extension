package ru.transitcard.aichat.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.mcp.McpTool

class CheckpointPathsTest {
    private fun tool(name: String) = McpTool("ide", "JetBrains IDE", name, name, name, JsonObject(emptyMap()))

    @Test
    fun `extracts paths from apply_patch formats`() {
        val patch = """
            *** Begin Patch
            *** Update File: src/app.ts
            @@
            -old
            +new
            *** Add File: src/new.ts
            +hello
            *** Delete File: src/old.ts
            *** Move to: src/moved.ts
            *** End Patch
        """.trimIndent()
        assertEquals(
            listOf("src/app.ts", "src/new.ts", "src/old.ts", "src/moved.ts"),
            CheckpointPaths.parsePatchPaths(patch),
        )

        val unified = "diff --git a/src/a.ts b/src/a.ts\n--- a/src/a.ts\n+++ b/src/a.ts\n@@ -1 +1 @@\n-x\n+y"
        assertEquals(listOf("src/a.ts"), CheckpointPaths.parsePatchPaths(unified))
    }

    @Test
    fun `touched extracts path arguments and ignores plans directory`() {
        val args = buildJsonObject {
            put("pathInProject", "src/a.ts")
        }
        assertEquals(listOf(TouchedPath("src/a.ts")), CheckpointPaths.touched("create_new_file", args))

        val patchArgs = buildJsonObject {
            put("input", "*** Add File: .aichat/plans/test.md\n+plan\n*** Update File: src/b.ts\n@@\n-x\n+y")
        }
        assertEquals(listOf(TouchedPath("src/b.ts")), CheckpointPaths.touched("apply_patch", patchArgs))
    }

    @Test
    fun `absolute path is preserved for store normalization`() {
        val args = buildJsonObject {
            put("pathInProject", "/Users/me/proj/src/a.ts")
        }
        assertEquals(
            listOf(TouchedPath("/Users/me/proj/src/a.ts")),
            CheckpointPaths.touched("create_new_file", args),
        )
    }

    @Test
    fun `delete treats path as expandable directory`() {
        val args = buildJsonObject {
            put("path", "src/assets")
            put("isRecursive", true)
        }
        val touched = CheckpointPaths.touched("delete_directory", args)
        assertEquals(listOf(TouchedPath("src/assets", expandDirectory = true)), touched)
    }

    @Test
    fun `mutating tools exclude read-only and builtin`() {
        assertTrue(CheckpointPaths.isMutatingTool(tool("apply_patch")))
        assertTrue(CheckpointPaths.isMutatingTool(tool("create_new_file")))
        assertFalse(CheckpointPaths.isMutatingTool(tool("read_file")))
        val builtin = McpTool(PlanTools.SERVER_ID, PlanTools.SERVER_LABEL, "create_plan", "create_plan", "plan", JsonObject(emptyMap()), readOnly = true)
        assertFalse(CheckpointPaths.isMutatingTool(builtin))
    }
}
