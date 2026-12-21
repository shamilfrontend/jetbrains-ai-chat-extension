package ru.transitcard.aichat.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WorkspacePathGuardTest {
    private val root: String = Files.createTempDirectory("tc-guard").toFile().canonicalPath

    @Test
    fun `relative project paths are inside workspace`() {
        assertFalse(WorkspacePathGuard.isOutsideWorkspace("src/main.kt", "pathInProject", root))
        assertFalse(WorkspacePathGuard.isOutsideWorkspace("/src/main.kt", "pathInProject", root))
        assertFalse(WorkspacePathGuard.isOutsideWorkspace("$root/src/main.kt", "path", root))
        assertFalse(WorkspacePathGuard.isOutsideWorkspace("src/main.kt", "path", root))
    }

    @Test
    fun `absolute paths and escapes outside workspace are detected`() {
        assertTrue(WorkspacePathGuard.isOutsideWorkspace("/etc/passwd", "path", root))
        assertTrue(WorkspacePathGuard.isOutsideWorkspace("../outside.txt", "pathInProject", root))
        assertTrue(WorkspacePathGuard.isOutsideWorkspace("~/secret.txt", "filePath", root))
        assertTrue(WorkspacePathGuard.isOutsideWorkspace("file:///etc/hosts", "uri", root))
    }

    @Test
    fun `path arguments include apply patch paths`() {
        val patch = buildJsonObject {
            put(
                "input",
                "*** Begin Patch\n*** Update File: src/a.kt\n@@\n-1\n+2\n*** End Patch",
            )
        }
        val paths = WorkspacePathGuard.pathArguments(patch)
        assertTrue(paths.any { it.second == "src/a.kt" })
    }

    @Test
    fun `blockedReason rejects outside path and allows inside path`() {
        val outside = buildJsonObject { put("path", "/etc/passwd") }
        assertNotNull(WorkspacePathGuard.blockedReason("read_file", outside, root))

        val inside = buildJsonObject { put("pathInProject", "src/main.kt") }
        assertNull(WorkspacePathGuard.blockedReason("read_file", inside, root))

        assertNull(WorkspacePathGuard.blockedReason("read_file", outside, null))
    }
}
