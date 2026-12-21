package ru.transitcard.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DefaultMcpServersTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `atlassian returns null when both tokens blank`() {
        assertNull(DefaultMcpServers.atlassian("", ""))
        assertNull(DefaultMcpServers.atlassian("  ", "\t"))
    }

    @Test
    fun `atlassian builds config with only jira token`() {
        val config = DefaultMcpServers.atlassian("jira-secret", "", uvxCandidates = listOf("/bin/true"))
        assertNotNull(config)
        assertEquals(DefaultMcpServers.ATLASSIAN_SERVER_ID, config!!.name)
        assertEquals(listOf("mcp-atlassian"), config.args)
        assertEquals("jira-secret", config.env["JIRA_PERSONAL_TOKEN"])
        assertFalse(config.env.containsKey("CONFLUENCE_PERSONAL_TOKEN"))
        assertEquals("https://jira.transitcard.ru", config.env["JIRA_URL"])
        assertEquals("https://wiki.transitcard.ru", config.env["CONFLUENCE_URL"])
        assertEquals("false", config.env["JIRA_SSL_VERIFY"])
        assertEquals("false", config.env["CONFLUENCE_SSL_VERIFY"])
    }

    @Test
    fun `atlassian builds config with both tokens`() {
        val config = DefaultMcpServers.atlassian("j", "c", uvxCandidates = listOf("/bin/true"))
        assertNotNull(config)
        assertEquals("j", config!!.env["JIRA_PERSONAL_TOKEN"])
        assertEquals("c", config.env["CONFLUENCE_PERSONAL_TOKEN"])
    }

    @Test
    fun `resolveUvx picks first executable absolute candidate`() {
        val uvx = temp.newFile("uvx")
        uvx.setExecutable(true)
        val resolved = DefaultMcpServers.resolveUvx(listOf("/nonexistent/uvx", uvx.absolutePath))
        assertEquals(uvx.absolutePath, resolved)
    }

    @Test
    fun `resolveUvx falls back to first absolute candidate when nothing executable`() {
        val resolved = DefaultMcpServers.resolveUvx(
            listOf(
                "/tmp/definitely-missing-uvx-aaa",
                "/tmp/definitely-missing-uvx-bbb",
            ),
        )
        assertEquals("/tmp/definitely-missing-uvx-aaa", resolved)
    }

    @Test
    fun `mergeConfigs lets later file override default`() {
        val default = ExternalServerConfig(
            name = "mcp-atlassian",
            command = "/opt/homebrew/bin/uvx",
            args = listOf("mcp-atlassian"),
            env = mapOf("JIRA_URL" to "https://jira.transitcard.ru"),
        )
        val override = ExternalServerConfig(
            name = "mcp-atlassian",
            command = "custom-uvx",
            args = listOf("mcp-atlassian", "--debug"),
            env = mapOf("JIRA_URL" to "https://other.example"),
        )
        val extra = ExternalServerConfig(
            name = "fs",
            command = "npx",
            args = listOf("-y", "server"),
        )
        val merged = ExternalMcpManager.mergeConfigs(listOf(default), listOf(override, extra))
        assertEquals(2, merged.size)
        assertEquals("custom-uvx", merged.first { it.name == "mcp-atlassian" }.command)
        assertEquals("https://other.example", merged.first { it.name == "mcp-atlassian" }.env["JIRA_URL"])
        assertTrue(merged.any { it.name == "fs" })
    }

    @Test
    fun `loadConfigs includes default and project override`() {
        val projectDir = temp.newFolder("project")
        val mcpDir = File(projectDir, ".transitcard").also { it.mkdirs() }
        File(mcpDir, "mcp.json").writeText(
            """
            {
              "mcpServers": {
                "mcp-atlassian": {
                  "command": "custom",
                  "args": ["mcp-atlassian"],
                  "env": { "JIRA_URL": "https://override" }
                },
                "other": {
                  "command": "echo",
                  "args": ["hi"]
                }
              }
            }
            """.trimIndent(),
        )

        val manager = ExternalMcpManager(
            projectBasePath = projectDir.absolutePath,
            projectConfigPath = ".transitcard/mcp.json",
            jiraTokenProvider = { "token" },
            confluenceTokenProvider = { "" },
        )
        val configs = manager.loadConfigs()
        assertEquals("custom", configs.first { it.name == "mcp-atlassian" }.command)
        assertEquals("https://override", configs.first { it.name == "mcp-atlassian" }.env["JIRA_URL"])
        assertTrue(configs.any { it.name == "other" })
    }

    @Test
    fun `loadConfigs returns only default when no files`() {
        val manager = ExternalMcpManager(
            projectBasePath = temp.newFolder("empty").absolutePath,
            projectConfigPath = ".transitcard/mcp.json",
            jiraTokenProvider = { "j" },
            confluenceTokenProvider = { "c" },
        )
        val configs = manager.loadConfigs()
        assertEquals(1, configs.size)
        assertEquals(DefaultMcpServers.ATLASSIAN_SERVER_ID, configs.single().name)
    }
}
