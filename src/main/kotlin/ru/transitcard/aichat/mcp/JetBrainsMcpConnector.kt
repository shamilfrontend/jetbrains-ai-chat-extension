package ru.transitcard.aichat.mcp

import com.intellij.openapi.application.ApplicationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.time.Duration

data class IdeMcpStatus(
    val connected: Boolean,
    val url: String? = null,
    val serverName: String? = null,
    val toolCount: Int = 0,
    val message: String = "",
)

class JetBrainsMcpConnector(
    private val projectBasePath: String? = null,
) {
    private var connection: SdkMcpConnection? = null
    private var cachedTools: List<RawMcpTool> = emptyList()
    private var currentStatus = IdeMcpStatus(
        connected = false,
        message = "Проверка подключения к MCP Server JetBrains...",
    )

    @Volatile
    private var lastUrl: String? = null

    val tools: List<RawMcpTool> get() = cachedTools
    val status: IdeMcpStatus get() = currentStatus

    suspend fun connect(overrideUrl: String): IdeMcpStatus {
        currentStatus = IdeMcpStatus(
            connected = false,
            message = "Подключение к MCP Server JetBrains...",
        )
        disconnectInternal()
        val explicit = overrideUrl.trim()
        val own = if (explicit.isEmpty()) platformOwnServerUrl() else null
        val candidates = if (explicit.isNotEmpty()) {
            listOf(normalizeEndpoint(explicit))
        } else {
            (listOfNotNull(own?.let(::normalizeEndpoint)) + discoverUrls()).distinct()
        }
        if (candidates.isEmpty()) {
            currentStatus = IdeMcpStatus(
                connected = false,
                message = "MCP Server JetBrains не подключён: сервер не найден. " +
                    "Откройте Settings | Tools | MCP Server и включите сервер.",
            )
            return currentStatus
        }

        var lastError: String? = null
        for (url in candidates) {
            var probe: SdkMcpConnection? = null
            try {
                var serverName = ""
                if (explicit.isEmpty()) {
                    probe = SdkMcpConnection.connectHttp(
                        serverId = "ide",
                        serverLabel = "JetBrains IDE",
                        url = url,
                        headers = emptyMap(),
                        connectTimeoutMs = 1_500,
                        requestTimeoutMs = 8_000,
                    )
                    serverName = probe.serverInfoName
                    if (!isJetBrainsServer(serverName)) {
                        probe.closeSuspend()
                        probe = null
                        continue
                    }
                    probe.closeSuspend()
                    probe = null
                }

                val established = SdkMcpConnection.connectHttp(
                    serverId = "ide",
                    serverLabel = "JetBrains IDE",
                    url = url,
                    headers = emptyMap(),
                    connectTimeoutMs = 2_000,
                    requestTimeoutMs = SdkMcpConnection.DEFAULT_HTTP_REQUEST_TIMEOUT_MS,
                )
                val tools = established.listTools()
                if (explicit.isEmpty() && !projectBasePath.isNullOrBlank() && !belongsToProject(established, tools)) {
                    established.closeSuspend()
                    lastError = "сервер отвечает, но проект не найден"
                    continue
                }
                connection = established
                cachedTools = tools
                if (explicit.isEmpty()) lastUrl = url
                currentStatus = IdeMcpStatus(
                    connected = true,
                    url = url,
                    serverName = established.serverInfoName.ifBlank {
                        serverName.ifBlank { "JetBrains IDE MCP" }
                    },
                    toolCount = tools.size,
                    message = "MCP Server JetBrains подключён (${tools.size} инструментов)",
                )
                return currentStatus
            } catch (e: CancellationException) {
                runCatching { probe?.closeSuspend() }
                throw e
            } catch (e: Exception) {
                lastError = e.message
                runCatching { probe?.closeSuspend() }
            }
        }

        currentStatus = IdeMcpStatus(
            connected = false,
            message = buildString {
                append("MCP Server JetBrains не подключён: сервер ")
                append(if (lastError.isNullOrBlank()) "не найден." else "недоступен.")
                if (!lastError.isNullOrBlank()) append(" Последняя ошибка: $lastError.")
                append(" Откройте Settings | Tools | MCP Server и включите сервер.")
            },
        )
        return currentStatus
    }

    suspend fun callTool(
        name: String,
        arguments: kotlinx.serialization.json.JsonObject,
        timeout: Duration = SdkMcpConnection.DEFAULT_TOOL_CALL_TIMEOUT,
    ): McpCallResult {
        val active = connection ?: throw McpConnectionException("MCP Server JetBrains не подключён")
        return active.callTool(name, arguments, timeout)
    }

    suspend fun refreshTools(): List<RawMcpTool> {
        val active = connection ?: return cachedTools
        return runCatching { active.listTools() }
            .onSuccess {
                cachedTools = it
                currentStatus = currentStatus.copy(toolCount = it.size)
            }
            .getOrDefault(cachedTools)
    }

    suspend fun disconnect() {
        disconnectInternal()
        currentStatus = IdeMcpStatus(
            connected = false,
            message = "MCP Server JetBrains не подключён: инструменты IDE недоступны. " +
                "Откройте Settings | Tools | MCP Server и включите сервер.",
        )
    }

    /**
     * URL MCP-сервера текущей IDE из плагина `com.intellij.mcpServer` (optional-зависимость).
     * Вызывается через рефлексию, чтобы плагин собирался и работал без этого плагина;
     * если API недоступно, подключение идёт через скан портов.
     */
    private fun platformOwnServerUrl(): String? = runCatching {
        val app = ApplicationManager.getApplication() ?: return@runCatching null
        val providerClass = Class.forName(
            "com.intellij.mcpserver.impl.util.network.McpServerConnectionAddressProvider",
        )
        val provider = app.getService(providerClass) ?: return@runCatching null
        val url = providerClass.getMethod("getServerStreamUrl").invoke(provider) as? String
        url?.trim()?.takeIf { it.isNotEmpty() && !it.contains("Cannot find") }
    }.getOrNull()

    /**
     * Fallback-скан по портам может найти чужую открытую IDE. Проверяем, что сервер
     * видит текущий проект: read-only вызов с projectPath должен пройти без ошибки.
     */
    private suspend fun belongsToProject(
        connection: SdkMcpConnection,
        tools: List<RawMcpTool>,
    ): Boolean {
        val base = projectBasePath ?: return true
        if (tools.none { it.name == "get_all_open_file_paths" }) return true
        val result = runCatching {
            connection.callTool(
                "get_all_open_file_paths",
                buildJsonObject { put("projectPath", base) },
            )
        }.getOrNull() ?: return true
        return !result.isError
    }

    private suspend fun disconnectInternal() {
        runCatching { connection?.closeSuspend() }
        connection = null
        cachedTools = emptyList()
    }

    private suspend fun discoverUrls(): List<String> = coroutineScope {
        val ports = LinkedHashSet<Int>()
        lastUrl?.let { url ->
            url.substringAfter("://", "").substringBefore("/").substringAfterLast(":")
                .toIntOrNull()?.let { ports.add(it) }
        }
        ports.add(64542)
        for (port in 64342..64642) ports.add(port)
        val discovered = mutableListOf<String>()
        ports.chunked(DISCOVERY_BATCH).forEach { batch ->
            val batchUrls = batch.map { port ->
                async(Dispatchers.IO) {
                    if (isPortOpen(port)) "http://127.0.0.1:$port/stream" else null
                }
            }.awaitAll().filterNotNull()
            discovered.addAll(batchUrls)
        }
        val cached = lastUrl?.takeIf { it in discovered }
        if (cached != null) listOf(cached) + discovered.filter { it != cached } else discovered
    }

    private fun isPortOpen(port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 80)
            true
        }
    }.getOrDefault(false)

    private fun normalizeEndpoint(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        val withoutScheme = trimmed.substringAfter("://", "")
        val hasPath = withoutScheme.contains('/')
        return if (hasPath) trimmed else "$trimmed/stream"
    }

    private fun isJetBrainsServer(name: String): Boolean {
        val lower = name.lowercase()
        return listOf(
            "jetbrains", "intellij", "webstorm", "phpstorm", "pycharm", "goland",
            "rubymine", "clion", "rider", "datagrip", "rustrover", "fleet", "mcp server",
        ).any { lower.contains(it) }
    }

    private companion object {
        const val DISCOVERY_BATCH = 32
    }
}
