package ru.transitcard.aichat.mcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JetBrainsMcpConnectorTest {

    @Test
    fun `initial status names the server being checked`() {
        val status = JetBrainsMcpConnector().status

        assertFalse(status.connected)
        assertTrue(status.message.contains("MCP Server JetBrains"))
        assertTrue(status.message.contains("Проверка подключения"))
    }

    @Test
    fun `disconnect status names the disconnected server and how to enable it`() = runBlocking {
        val connector = JetBrainsMcpConnector()
        connector.disconnect()

        assertFalse(connector.status.connected)
        assertTrue(connector.status.message.contains("MCP Server JetBrains не подключён"))
        assertTrue(connector.status.message.contains("Settings | Tools | MCP Server"))
    }
}
