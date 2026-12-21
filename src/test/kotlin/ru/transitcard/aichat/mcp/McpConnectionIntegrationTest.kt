package ru.transitcard.aichat.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

class McpConnectionIntegrationTest {

    private fun pythonCommand(): String? {
        val candidates = listOf("python3", "/opt/homebrew/bin/python3", "/usr/bin/python3")
        return candidates.firstOrNull { command ->
            runCatching {
                val process = ProcessBuilder(command, "--version").redirectErrorStream(true).start()
                process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0
            }.getOrDefault(false)
        }
    }

    private fun resourcePath(name: String): String =
        File(javaClass.getResource("/$name")!!.toURI()).absolutePath

    @Test
    fun `stdio connection lists and calls tools`() = runBlocking {
        val python = pythonCommand()
        assumeTrue("python3 is required for MCP integration tests", python != null)

        val stderrLines = mutableListOf<String>()
        val connection = SdkMcpConnection.connectStdio(
            serverId = "fake-stdio",
            serverLabel = "Fake Stdio",
            command = python!!,
            args = listOf(resourcePath("fake_mcp_stdio.py")),
            env = emptyMap(),
            workDirectory = null,
            onStderr = { stderrLines.add(it) },
        )
        try {
            val tools = connection.listTools()
            assertEquals(listOf("echo", "fail"), tools.map { it.name })
            assertEquals("Echo text", tools.first().description)
            assertTrue(tools.first().inputSchema.containsKey("properties"))

            val ok = connection.callTool("echo", buildJsonObject { put("text", "hello") })
            assertEquals("echo:hello", ok.text)
            assertEquals(false, ok.isError)

            val failed = connection.callTool("fail", buildJsonObject { })
            assertEquals("boom", failed.text)
            assertEquals(true, failed.isError)
        } finally {
            connection.closeSuspend()
        }
    }

    @Test
    fun `streamable http connection lists and calls tools`() = runBlocking {
        val python = pythonCommand()
        assumeTrue("python3 is required for MCP integration tests", python != null)

        val port = ServerSocket(0).use { it.localPort }
        val process = ProcessBuilder(python!!, resourcePath("fake_mcp_http.py"), port.toString())
            .redirectErrorStream(true)
            .start()
        try {
            waitForPort(port)
            val connection = SdkMcpConnection.connectHttp(
                serverId = "fake-http",
                serverLabel = "Fake HTTP",
                url = "http://127.0.0.1:$port/stream",
                headers = emptyMap(),
                connectTimeoutMs = 3_000,
                requestTimeoutMs = 10_000,
            )
            try {
                val tools = connection.listTools()
                assertEquals(listOf("ping_tool"), tools.map { it.name })
                val result = connection.callTool("ping_tool", buildJsonObject { put("value", "42") })
                assertEquals("pong:42", result.text)
            } finally {
                connection.closeSuspend()
            }
        } finally {
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun waitForPort(port: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val ok = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 150)
                    true
                }
            }.getOrDefault(false)
            if (ok) return
            Thread.sleep(100)
        }
        error("Fake MCP HTTP server did not start on port $port")
    }
}
