package ru.transitcard.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class SdkMcpConnection private constructor(
    val serverId: String,
    val serverLabel: String,
    private val client: Client,
    val serverInfoName: String,
    private val closeAction: suspend () -> Unit,
) {

    suspend fun listTools(): List<RawMcpTool> {
        val result = client.listTools()
        return result.tools.map { tool ->
            RawMcpTool(
                serverId = serverId,
                serverLabel = serverLabel,
                name = tool.name,
                description = tool.description.orEmpty(),
                inputSchema = tool.inputSchema.toJsonObject(),
                annotationsReadOnly = tool.annotations?.readOnlyHint == true,
            )
        }
    }

    suspend fun callTool(
        name: String,
        arguments: JsonObject,
        timeout: Duration = DEFAULT_TOOL_CALL_TIMEOUT,
    ): McpCallResult {
        val result = client.callTool(
            CallToolRequest(CallToolRequestParams(name = name, arguments = arguments)),
            RequestOptions(timeout = timeout),
        )
        val text = buildString {
            result.content.forEach { block ->
                val chunk = when (block) {
                    is TextContent -> block.text
                    is ImageContent -> "[image ${block.mimeType}]"
                    is AudioContent -> "[audio ${block.mimeType}]"
                    else -> block.toString().take(500)
                }
                if (chunk.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(chunk)
                }
            }
        }.ifBlank { result.structuredContent?.toString().orEmpty() }
        return McpCallResult(text = text, isError = result.isError == true)
    }

    suspend fun closeSuspend() {
        runCatching { client.close() }
        runCatching { closeAction() }
    }

    override fun toString(): String = "SdkMcpConnection(serverId=$serverId, server=$serverInfoName)"

    companion object {
        suspend fun connectStdio(
            serverId: String,
            serverLabel: String,
            command: String,
            args: List<String>,
            env: Map<String, String>,
            workDirectory: String?,
            onStderr: (String) -> Unit,
            onToolsChanged: (() -> Unit)? = null,
        ): SdkMcpConnection {
            val process = try {
                val builder = ProcessBuilder(listOf(command) + args)
                if (!workDirectory.isNullOrBlank()) {
                    builder.directory(File(workDirectory))
                }
                // Не наследуем весь process.env: только безопасный allowlist + env из конфига.
                val environment = builder.environment()
                environment.clear()
                environment.putAll(McpEnvironment.buildFromSystem(env))
                builder.start()
            } catch (e: Exception) {
                throw McpConnectionException("Не удалось запустить MCP-сервер '$serverId': ${e.message}", e)
            }

            val transport = StdioClientTransport(
                input = process.inputStream.asSource().buffered(),
                output = process.outputStream.asSink().buffered(),
                error = process.errorStream.asSource().buffered(),
                classifyStderr = { line ->
                    if (line.isNotBlank()) onStderr(line)
                    StdioClientTransport.StderrSeverity.INFO
                },
            )
            val client = Client(Implementation(name = "transitcard-ai", version = "0.1.0"))
            registerToolsListChanged(client, onToolsChanged)
            try {
                client.connect(transport)
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { process.destroyForcibly() }
                throw e
            } catch (e: Exception) {
                runCatching { process.destroyForcibly() }
                throw McpConnectionException("MCP-сервер '$serverId' не завершил handshake: ${e.message}", e)
            }

            return SdkMcpConnection(
                serverId = serverId,
                serverLabel = serverLabel,
                client = client,
                serverInfoName = client.serverVersion?.name.orEmpty(),
                closeAction = {
                    runCatching { transport.close() }
                    process.destroy()
                    if (process.isAlive) {
                        process.destroyForcibly()
                    }
                },
            )
        }

        /** Таймаут MCP-запроса инструмента по умолчанию (SDK по умолчанию даёт только 60 секунд). */
        val DEFAULT_TOOL_CALL_TIMEOUT: Duration = 10.minutes

        /** Таймаут HTTP-запроса к MCP-серверу: больше [DEFAULT_TOOL_CALL_TIMEOUT], чтобы не обрывать долгие вызовы. */
        const val DEFAULT_HTTP_REQUEST_TIMEOUT_MS: Long = 15 * 60_000L

        suspend fun connectHttp(
            serverId: String,
            serverLabel: String,
            url: String,
            headers: Map<String, String>,
            connectTimeoutMs: Long = 5_000,
            requestTimeoutMs: Long = DEFAULT_HTTP_REQUEST_TIMEOUT_MS,
            onToolsChanged: (() -> Unit)? = null,
        ): SdkMcpConnection {
            val httpClient = HttpClient(CIO) {
                install(SSE)
                install(HttpTimeout) {
                    connectTimeoutMillis = connectTimeoutMs
                    requestTimeoutMillis = requestTimeoutMs
                    socketTimeoutMillis = requestTimeoutMs
                }
            }
            val transport = StreamableHttpClientTransport(
                client = httpClient,
                url = url,
                requestBuilder = {
                    headers.forEach { (name, value) -> header(name, value) }
                },
            )
            val client = Client(Implementation(name = "transitcard-ai", version = "0.1.0"))
            registerToolsListChanged(client, onToolsChanged)
            try {
                client.connect(transport)
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { httpClient.close() }
                throw e
            } catch (e: Exception) {
                runCatching { httpClient.close() }
                throw McpConnectionException("MCP-сервер '$serverId' недоступен по $url: ${e.message}", e)
            }

            return SdkMcpConnection(
                serverId = serverId,
                serverLabel = serverLabel,
                client = client,
                serverInfoName = client.serverVersion?.name.orEmpty(),
                closeAction = {
                    runCatching { transport.close() }
                    runCatching { httpClient.close() }
                },
            )
        }

        /** Уведомление tools/list_changed: помечаем сервер, список обновится при следующем обращении. */
        private fun registerToolsListChanged(client: Client, onToolsChanged: (() -> Unit)?) {
            if (onToolsChanged == null) return
            runCatching {
                client.setNotificationHandler<ToolListChangedNotification>(Method.Defined.NotificationsToolsListChanged) {
                    onToolsChanged()
                    CompletableDeferred(Unit)
                }
            }
        }

        private fun ToolSchema.toJsonObject(): JsonObject = buildJsonObject {
            put("type", "object")
            properties?.let { put("properties", it) }
            required?.let { req ->
                put("required", buildJsonArray { req.forEach { add(JsonPrimitive(it)) } })
            }
            defs?.let { put("\$defs", it) }
            schema?.let { put("\$schema", it) }
        }
    }
}
