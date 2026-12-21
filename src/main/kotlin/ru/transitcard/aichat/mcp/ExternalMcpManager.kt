package ru.transitcard.aichat.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import ru.transitcard.aichat.PluginPaths
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

data class ExternalServerConfig(
    val name: String,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val cwd: String? = null,
)

data class ExternalServerStatus(
    val name: String,
    val connected: Boolean,
    val toolCount: Int,
    val error: String? = null,
    val logs: List<String> = emptyList(),
)

class ExternalMcpManager(
    private val projectBasePath: String?,
    private val projectConfigPath: String,
    private val jiraTokenProvider: () -> String = { "" },
    private val confluenceTokenProvider: () -> String = { "" },
    private val loadProjectMcpConfigs: Boolean = false,
    private val envProvider: () -> Map<String, String> = { System.getenv() },
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val connections = linkedMapOf<String, SdkMcpConnection>()
    private val toolsByServer = linkedMapOf<String, List<RawMcpTool>>()
    private val errors = linkedMapOf<String, String>()
    private val logs = linkedMapOf<String, MutableList<String>>()
    private val dirtyServers = linkedSetOf<String>()
    private val lock = Any()
    private val initMutex = Mutex()
    private var initialized = false
    private var configFingerprint: String = ""

    suspend fun ensureInitialized() {
        val currentFingerprint = fingerprint(candidateFiles())
        val needInit = synchronized(lock) { !initialized || configFingerprint != currentFingerprint }
        if (needInit) {
            initMutex.withLock {
                val changed = synchronized(lock) { !initialized || configFingerprint != currentFingerprint }
                if (changed) {
                    initializeInternal()
                }
            }
            return
        }
        refreshDirtyServers()
    }

    suspend fun initialize() {
        initMutex.withLock { initializeInternal() }
    }

    private suspend fun refreshDirtyServers() {
        val dirty = synchronized(lock) { dirtyServers.toList() }
        if (dirty.isEmpty()) return
        initMutex.withLock {
            val pending = synchronized(lock) { dirtyServers.toList() }
            if (pending.isEmpty()) return@withLock
            pending.forEach { serverId ->
                val connection = synchronized(lock) { connections[serverId] } ?: return@forEach
                runCatching { connection.listTools() }.onSuccess { tools ->
                    synchronized(lock) {
                        toolsByServer[serverId] = tools
                        dirtyServers.remove(serverId)
                    }
                }
            }
        }
    }

    private suspend fun initializeInternal() {
        closeConnections()
        val files = candidateFiles()
        val configs = loadConfigs(files)
        val missingAtlassianTokens = configs.none { it.name == DefaultMcpServers.ATLASSIAN_SERVER_ID } &&
            jiraTokenProvider().isBlank() &&
            confluenceTokenProvider().isBlank()
        if (missingAtlassianTokens) {
            synchronized(lock) {
                errors[DefaultMcpServers.ATLASSIAN_SERVER_ID] = DefaultMcpServers.MISSING_TOKENS_MESSAGE
            }
        }
        if (configs.isNotEmpty()) {
            supervisorScope {
                configs.map { config ->
                    async {
                        try {
                            withTimeoutOrNull(20_000) {
                                connect(config)
                            } ?: throw McpConnectionException("Таймаут подключения MCP-сервера '${config.name}'")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            synchronized(lock) {
                                errors[config.name] = e.message ?: "Ошибка подключения"
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        synchronized(lock) {
            initialized = true
            configFingerprint = fingerprint(files)
            dirtyServers.clear()
        }
    }

    private suspend fun connect(config: ExternalServerConfig) {
        val connection = when {
            !config.url.isNullOrBlank() -> SdkMcpConnection.connectHttp(
                serverId = config.name,
                serverLabel = config.name,
                url = config.url.trim(),
                headers = config.headers,
                onToolsChanged = { markToolsDirty(config.name) },
            )
            !config.command.isNullOrBlank() -> SdkMcpConnection.connectStdio(
                serverId = config.name,
                serverLabel = config.name,
                command = config.command.trim(),
                args = config.args,
                env = config.env,
                workDirectory = resolveWorkDirectory(config.cwd),
                onStderr = { line -> addLog(config.name, line) },
                onToolsChanged = { markToolsDirty(config.name) },
            )
            else -> throw McpConnectionException("У MCP-сервера '${config.name}' не задан ни command, ни url")
        }
        val tools = connection.listTools()
        synchronized(lock) {
            connections[config.name] = connection
            toolsByServer[config.name] = tools
            errors.remove(config.name)
            dirtyServers.remove(config.name)
        }
    }

    private fun resolveWorkDirectory(cwd: String?): String? {
        val trimmed = cwd?.trim().orEmpty()
        if (trimmed.isEmpty()) return projectBasePath
        val cwdFile = File(trimmed)
        return if (cwdFile.isAbsolute || projectBasePath.isNullOrBlank()) {
            trimmed
        } else {
            File(projectBasePath, trimmed).path
        }
    }

    private fun markToolsDirty(serverId: String) {
        synchronized(lock) { dirtyServers.add(serverId) }
    }

    fun tools(): List<RawMcpTool> = synchronized(lock) {
        toolsByServer.values.flatten()
    }

    fun statuses(): List<ExternalServerStatus> = synchronized(lock) {
        val names = LinkedHashSet<String>()
        names.add(DefaultMcpServers.ATLASSIAN_SERVER_ID)
        names.addAll(connections.keys)
        names.addAll(errors.keys)
        names.addAll(logs.keys)
        names.map { name ->
            ExternalServerStatus(
                name = name,
                connected = connections.containsKey(name),
                toolCount = toolsByServer[name]?.size ?: 0,
                error = errors[name],
                logs = logs[name]?.takeLast(100)?.toList().orEmpty(),
            )
        }
    }

    suspend fun callTool(
        serverId: String,
        rawName: String,
        arguments: JsonObject,
        timeout: kotlin.time.Duration = SdkMcpConnection.DEFAULT_TOOL_CALL_TIMEOUT,
    ): McpCallResult {
        val connection = synchronized(lock) { connections[serverId] }
            ?: throw McpConnectionException("MCP-сервер '$serverId' не подключён")
        return connection.callTool(rawName, arguments, timeout)
    }

    suspend fun closeConnections() {
        val toClose = synchronized(lock) {
            initialized = false
            val values = connections.values.toList()
            connections.clear()
            toolsByServer.clear()
            errors.clear()
            dirtyServers.clear()
            values
        }
        toClose.forEach { runCatching { it.closeSuspend() } }
    }

    fun logsFor(serverId: String): List<String> = synchronized(lock) {
        logs[serverId]?.takeLast(200)?.toList().orEmpty()
    }

    private fun addLog(serverId: String, line: String) {
        synchronized(lock) {
            val list = logs.getOrPut(serverId) { mutableListOf() }
            list.add(line)
            if (list.size > MAX_LOG_LINES) {
                list.subList(0, list.size - MAX_LOG_LINES).clear()
            }
        }
    }

    /** Файлы конфигурации в порядке приоритета (позже перекрывают раньше). */
    private fun candidateFiles(): List<File> {
        val files = mutableListOf<File>()
        File(System.getProperty("user.home"), PluginPaths.GLOBAL_MCP_CONFIG).let { if (it.isFile) files.add(it) }
        if (!projectBasePath.isNullOrBlank()) {
            if (projectConfigPath.isNotBlank()) {
                val configured = File(projectConfigPath)
                val projectFile = if (configured.isAbsolute) configured else File(projectBasePath, projectConfigPath)
                if (projectFile.isFile) files.add(projectFile)
            }
            if (loadProjectMcpConfigs) {
                File(projectBasePath, ".vscode/mcp.json").let { if (it.isFile) files.add(it) }
                File(projectBasePath, ".cursor/mcp.json").let { if (it.isFile) files.add(it) }
            }
        }
        return files
    }

    private fun fingerprint(files: List<File>): String =
        files.joinToString("|") { file -> "${file.absolutePath}:${file.lastModified()}:${file.length()}" }

    internal fun loadConfigs(): List<ExternalServerConfig> = loadConfigs(candidateFiles())

    private fun loadConfigs(files: List<File>): List<ExternalServerConfig> {
        val merged = linkedMapOf<String, ExternalServerConfig>()
        DefaultMcpServers.atlassian(
            jiraToken = jiraTokenProvider(),
            confluenceToken = confluenceTokenProvider(),
        )?.let { merged[it.name] = it }

        files.forEach { file ->
            runCatching { parseConfigFile(file) }
                .onSuccess { list -> list.forEach { merged[it.name] = it } }
        }
        return merged.values.toList()
    }

    private fun parseConfigFile(file: File): List<ExternalServerConfig> {
        val raw = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        return parseConfigContent(raw)
    }

    internal fun parseConfigContent(raw: String): List<ExternalServerConfig> {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
        val serversObject = (root["mcpServers"] as? JsonObject)
            ?: (root["servers"] as? JsonObject)
            ?: root
        val result = mutableListOf<ExternalServerConfig>()
        serversObject.forEach { (name, element) ->
            val obj = element as? JsonObject ?: return@forEach
            val command = obj["command"]?.stringValue()?.trim()?.ifBlank { null }
            val url = obj["url"]?.stringValue()?.trim()?.ifBlank { null }
            val args = (obj["args"] as? JsonArray)?.mapNotNull { it.stringValue() }.orEmpty()
            val env = (obj["env"] as? JsonObject)?.mapNotNull { (k, v) ->
                v.stringValue()?.let { k to substituteEnv(it) }
            }?.toMap().orEmpty()
            val headers = (obj["headers"] as? JsonObject)?.mapNotNull { (k, v) ->
                v.stringValue()?.let { k to substituteEnv(it) }
            }?.toMap().orEmpty()
            val cwd = obj["cwd"]?.stringValue()?.trim()?.ifBlank { null }
            if (command.isNullOrBlank() && url.isNullOrBlank()) return@forEach
            result.add(
                ExternalServerConfig(
                    name = name,
                    command = command,
                    args = args,
                    env = env,
                    url = url,
                    headers = headers,
                    cwd = cwd,
                ),
            )
        }
        return result
    }

    /** Подстановка ${env:NAME} из окружения IDE; неизвестная переменная превращается в пустую строку. */
    private fun substituteEnv(value: String): String {
        if (!value.contains("\${env:")) return value
        val env = envProvider()
        return envVarRegex.replace(value) { match ->
            env[match.groupValues[1]].orEmpty()
        }
    }

    private fun kotlinx.serialization.json.JsonElement.stringValue(): String? =
        (this as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val MAX_LOG_LINES = 500
        private val envVarRegex = Regex("""\$\{env:([A-Za-z_][A-Za-z0-9_]*)}""")

        fun mergeConfigs(
            defaults: List<ExternalServerConfig>,
            vararg fileConfigs: List<ExternalServerConfig>,
        ): List<ExternalServerConfig> {
            val merged = linkedMapOf<String, ExternalServerConfig>()
            defaults.forEach { merged[it.name] = it }
            fileConfigs.forEach { list -> list.forEach { merged[it.name] = it } }
            return merged.values.toList()
        }
    }
}
