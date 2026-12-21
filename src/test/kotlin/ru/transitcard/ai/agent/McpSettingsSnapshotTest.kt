package ru.transitcard.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class McpSettingsSnapshotTest {
    private val base = McpSettingsSnapshot(
        mcpServerUrl = "http://127.0.0.1:64542/stream",
        projectMcpConfigPath = ".transitcard/mcp.json",
        jiraToken = "jira",
        confluenceToken = "confluence",
    )

    @Test
    fun `equal snapshots compare equal`() {
        assertEquals(base, base.copy())
    }

    @Test
    fun `each field change is detected`() {
        assertNotEquals(base, base.copy(mcpServerUrl = "http://127.0.0.1:64543/stream"))
        assertNotEquals(base, base.copy(projectMcpConfigPath = "custom/mcp.json"))
        assertNotEquals(base, base.copy(jiraToken = "jira-2"))
        assertNotEquals(base, base.copy(confluenceToken = "confluence-2"))
    }
}
