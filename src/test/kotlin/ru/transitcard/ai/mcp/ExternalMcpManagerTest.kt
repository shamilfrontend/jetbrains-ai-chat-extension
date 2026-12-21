package ru.transitcard.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ExternalMcpManagerTest {
    private fun tempDir(): File = Files.createTempDirectory("tc-mcp").toFile().canonicalFile

    private fun write(root: File, relative: String, content: String): File {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeText(content)
        return file
    }

    @Test
    fun `parses mcpServers and vscode servers formats with cwd and env substitution`() {
        val manager = ExternalMcpManager(
            projectBasePath = "/project",
            projectConfigPath = ".transitcard/mcp.json",
            envProvider = { mapOf("CORP_TOKEN" to "secret-token") },
        )
        val cursorStyle = manager.parseConfigContent(
            """
            {
              "mcpServers": {
                "fs": {
                  "command": "npx",
                  "args": ["-y", "server-fs"],
                  "env": { "TOKEN": "${'$'}{env:CORP_TOKEN}", "PLAIN": "x" },
                  "cwd": "sub"
                }
              }
            }
            """.trimIndent(),
        )
        assertEquals(1, cursorStyle.size)
        val fs = cursorStyle.single()
        assertEquals("fs", fs.name)
        assertEquals("npx", fs.command)
        assertEquals(listOf("-y", "server-fs"), fs.args)
        assertEquals("secret-token", fs.env["TOKEN"])
        assertEquals("x", fs.env["PLAIN"])
        assertEquals("sub", fs.cwd)

        val vscodeStyle = manager.parseConfigContent(
            """
            {
              "servers": {
                "remote": {
                  "type": "http",
                  "url": "https://mcp.example.com/mcp",
                  "headers": { "Authorization": "Bearer ${'$'}{env:CORP_TOKEN}" }
                }
              }
            }
            """.trimIndent(),
        )
        assertEquals(1, vscodeStyle.size)
        val remote = vscodeStyle.single()
        assertEquals("remote", remote.name)
        assertEquals("https://mcp.example.com/mcp", remote.url)
        assertEquals("Bearer secret-token", remote.headers["Authorization"])
    }

    @Test
    fun `project cursor and vscode configs are loaded only with trust flag and override order`() {
        val root = tempDir()
        write(
            root,
            ".transitcard/mcp.json",
            """{"mcpServers": {"shared": {"command": "configured"}, "onlyConfigured": {"command": "c1"}}}""",
        )
        write(
            root,
            ".vscode/mcp.json",
            """{"servers": {"shared": {"command": "vscode"}, "onlyVscode": {"command": "v1"}}}""",
        )
        write(
            root,
            ".cursor/mcp.json",
            """{"mcpServers": {"shared": {"command": "cursor"}}}""",
        )

        val untrusted = ExternalMcpManager(
            projectBasePath = root.absolutePath,
            projectConfigPath = ".transitcard/mcp.json",
            loadProjectMcpConfigs = false,
        )
        val namesOff = untrusted.loadConfigs().map { it.name }.toSet()
        assertTrue("onlyConfigured" in namesOff)
        assertFalse("onlyVscode" in namesOff)

        val trusted = ExternalMcpManager(
            projectBasePath = root.absolutePath,
            projectConfigPath = ".transitcard/mcp.json",
            loadProjectMcpConfigs = true,
        )
        val configs = trusted.loadConfigs().associateBy { it.name }
        assertTrue("onlyConfigured" in configs)
        assertTrue("onlyVscode" in configs)
        assertEquals("cursor", configs.getValue("shared").command)
    }

    @Test
    fun `invalid json is skipped and missing command and url entries ignored`() {
        val manager = ExternalMcpManager(projectBasePath = null, projectConfigPath = "")
        assertTrue(manager.parseConfigContent("not json").isEmpty())
        assertTrue(manager.parseConfigContent("""{"mcpServers": {"broken": {"args": ["x"]}}}""").isEmpty())
    }
}
