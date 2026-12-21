package ru.transitcard.aichat.mcp

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import ru.transitcard.aichat.settings.SecretStore

data class HubStatus(
    val ide: IdeMcpStatus,
    val servers: List<ExternalServerStatus>,
)

class McpHub(
    private val projectBasePath: String?,
    projectMcpConfigPath: String,
    jiraTokenProvider: () -> String = { SecretStore.load().jiraToken },
    confluenceTokenProvider: () -> String = { SecretStore.load().confluenceToken },
    loadProjectMcpConfigs: Boolean = false,
) {
    val ideConnector = JetBrainsMcpConnector(projectBasePath)
    val externalManager = ExternalMcpManager(
        projectBasePath = projectBasePath,
        projectConfigPath = projectMcpConfigPath,
        jiraTokenProvider = jiraTokenProvider,
        confluenceTokenProvider = confluenceTokenProvider,
        loadProjectMcpConfigs = loadProjectMcpConfigs,
    )

    private val hubMutex = Mutex()

    @Volatile
    var registry: ToolRegistry = ToolRegistry.empty()
        private set

    suspend fun ensureReady(
        mcpServerUrl: String,
        forceReconnect: Boolean = false,
        onIdeStatus: ((HubStatus) -> Unit)? = null,
    ): HubStatus =
        hubMutex.withLock {
            if (forceReconnect) {
                ideConnector.disconnect()
                ideConnector.connect(mcpServerUrl)
                onIdeStatus?.invoke(status())
                externalManager.initialize()
            } else {
                if (ideConnector.status.connected) {
                    ideConnector.refreshTools()
                } else {
                    ideConnector.connect(mcpServerUrl)
                }
                onIdeStatus?.invoke(status())
                externalManager.ensureInitialized()
            }
            registry = ToolRegistry(ideConnector.tools, externalManager.tools())
            status()
        }

    fun status(): HubStatus = HubStatus(
        ide = ideConnector.status,
        servers = externalManager.statuses(),
    )

    suspend fun callTool(
        tool: McpTool,
        arguments: JsonObject,
        timeout: kotlin.time.Duration = SdkMcpConnection.DEFAULT_TOOL_CALL_TIMEOUT,
    ): McpCallResult {
        return if (tool.serverId == "ide") {
            ideConnector.callTool(tool.name, arguments, timeout)
        } else {
            externalManager.callTool(tool.serverId, tool.name, arguments, timeout)
        }
    }

    suspend fun close() {
        hubMutex.withLock {
            runCatching { ideConnector.disconnect() }
            runCatching { externalManager.closeConnections() }
        }
    }
}
