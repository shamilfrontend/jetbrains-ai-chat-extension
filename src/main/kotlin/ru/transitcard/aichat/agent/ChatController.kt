package ru.transitcard.aichat.agent

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import ru.transitcard.aichat.PluginPaths
import com.intellij.openapi.application.TransactionGuard
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ru.transitcard.aichat.llm.ChatCompletionRequest
import ru.transitcard.aichat.llm.ChatResult
import ru.transitcard.aichat.llm.ChatStreamListener
import ru.transitcard.aichat.llm.GatewayErrorMessages
import ru.transitcard.aichat.llm.GatewayException
import ru.transitcard.aichat.llm.GatewayFunctionCall
import ru.transitcard.aichat.llm.GatewayMessage
import ru.transitcard.aichat.llm.GatewayToolCall
import ru.transitcard.aichat.llm.ModelCapabilities
import ru.transitcard.aichat.llm.ModelReasoning
import ru.transitcard.aichat.llm.ModelReasoningCapabilities
import ru.transitcard.aichat.llm.OpenAiFunctionDef
import ru.transitcard.aichat.llm.OpenAiGatewayClient
import ru.transitcard.aichat.llm.OpenAiToolDef
import ru.transitcard.aichat.llm.ProviderRegistry
import ru.transitcard.aichat.llm.StreamOptions
import ru.transitcard.aichat.mcp.ApprovalPolicy
import ru.transitcard.aichat.mcp.ChatMode
import ru.transitcard.aichat.mcp.HubStatus
import ru.transitcard.aichat.mcp.IdeMcpStatus
import ru.transitcard.aichat.mcp.LongRunningCommand
import ru.transitcard.aichat.mcp.McpCallResult
import ru.transitcard.aichat.mcp.McpHub
import ru.transitcard.aichat.mcp.McpTool
import ru.transitcard.aichat.mcp.PermissionEffect
import ru.transitcard.aichat.mcp.PermissionPolicy
import ru.transitcard.aichat.mcp.SdkMcpConnection
import ru.transitcard.aichat.settings.ModelContextWindows
import ru.transitcard.aichat.settings.ModelDisabledModels
import ru.transitcard.aichat.settings.ModelKeys
import ru.transitcard.aichat.settings.ModelOverride
import ru.transitcard.aichat.settings.ModelOverrides
import ru.transitcard.aichat.settings.ModelReasoningEfforts
import ru.transitcard.aichat.settings.ProviderConfig
import ru.transitcard.aichat.settings.ProviderConfigStore
import ru.transitcard.aichat.settings.ProviderRuntime
import ru.transitcard.aichat.settings.SecretStore
import ru.transitcard.aichat.settings.SettingsState
import ru.transitcard.aichat.settings.TransitCardSettingsListener
import ru.transitcard.aichat.ui.ApprovalDiffPresenter
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ChatController(
    private val project: Project,
    private val ui: UiBridge,
) : Disposable, AgentLoopHost {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val logger = Logger.getInstance(ChatController::class.java)
    /** Дочерний scope платформенного scope проекта: отменяется при закрытии проекта и при dispose панели. */
    private val scope = CoroutineScope(PluginProjectScope.get(project).coroutineContext + SupervisorJob())
    private val lock = Any()
    private val projectStorageId: String = ProjectStorage.storageId(project)
    private val sessionStore = SessionStore(projectStorageId)
    private val contextCollector = ContextCollector(project)
    private val settings: SettingsState get() = SettingsState.getInstance()
    private val mentionService = FileMentionService(project.basePath, project)
    private val calibrators = ConcurrentHashMap<String, TokenCalibrator>()

    private fun calibratorFor(model: String): TokenCalibrator =
        calibrators.computeIfAbsent(model.trim().ifBlank { "*" }) { TokenCalibrator() }

    @Volatile
    private var compactionFailedAt: Long = 0L

    private val checkpointStore: CheckpointStore by lazy {
        val key = sha1(projectStorageId).take(24)
        val root = File(PathManager.getSystemPath(), "${PluginPaths.CHECKPOINTS_DIR}/$key")
        CheckpointStore(
            rootDir = root,
            projectBasePath = project.basePath,
            beforeDiskRead = { DocumentSync.saveAll() },
            restoreWriter = CheckpointStore.RestoreWriter { relativePath, content ->
                writeProjectFileThroughVfs(relativePath, content)
            },
        )
    }

    /** Откат чекпоинта через VFS в WriteCommandAction с синхронным обновлением открытых документов. */
    private fun writeProjectFileThroughVfs(relativePath: String, content: ByteArray?): Boolean {
        val base = project.basePath ?: return false
        val app = ApplicationManager.getApplication() ?: return false
        var ok = false
        val action = Runnable {
            runCatching {
                val reloaded = mutableListOf<VirtualFile>()
                WriteCommandAction.runWriteCommandAction(
                    project,
                    "AI Chat: откат изменений",
                    null,
                    {
                        val fs = LocalFileSystem.getInstance()
                        val target = File(base, relativePath)
                        if (content == null) {
                            val vf = fs.findFileByIoFile(target)
                            if (vf != null && vf.isValid) {
                                vf.delete(project)
                            } else {
                                target.deleteRecursively()
                            }
                        } else {
                            val parentDir = target.parentFile ?: File(base)
                            val parentVf = VfsUtil.createDirectoryIfMissing(parentDir.path)
                            if (parentVf != null) {
                                val child = parentVf.findChild(target.name)
                                    ?: parentVf.createChildData(project, target.name)
                                child.setBinaryContent(content)
                                reloaded.add(child)
                            }
                        }
                    },
                )
                reloaded.forEach { vf ->
                    runCatching { FileDocumentManager.getInstance().reloadFiles(vf) }
                }
                ok = true
            }
        }
        if (app.isDispatchThread) {
            action.run()
        } else {
            runCatching { app.invokeAndWait(action) }
        }
        return ok
    }

    private val memoryRepository: MemoryRepository by lazy { MemoryRepository(projectStorageId) }

    private var hubConfigPath: String = settings.state.projectMcpConfigPath
    private var hubLoadProjectConfigs: Boolean = settings.state.loadProjectMcpConfigs
    private var hub: McpHub = McpHub(project.basePath, hubConfigPath, loadProjectMcpConfigs = hubLoadProjectConfigs)

    @Volatile
    private var lastMcpSettings: McpSettingsSnapshot? = null

    private var session: ChatSession = initialSession()
    private var pendingAttachments: List<ChatAttachment> = emptyList()

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var deferredMcpRefresh: Boolean = false

    @Volatile
    private var stopRequested: Boolean = false

    @Volatile
    private var lastPauseReason: String? = null

    @Volatile
    private var activeRunModel: String? = null

    @Volatile
    private var activeRunProvider: String? = null

    @Volatile
    private var autoResolvePending: Boolean = false

    @Volatile
    private var autoResolvedModel: String? = null

    /** Модели, которые уже не отвечают в текущем прогоне (для роутинга на другую модель). */
    private val failedRunModels = ConcurrentHashMap.newKeySet<String>()

    /** Модель, которая оказалась недоступна перед следующим onAssistantStarted (для заметки в ленте). */
    @Volatile
    private var pendingFallbackFrom: String? = null

    @Volatile
    private var activeToolGroups: Set<String>? = null

    /** В этом прогоне уже был недоверенный текст (MCP, терминал, файл вне workspace). */
    @Volatile
    private var untrustedContentInTurn: Boolean = false

    /** Скрытые подсказки на следующий запрос: в ленту и историю не попадают. */
    @Volatile
    private var ephemeralNudges: List<String> = emptyList()

    /** Следующий прогон стартует с недоверенным текстом в user-сообщении (например /issue из Jira). */
    @Volatile
    private var pendingUntrustedPrompt: Boolean = false

    /** Следующий прогон получает все доступные группы инструментов (нужно для /issue). */
    @Volatile
    private var forceAllToolGroupsForRun: Boolean = false

    private val pendingApprovals = ConcurrentHashMap<String, CompletableDeferred<ApprovalDecision>>()
    private val pendingApprovalSpecs = ConcurrentHashMap<String, Pair<McpTool, JsonObject>>()
    private val alwaysAllowed = ConcurrentHashMap.newKeySet<String>()
    private val streaming = ConcurrentHashMap<String, StreamingBuffer>()
    private val deltaLock = Any()
    private val pendingDeltaBatches = LinkedHashMap<String, DeltaBatch>()
    private var deltaFlushScheduled = false
    private var deltaFlushGeneration = 0L
    /** Модели, полученные от GET /v1/models по провайдерам. */
    private val cachedModels = ConcurrentHashMap<String, List<String>>()
    /** Контекстные окна из ответа провайдера, ключ - `provider/model`. */
    private val detectedContextWindows = ConcurrentHashMap<String, Int>()

    @Volatile
    private var cachedClient: Pair<String, OpenAiGatewayClient>? = null

    private fun apiKeys(): Map<String, String> =
        runCatching { SecretStore.load().apiKeys }.getOrDefault(emptyMap())

    private fun providerConfigs(): Map<String, ProviderConfig> {
        val keys = apiKeys()
        return ProviderRuntime.effectiveConfigs(ProviderConfigStore.parse(settings.state.providerConfigs), keys)
    }

    private fun configFor(providerId: String): ProviderConfig? = providerConfigs()[providerId]

    private fun readyProviderIds(): List<String> {
        val keys = apiKeys()
        return ProviderRuntime.readyProviders(providerConfigs(), keys)
    }

    private fun isConfigured(): Boolean = readyProviderIds().isNotEmpty()

    private fun defaultModelFor(providerId: String): String =
        configFor(providerId)?.defaultModel.orEmpty().trim()

    private fun providerForSession(s: ChatSession): String {
        val ready = readyProviderIds()
        val candidate = s.provider.trim()
        if (candidate in ready) return candidate
        val active = settings.state.activeProvider.trim()
        if (active in ready) return active
        return ready.firstOrNull() ?: candidate.ifBlank { active.ifBlank { ProviderRegistry.DEFAULT_PROVIDER_ID } }
    }

    private fun currentProviderId(): String = activeRunProvider ?: providerForSession(snapshot())

    private fun disabledModelIds(): Set<String> = ModelDisabledModels.parse(settings.state.disabledModels)

    /** Все модели провайдера: дефолтные из реестра плюс полученные от GET /v1/models. */
    private fun availableModelsFor(providerId: String): List<String> {
        val merged = LinkedHashSet<String>()
        ProviderRegistry.defaultModelsOf(providerId)
            .filter { ModelCapabilities.isChatModel(it) }
            .forEach { merged.add(it) }
        cachedModels[providerId].orEmpty()
            .filter { ModelCapabilities.isChatModel(it) }
            .forEach { merged.add(it) }
        return merged.toList()
    }

    private fun enabledModels(providerId: String = currentProviderId()): List<String> {
        if (providerId.isBlank() || providerId !in readyProviderIds()) return emptyList()
        val all = availableModelsFor(providerId)
        val disabled = disabledModelIds()
            .filter { ModelKeys.providerIdOf(it) == providerId }
            .mapTo(HashSet()) { ModelKeys.modelOf(it) }
        return ModelDisabledModels.enabled(all, disabled)
    }

    private fun modelOverrideFor(model: String, providerId: String = currentProviderId()): ModelOverride? =
        ModelOverrides.get(settings.state.modelOverrides, ModelKeys.composite(providerId, model))

    private fun visionFor(model: String, providerId: String = currentProviderId()): Boolean =
        ModelOverrides.effectiveVision(modelOverrideFor(model, providerId), ModelCapabilities.supportsVision(model))

    private fun reasoningCapabilitiesFor(
        model: String,
        providerId: String = currentProviderId(),
    ): ModelReasoningCapabilities? =
        ModelOverrides.effectiveReasoningCapabilities(
            modelOverrideFor(model, providerId),
            ModelReasoning.capabilitiesFor(model),
        )

    private fun effectiveMaxOutputTokens(model: String, providerId: String = currentProviderId()): Int =
        modelOverrideFor(model, providerId)?.reservedOutputTokenSpace ?: settings.state.maxOutputTokens

    private fun fallbackModel(
        enabled: List<String> = enabledModels(),
        providerId: String = currentProviderId(),
    ): String {
        if (enabled.isEmpty()) return ""
        val enabledSet = enabled.toSet()
        val defaultModel = defaultModelFor(providerId)
        if (defaultModel.isNotBlank() && (defaultModel == AUTO_MODEL || defaultModel in enabledSet)) {
            return defaultModel
        }
        return enabled.first()
    }

    private fun normalizeSessionModel(): Boolean {
        val ready = readyProviderIds()
        if (ready.isEmpty()) return false
        var updated = false
        synchronized(lock) {
            val currentProvider = session.provider.trim()
            val targetProvider = when {
                currentProvider in ready -> currentProvider
                else -> settings.state.activeProvider.takeIf { it in ready } ?: ready.first()
            }
            val enabled = enabledModels(targetProvider)
            val enabledSet = enabled.toSet()
            val currentModel = session.model.trim()
            val sameProvider = currentProvider == targetProvider || currentProvider.isBlank()
            val preferred = currentModel.takeIf {
                sameProvider && it.isNotBlank() && (it == AUTO_MODEL || it in enabledSet)
            }
            val defaultModel = defaultModelFor(targetProvider)
            val targetModel = preferred
                ?: defaultModel.takeIf { it.isNotBlank() && (it == AUTO_MODEL || it in enabledSet) }
                ?: fallbackModel(enabled, targetProvider).ifBlank { currentModel }
            if (session.provider != targetProvider || session.model != targetModel) {
                session = session.copy(
                    provider = targetProvider,
                    model = targetModel,
                    updatedAt = System.currentTimeMillis(),
                )
                updated = true
            }
        }
        return updated
    }

    private fun autoPool(providerId: String = currentProviderId()): List<AutoPoolEntry> = AutoModelRouter.enrich(
        models = enabledModels(providerId),
        windowOf = { windowFor(it, providerId) },
        visionOf = { visionFor(it, providerId) },
        reasoningOf = { reasoningCapabilitiesFor(it, providerId) },
    )

    init {
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(
                TransitCardSettingsListener.TOPIC,
                object : TransitCardSettingsListener {
                    override fun settingsChanged() = onSettingsChanged()
                    override fun mcpRefreshRequested() = refreshMcp()
                },
            )
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(
                LafManagerListener.TOPIC,
                object : LafManagerListener {
                    override fun lookAndFeelChanged(source: LafManager) {
                        ApplicationManager.getApplication().invokeLater {
                            emit("theme", ui.theme())
                        }
                    }
                },
            )
    }

    private fun initialSession(): ChatSession {
        val restored = sessionStore.getLastSessionId()?.let { sessionStore.load(it) }
            ?: sessionStore.latest()
        if (restored != null) return restored
        val providerId = settings.state.activeProvider.takeIf { ProviderRegistry.isKnown(it) }
            ?: ProviderRegistry.DEFAULT_PROVIDER_ID
        return ChatSession(
            id = UUID.randomUUID().toString(),
            mode = ChatMode.AGENT.id,
            provider = providerId,
            model = defaultModelFor(providerId),
        )
    }

    private fun snapshot(): ChatSession = synchronized(lock) { session }

    fun onReady() {
        val theme = ui.theme()
        val current = snapshot()
        scope.launch {
            val configured = isConfigured()
            if (lastMcpSettings == null) {
                lastMcpSettings = currentMcpSettings()
            }
            emit(
                "init",
                buildJsonObject {
                    put("configured", configured)
                    put("projectKey", projectStorageId)
                    put("projectName", project.name)
                    put("session", sessionJson(current))
                    put("sessions", sessionsArray())
                    put("folders", foldersArray())
                    put("restorable", restorableJson())
                    put("changes", changesJson(current))
                    put("attachments", attachmentsArray(pendingAttachments))
                    put("models", modelsArray())
                    put("selectedModel", selectedModelFor(current))
                    put("selectedProvider", providerForSession(current))
                    put("theme", theme)
                    put("mcp", mcpStatusJson(hub.status()))
                    put("commands", commandsArray())
                    settingsJson().forEach { (key, value) -> put(key, value) }
                },
            )
            emit("running", buildJsonObject { put("running", false) })
            refreshModelsInternal(silent = true)
            refreshMcpInternal(force = false, reportErrors = false)
        }
    }

    fun onSettingsChanged() {
        scope.launch {
            val configured = isConfigured()
            emit("configured", buildJsonObject { put("configured", configured) })
            emitSettings()

            val modelUpdated = normalizeSessionModel()
            if (modelUpdated) {
                emitSession(snapshot())
            }

            if (configured) {
                refreshModelsInternal(silent = false)
            } else {
                cachedModels.clear()
                detectedContextWindows.clear()
                emitModels()
            }

            val currentMcp = currentMcpSettings()
            val previousMcp = lastMcpSettings
            lastMcpSettings = currentMcp
            if (previousMcp == null || currentMcp != previousMcp) {
                alwaysAllowed.clear()
                refreshMcpInternal(force = true, reportErrors = false)
            }
        }
    }

    private fun currentMcpSettings(): McpSettingsSnapshot {
        val secrets = SecretStore.load()
        return McpSettingsSnapshot(
            mcpServerUrl = settings.state.mcpServerUrl,
            projectMcpConfigPath = settings.state.projectMcpConfigPath,
            jiraToken = secrets.jiraToken,
            confluenceToken = secrets.confluenceToken,
            loadProjectMcpConfigs = settings.state.loadProjectMcpConfigs,
        )
    }

    fun refreshMcp() {
        scope.launch {
            refreshMcpInternal(force = true, reportErrors = true)
        }
    }

    // region Send / queue / runs

    fun send(text: String, modeId: String?, model: String?, provider: String? = null) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val attachments = synchronized(lock) {
            val captured = pendingAttachments
            pendingAttachments = emptyList()
            captured
        }
        if (attachments.isNotEmpty()) emitAttachments()

        val invocation = SlashCommands.parseInvocation(trimmed)
        val commandName = invocation?.first
        val commandArgs = invocation?.second.orEmpty()
        if (commandName != null && commandName in WORKFLOW_COMMANDS) {
            val active = currentJob
            if (active != null && active.isActive) {
                sendError("Агент уже выполняется. Дождитесь ответа или нажмите Stop.")
                return
            }
            when (commandName) {
                "commit", "pr" -> runGitWorkflow(commandName, commandArgs, trimmed, modeId, model, provider)
                "issue" -> handleIssueCommand(commandArgs, trimmed, modeId, model, attachments, provider)
            }
            return
        }

        val expanded = SlashCommands.expandMessage(project.basePath, trimmed)
        val activeJob = currentJob
        if (activeJob != null && activeJob.isActive) {
            if (stopRequested) {
                scope.launch {
                    activeJob.cancelAndJoin()
                    stopRequested = false
                    addUserMessageAndRun(expanded, modeId, model, attachments)
                }
                return
            }
            val queued = QueuedMessageRecord(
                id = UUID.randomUUID().toString(),
                text = expanded,
                mode = modeId?.let { ChatMode.fromId(it).id } ?: snapshot().mode,
                model = model ?: snapshot().model,
                attachments = attachments,
                provider = provider?.takeIf { ProviderRegistry.isKnown(it) } ?: snapshot().provider,
            )
            synchronized(lock) {
                session = session.copy(queued = session.queued + queued, updatedAt = System.currentTimeMillis())
            }
            sessionStore.save(snapshot())
            emitQueue()
            return
        }
        stopRequested = false
        addUserMessageAndRun(expanded, modeId, model, attachments, provider)
    }

    // region Slash command workflows

    private fun runGitWorkflow(
        kind: String,
        args: String,
        userText: String,
        modeId: String?,
        model: String?,
        provider: String? = null,
    ) {
        val base = project.basePath
        if (base.isNullOrBlank()) {
            sendError("Не открыт проект для git-команды.")
            return
        }
        stopRequested = false
        currentJob = scope.launch {
            var completedNormally = false
            try {
                emit("running", buildJsonObject { put("running", true) })
                sendStatus("thinking", if (kind == "commit") "Готовлю commit message..." else "Готовлю описание PR...")
                if (!isConfigured()) {
                    throw GatewayException("Нет настроенного провайдера. Откройте Settings | Tools | AI Chat.")
                }
                val assistantText = if (kind == "commit") {
                    val change = collectCommitDiff(base)
                        ?: throw GatewayException("Не удалось собрать git diff. Проверьте, что проект - git-репозиторий.")
                    if (change.diff.isBlank()) {
                        throw GatewayException(
                            if (change.status.isBlank()) {
                                "Нет изменений для коммита: рабочее дерево чистое."
                            } else {
                                "Нет отслеживаемых изменений для коммита: добавьте файлы через git add."
                            },
                        )
                    }
                    val reply = generateWorkflowReply(GitWorkflowService.buildCommitMessages(change, args))
                    GitWorkflowService.formatCommitMessage(GitWorkflowService.parseCommitMessage(reply))
                } else {
                    val tokens = args.trim().split(Regex("\\s+"), limit = 2)
                    val baseArg = tokens.firstOrNull()?.takeIf { it.isNotBlank() }
                    val hint = tokens.getOrNull(1).orEmpty()
                    val packet = collectPrPacket(base, baseArg)
                        ?: throw GatewayException("Не удалось собрать diff ветки. Проверьте базу PR: /pr [base].")
                    if (packet.diff.isBlank()) {
                        throw GatewayException("Нет изменений ветки относительно базы ${packet.base ?: ""}. ".trim())
                    }
                    val reply = generateWorkflowReply(GitWorkflowService.buildPullRequestMessages(packet, hint))
                    GitWorkflowService.formatPullRequest(
                        GitWorkflowService.parsePullRequest(reply),
                        packet.branch,
                        packet.base,
                    )
                }
                appendWorkflowMessages(userText, assistantText, modeId, model, provider)
                completedNormally = true
            } catch (e: CancellationException) {
                finalizeDanglingStreams()
            } catch (e: Exception) {
                val message = userFriendlyError(e)
                if (!finalizeDanglingStreams()) {
                    addErrorAssistantMessage(message)
                }
                sendError(message)
            } finally {
                emit("approvalsCleared", JsonObject(emptyMap()))
                emit("running", buildJsonObject { put("running", false) })
                sendStatus("idle", "")
                saveSession()
                emitSessions()
                emitRestorable()
                currentJob = null
                if (completedNormally && !stopRequested && snapshot().queued.isNotEmpty()) drainNextQueued()
            }
        }
    }

    private fun handleIssueCommand(
        args: String,
        userText: String,
        modeId: String?,
        model: String?,
        attachments: List<ChatAttachment>,
        provider: String? = null,
    ) {
        val parsed = GitWorkflowService.parseIssueCommand(args)
        if (parsed == null) {
            sendError("Укажите ключ задачи Jira, например: /issue ABC-123")
            return
        }
        val (key, hint) = parsed
        scope.launch {
            try {
                sendStatus("thinking", "Загружаю задачу $key из Jira...")
                val status = ensureHubReady(force = false)
                emit("mcpStatus", mcpStatusJson(status))
                val tool = findJiraIssueTool()
                if (tool == null) {
                    sendStatus("idle", "")
                    sendError(
                        "Jira MCP не подключён или не найден инструмент jira_get_issue. " +
                            "Проверьте Jira Personal Token в Settings | Tools | AI Chat и статус MCP.",
                    )
                    return@launch
                }
                val properties = (tool.inputSchema["properties"] as? JsonObject)?.keys.orEmpty()
                val result = hub.callTool(tool, GitWorkflowService.issueToolArguments(properties, key))
                if (result.isError) {
                    sendStatus("idle", "")
                    sendError("Не удалось получить задачу $key из Jira: ${result.text.take(400)}")
                    return@launch
                }
                if (result.text.isBlank()) {
                    sendStatus("idle", "")
                    sendError("Jira вернула пустое описание задачи $key.")
                    return@launch
                }
                if (currentJob?.isActive == true) {
                    sendStatus("idle", "")
                    sendError("Агент уже выполняется. Дождитесь ответа или нажмите Stop.")
                    return@launch
                }
                val requested = ChatMode.fromId(modeId ?: snapshot().mode)
                val targetMode = if (requested == ChatMode.CHAT) ChatMode.PLAN else requested
                val prompt = GitWorkflowService.buildIssuePrompt(key, result.text, targetMode, hint)
                pendingUntrustedPrompt = true
                forceAllToolGroupsForRun = true
                stopRequested = false
                sendStatus("idle", "")
                addUserMessageAndRun(prompt, targetMode.id, model, attachments, provider)
            } catch (e: CancellationException) {
                sendStatus("idle", "")
            } catch (e: Exception) {
                sendStatus("idle", "")
                sendError(userFriendlyError(e))
            }
        }
    }

    private fun findJiraIssueTool(): McpTool? {
        val external = hub.registry.allTools.filter { it.serverId != "ide" }
        return external.firstOrNull { it.name.equals("jira_get_issue", ignoreCase = true) }
            ?: external.firstOrNull {
                it.name.startsWith("jira_get", ignoreCase = true) &&
                    it.name.contains("issue", ignoreCase = true)
            }
    }

    private suspend fun generateWorkflowReply(messages: List<GatewayMessage>): String {
        resolveModelForRun()
        val model = activeRunModel ?: currentModel()
        val client = gatewayClientInternal()
        val maxTokens = effectiveMaxOutputTokens(model).takeIf { it > 0 }
        return withTimeoutOrNull(WORKFLOW_TIMEOUT_MS) {
            GitWorkflowService.generate(client, model, messages, maxTokens)
        } ?: throw GatewayException("Модель не ответила за отведённое время.")
    }

    private fun appendWorkflowMessages(
        userText: String,
        assistantText: String,
        modeId: String?,
        model: String?,
        provider: String? = null,
    ) {
        val userMessage: ChatMessageRecord
        val assistantMessage: ChatMessageRecord
        synchronized(lock) {
            if (!modeId.isNullOrBlank()) {
                session = session.copy(mode = ChatMode.fromId(modeId).id)
            }
            val requestedProvider = provider?.trim()?.takeIf { ProviderRegistry.isKnown(it) }
            if (requestedProvider != null && requestedProvider != session.provider) {
                session = session.copy(provider = requestedProvider)
                if (settings.state.activeProvider != requestedProvider) {
                    settings.state.activeProvider = requestedProvider
                }
            }
            if (!model.isNullOrBlank()) {
                val providerId = providerForSession(session)
                val enabled = enabledModels(providerId)
                val allowed = enabled.isEmpty() || model == AUTO_MODEL || model in enabled
                val resolved = if (allowed) model else fallbackModel(enabled, providerId).ifBlank { model }
                session = session.copy(provider = providerId, model = resolved)
            }
            val isFirstUserMessage = session.messages.none { it.role == "user" }
            val now = System.currentTimeMillis()
            userMessage = ChatMessageRecord(
                id = UUID.randomUUID().toString(),
                role = "user",
                content = userText,
                checkpointId = UUID.randomUUID().toString(),
                createdAt = now,
            )
            val title = if (isFirstUserMessage && session.title == "Новый чат") {
                userText.lineSequence().firstOrNull()?.trim()?.take(60)?.ifBlank { "Новый чат" } ?: "Новый чат"
            } else {
                session.title
            }
            assistantMessage = ChatMessageRecord(
                id = UUID.randomUUID().toString(),
                role = "assistant",
                content = assistantText,
                createdAt = now + 1,
            )
            session = session.copy(
                title = title,
                messages = session.messages + userMessage + assistantMessage,
                updatedAt = now,
            )
            sessionStore.save(session)
            sessionStore.setLastSessionId(session.id)
        }
        emit("messageAdded", buildJsonObject { put("message", messageJson(userMessage)) })
        emit("messageAdded", buildJsonObject { put("message", messageJson(assistantMessage)) })
        emit("contextCleared", JsonObject(emptyMap()))
        emitSessions()
        emitRestorable()
    }

    private fun collectCommitDiff(base: String): CommitDiff? {
        DocumentSync.saveAll()
        val roots = gitRoots(base).ifEmpty { listOf(base) }
        val multi = roots.size > 1
        val status = roots.joinToString("\n") { root ->
            val statusText = runGit(listOf("status", "--porcelain"), root).orEmpty().trim()
            when {
                statusText.isEmpty() -> ""
                multi -> "## ${relativeRepoRoot(base, root)}\n$statusText"
                else -> statusText
            }
        }.trim()
        val stats = mutableListOf<String>()
        val diffs = mutableListOf<String>()
        for (root in roots) {
            val stagedDiff = runGit(listOf("--no-pager", "diff", "--cached"), root)
            val (stat, diff) = if (!stagedDiff.isNullOrBlank()) {
                runGit(listOf("--no-pager", "diff", "--cached", "--stat"), root).orEmpty() to stagedDiff
            } else {
                val headDiff = runGit(listOf("--no-pager", "diff", "HEAD"), root)
                if (headDiff != null) {
                    runGit(listOf("--no-pager", "diff", "HEAD", "--stat"), root).orEmpty() to headDiff
                } else {
                    val unstaged = runGit(listOf("--no-pager", "diff"), root) ?: continue
                    runGit(listOf("--no-pager", "diff", "--stat"), root).orEmpty() to unstaged
                }
            }
            val prefix = if (multi) "## ${relativeRepoRoot(base, root)}\n" else ""
            stats.add(prefix + stat)
            diffs.add(prefix + diff)
        }
        if (diffs.isEmpty() && status.isEmpty()) return null
        val (clipped, truncated) = LocalReview.clip(diffs.joinToString("\n"))
        return CommitDiff(
            stat = stats.joinToString("\n"),
            status = status,
            diff = clipped,
            truncated = truncated,
        )
    }

    private fun collectPrPacket(base: String, baseArg: String?): ReviewPacket? {
        DocumentSync.saveAll()
        val roots = gitRoots(base).ifEmpty { listOf(base) }
        val branches = roots.map { root -> runGit(listOf("rev-parse", "--abbrev-ref", "HEAD"), root).orEmpty().trim() }
        val branch = if (roots.size > 1) {
            roots.indices.joinToString(", ") { index -> "${relativeRepoRoot(base, roots[index])}:${branches[index]}" }
        } else {
            branches.firstOrNull().orEmpty()
        }
        val candidates = if (!baseArg.isNullOrBlank()) {
            listOf(baseArg)
        } else {
            listOf("origin/HEAD", "origin/main", "main", "master")
        }
        for (root in roots) {
            val baseRef = candidates.firstOrNull { ref ->
                runGit(listOf("rev-parse", "--verify", "--quiet", ref), root) != null
            } ?: continue
            val stat = runGit(listOf("--no-pager", "diff", "$baseRef...HEAD", "--stat"), root) ?: continue
            val diff = runGit(listOf("--no-pager", "diff", "$baseRef...HEAD"), root) ?: continue
            val (clipped, truncated) = LocalReview.clip(diff)
            return ReviewPacket(
                kind = "branch",
                branch = branch,
                base = baseRef,
                stat = stat,
                diff = clipped,
                truncated = truncated,
            )
        }
        return null
    }

    /**
     * Корни git-репозиториев проекта. Сначала берём список из IDE (git4idea),
     * чтобы учитывать вложенные и множественные репозитории; fallback - `git rev-parse`.
     */
    private fun gitRoots(base: String): List<String> {
        val fromIde = runCatching {
            val managerClass = Class.forName("git4idea.repo.GitRepositoryManager")
            val instance = managerClass.getMethod("getInstance", Project::class.java).invoke(null, project)
            @Suppress("UNCHECKED_CAST")
            val repositories = managerClass.getMethod("getRepositories").invoke(instance) as? List<Any>
                ?: emptyList()
            repositories.mapNotNull { repository ->
                val root = runCatching {
                    repository.javaClass.getMethod("getRoot").invoke(repository)
                }.getOrNull() ?: return@mapNotNull null
                runCatching {
                    root.javaClass.getMethod("getPath").invoke(root) as? String
                }.getOrNull()
            }
        }.getOrNull().orEmpty().filter { it.isNotBlank() }.distinct()
        if (fromIde.isNotEmpty()) return fromIde
        val top = runGit(listOf("rev-parse", "--show-toplevel"), base)?.trim()
        return listOfNotNull(top?.takeIf { it.isNotBlank() })
    }

    /** Путь к git: PATH процесса IDE может быть урезан (особенно в GUI на macOS). */
    private fun gitExecutable(): String {
        val fromPath = ru.transitcard.aichat.mcp.DefaultMcpServers.findOnPath("git")
        if (fromPath != null) return fromPath
        val candidates = listOf("/opt/homebrew/bin/git", "/usr/local/bin/git", "/usr/bin/git")
        return candidates.firstOrNull { File(it).canExecute() } ?: "git"
    }

    private fun relativeRepoRoot(base: String, root: String): String {
        val baseFile = runCatching { File(base).canonicalFile }.getOrNull() ?: return root
        val rootFile = runCatching { File(root).canonicalFile }.getOrNull() ?: return root
        return runCatching {
            val rel = baseFile.toPath().relativize(rootFile.toPath()).toString().replace('\\', '/')
            rel.ifBlank { "." }
        }.getOrDefault(root)
    }

    // endregion

    private fun addUserMessageAndRun(
        text: String,
        modeId: String?,
        model: String?,
        attachments: List<ChatAttachment>,
        provider: String? = null,
    ) {
        val checkpointId = UUID.randomUUID().toString()
        val userMessage: ChatMessageRecord
        val shouldRefreshSessions: Boolean
        val hadSession: Boolean
        synchronized(lock) {
            if (!modeId.isNullOrBlank()) {
                session = session.copy(mode = ChatMode.fromId(modeId).id)
            }
            if (!provider.isNullOrBlank() || !model.isNullOrBlank()) {
                val targetProvider = provider?.trim()?.takeIf { ProviderRegistry.isKnown(it) }
                    ?: providerForSession(session)
                val enabled = enabledModels(targetProvider)
                val rawModel = model?.trim().orEmpty()
                val allowed = rawModel.isEmpty() || enabled.isEmpty() ||
                    rawModel == AUTO_MODEL || rawModel in enabled
                val targetModel = when {
                    rawModel.isNotEmpty() && allowed -> rawModel
                    session.provider == targetProvider && session.model.isNotBlank() -> session.model
                    else -> fallbackModel(enabled, targetProvider).ifBlank { rawModel }
                }
                session = session.copy(provider = targetProvider, model = targetModel)
                if (settings.state.activeProvider != targetProvider) {
                    settings.state.activeProvider = targetProvider
                }
            }
            val isFirstUserMessage = session.messages.none { it.role == "user" }
            val message = ChatMessageRecord(
                id = UUID.randomUUID().toString(),
                role = "user",
                content = text,
                attachments = attachments,
                checkpointId = checkpointId,
            )
            val title = if (isFirstUserMessage && session.title == "Новый чат") {
                text.lineSequence().firstOrNull()?.trim()?.take(60)?.ifBlank { "Новый чат" } ?: "Новый чат"
            } else {
                session.title
            }
            session = session.copy(
                title = title,
                messages = session.messages + message,
                updatedAt = System.currentTimeMillis(),
            )
            sessionStore.save(session)
            sessionStore.setLastSessionId(session.id)
            userMessage = message
            shouldRefreshSessions = true
            hadSession = true
            isFirstUserMessage
        }

        emit("messageAdded", buildJsonObject { put("message", messageJson(userMessage)) })
        emit("contextCleared", JsonObject(emptyMap()))
        if (shouldRefreshSessions || hadSession) emitSessions()
        emitRestorable()
        runAgent()
    }

    private fun drainNextQueued() {
        val next = synchronized(lock) {
            val first = session.queued.firstOrNull() ?: return
            session = session.copy(queued = session.queued.drop(1), updatedAt = System.currentTimeMillis())
            first
        }
        sessionStore.save(snapshot())
        emitQueue()
        stopRequested = false
        addUserMessageAndRun(next.text, next.mode, next.model, next.attachments, next.provider)
    }

    fun steerQueued(id: String) {
        scope.launch {
            val item = synchronized(lock) {
                val found = session.queued.firstOrNull { it.id == id } ?: return@synchronized null
                session = session.copy(queued = session.queued.filter { it.id != id }, updatedAt = System.currentTimeMillis())
                found
            } ?: return@launch
            sessionStore.save(snapshot())
            emitQueue()
            stopRequested = true
            currentJob?.cancelAndJoin()
            stopRequested = false
            addUserMessageAndRun(item.text, item.mode, item.model, item.attachments)
        }
    }

    fun removeQueued(id: String, toDraft: Boolean) {
        val removed = synchronized(lock) {
            val found = session.queued.firstOrNull { it.id == id } ?: return@synchronized null
            session = session.copy(queued = session.queued.filter { it.id != id }, updatedAt = System.currentTimeMillis())
            found
        } ?: return
        sessionStore.save(snapshot())
        emitQueue()
        if (toDraft) {
            synchronized(lock) {
                pendingAttachments = (pendingAttachments + removed.attachments).take(MAX_ATTACHMENTS)
            }
            emitAttachments()
            emit(
                "draftPrefill",
                buildJsonObject {
                    put("text", removed.text)
                    put("attachments", attachmentsArray(removed.attachments))
                },
            )
        }
    }

    fun stop() {
        stopRequested = true
        val job = currentJob
        if (job != null && job.isActive) {
            job.cancel()
            pendingApprovals.values.forEach { deferred ->
                if (!deferred.isCompleted) deferred.complete(ApprovalDecision.REJECT)
            }
            pendingApprovals.clear()
            emit("approvalsCleared", JsonObject(emptyMap()))
        }
    }

    fun approve(toolCallId: String, decisionRaw: String) {
        val decision = when (decisionRaw.lowercase()) {
            "always" -> ApprovalDecision.ALWAYS
            "reject" -> ApprovalDecision.REJECT
            else -> ApprovalDecision.APPROVE
        }
        val deferred = pendingApprovals.remove(toolCallId) ?: return
        if (!deferred.isCompleted) {
            deferred.complete(decision)
        }
        emit(
            "approvalResolved",
            buildJsonObject {
                put("toolCallId", toolCallId)
                put("decision", decision.name.lowercase())
            },
        )
    }

    // endregion

    // region Attachments

    fun attachContext() {
        val context = contextCollector.collectActive()
        if (context == null) {
            sendError("Нет открытого файла или выделения для прикрепления контекста.")
            return
        }
        val attachment = ChatAttachment(
            id = UUID.randomUUID().toString(),
            kind = if (context.isSelection) "selection" else "file",
            label = context.label,
            path = context.path,
            content = context.text,
            preview = context.text.lineSequence().firstOrNull()?.take(120).orEmpty(),
            isSelection = context.isSelection,
        )
        addPendingAttachment(attachment)
    }

    fun attachPath(path: String, isDirectory: Boolean) {
        scope.launch {
            val attachment = contextCollector.collectPath(path, isDirectory)
            if (attachment == null) {
                sendError("Не удалось прикрепить $path: путь вне проекта или файл недоступен.")
            } else {
                addPendingAttachment(attachment)
            }
        }
    }

    fun attachInline(kind: String, label: String, content: String?, dataUrl: String?, mediaType: String?) {
        if (kind == "image") {
            attachImage(label, mediaType, dataUrl)
            return
        }
        val safeKind = if (kind in setOf("file", "snippet", "folder", "selection")) kind else "file"
        val text = content.orEmpty()
        val attachment = ChatAttachment(
            id = UUID.randomUUID().toString(),
            kind = safeKind,
            label = label.ifBlank { if (safeKind == "snippet") "Фрагмент" else "Вложение" },
            content = text.take(100_000),
            preview = text.lineSequence().firstOrNull()?.take(120).orEmpty(),
        )
        addPendingAttachment(attachment)
    }

    fun attachImage(name: String, mediaType: String?, dataUrl: String?) {
        if (dataUrl.isNullOrBlank() || !dataUrl.startsWith("data:image/")) {
            sendError("Можно прикрепить только изображение (paste или drag-and-drop файла-картинки).")
            return
        }
        if (dataUrl.length > MAX_IMAGE_DATA_URL_CHARS) {
            sendError("Изображение слишком большое (максимум ~10 МБ).")
            return
        }
        val existingImages = synchronized(lock) { pendingAttachments.count { it.kind == "image" } }
        if (existingImages >= MAX_IMAGES) {
            sendError("Не больше $MAX_IMAGES изображений к одному сообщению.")
            return
        }
        val attachment = ChatAttachment(
            id = UUID.randomUUID().toString(),
            kind = "image",
            label = name.ifBlank { "image" },
            preview = name,
            dataUrl = dataUrl,
            mediaType = mediaType ?: dataUrl.substringAfter("data:").substringBefore(";"),
        )
        addPendingAttachment(attachment)
    }

    fun removeAttachment(id: String) {
        val changed = synchronized(lock) {
            val before = pendingAttachments.size
            pendingAttachments = pendingAttachments.filterNot { it.id == id }
            before != pendingAttachments.size
        }
        if (changed) emitAttachments()
    }

    fun clearContext() {
        val had = synchronized(lock) {
            val empty = pendingAttachments.isEmpty()
            pendingAttachments = emptyList()
            !empty
        }
        if (had) emitAttachments()
        emit("contextCleared", JsonObject(emptyMap()))
    }

    private fun addPendingAttachment(attachment: ChatAttachment) {
        synchronized(lock) {
            val filtered = pendingAttachments.filterNot { existing ->
                existing.id == attachment.id ||
                    (attachment.path != null && existing.path == attachment.path &&
                        existing.kind == attachment.kind && existing.isSelection == attachment.isSelection)
            }
            pendingAttachments = (filtered + attachment).take(MAX_ATTACHMENTS)
        }
        emitAttachments()
    }

    fun pickFiles() {
        ApplicationManager.getApplication().invokeLater({
            val descriptor = FileChooserDescriptor(true, true, false, false, false, true).apply {
                title = "Прикрепить файлы или папки"
                description = "Выберите один или несколько файлов и/или папок проекта"
            }
            val chosen = runCatching {
                FileChooserFactory.getInstance().createFileChooser(descriptor, project, null).choose(project)
            }.getOrDefault(emptyArray())
            if (chosen.isEmpty()) return@invokeLater
            scope.launch {
                var added = 0
                for (vf in chosen) {
                    val attachment = contextCollector.collectPath(vf.path, vf.isDirectory) ?: continue
                    addPendingAttachment(attachment)
                    added++
                }
                if (added == 0) {
                    sendError("Не удалось прочитать выбранные файлы (они вне проекта или недоступны).")
                }
            }
        }, ModalityState.any())
    }

    fun searchFiles(requestId: String, query: String) {
        scope.launch {
            val results = mentionService.search(query, 20)
            emit(
                "fileSearchResults",
                buildJsonObject {
                    put("requestId", requestId)
                    put("query", query)
                    put("results", JsonArray(results.map { JsonPrimitive(it) }))
                },
            )
        }
    }

    private fun emitAttachments() {
        val list = synchronized(lock) { pendingAttachments }
        emit("attachmentsUpdated", buildJsonObject { put("attachments", attachmentsArray(list)) })
    }

    private fun attachmentsArray(list: List<ChatAttachment>): JsonArray =
        JsonArray(list.map { json.encodeToJsonElement(ChatAttachment.serializer(), it) })

    // endregion

    // region Session / mode / model

    fun setMode(modeId: String) {
        val mode = ChatMode.fromId(modeId)
        synchronized(lock) {
            session = session.copy(mode = mode.id, updatedAt = System.currentTimeMillis())
            saveIfNotEmptyLocked()
        }
        emitSettings()
    }

    fun setModel(model: String, provider: String? = null) {
        val trimmed = model.trim()
        if (trimmed.isEmpty()) return
        val targetProvider = provider?.trim()?.takeIf { ProviderRegistry.isKnown(it) } ?: currentProviderId()
        val enabled = enabledModels(targetProvider)
        if (trimmed != AUTO_MODEL && enabled.isNotEmpty() && trimmed !in enabled) return
        activeRunModel = null
        activeRunProvider = null
        if (ProviderRegistry.isKnown(targetProvider)) {
            settings.state.activeProvider = targetProvider
        }
        synchronized(lock) {
            session = session.copy(
                provider = targetProvider,
                model = trimmed,
                updatedAt = System.currentTimeMillis(),
            )
            saveIfNotEmptyLocked()
        }
        emitModels()
    }

    fun setModelEffort(model: String, effort: String?, provider: String? = null) {
        val key = model.trim()
        if (key.isEmpty()) return
        val targetProvider = provider?.trim()?.takeIf { ProviderRegistry.isKnown(it) } ?: currentProviderId()
        val capabilitiesOf: (String) -> ModelReasoningCapabilities? = { rawKey ->
            reasoningCapabilitiesFor(
                ModelKeys.modelOf(rawKey),
                ModelKeys.providerOr(rawKey, targetProvider),
            )
        }
        val composite = if (ModelKeys.isComposite(key)) key else ModelKeys.composite(targetProvider, key)
        settings.state.modelReasoningEfforts = ModelReasoningEfforts.withEffort(
            settings.state.modelReasoningEfforts,
            composite,
            effort,
            capabilitiesOf,
        )
        emitSettings()
        emitModels()
    }

    fun setMessageUseful(messageId: String, useful: Boolean) {
        val updated = synchronized(lock) {
            val current = session
            val index = current.messages.indexOfFirst { it.id == messageId }
            if (index < 0) return@synchronized null
            val message = current.messages[index].copy(useful = useful)
            val messages = current.messages.toMutableList().also { it[index] = message }
            session = current.copy(messages = messages, updatedAt = System.currentTimeMillis())
            saveIfNotEmptyLocked()
            message
        } ?: return
        emit(
            "messageCompleted",
            buildJsonObject {
                put("messageId", updated.id)
                put("message", messageJson(updated))
            },
        )
    }

    fun editMessage(messageId: String, newText: String) {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return
        stopRequested = true
        scope.launch {
            currentJob?.cancelAndJoin()
            var attachments = emptyList<ChatAttachment>()
            val edited = synchronized(lock) {
                val current = session
                val index = current.messages.indexOfFirst { it.id == messageId && it.role == "user" }
                if (index < 0) return@synchronized false
                attachments = current.messages[index].attachments
                val keep = current.messages.subList(0, index)
                val title = if (keep.none { it.role == "user" }) {
                    trimmed.lineSequence().firstOrNull()?.trim()?.take(60)?.ifBlank { "Новый чат" } ?: "Новый чат"
                } else {
                    current.title
                }
                val remainingCheckpoints = keep.mapNotNull { it.checkpointId }.toSet()
                session = current.copy(
                    title = title,
                    messages = keep,
                    acceptedChangeCheckpoints = current.acceptedChangeCheckpoints.filter { it in remainingCheckpoints },
                    updatedAt = System.currentTimeMillis(),
                )
                true
            }
            if (!edited) {
                stopRequested = false
                return@launch
            }
            val current = snapshot()
            checkpointStore.retainCheckpoints(current.id, current.messages.mapNotNull { it.checkpointId })
            saveSession()
            emit(
                "transcript",
                buildJsonObject {
                    put("messages", messagesArray(current.messages))
                    put("sessionId", current.id)
                },
            )
            emitRestorable()
            emitSessions()
            stopRequested = false
            addUserMessageAndRun(trimmed, current.mode, current.model, attachments)
        }
    }

    private fun settingsJson(): JsonObject = buildJsonObject {
        put("maxRunTokens", settings.state.maxRunTokens)
        put("chatFontSize", settings.state.chatFontSize)
        put("chatScrollSpeed", settings.state.chatScrollSpeed)
        put("commands", commandsArray())
        modelSettingsJson().forEach { (key, value) -> put(key, value) }
    }

    private fun modelSettingsJson(): JsonObject = buildJsonObject {
        val breakdown = contextBreakdownFor(ChatMode.fromId(snapshot().mode))
        put("defaultContextWindow", settings.state.contextWindowTokens)
        put("contextWindows", contextWindowsJson())
        put("reasoningCapabilities", reasoningCapabilitiesJson())
        put("modelEfforts", modelEffortsJson())
        put("tokenCalibration", calibratorFor(activeRunModel ?: selectedModelFor(snapshot())).calibration)
        put("contextOverheadTokens", breakdown.total)
        put(
            "contextBreakdown",
            buildJsonObject {
                put("systemTokens", breakdown.system)
                put("toolsTokens", breakdown.tools)
                put("mcpTokens", breakdown.mcp)
            },
        )
        put("reserveOutputTokens", settings.state.maxOutputTokens)
        put("reserveOutputTokensByModel", reserveOutputTokensByModelJson())
        put("autoContextWindow", resolveWindow(AUTO_MODEL))
        put("modelVision", modelVisionJson())
    }

    private fun emitSettings() {
        emit("settings", settingsJson())
    }

    private fun manualContextWindows(): Map<String, Int> =
        ModelContextWindows.parse(settings.state.modelContextWindows)

    private fun manualReasoningEfforts(): Map<String, String> =
        ModelReasoningEfforts.parse(
            settings.state.modelReasoningEfforts,
            { key ->
                reasoningCapabilitiesFor(
                    ModelKeys.modelOf(key),
                    ModelKeys.providerOr(key, currentProviderId()),
                )
            },
        )

    private fun modelOverrideKeys(): Set<String> = ModelOverrides.parse(settings.state.modelOverrides).keys

    private fun enabledCompositeModels(): Set<String> {
        val result = LinkedHashSet<String>()
        readyProviderIds().forEach { providerId ->
            enabledModels(providerId).forEach { model -> result.add(ModelKeys.composite(providerId, model)) }
        }
        return result
    }

    private fun compositeModelsForEmit(extra: Iterable<String> = emptyList()): LinkedHashSet<String> {
        val keys = LinkedHashSet<String>()
        keys.addAll(enabledCompositeModels())
        val currentProvider = currentProviderId()
        val selected = selectedModelFor(snapshot())
        if (selected.isNotBlank() && selected != AUTO_MODEL) {
            keys.add(ModelKeys.composite(currentProvider, selected))
        }
        val current = currentModel()
        if (current.isNotBlank() && current != AUTO_MODEL) {
            keys.add(ModelKeys.composite(currentProvider, current))
        }
        extra.forEach { keys.add(it) }
        return keys
    }

    private fun contextWindowsJson(): JsonObject = buildJsonObject {
        val keys = compositeModelsForEmit(
            manualContextWindows().keys + modelOverrideKeys(),
        )
        val enabledSet = enabledCompositeModels()
        keys.forEach { rawKey ->
            val providerId = ModelKeys.providerOr(rawKey, currentProviderId())
            val model = ModelKeys.modelOf(rawKey)
            if (model.isBlank() || model == AUTO_MODEL) return@forEach
            val key = ModelKeys.composite(providerId, model)
            if (enabledSet.isNotEmpty() && key !in enabledSet) return@forEach
            val override = modelOverrideFor(model, providerId)?.contextWindow
            val manual = manualContextWindows()[rawKey] ?: manualContextWindows()[key]
            val detected = detectedContextWindows[key]
            val limit = override ?: manual ?: detected ?: return@forEach
            put(key, limit)
        }
    }

    private fun reasoningCapabilitiesJson(): JsonObject {
        val keys = compositeModelsForEmit(
            manualContextWindows().keys + manualReasoningEfforts().keys + modelOverrideKeys(),
        )
        val enabledSet = enabledCompositeModels()
        return buildJsonObject {
            keys.forEach { rawKey ->
                val providerId = ModelKeys.providerOr(rawKey, currentProviderId())
                val model = ModelKeys.modelOf(rawKey)
                if (model.isBlank() || model == AUTO_MODEL) return@forEach
                val key = ModelKeys.composite(providerId, model)
                if (enabledSet.isNotEmpty() && key !in enabledSet) return@forEach
                val capabilities = reasoningCapabilitiesFor(model, providerId) ?: return@forEach
                put(
                    key,
                    buildJsonObject {
                        put("canTurnOff", capabilities.canTurnOff)
                        put("efforts", JsonArray(capabilities.efforts.map { JsonPrimitive(it) }))
                        put("default", capabilities.default?.let { JsonPrimitive(it) } ?: JsonNull)
                    },
                )
            }
        }
    }

    private fun modelEffortsJson(): JsonObject = buildJsonObject {
        manualReasoningEfforts().forEach { (rawKey, effort) ->
            val providerId = ModelKeys.providerOr(rawKey, currentProviderId())
            val model = ModelKeys.modelOf(rawKey)
            if (model.isNotBlank()) put(ModelKeys.composite(providerId, model), effort)
        }
    }

    private fun modelVisionJson(): JsonObject = buildJsonObject {
        val keys = compositeModelsForEmit(modelOverrideKeys())
        val enabledSet = enabledCompositeModels()
        keys.forEach { rawKey ->
            val providerId = ModelKeys.providerOr(rawKey, currentProviderId())
            val model = ModelKeys.modelOf(rawKey)
            if (model.isBlank() || model == AUTO_MODEL) return@forEach
            val key = ModelKeys.composite(providerId, model)
            if (enabledSet.isNotEmpty() && key !in enabledSet) return@forEach
            put(key, visionFor(model, providerId))
        }
    }

    private fun reserveOutputTokensByModelJson(): JsonObject = buildJsonObject {
        val keys = compositeModelsForEmit(modelOverrideKeys())
        val enabledSet = enabledCompositeModels()
        keys.forEach { rawKey ->
            val providerId = ModelKeys.providerOr(rawKey, currentProviderId())
            val model = ModelKeys.modelOf(rawKey)
            if (model.isBlank() || model == AUTO_MODEL) return@forEach
            val key = ModelKeys.composite(providerId, model)
            if (enabledSet.isNotEmpty() && key !in enabledSet) return@forEach
            put(key, effectiveMaxOutputTokens(model, providerId))
        }
    }

    // endregion

    // region Folders / sessions

    fun createFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val folders = sessionStore.folders()
        val folder = ChatFolder(
            id = UUID.randomUUID().toString(),
            name = trimmed.take(80),
            order = (folders.maxOfOrNull { it.order } ?: -1) + 1,
        )
        sessionStore.saveFolders(folders + folder)
        emitSessions()
    }

    fun renameFolder(id: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val folders = sessionStore.folders()
        if (folders.none { it.id == id }) return
        sessionStore.saveFolders(folders.map { if (it.id == id) it.copy(name = trimmed.take(80)) else it })
        emitSessions()
    }

    fun deleteFolder(id: String) {
        val folders = sessionStore.folders()
        if (folders.none { it.id == id }) return
        sessionStore.saveFolders(folders.filterNot { it.id == id })
        sessionStore.clearFolderFromSessions(id)
        synchronized(lock) {
            if (session.folderId == id) session = session.copy(folderId = null)
        }
        emitSessions()
    }

    fun setSessionFolder(sessionId: String, folderId: String?) {
        val validFolder = folderId?.takeIf { fid -> sessionStore.folders().any { it.id == fid } }
        val editedCurrent = synchronized(lock) {
            if (session.id == sessionId) {
                session = session.copy(folderId = validFolder)
                sessionStore.save(session)
                true
            } else {
                false
            }
        }
        if (!editedCurrent) {
            sessionStore.updateSession(sessionId) { it.copy(folderId = validFolder) }
        }
        emitSessions()
    }

    fun togglePin(sessionId: String) {
        val editedCurrent = synchronized(lock) {
            if (session.id == sessionId) {
                session = session.copy(pinned = !session.pinned)
                sessionStore.save(session)
                true
            } else {
                false
            }
        }
        if (!editedCurrent) {
            sessionStore.updateSession(sessionId) { it.copy(pinned = !it.pinned) }
        }
        emitSessions()
    }

    fun newChat() {
        stopRequested = true
        val oldJob = currentJob
        scope.launch {
            oldJob?.cancelAndJoin()
            val previous = snapshot()
            val freshProvider = providerForSession(previous)
            val fresh = ChatSession(
                id = UUID.randomUUID().toString(),
                mode = previous.mode,
                provider = freshProvider,
                model = previous.model.ifBlank { defaultModelFor(freshProvider) },
            )
            synchronized(lock) {
                session = fresh
                pendingAttachments = emptyList()
                activeToolGroups = null
            }
            stopRequested = false
            sessionStore.setLastSessionId(fresh.id)
            pendingApprovals.clear()
            alwaysAllowed.clear()
            emitSession(fresh)
            emitSettings()
            emit("contextCleared", JsonObject(emptyMap()))
            emit("approvalsCleared", JsonObject(emptyMap()))
            emitAttachments()
            emitQueue()
            emitSessions()
        }
    }

    fun loadSession(id: String) {
        stopRequested = true
        val oldJob = currentJob
        scope.launch {
            oldJob?.cancelAndJoin()
            val loaded = sessionStore.load(id)
            if (loaded == null) {
                stopRequested = false
                sendError("Сессия не найдена")
                return@launch
            }
            synchronized(lock) {
                session = loaded
                pendingAttachments = emptyList()
                activeToolGroups = null
            }
            stopRequested = false
            sessionStore.setLastSessionId(loaded.id)
            pendingApprovals.clear()
            alwaysAllowed.clear()
            normalizeSessionModel()
            emitSession(snapshot())
            emitModels()
            emitSettings()
            emit("contextCleared", JsonObject(emptyMap()))
            emit("approvalsCleared", JsonObject(emptyMap()))
            emitAttachments()
            emitQueue()
            emitSessions()
        }
    }

    fun deleteSession(id: String) {
        stopRequested = true
        val oldJob = currentJob
        scope.launch {
            val active = snapshot().id == id
            if (active) oldJob?.cancelAndJoin()
            sessionStore.delete(id)
            checkpointStore.deleteSession(id)
            if (active) {
                val previous = snapshot()
                val freshProvider = providerForSession(previous)
                val fresh = ChatSession(
                    id = UUID.randomUUID().toString(),
                    mode = previous.mode,
                    provider = freshProvider,
                    model = previous.model.ifBlank { defaultModelFor(freshProvider) },
                )
                synchronized(lock) {
                    session = fresh
                    pendingAttachments = emptyList()
                    activeToolGroups = null
                }
                stopRequested = false
                sessionStore.setLastSessionId(null)
                pendingApprovals.clear()
                alwaysAllowed.clear()
                emitSession(fresh)
                emitSettings()
                emit("contextCleared", JsonObject(emptyMap()))
                emit("approvalsCleared", JsonObject(emptyMap()))
                emitAttachments()
                emitQueue()
            } else {
                stopRequested = false
            }
            emitSessions()
        }
    }

    // endregion

    // region Export / restore / plan / apply

    fun exportSession(format: String) {
        val current = snapshot()
        val isJson = format.equals("json", ignoreCase = true)
        val extension = if (isJson) "json" else "md"
        val content = if (isJson) ChatExport.toJson(current) else ChatExport.toMarkdown(current)
        val defaultName = "chat-${current.id.take(8)}.$extension"
        ApplicationManager.getApplication().invokeLater({
            val descriptor = FileChooserDescriptor(false, true, false, false, false, false).apply {
                title = "Экспорт чата"
                description = "Выберите папку для сохранения"
            }
            val dir = runCatching {
                FileChooserFactory.getInstance().createFileChooser(descriptor, project, null).choose(project).firstOrNull()
            }.getOrNull()?.let { File(it.path) }
            if (dir == null) return@invokeLater
            scope.launch {
                val result = runCatching {
                    dir.mkdirs()
                    val file = File(dir, defaultName)
                    file.writeText(content)
                    file
                }
                result.fold(
                    onSuccess = { file -> notify("Чат экспортирован", file.absolutePath) },
                    onFailure = { error -> sendError("Не удалось экспортировать чат: ${error.message ?: error.javaClass.simpleName}") },
                )
            }
        }, ModalityState.any())
    }

    fun prepareRestore(messageId: String) {
        if (currentJob?.isActive == true) {
            sendError("Дождитесь завершения прогона агента, прежде чем восстанавливать файлы.")
            return
        }
        scope.launch {
            val plan = buildRestorePlan(messageId)
            if (plan == null) {
                sendError("Сообщение не найдено или у него нет снимков файлов.")
                return@launch
            }
            emit(
                "restorePreview",
                buildJsonObject {
                    put("messageId", messageId)
                    put(
                        "files",
                        JsonArray(
                            plan.files.map { file ->
                                buildJsonObject {
                                    put("path", file.relativePath)
                                    put("action", file.action)
                                }
                            },
                        ),
                    )
                    put("conflicts", JsonArray(plan.conflicts.map { JsonPrimitive(it) }))
                    put("noRollbackNote", plan.noRollbackNote)
                },
            )
        }
    }

    private fun buildRestorePlan(messageId: String): RestorePlan? {
        val current = snapshot()
        val index = current.messages.indexOfFirst { it.id == messageId && it.role == "user" }
        if (index < 0) return null
        val checkpoints = current.messages.drop(index).mapNotNull { it.checkpointId }
        val target = current.messages[index].checkpointId ?: return null
        return checkpointStore.planRestore(current.id, checkpoints, target)
    }

    fun applyRestore(messageId: String) {
        if (currentJob?.isActive == true) {
            sendError("Дождитесь завершения прогона агента, прежде чем восстанавливать файлы.")
            return
        }
        scope.launch {
            val current = snapshot()
            val index = current.messages.indexOfFirst { it.id == messageId && it.role == "user" }
            if (index < 0) {
                sendError("Сообщение не найдено.")
                return@launch
            }
            val checkpoints = current.messages.drop(index).mapNotNull { it.checkpointId }
            val target = current.messages[index].checkpointId ?: return@launch
            applyRestoreToCheckpoints(current, checkpoints, target, messageId)
        }
    }

    /** Принять все ожидающие изменения: скрыть их из панели, оставив снимки для кнопок «Восстановить». */
    fun acceptChanges() {
        if (currentJob?.isActive == true) {
            sendError("Дождитесь завершения прогона агента, прежде чем принимать изменения.")
            return
        }
        scope.launch {
            val accepted = synchronized(lock) {
                val current = session
                val pending = pendingChangeCheckpoints(current)
                if (pending.isEmpty()) return@synchronized false
                session = current.copy(
                    acceptedChangeCheckpoints = (current.acceptedChangeCheckpoints + pending).distinct(),
                    updatedAt = System.currentTimeMillis(),
                )
                saveIfNotEmptyLocked()
                true
            }
            if (accepted) emitRestorable()
        }
    }

    /** Отклонить все ожидающие изменения: откатить файлы к состоянию до первого непринятого сообщения. */
    fun rejectChanges() {
        if (currentJob?.isActive == true) {
            sendError("Дождитесь завершения прогона агента, прежде чем отклонять изменения.")
            return
        }
        scope.launch {
            val current = snapshot()
            val checkpoints = pendingChangeCheckpoints(current)
            if (checkpoints.isEmpty()) {
                emitRestorable()
                return@launch
            }
            applyRestoreToCheckpoints(current, checkpoints, checkpoints.first())
        }
    }

    private fun applyRestoreToCheckpoints(
        current: ChatSession,
        checkpoints: List<String>,
        target: String,
        resultMessageId: String = target,
    ) {
        val outcome = checkpointStore.applyRestore(current.id, checkpoints, target)
        // Удаляем снимки только при полном успехе: при конфликтах blobs нужны для повторного отката.
        if (outcome.conflicts.isEmpty() && outcome.failed.isEmpty()) {
            checkpoints.forEach { id -> checkpointStore.deleteCheckpoint(current.id, id) }
        }
        val parts = mutableListOf<String>()
        if (outcome.restored.isNotEmpty()) parts.add("восстановлено файлов: ${outcome.restored.size}")
        if (outcome.deleted.isNotEmpty()) parts.add("удалено файлов: ${outcome.deleted.size}")
        if (outcome.conflicts.isNotEmpty()) {
            parts.add("конфликты (файл менялся после агента): ${outcome.conflicts.joinToString(", ")}")
        }
        if (outcome.failed.isNotEmpty()) parts.add("не удалось восстановить: ${outcome.failed.joinToString(", ")}")
        val noteText = if (parts.isEmpty()) "Откат: файлы не изменялись." else "Файлы восстановлены к состоянию до сообщения: ${parts.joinToString("; ")}."
        val note = ChatMessageRecord(
            id = UUID.randomUUID().toString(),
            role = "restore_note",
            content = noteText,
        )
        synchronized(lock) {
            session = session.copy(
                messages = session.messages + note,
                updatedAt = System.currentTimeMillis(),
            )
        }
        saveSession()
        emit("messageAdded", buildJsonObject { put("message", messageJson(note)) })
        emitRestorable()
        emit(
            "restoreResult",
            buildJsonObject {
                put("messageId", resultMessageId)
                put("restored", JsonArray(outcome.restored.map { JsonPrimitive(it) }))
                put("deleted", JsonArray(outcome.deleted.map { JsonPrimitive(it) }))
                put("conflicts", JsonArray(outcome.conflicts.map { JsonPrimitive(it) }))
                put("failed", JsonArray(outcome.failed.map { JsonPrimitive(it) }))
            },
        )
        notify("AI Chat", noteText)
    }

    fun openPlan(path: String) {
        val base = project.basePath ?: return
        val file = if (File(path).isAbsolute) File(path) else File(base, path)
        runWriteSafeOnEdt {
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file) ?: return@runWriteSafeOnEdt
            FileEditorManager.getInstance(project).openFile(vf, true)
        }
    }

    /** Выполняет действие на EDT в write-safe контексте (без ModalityState.any()). */
    private fun runWriteSafeOnEdt(action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread && TransactionGuard.getInstance().isWritingAllowed) {
            action()
        } else {
            app.invokeLater(action)
        }
    }

    /** Открыть файл по клику на путь из Markdown: с проверкой выхода за проект и секретных путей. */
    fun openFile(path: String, line: Int?) {
        val raw = path.trim()
        if (raw.isEmpty()) return
        val lower = raw.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return
        val base = project.basePath
        if (base != null && WorkspacePathGuard.isOutsideWorkspace(raw, "path", base)) {
            notify("AI Chat", "Путь вне проекта не открывается из чата: $raw")
            return
        }
        val normalized = WorkspacePathGuard.normalizePathValue(raw)
        if (SecretPaths.isSecretPath(normalized) || SecretPaths.referencesHomeSecret(normalized)) {
            notify("AI Chat", "Секретный путь не открывается из чата: $raw")
            return
        }
        val file = when {
            base == null -> File(normalized)
            File(normalized).isAbsolute || Regex("""^[A-Za-z]:[\\/]""").containsMatchIn(normalized) -> File(normalized)
            else -> File(base, normalized)
        }
        runWriteSafeOnEdt {
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file) ?: return@runWriteSafeOnEdt
            val targetLine = (line ?: 0).coerceAtLeast(0)
            if (targetLine > 0) {
                OpenFileDescriptor(project, vf, targetLine - 1, 0).navigate(true)
            } else {
                FileEditorManager.getInstance(project).openFile(vf, true)
            }
        }
    }

    /** Открывает нативный diff «До/После» для файла из панели «Изменённые файлы». */
    fun openChangedFileDiff(path: String) {
        val raw = path.trim()
        if (raw.isEmpty()) return
        val lower = raw.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return
        val base = project.basePath
        if (base != null && WorkspacePathGuard.isOutsideWorkspace(raw, "path", base)) {
            notify("AI Chat", "Путь вне проекта не открывается из чата: $raw")
            return
        }
        val normalized = WorkspacePathGuard.normalizePathValue(raw)
        if (SecretPaths.isSecretPath(normalized) || SecretPaths.referencesHomeSecret(normalized)) {
            notify("AI Chat", "Секретный путь не открывается из чата: $raw")
            return
        }
        if (base == null) {
            openFile(raw, null)
            return
        }
        val root = runCatching { File(base).canonicalFile }.getOrNull() ?: return
        val file = when {
            File(normalized).isAbsolute || Regex("""^[A-Za-z]:[\\/]""").containsMatchIn(normalized) -> File(normalized)
            else -> File(base, normalized)
        }
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return
        if (!canonical.toPath().startsWith(root.toPath())) {
            openFile(raw, null)
            return
        }
        val relativePath = root.toPath().relativize(canonical.toPath()).toString().replace('\\', '/')
        val current = snapshot()
        val pending = pendingChangeCheckpoints(current)
        val changed = if (pending.isEmpty()) {
            null
        } else {
            checkpointStore.changedFiles(current.id, pending).firstOrNull { it.relativePath == relativePath }
        }
        if (changed == null) {
            openFile(raw, null)
            return
        }
        DocumentSync.saveAll()
        val before = if (changed.status == CheckpointStore.STATUS_ADDED) {
            ""
        } else {
            val snapshot = checkpointStore.beforeSnapshot(current.id, pending, relativePath)
            if (snapshot == null) {
                notify("AI Chat", "Не удалось найти исходный снимок файла $relativePath — открываю файл.")
                openFile(raw, null)
                return
            }
            if (!snapshot.existed) {
                ""
            } else {
                decodeChangedFileText(snapshot.bytes ?: ByteArray(0), "Исходный файл $relativePath") ?: return
            }
        }
        val after = if (changed.status == CheckpointStore.STATUS_DELETED) {
            ""
        } else {
            val bytes = runCatching { canonical.readBytes() }.getOrNull()
            if (bytes == null) {
                notify("AI Chat", "Не удалось прочитать файл $relativePath для сравнения.")
                return
            }
            decodeChangedFileText(bytes, "Файл $relativePath") ?: return
        }
        val preview = NativeDiffPreview(
            filePath = relativePath,
            before = before,
            after = after,
            isNew = changed.status == CheckpointStore.STATUS_ADDED,
            isDeleted = changed.status == CheckpointStore.STATUS_DELETED,
        )
        runWriteSafeOnEdt {
            runCatching { ApprovalDiffPresenter.show(project, preview) }
                .onFailure { notify("AI Chat", "Не удалось открыть diff: ${it.message ?: it.javaClass.simpleName}") }
        }
    }

    /** Декодирует содержимое файла для diff; для бинарных, не-UTF-8 и слишком больших файлов показывает уведомление. */
    private fun decodeChangedFileText(bytes: ByteArray, label: String): String? {
        if (bytes.size > CheckpointStore.MAX_FILE_BYTES) {
            notify("AI Chat", "$label превышает лимит размера для сравнения.")
            return null
        }
        if (bytes.contains(0.toByte())) {
            notify("AI Chat", "$label — бинарный файл, сравнение недоступно.")
            return null
        }
        val text = String(bytes, Charsets.UTF_8)
        if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) {
            notify("AI Chat", "$label не является текстом UTF-8, сравнение недоступно.")
            return null
        }
        return text
    }

    /** Локальный review изменений git: открывает новый чат в режиме Chat и отправляет промпт. */
    fun reviewChanges() {
        val base = project.basePath
        if (base.isNullOrBlank()) {
            sendError("Не открыт проект для проверки изменений.")
            return
        }
        val activeJob = currentJob
        if (activeJob != null && activeJob.isActive) {
            sendError("Агент уже выполняется. Дождитесь ответа или нажмите Stop.")
            return
        }
        scope.launch {
            val packet = runCatching { collectReviewPacket(base) }.getOrNull()
            if (packet == null) {
                sendError("Не удалось собрать git diff для проверки изменений.")
                return@launch
            }
            if (packet.diff.isBlank()) {
                notify("AI Chat", "Нет изменений для проверки: рабочее дерево и ветка совпадают с базой.")
                return@launch
            }
            val prompt = LocalReview.buildPrompt(packet)
            val previous = snapshot()
            val freshProvider = providerForSession(previous)
            val fresh = ChatSession(
                id = UUID.randomUUID().toString(),
                title = "Проверка изменений",
                mode = ChatMode.CHAT.id,
                provider = freshProvider,
                model = previous.model.ifBlank { defaultModelFor(freshProvider) },
            )
            synchronized(lock) {
                session = fresh
                pendingAttachments = emptyList()
                activeToolGroups = null
            }
            alwaysAllowed.clear()
            sessionStore.setLastSessionId(fresh.id)
            emitSession(fresh)
            emitSettings()
            emit("contextCleared", JsonObject(emptyMap()))
            emitAttachments()
            emitQueue()
            emitSessions()
            stopRequested = false
            addUserMessageAndRun(prompt, ChatMode.CHAT.id, fresh.model, emptyList())
        }
    }

    /** Применить выбранные замечания review: запускает обычный прогон Agent с approval и чекпоинтом. */
    fun applyReview(messageId: String, indices: List<Int>) {
        val activeJob = currentJob
        if (activeJob != null && activeJob.isActive) {
            sendError("Агент уже выполняется. Дождитесь ответа или нажмите Stop.")
            return
        }
        val current = snapshot()
        val message = current.messages.firstOrNull { it.id == messageId }
        if (message == null || message.reviewComments.isEmpty()) {
            sendError("Замечания review не найдены: возможно, сообщение изменилось или сессия другая.")
            return
        }
        val distinctIndices = indices.filter { it in message.reviewComments.indices }.distinct()
        if (distinctIndices.isEmpty()) {
            sendError("Не выбрано ни одного замечания для применения.")
            return
        }
        val selected = distinctIndices.map { message.reviewComments[it] }
        val (applicable, rejected) = ReviewComments.filterApplicable(selected, project.basePath)
        if (applicable.isEmpty()) {
            sendError(
                "Все выбранные замечания отклонены: путь вне проекта или секретный (" +
                    rejected.joinToString(", ") { it.path } + ").",
            )
            return
        }
        val prompt = ReviewComments.buildApplyPrompt(applicable, rejected)
        emit(
            "reviewApplied",
            buildJsonObject {
                put("messageId", messageId)
                put("applied", applicable.size)
                put("rejected", rejected.size)
            },
        )
        stopRequested = false
        addUserMessageAndRun(prompt, ChatMode.AGENT.id, snapshot().model, emptyList())
    }

    private fun collectReviewPacket(base: String): ReviewPacket {
        DocumentSync.saveAll()
        val roots = gitRoots(base).ifEmpty { listOf(base) }
        val multi = roots.size > 1
        val status = roots.joinToString("\n") { root ->
            val statusText = runGit(listOf("status", "--porcelain"), root).orEmpty().trim()
            when {
                statusText.isEmpty() -> ""
                multi -> "## ${relativeRepoRoot(base, root)}\n$statusText"
                else -> statusText
            }
        }.trim()
        val branch = roots.joinToString(multi.takeIf { it }?.let { ", " } ?: "") { root ->
            val b = runGit(listOf("rev-parse", "--abbrev-ref", "HEAD"), root).orEmpty().trim()
            if (multi) "${relativeRepoRoot(base, root)}:$b" else b
        }
        if (status.isNotEmpty()) {
            val stats = mutableListOf<String>()
            val diffs = mutableListOf<String>()
            for (root in roots) {
                val stat = runGit(listOf("--no-pager", "diff", "HEAD", "--stat"), root).orEmpty()
                val diff = runGit(listOf("--no-pager", "diff", "HEAD"), root).orEmpty()
                if (stat.isBlank() && diff.isBlank()) continue
                val prefix = if (multi) "## ${relativeRepoRoot(base, root)}\n" else ""
                stats.add(prefix + stat)
                diffs.add(prefix + diff)
            }
            val (clipped, truncated) = LocalReview.clip(diffs.joinToString("\n"))
            return ReviewPacket(
                kind = "working-tree",
                branch = branch,
                base = "HEAD",
                stat = stats.joinToString("\n"),
                diff = clipped,
                truncated = truncated,
            )
        }
        for (root in roots) {
            val baseRef = listOf("origin/HEAD", "origin/main", "main", "master").firstOrNull { ref ->
                runGit(listOf("rev-parse", "--verify", "--quiet", ref), root) != null
            } ?: continue
            val stat = runGit(listOf("--no-pager", "diff", "$baseRef...HEAD", "--stat"), root).orEmpty()
            val diff = runGit(listOf("--no-pager", "diff", "$baseRef...HEAD"), root).orEmpty()
            val (clipped, truncated) = LocalReview.clip(diff)
            return ReviewPacket(
                kind = "branch",
                branch = branch,
                base = baseRef,
                stat = stat,
                diff = clipped,
                truncated = truncated,
            )
        }
        return ReviewPacket("branch", branch, null, "", "", false)
    }

    /** Запуск git без интерактивности с таймаутом; null, если команда не успешна. */
    private fun runGit(args: List<String>, workDir: String): String? {
        return runCatching {
            val process = ProcessBuilder(listOf(gitExecutable()) + args)
                .directory(File(workDir))
                .apply { environment()["GIT_PAGER"] = "cat" }
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            val readerThread = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { reader ->
                        output.append(reader.readText())
                    }
                }
            }.apply { isDaemon = true }
            readerThread.start()
            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@runCatching null
            }
            readerThread.join(1_000)
            if (process.exitValue() == 0) output.toString() else null
        }.getOrNull()
    }

    fun buildPlan() {
        val active = snapshot().activePlan ?: return
        val activeJob = currentJob
        if (activeJob != null && activeJob.isActive) {
            sendError("Агент уже выполняется. Дождитесь ответа или нажмите Stop.")
            return
        }
        val base = project.basePath
        val content = base?.let { PlanTools.readPlan(it, active.planPath) }
            .orEmpty()
            .ifBlank { active.overview.ifBlank { active.name } }
        stopRequested = true
        scope.launch {
            currentJob?.cancelAndJoin()
            val plan = active
            synchronized(lock) {
                session = session.copy(
                    mode = ChatMode.AGENT.id,
                    activePlan = plan.copy(status = "building"),
                    updatedAt = System.currentTimeMillis(),
                )
            }
            stopRequested = false
            saveSession()
            emitSession(snapshot())
            val instruction = buildString {
                append("Выполни план из файла ").append(plan.planPath).append(" шаг за шагом. ")
                append("После каждого шага обновляй прогресс через update_plan (todos со статусами pending/in_progress/completed).\n\n")
                append("---\n").append(content).append("\n---")
            }
            addUserMessageAndRun(instruction, ChatMode.AGENT.id, snapshot().model, emptyList())
        }
    }

    fun applyCode(code: String, language: String?) {
        if (code.isBlank()) return
        ApplicationManager.getApplication().invokeLater({
            val editor = FileEditorManager.getInstance(project).selectedTextEditor
            if (editor == null) {
                notify("AI Chat", "Нет открытого редактора для применения кода.")
                return@invokeLater
            }
            runCatching {
                WriteCommandAction.runWriteCommandAction(project) {
                    val document = editor.document
                    val selection = editor.selectionModel
                    if (selection.hasSelection()) {
                        document.replaceString(selection.selectionStart, selection.selectionEnd, code)
                    } else {
                        val offset = editor.caretModel.offset.coerceIn(0, document.textLength)
                        document.insertString(offset, code)
                    }
                }
            }.fold(
                onSuccess = { notify("AI Chat", "Код применён в активный редактор.") },
                onFailure = { notify("AI Chat", "Не удалось применить код: ${it.message ?: it.javaClass.simpleName}") },
            )
        })
    }

    private fun notify(title: String, content: String) {
        runCatching {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            Notifications.Bus.notify(group.createNotification(title, content, NotificationType.INFORMATION))
        }
    }

    // endregion

    // region Agent run

    private fun runAgent() {
        lastPauseReason = null
        untrustedContentInTurn = pendingUntrustedPrompt
        pendingUntrustedPrompt = false
        ephemeralNudges = emptyList()
        failedRunModels.clear()
        pendingFallbackFrom = null
        currentJob = scope.launch {
            var completedNormally = false
            try {
                emit("running", buildJsonObject { put("running", true) })
                sendStatus("thinking", "Думаю...")

                val status = ensureHubReady(force = false)
                emit("mcpStatus", mcpStatusJson(status))

                if (!isConfigured()) {
                    throw GatewayException(noProviderMessage())
                }
                resolveModelForRun()
                resolveToolPolicy()
                AgentLoop(this@ChatController).run()
                completedNormally = true
            } catch (e: CancellationException) {
                finalizeDanglingStreams()
            } catch (e: Exception) {
                val message = userFriendlyError(e)
                val finalized = finalizeDanglingStreams()
                sendError(message)
                if (!finalized) {
                    addErrorAssistantMessage(message)
                }
            } finally {
                activeToolGroups = null
                forceAllToolGroupsForRun = false
                ephemeralNudges = emptyList()
                finishPlanRun(completedNormally && lastPauseReason == null && !stopRequested)
                finalizeInterruptedToolCalls()
                emit("approvalsCleared", JsonObject(emptyMap()))
                emit("running", buildJsonObject { put("running", false) })
                sendStatus("idle", "")
                saveSession()
                emitSessions()
                emitRestorable()
                currentJob = null
                val pendingMcpRefresh = deferredMcpRefresh
                deferredMcpRefresh = false
                if (pendingMcpRefresh) {
                    scope.launch { refreshMcpInternal(force = true, reportErrors = false) }
                }
                val shouldDrain = completedNormally && lastPauseReason == null && !stopRequested &&
                    snapshot().queued.isNotEmpty()
                if (shouldDrain) drainNextQueued()
            }
        }
    }

    /** Закрывает незавершённые tool-call, чтобы карточка не залипала в статусе «выполняется». */
    private fun finalizeInterruptedToolCalls() {
        val updates = mutableListOf<Pair<String, UiToolCall>>()
        synchronized(lock) {
            val current = session
            var changed = false
            val updatedMessages = current.messages.map { message ->
                if (message.toolCalls.isEmpty()) return@map message
                var messageChanged = false
                val updatedCalls = message.toolCalls.map { call ->
                    if (call.status != "pending" && call.status != "running" && call.status != "awaiting_approval") {
                        return@map call
                    }
                    messageChanged = true
                    val awaiting = call.status == "awaiting_approval"
                    val closed = call.copy(
                        status = "error",
                        result = if (awaiting) {
                            "Подтверждение не получено: прогон остановлен."
                        } else {
                            "Выполнение прервано: прогон остановлен."
                        },
                        approvalState = if (awaiting) "rejected" else call.approvalState,
                    )
                    updates.add(message.id to closed)
                    closed
                }
                if (!messageChanged) return@map message
                changed = true
                message.copy(toolCalls = updatedCalls)
            }
            if (changed) {
                session = current.copy(messages = updatedMessages, updatedAt = System.currentTimeMillis())
                sessionStore.save(session)
            }
        }
        updates.forEach { (messageId, call) ->
            emit(
                "toolUpdate",
                buildJsonObject {
                    put("messageId", messageId)
                    put("toolCall", toolCallJson(call))
                },
            )
        }
    }

    private fun finishPlanRun(success: Boolean) {
        val plan = snapshot().activePlan ?: return
        if (plan.status != "building" || !success) return
        val updated = plan.copy(status = "built")
        synchronized(lock) {
            session = session.copy(activePlan = updated, updatedAt = System.currentTimeMillis())
        }
        saveSession()
        emit("planState", planStateJson(updated))
    }

    private suspend fun ensureHubReady(
        force: Boolean,
        onIdeStatus: ((HubStatus) -> Unit)? = null,
    ): HubStatus {
        val configPath = settings.state.projectMcpConfigPath
        val loadProject = settings.state.loadProjectMcpConfigs
        if (configPath != hubConfigPath || loadProject != hubLoadProjectConfigs) {
            val oldHub = hub
            hub = McpHub(project.basePath, configPath, loadProjectMcpConfigs = loadProject)
            hubConfigPath = configPath
            hubLoadProjectConfigs = loadProject
            runCatching { oldHub.close() }
        }
        val status = hub.ensureReady(settings.state.mcpServerUrl, force, onIdeStatus)
        emitSettings()
        return status
    }

    private suspend fun refreshModelsInternal(silent: Boolean) {
        val ready = readyProviderIds()
        if (ready.isEmpty()) {
            cachedModels.clear()
            detectedContextWindows.clear()
            emitModels()
            return
        }
        val previousKeys = detectedContextWindows.keys.toSet()
        var firstError: Exception? = null
        val failedProviders = mutableListOf<String>()
        for (providerId in ready) {
            try {
                val details = gatewayClientInternal(providerId).listModelDetails()
                cachedModels[providerId] = details.map { it.id }
                previousKeys.filter { ModelKeys.providerIdOf(it) == providerId }.forEach { detectedContextWindows.remove(it) }
                details.forEach { model ->
                    model.contextWindow?.let {
                        detectedContextWindows[ModelKeys.composite(providerId, model.id)] = it
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                firstError = firstError ?: e
                failedProviders.add(providerId)
            }
        }
        cachedModels.keys.retainAll(ready.toSet())
        val modelUpdated = normalizeSessionModel()
        emitModels()
        if (modelUpdated) emitSession(snapshot())
        if (!silent && firstError != null) {
            val current = currentProviderId()
            if (current in failedProviders || ready.size == 1) sendError(userFriendlyError(firstError))
        }
    }

    private fun noProviderMessage(): String =
        "Нет настроенного провайдера. Откройте Settings | Tools | AI Chat и укажите API-ключ или Base URL."

    private suspend fun refreshMcpInternal(force: Boolean, reportErrors: Boolean) {
        if (force && currentJob?.isActive == true) {
            // Force-reconnect рвёт IDE/external-соединения и подменяет registry посреди прогона.
            deferredMcpRefresh = true
            return
        }
        try {
            val status = ensureHubReady(force) { ideStatus ->
                emit("mcpStatus", mcpStatusJson(ideStatus))
            }
            emit("mcpStatus", mcpStatusJson(status))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (reportErrors) {
                sendError(userFriendlyError(e))
            } else {
                val fallback = HubStatus(
                    ide = IdeMcpStatus(false, message = userFriendlyError(e)),
                    servers = hub.externalManager.statuses(),
                )
                emit("mcpStatus", mcpStatusJson(fallback))
            }
        }
    }

    private suspend fun resolveModelForRun(): String {
        val providerId = providerForSession(snapshot())
        activeRunProvider = providerId
        val problem = ProviderRuntime.readinessProblem(
            providerId,
            configFor(providerId),
            apiKeys()[providerId].orEmpty(),
        )
        if (problem != null) throw GatewayException(problem)
        var selected = selectedModelFor(snapshot())
        val compositeSelected = ModelKeys.composite(providerId, selected)
        val needsModelList = selected.isBlank() ||
            (selected != AUTO_MODEL && compositeSelected in disabledModelIds())
        if (needsModelList) {
            val details = gatewayClientInternal(providerId).listModelDetails()
            cachedModels[providerId] = details.map { it.id }
            detectedContextWindows.keys
                .filter { ModelKeys.providerIdOf(it) == providerId }
                .forEach { detectedContextWindows.remove(it) }
            details.forEach { model ->
                model.contextWindow?.let {
                    detectedContextWindows[ModelKeys.composite(providerId, model.id)] = it
                }
            }
            normalizeSessionModel()
            selected = selectedModelFor(snapshot())
            emitModels()
        }
        if (selected.isBlank()) {
            throw GatewayException("Выберите модель: провайдер не вернул список моделей.")
        }
        if (selected != AUTO_MODEL) {
            val enabled = enabledModels(providerId)
            if (enabled.isNotEmpty() && selected !in enabled) {
                selected = fallbackModel(enabled, providerId).ifBlank { enabled.first() }
            }
        } else {
            sendStatus("thinking", "Auto выбирает модель...")
            val resolved = resolveAutoModel(providerId)
            activeRunModel = resolved
            activeRunProvider = providerId
            autoResolvedModel = resolved
            autoResolvePending = true
            return resolved
        }
        activeRunModel = selected
        activeRunProvider = providerId
        autoResolvedModel = null
        autoResolvePending = false
        if (snapshot().model != selected) {
            synchronized(lock) {
                session = session.copy(
                    provider = providerId,
                    model = selected,
                    updatedAt = System.currentTimeMillis(),
                )
            }
            emitModels()
        }
        return selected
    }

    private suspend fun resolveAutoModel(providerId: String): String {
        val pool = autoPool(providerId)
        if (pool.isEmpty()) {
            throw GatewayException("Auto: нет доступных моделей у провайдера.")
        }
        if (pool.size == 1) return pool.first().model
        val messages = snapshot().messages
        val lastUser = messages.lastOrNull { it.role == "user" }
        val requireVision = lastUser?.attachments?.any { it.kind == "image" } == true
        val threadTokens = estimatePromptTokens()
        val candidates = AutoModelRouter.filterCandidates(pool, threadTokens, requireVision).ifEmpty { pool }
        val router = AutoModelRouter.pickRouterModel(candidates)
        if (router != null) {
            val task = lastUser?.content.orEmpty()
            val userTurns = messages.count { it.role == "user" }
            val recentTools = messages.asReversed()
                .firstOrNull { it.role == "assistant" && it.toolCalls.isNotEmpty() }
                ?.toolCalls?.map { it.rawName.ifBlank { it.exposedName } }?.takeLast(6).orEmpty()
            val windows = pool.associate { it.model to it.contextWindow }
            val reply = runCatching {
                withTimeoutOrNull(AUTO_ROUTER_TIMEOUT_MS) {
                    val client = gatewayClientInternal(providerId)
                    val content = StringBuilder()
                    val listener = object : ChatStreamListener {
                        override fun onContentDelta(text: String) {
                            content.append(text)
                        }
                    }
                    val request = ChatCompletionRequest(
                        model = router.model,
                        messages = listOf(
                            GatewayMessage("system", "You are a model router. Answer with JSON only."),
                            GatewayMessage(
                                "user",
                                AutoModelRouter.buildRouterPrompt(
                                    task = task,
                                    candidates = candidates.map { it.model },
                                    userTurns = userTurns,
                                    recentTools = recentTools,
                                    hasImage = requireVision,
                                    windows = windows,
                                    threadTokens = threadTokens,
                                ),
                            ),
                        ),
                        stream = true,
                        streamOptions = StreamOptions(includeUsage = true),
                        maxTokens = 200,
                        reasoningEffort = null,
                    )
                    client.streamChat(request, listener)
                    content.toString()
                }
            }.getOrNull()
            val picked = reply?.let { AutoModelRouter.parseRouterReply(it, candidates.map { entry -> entry.model }) }
            if (picked != null) return picked
        }
        val fallback = AutoModelRouter.pickFallbackModel(candidates, requireVision)
            ?: AutoModelRouter.pickFallbackModel(pool, requireVision)
        return fallback?.model ?: throw GatewayException("Auto: не удалось выбрать модель.")
    }

    private suspend fun resolveToolPolicy() {
        val current = snapshot()
        val mode = ChatMode.fromId(current.mode)
        val available = availableToolGroups()
        val availableIds = available.mapTo(LinkedHashSet()) { it.id }
        val lastUser = current.messages.lastOrNull { it.role == "user" }
        if (mode == ChatMode.CHAT || available.isEmpty()) {
            applyToolPolicy(
                ToolPolicy(
                    groups = emptySet(),
                    source = ToolNeedSource.HEURISTIC,
                    reason = if (mode == ChatMode.CHAT) "chat mode has no tools" else "no mcp tool groups connected",
                ),
            )
            return
        }
        val previousGroups = current.toolGroups.orEmpty().filterTo(LinkedHashSet()) { it in availableIds }
        val lastToolGroups = lastUsedToolGroups(current, availableIds)
        if (forceAllToolGroupsForRun) {
            forceAllToolGroupsForRun = false
            applyToolPolicy(ToolPolicy(availableIds, ToolNeedSource.HEURISTIC, "forced for slash command"))
            return
        }
        val buildingPlan = current.activePlan?.status == "building"
        val userText = lastUser?.content.orEmpty()
        val policy = when (
            val result = ToolNeedAnalyzer.heuristic(
                mode = mode,
                userText = userText,
                attachments = lastUser?.attachments.orEmpty(),
                previousGroups = previousGroups,
                availableGroups = available,
                lastToolGroups = lastToolGroups,
                buildingPlan = buildingPlan,
            )
        ) {
            is ToolNeedResult.Decided -> ToolPolicy(result.groups, result.source, result.reason)
            is ToolNeedResult.Ambiguous -> resolveToolPolicyWithRouter(mode, userText, available, availableIds)
        }
        applyToolPolicy(policy)
    }

    private suspend fun resolveToolPolicyWithRouter(
        mode: ChatMode,
        userText: String,
        groups: List<ToolGroupInfo>,
        availableIds: Set<String>,
    ): ToolPolicy {
        sendStatus("thinking", "Проверяю, нужны ли инструменты...")
        val reply = runCatching {
            withTimeoutOrNull(TOOL_ROUTER_TIMEOUT_MS) {
                val client = gatewayClientInternal(currentProviderId())
                val content = StringBuilder()
                val listener = object : ChatStreamListener {
                    override fun onContentDelta(text: String) {
                        content.append(text)
                    }
                }
                val request = ChatCompletionRequest(
                    model = toolRouterModel(),
                    messages = listOf(
                        GatewayMessage("system", "You are a tool router. Answer with JSON only."),
                        GatewayMessage("user", ToolNeedAnalyzer.buildRouterPrompt(mode, groups, userText)),
                    ),
                    stream = true,
                    streamOptions = StreamOptions(includeUsage = true),
                    maxTokens = TOOL_ROUTER_MAX_TOKENS,
                    reasoningEffort = null,
                )
                client.streamChat(request, listener)
                content.toString()
            }
        }.getOrNull()
        return ToolNeedAnalyzer.resolveRouterReply(reply, availableIds)
    }

    private fun toolRouterModel(): String {
        val pool = autoPool()
        AutoModelRouter.pickRouterModel(pool)?.model?.let { return it }
        val current = currentModel()
        if (current.isNotBlank() && current != AUTO_MODEL) return current
        return selectedModelFor(snapshot()).ifBlank { current }
    }

    private fun applyToolPolicy(policy: ToolPolicy) {
        activeToolGroups = policy.groups
        synchronized(lock) {
            session = session.copy(toolGroups = policy.groups.toList())
        }
        saveSession()
        emitSettings()
    }

    private fun lastUsedToolGroups(current: ChatSession, availableIds: Set<String>): Set<String> {
        val lastWithCalls = current.messages.asReversed()
            .firstOrNull { it.role == "assistant" && it.toolCalls.isNotEmpty() }
            ?: return emptySet()
        return lastWithCalls.toolCalls.asSequence()
            .map { it.serverId }
            .filter { it != PlanTools.SERVER_ID && it in availableIds }
            .toSet()
    }

    private fun availableToolGroups(): List<ToolGroupInfo> {
        val tools = hub.registry.allTools
        val groups = linkedMapOf<String, ToolGroupInfo>()
        val ideTools = tools.filter { it.serverId == "ide" }
        if (ideTools.isNotEmpty()) {
            groups[ToolNeedAnalyzer.IDE_GROUP] = ToolGroupInfo(
                id = ToolNeedAnalyzer.IDE_GROUP,
                label = "JetBrains IDE",
                hint = "чтение и поиск файлов, диагностика, редактирование, терминал, git",
                toolCount = ideTools.size,
            )
        }
        tools.filter { it.serverId != "ide" }.groupBy { it.serverId }.forEach { (serverId, serverTools) ->
            val label = serverTools.firstOrNull()?.serverLabel?.ifBlank { null } ?: serverId
            groups[serverId] = ToolGroupInfo(
                id = serverId,
                label = label,
                hint = externalGroupHint(serverId, label),
                toolCount = serverTools.size,
            )
        }
        return groups.values.toList()
    }

    private fun externalGroupHint(serverId: String, label: String): String {
        val haystack = "$serverId $label".lowercase()
        return when {
            listOf("figma", "фигм").any { it in haystack } -> "Figma: макеты, дизайн-система, скриншоты, комментарии"
            listOf("jira", "confluence", "atlassian", "wiki").any { it in haystack } -> "Jira и Confluence"
            else -> "внешний MCP-сервер"
        }
    }

    private suspend fun gatewayClientInternal(providerId: String = currentProviderId()): OpenAiGatewayClient {
        val keys = apiKeys()
        val configs = ProviderRuntime.effectiveConfigs(ProviderConfigStore.parse(settings.state.providerConfigs), keys)
        val apiKey = keys[providerId].orEmpty()
        ProviderRuntime.readinessProblem(providerId, configs[providerId], apiKey)?.let { problem ->
            throw GatewayException(problem)
        }
        val connection = ProviderRuntime.connection(providerId, configs[providerId], apiKey)
            ?: throw GatewayException("Не удалось собрать подключение провайдера ${ProviderRegistry.titleOf(providerId)}.")
        val cacheKey = connection.cacheKey
        cachedClient?.let { cached ->
            if (cached.first == cacheKey) return cached.second
            cached.second.close()
        }
        val client = connection.createClient(feature = "Chat")
        cachedClient = cacheKey to client
        return client
    }

    private fun selectedModelFor(s: ChatSession): String {
        val providerId = providerForSession(s)
        val enabled = enabledModels(providerId)
        val defaultModel = defaultModelFor(providerId)
        if (enabled.isEmpty()) {
            return s.model.ifBlank { defaultModel }
        }
        val enabledSet = enabled.toSet()
        val current = s.model.trim()
        val sameProvider = s.provider == providerId || s.provider.isBlank()
        if (sameProvider && current.isNotBlank() && (current == AUTO_MODEL || current in enabledSet)) return current
        if (defaultModel.isNotBlank() && (defaultModel == AUTO_MODEL || defaultModel in enabledSet)) {
            return defaultModel
        }
        return enabled.firstOrNull().orEmpty()
    }

    private fun windowFor(model: String, providerId: String = currentProviderId()): Int {
        val composite = ModelKeys.composite(providerId, model)
        return modelOverrideFor(model, providerId)?.contextWindow ?: ModelContextWindows.resolve(
            composite,
            manualContextWindows(),
            detectedContextWindows,
            settings.state.contextWindowTokens,
        )
    }

    private fun resolveWindow(model: String, providerId: String = currentProviderId()): Int =
        if (model == AUTO_MODEL) {
            val fallback = AutoModelRouter.pickFallbackModel(autoPool(providerId))?.model
            if (fallback != null) windowFor(fallback, providerId) else settings.state.contextWindowTokens
        } else {
            windowFor(model, providerId)
        }

    private fun contextOverheadTokensFor(mode: ChatMode): Int = contextBreakdownFor(mode).total

    private fun currentUserText(): String =
        snapshot().messages.lastOrNull { it.role == "user" }?.content.orEmpty()

    private fun projectGuidelinesBlock(): String =
        ProjectRules.collectBlock(project.basePath, currentUserText(), settings.state.personalRules)

    private fun skillsBlock(): String =
        AgentSkills.collectBlock(project.basePath, currentUserText())

    private fun commandsBlock(): String =
        SlashCommands.collectBlock(project.basePath, currentUserText())

    private fun memoryBlock(mode: ChatMode): String {
        if (mode != ChatMode.AGENT) return ""
        return MemoryStore.formatPrompt(
            memoryRepository.loadUser(),
            memoryRepository.loadWorkspace(),
            currentUserText(),
        )
    }

    private fun contextBreakdownFor(mode: ChatMode): TokenEstimator.ContextOverhead {
        val systemPrompt = SystemPrompts.systemPrompt(
            contextCollector.systemInfo(),
            mode,
            projectGuidelinesBlock(),
            skillsBlock(),
            memoryBlock(mode),
            commandsBlock(),
        )
        val groups = toolGroupsForContext(mode)
        val builtinJson = encodeTools(if (builtinToolsAllowed(mode, groups)) builtinToolsFor(mode) else emptyList())
        val mcpJson = encodeTools(hub.registry.openAiTools(mode, groups))
        return TokenEstimator.estimateContextOverhead(systemPrompt, builtinJson, mcpJson)
    }

    private fun encodeTools(tools: List<OpenAiToolDef>): String =
        runCatching {
            json.encodeToString(ListSerializer(OpenAiToolDef.serializer()), tools)
        }.getOrDefault("")

    private fun allowUpdatePlan(mode: ChatMode): Boolean =
        mode == ChatMode.PLAN || (mode == ChatMode.AGENT && snapshot().activePlan?.status == "building")

    private fun emitModels() {
        emit(
            "models",
            buildJsonObject {
                put("models", modelsArray())
                put("selected", selectedModelFor(snapshot()))
                put("selectedProvider", providerForSession(snapshot()))
                modelSettingsJson().forEach { (key, value) -> put(key, value) }
            },
        )
    }

    private fun modelsArray(): JsonArray = JsonArray(
        readyProviderIds().flatMap { providerId ->
            val title = ProviderRegistry.titleOf(providerId)
            val defaultModel = defaultModelFor(providerId)
            enabledModels(providerId).flatMap { model ->
                val label = if (model == defaultModel) "$title · $model (по умолчанию)" else "$title · $model"
                listOf(
                    buildJsonObject {
                        put("provider", providerId)
                        put("providerTitle", title)
                        put("model", model)
                        put("label", label)
                        put("key", ModelKeys.composite(providerId, model))
                    },
                )
            }
        },
    )

    private fun commandsArray(): JsonArray =
        JsonArray(
            SlashCommands.allCommands(project.basePath).map { command ->
                buildJsonObject {
                    put("name", command.name)
                    put("description", command.description)
                    put("builtin", command.builtin)
                }
            },
        )

    private fun hasUserMessage(session: ChatSession): Boolean =
        session.messages.any { it.role == "user" }

    private fun sessionsArray(): JsonArray {
        val current = snapshot()
        val persisted = sessionStore.summaries()
        val all = if (!hasUserMessage(current) || persisted.any { it.id == current.id }) {
            persisted
        } else {
            listOf(SessionSummary(current.id, current.title, current.updatedAt, current.pinned, current.folderId)) + persisted
        }
        return JsonArray(all.map { json.encodeToJsonElement(SessionSummary.serializer(), it) })
    }

    private fun foldersArray(): JsonArray {
        val folders = sessionStore.folders()
        return JsonArray(folders.map { json.encodeToJsonElement(ChatFolder.serializer(), it) })
    }

    private fun emitSessions() {
        val current = snapshot()
        emit(
            "sessions",
            buildJsonObject {
                put("sessions", sessionsArray())
                put("folders", foldersArray())
                put("activeId", current.id)
            },
        )
    }

    private fun emitSession(s: ChatSession) {
        emit(
            "session",
            buildJsonObject {
                put("session", sessionJson(s))
                put("restorable", restorableJson())
                put("changes", changesJson(s))
            },
        )
    }

    private fun restorableCheckpoints(sessionId: String, messages: List<ChatMessageRecord>): List<String> =
        messages.filter { it.role == "user" }.mapNotNull { it.checkpointId }
            .filter { checkpointStore.hasEntries(sessionId, it) }

    private fun restorableJson(): JsonArray {
        val current = snapshot()
        return JsonArray(restorableCheckpoints(current.id, current.messages).map { JsonPrimitive(it) })
    }

    private fun emitRestorable() {
        emit(
            "restorable",
            buildJsonObject {
                put("ids", restorableJson())
                put("changes", changesJson(snapshot()))
            },
        )
    }

    private fun pendingChangeCheckpoints(s: ChatSession): List<String> {
        val accepted = s.acceptedChangeCheckpoints.toSet()
        return s.messages
            .filter { it.role == "user" }
            .mapNotNull { it.checkpointId }
            .filter { it !in accepted }
            .distinct()
    }

    private fun changesJson(s: ChatSession): JsonArray {
        val pending = pendingChangeCheckpoints(s)
        if (pending.isEmpty()) return JsonArray(emptyList())
        val files = checkpointStore.changedFiles(s.id, pending)
        return JsonArray(
            files.map { file ->
                buildJsonObject {
                    put("path", file.relativePath)
                    put("status", file.status)
                    if (file.conflicted) put("conflicted", true)
                }
            },
        )
    }

    private fun emitQueue() {
        val queue = snapshot().queued
        emit("queue", buildJsonObject { put("queue", queueArray(queue)) })
    }

    private fun queueArray(list: List<QueuedMessageRecord>): JsonArray =
        JsonArray(list.map { json.encodeToJsonElement(QueuedMessageRecord.serializer(), it) })

    private fun planStateJson(state: ActivePlanState): JsonObject = buildJsonObject {
        put("planPath", state.planPath)
        put("name", state.name)
        put("overview", state.overview)
        put("status", state.status)
        state.progressLabel?.let { put("progressLabel", it) } ?: put("progressLabel", JsonNull)
        put("completedTodos", state.completedTodos)
        put("totalTodos", state.totalTodos)
    }

    private fun mcpStatusJson(status: HubStatus): JsonObject = buildJsonObject {
        put("ideConnected", status.ide.connected)
        put("ideMessage", status.ide.message)
        put(
            "servers",
            JsonArray(
                status.servers.map { server ->
                    buildJsonObject {
                        put("name", server.name)
                        put("connected", server.connected)
                        put("toolCount", server.toolCount)
                        server.error?.let { put("error", it) }
                    }
                },
            ),
        )
    }

    private fun sessionJson(s: ChatSession): JsonElement =
        json.encodeToJsonElement(ChatSession.serializer(), s)

    private fun messagesArray(messages: List<ChatMessageRecord>): JsonArray =
        JsonArray(messages.map { messageJson(it) })

    private fun messageJson(m: ChatMessageRecord): JsonElement =
        json.encodeToJsonElement(ChatMessageRecord.serializer(), m)

    private fun toolCallJson(call: UiToolCall): JsonElement =
        json.encodeToJsonElement(UiToolCall.serializer(), call)

    private fun emit(type: String, payload: JsonElement) {
        ui.post(type, payload)
    }

    private fun sendError(message: String) {
        emit("error", buildJsonObject { put("message", message) })
    }

    private fun sendStatus(status: String, message: String) {
        emit(
            "assistantStatus",
            buildJsonObject {
                put("status", status)
                put("message", message)
            },
        )
    }

    private fun saveIfNotEmptyLocked() {
        if (session.messages.isNotEmpty()) {
            sessionStore.save(session)
            sessionStore.setLastSessionId(session.id)
        }
    }

    private fun saveSession() {
        synchronized(lock) {
            session = session.copy(updatedAt = System.currentTimeMillis())
            if (session.messages.isNotEmpty() || session.id.isNotBlank()) {
                sessionStore.save(session)
            }
            if (session.messages.isNotEmpty()) {
                sessionStore.setLastSessionId(session.id)
            }
        }
    }

    private fun finalizeDanglingStreams(): Boolean {
        flushPendingDeltas()
        val ids = streaming.keys.toList()
        var finalizedAny = false
        var removedAny = false
        for (id in ids) {
            val buffer = streaming.remove(id) ?: continue
            val content = buffer.content.toString()
            val reasoning = buffer.reasoning.toString().ifBlank { null }
            if (content.isBlank() && reasoning == null) {
                // Пустой placeholder после ошибки/отмены не должен оставаться в ленте
                // и показывать бесконечные точки «в процессе».
                val removed = synchronized(lock) {
                    val current = session
                    val index = current.messages.indexOfFirst { it.id == id }
                    if (index < 0) return@synchronized false
                    val updated = current.messages.toMutableList().also { it.removeAt(index) }
                    session = current.copy(messages = updated, updatedAt = System.currentTimeMillis())
                    sessionStore.save(session)
                    true
                }
                if (removed) removedAny = true
                continue
            }
            val record = synchronized(lock) {
                val current = session
                val index = current.messages.indexOfFirst { it.id == id }
                if (index < 0) return@synchronized null
                val message = current.messages[index].copy(
                    content = content,
                    reasoning = reasoning,
                    durationMs = (System.currentTimeMillis() - buffer.startedAt).coerceAtLeast(1),
                )
                val updated = current.messages.toMutableList().also { it[index] = message }
                session = current.copy(messages = updated, updatedAt = System.currentTimeMillis())
                sessionStore.save(session)
                message
            } ?: continue
            emit(
                "messageCompleted",
                buildJsonObject {
                    put("messageId", id)
                    put("message", messageJson(record))
                },
            )
            finalizedAny = true
        }
        if (removedAny) {
            val current = snapshot()
            emit(
                "transcript",
                buildJsonObject {
                    put("messages", messagesArray(current.messages))
                    put("sessionId", current.id)
                },
            )
        }
        return finalizedAny
    }

    private fun addErrorAssistantMessage(message: String) {
        val record = ChatMessageRecord(
            id = UUID.randomUUID().toString(),
            role = "assistant",
            content = "Ошибка: $message",
            isError = true,
        )
        synchronized(lock) {
            session = session.copy(
                messages = session.messages + record,
                updatedAt = System.currentTimeMillis(),
            )
            sessionStore.save(session)
            sessionStore.setLastSessionId(session.id)
        }
        emit("messageAdded", buildJsonObject { put("message", messageJson(record)) })
    }

    private fun userFriendlyError(error: Throwable): String {
        if (error is GatewayException) {
            val providerTitle = ProviderRegistry.titleOf(currentProviderId())
            logger.info("LLM provider error ($providerTitle): ${error.message}", error)
            val text = GatewayErrorMessages.friendly(error)
            return if (text.startsWith(providerTitle)) text else "$providerTitle: $text"
        }
        return GatewayErrorMessages.friendly(error)
    }

    private fun estimatePromptTokens(current: ChatSession = snapshot()): Int {
        val mode = ChatMode.fromId(current.mode)
        return (contextOverheadTokensFor(mode) + TokenEstimator.estimateMessages(current.messages)).coerceAtLeast(1)
    }

    private fun estimateCompletionTokens(result: ChatResult): Int {
        val chars = result.content.length + result.reasoningContent.length
        return (chars / 4).coerceAtLeast(1)
    }

    private fun buildMessagesFrom(current: ChatSession, modelOverride: String? = null): List<GatewayMessage> {
        val messages = mutableListOf<GatewayMessage>()
        val mode = ChatMode.fromId(current.mode)
        val model = modelOverride ?: activeRunModel ?: selectedModelFor(current)
        val vision = visionFor(model)
        messages.add(
            GatewayMessage(
                role = "system",
                content = SystemPrompts.systemPrompt(
                    contextCollector.systemInfo(),
                    mode,
                    projectGuidelinesBlock(),
                    skillsBlock(),
                    memoryBlock(mode),
                    commandsBlock(),
                ),
            ),
        )
        current.messages.forEach { message ->
            when (message.role) {
                "user" -> messages.add(buildUserMessage(message, vision))
                "context_summary" -> messages.add(
                    GatewayMessage(role = "user", content = ContextCompactor.SUMMARY_PREFIX + message.content),
                )
                "restore_note" -> messages.add(
                    GatewayMessage(role = "user", content = "[RESTORE NOTE]\n" + message.content),
                )
                "assistant" -> {
                    if (message.isError || message.pauseReason != null) return@forEach
                    val toolCalls = message.toolCalls.map { call ->
                        GatewayToolCall(
                            id = call.id,
                            function = GatewayFunctionCall(name = call.exposedName, arguments = call.arguments),
                        )
                    }
                    messages.add(
                        GatewayMessage(
                            role = "assistant",
                            content = message.content,
                            reasoningContent = message.reasoning?.ifBlank { null },
                            toolCalls = toolCalls.ifEmpty { null },
                        ),
                    )
                    message.toolCalls.forEach { call ->
                        val rawResult = call.result ?: when (call.status) {
                            "rejected" -> "Tool call rejected by user."
                            "pending", "awaiting_approval", "running" -> "Tool call did not complete."
                            else -> "(empty result)"
                        }
                        val content = rawResult.ifBlank { "(empty result)" }
                        val source = UntrustedPolicy.sourceFor(
                            serverId = call.serverId,
                            toolName = call.rawName.ifBlank { call.exposedName },
                            argumentsJson = call.arguments,
                            projectBasePath = project.basePath,
                        )
                        val fenced = if (source != null) {
                            UntrustedContent.wrap(source.label, content, source)
                        } else {
                            content
                        }
                        messages.add(
                            GatewayMessage(
                                role = "tool",
                                content = fenced,
                                toolCallId = call.id,
                            ),
                        )
                    }
                }
            }
        }
        // Скрытые nudge-сообщения живут только в этом запросе и не попадают в историю.
        ephemeralNudges.forEach { nudge ->
            messages.add(GatewayMessage(role = "user", content = nudge))
        }
        val window = resolveWindow(model)
        val reserve = TokenEstimator.reserveOutputTokens(effectiveMaxOutputTokens(model), window)
        val breakdown = contextBreakdownFor(mode)
        val trimmed = ProviderMessageTrimmer.trimToWindow(
            messages = messages,
            window = window,
            reserve = reserve,
            extraOverheadTokens = breakdown.tools + breakdown.mcp,
            calibration = calibratorFor(model).calibration,
        )
        return trimmed
    }

    private fun buildUserMessage(message: ChatMessageRecord, supportsVision: Boolean): GatewayMessage {
        val attachments = message.attachments.ifEmpty {
            if (!message.contextText.isNullOrBlank()) {
                listOf(
                    ChatAttachment(
                        id = "legacy",
                        kind = "file",
                        label = message.contextLabel ?: "current file/selection",
                        content = message.contextText,
                    ),
                )
            } else {
                emptyList()
            }
        }
        val text = buildString {
            append(message.content)
            for (attachment in attachments) {
                if (attachment.kind == "image") continue
                if (attachment.content.isNullOrBlank()) continue
                append("\n\n[Attached: ").append(attachment.label)
                if (!attachment.path.isNullOrBlank() && !attachment.label.startsWith(attachment.path)) {
                    append(" (").append(attachment.path).append(")")
                }
                append("]\n```\n").append(attachment.content).append("\n```")
            }
        }
        val images = attachments.filter { it.kind == "image" && !it.dataUrl.isNullOrBlank() }
        if (images.isEmpty() || !supportsVision) {
            if (images.isNotEmpty()) {
                return GatewayMessage(
                    role = "user",
                    content = "$text\n\n[Прикреплено изображений: ${images.size}; текущая модель не поддерживает изображения]",
                )
            }
            return GatewayMessage(role = "user", content = text)
        }
        val parts = buildJsonArray {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", text)
                },
            )
            images.forEach { image ->
                add(
                    buildJsonObject {
                        put("type", "image_url")
                        put(
                            "image_url",
                            buildJsonObject { put("url", image.dataUrl) },
                        )
                    },
                )
            }
        }
        return GatewayMessage(role = "user", content = parts)
    }

    override fun dispose() {
        stop()
        scope.cancel()
        val hubToClose = hub
        // Закрытие MCP-соединений suspend-ное: не блокируем EDT в dispose, делаем в фоне.
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { runBlocking { hubToClose.close() } }
        }
        runCatching { cachedClient?.second?.close() }
        cachedClient = null
    }

    // region AgentLoopHost

    override fun maxRunTokens(): Int = settings.state.maxRunTokens

    override fun currentModel(): String =
        activeRunModel ?: snapshot().model.ifBlank { selectedModelFor(snapshot()) }

    override fun currentMode(): ChatMode = ChatMode.fromId(snapshot().mode)

    override fun maxTokens(): Int? = effectiveMaxOutputTokens(currentModel()).takeIf { it > 0 }

    override fun reasoningEffort(): String? {
        val providerId = currentProviderId()
        val rawEfforts = manualReasoningEfforts().entries
            .filter { ModelKeys.providerIdOf(it.key) == providerId }
            .associate { ModelKeys.modelOf(it.key) to it.value }
        return ModelReasoningEfforts.requestEffort(
            currentModel(),
            rawEfforts,
            { model -> reasoningCapabilitiesFor(model, providerId) },
        )
    }

    override suspend fun gatewayClient(): OpenAiGatewayClient = gatewayClientInternal()

    override fun buildMessages(): List<GatewayMessage> = buildMessagesFrom(snapshot())

    override fun openAiTools(mode: ChatMode): List<OpenAiToolDef> {
        val groups = activeGroupsForRun()
        val mcpTools = hub.registry.openAiTools(mode, groups)
        val builtin = if (builtinToolsAllowed(mode, groups)) builtinToolsFor(mode) else emptyList()
        return mcpTools + builtin
    }

    private fun activeGroupsForRun(): Set<String>? =
        activeToolGroups ?: snapshot().toolGroups?.toSet()

    private fun toolGroupsForContext(mode: ChatMode): Set<String>? {
        if (mode == ChatMode.CHAT) return emptySet()
        return activeGroupsForRun()
    }

    private fun builtinToolsAllowed(mode: ChatMode, groups: Set<String>?): Boolean =
        mode == ChatMode.PLAN || groups == null || groups.isNotEmpty() || snapshot().activePlan?.status == "building"

    private fun builtinToolsFor(mode: ChatMode): List<OpenAiToolDef> {
        val tools = mutableListOf<McpTool>()
        tools.addAll(PlanTools.toolsFor(mode, allowUpdatePlan(mode)))
        MemoryTools.find(MemoryTools.SAVE_MEMORY, mode)?.let { tools.add(it) }
        return tools.map { tool ->
            OpenAiToolDef(
                function = OpenAiFunctionDef(
                    name = tool.exposedName,
                    description = tool.description,
                    parameters = tool.inputSchema,
                ),
            )
        }
    }

    override fun toolByExposedName(name: String): McpTool? {
        val mode = currentMode()
        val groups = activeGroupsForRun()
        if (builtinToolsAllowed(mode, groups)) {
            PlanTools.find(name, mode, allowUpdatePlan(mode))?.let { return it }
            MemoryTools.find(name, mode)?.let { return it }
        }
        val tool = hub.registry.find(name) ?: return null
        if (groups == null || tool.serverId in groups) return tool
        return null
    }

    override fun prepareArguments(tool: McpTool, arguments: JsonObject): JsonObject =
        if (tool.serverId == PlanTools.SERVER_ID) {
            arguments
        } else {
            hub.registry.prepareArguments(tool, arguments, project.basePath)
        }

    override fun emitStatus(status: String, text: String) = sendStatus(status, text)

    override fun emitError(message: String) = sendError(message)

    override suspend fun fallbackModelAfterFailure(failedModel: String, error: GatewayException): String? {
        failedRunModels.add(failedModel)
        val failed = failedRunModels.toSet()
        val providerId = currentProviderId()
        val candidates = enabledModels(providerId)
            .filter { it != AUTO_MODEL && ModelCapabilities.isChatModel(it) && it !in failed }
        if (candidates.isEmpty()) return null
        val defaultModel = defaultModelFor(providerId)
        if (defaultModel.isNotBlank() && defaultModel != AUTO_MODEL && defaultModel in candidates) {
            return defaultModel
        }
        val pool = AutoModelRouter.enrich(
            models = candidates,
            windowOf = { windowFor(it, providerId) },
            visionOf = { visionFor(it, providerId) },
            reasoningOf = { reasoningCapabilitiesFor(it, providerId) },
        )
        return AutoModelRouter.pickFallbackModel(pool)?.model ?: candidates.first()
    }

    override fun onModelFallback(failedModel: String, nextModel: String) {
        activeRunModel = nextModel
        pendingFallbackFrom = failedModel
        val autoMode = snapshot().model.trim() == AUTO_MODEL
        if (autoMode) {
            autoResolvedModel = nextModel
            autoResolvePending = true
            return
        }
        val updated = synchronized(lock) {
            if (session.model == nextModel) {
                false
            } else {
                session = session.copy(model = nextModel, updatedAt = System.currentTimeMillis())
                saveIfNotEmptyLocked()
                true
            }
        }
        if (updated) {
            emitSession(snapshot())
        }
        emitModels()
    }

    override fun onAssistantRetry(messageId: String) {
        flushPendingDeltas()
        streaming.remove(messageId)
        synchronized(deltaLock) {
            pendingDeltaBatches.remove(messageId)
        }
        val removed = synchronized(lock) {
            val current = session
            val index = current.messages.indexOfFirst { it.id == messageId }
            if (index < 0) return@synchronized false
            val updated = current.messages.toMutableList().also { it.removeAt(index) }
            session = current.copy(messages = updated, updatedAt = System.currentTimeMillis())
            true
        }
        if (removed) {
            val current = snapshot()
            emit(
                "transcript",
                buildJsonObject {
                    put("messages", messagesArray(current.messages))
                    put("sessionId", current.id)
                },
            )
        }
    }

    override fun onAssistantStarted(messageId: String) {
        flushPendingDeltas()
        val autoModel = if (autoResolvePending) autoResolvedModel else null
        if (autoModel != null) autoResolvePending = false
        val fallbackFromModel = pendingFallbackFrom
        pendingFallbackFrom = null
        val placeholder = ChatMessageRecord(
            id = messageId,
            role = "assistant",
            content = "",
            autoResolvedModel = autoModel,
            fallbackFromModel = fallbackFromModel,
        )
        streaming[messageId] = StreamingBuffer()
        synchronized(lock) {
            session = session.copy(
                messages = session.messages + placeholder,
                updatedAt = System.currentTimeMillis(),
            )
        }
        emit(
            "messageStarted",
            buildJsonObject {
                put("messageId", messageId)
                autoModel?.let { put("autoResolvedModel", it) }
                fallbackFromModel?.let { put("fallbackFromModel", it) }
            },
        )
    }

    override fun onContentDelta(messageId: String, delta: String) {
        streaming[messageId]?.let { buffer ->
            synchronized(buffer) { buffer.content.append(delta) }
        }
        enqueueDelta(messageId, content = delta)
    }

    override fun onReasoningDelta(messageId: String, delta: String) {
        streaming[messageId]?.let { buffer ->
            synchronized(buffer) { buffer.reasoning.append(delta) }
        }
        enqueueDelta(messageId, reasoning = delta)
    }

    private class DeltaBatch {
        val content = StringBuilder()
        val reasoning = StringBuilder()
    }

    /** Копит дельты стрима и отправляет в webview одним сообщением раз в DELTA_FLUSH_INTERVAL_MS. */
    private fun enqueueDelta(messageId: String, content: String? = null, reasoning: String? = null) {
        var generation = 0L
        var schedule = false
        synchronized(deltaLock) {
            val batch = pendingDeltaBatches.getOrPut(messageId) { DeltaBatch() }
            if (!content.isNullOrEmpty()) batch.content.append(content)
            if (!reasoning.isNullOrEmpty()) batch.reasoning.append(reasoning)
            if (!deltaFlushScheduled) {
                deltaFlushScheduled = true
                generation = ++deltaFlushGeneration
                schedule = true
            }
        }
        if (schedule) {
            val expected = generation
            scope.launch {
                delay(DELTA_FLUSH_INTERVAL_MS)
                synchronized(deltaLock) {
                    if (!deltaFlushScheduled || deltaFlushGeneration != expected) return@synchronized
                    deltaFlushScheduled = false
                    deltaFlushGeneration++
                    emitPendingDeltasLocked()
                }
            }
        }
    }

    /** Принудительно отправляет накопленные дельты (перед terminal-событиями). */
    private fun flushPendingDeltas() {
        synchronized(deltaLock) {
            deltaFlushScheduled = false
            deltaFlushGeneration++
            emitPendingDeltasLocked()
        }
    }

    private fun emitPendingDeltasLocked() {
        if (pendingDeltaBatches.isEmpty()) return
        val batches = pendingDeltaBatches.map { (id, batch) ->
            id to (batch.content.toString() to batch.reasoning.toString())
        }
        pendingDeltaBatches.clear()
        for ((id, pair) in batches) {
            emit(
                "messageDelta",
                buildJsonObject {
                    put("messageId", id)
                    if (pair.first.isNotEmpty()) put("contentDelta", pair.first)
                    if (pair.second.isNotEmpty()) put("reasoningDelta", pair.second)
                },
            )
        }
    }

    override fun onAssistantCompleted(
        messageId: String,
        result: ChatResult,
        toolCalls: List<UiToolCall>,
    ): ChatMessageRecord {
        flushPendingDeltas()
        val buffer = streaming[messageId]
        val estimatedPrompt = estimatePromptTokens()
        calibratorFor(activeRunModel ?: currentModel()).record(estimatedPrompt, result.promptTokens)
        val promptTokens = result.promptTokens ?: estimatedPrompt
        val completionTokens = result.completionTokens ?: estimateCompletionTokens(result)
        val durationMs = ((System.currentTimeMillis() - (buffer?.startedAt ?: System.currentTimeMillis())).coerceAtLeast(1))
        val tokensPerSecond = if (durationMs > 0) {
            Math.round(completionTokens * 1000.0 / durationMs * 10.0) / 10.0
        } else {
            null
        }
        val previous = streaming.remove(messageId)
        val (autoModel, fallbackFromModel) = synchronized(lock) {
            val existing = session.messages.firstOrNull { it.id == messageId }
            existing?.autoResolvedModel to existing?.fallbackFromModel
        }
        val record = ChatMessageRecord(
            id = messageId,
            role = "assistant",
            content = result.content,
            reasoning = result.reasoningContent.ifBlank { null },
            toolCalls = toolCalls,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            autoResolvedModel = autoModel,
            fallbackFromModel = fallbackFromModel,
            durationMs = durationMs,
            tokensPerSecond = tokensPerSecond,
            reviewComments = ReviewComments.parse(result.content),
        )
        synchronized(lock) {
            val current = session
            val index = current.messages.indexOfFirst { it.id == messageId }
            val updatedMessages = if (index >= 0) {
                current.messages.toMutableList().also { it[index] = record }
            } else {
                current.messages + record
            }
            session = current.copy(messages = updatedMessages, updatedAt = System.currentTimeMillis())
            saveIfNotEmptyLocked()
        }
        emit(
            "messageCompleted",
            buildJsonObject {
                put("messageId", messageId)
                put("message", messageJson(record))
            },
        )
        return record
    }

    override fun onToolUpdated(messageId: String, toolCall: UiToolCall) {
        // На диске сохраняем только терминальные статусы: running/pending/awaiting_approval
        // сыплются на каждый шаг и гоняют полную сериализацию сессии с результатами до 60k.
        val isTerminal = toolCall.status == "done" || toolCall.status == "error" || toolCall.status == "rejected"
        synchronized(lock) {
            val current = session
            val index = current.messages.indexOfFirst { it.id == messageId }
            if (index >= 0) {
                val message = current.messages[index]
                val updatedCalls = message.toolCalls.map { if (it.id == toolCall.id) toolCall else it }
                val updatedMessage = message.copy(toolCalls = updatedCalls)
                val updatedMessages = current.messages.toMutableList().also { it[index] = updatedMessage }
                session = current.copy(messages = updatedMessages, updatedAt = System.currentTimeMillis())
                if (isTerminal) saveIfNotEmptyLocked()
            }
        }
        emit(
            "toolUpdate",
            buildJsonObject {
                put("messageId", messageId)
                put("toolCall", toolCallJson(toolCall))
            },
        )
    }

    override fun onRunPaused(reason: String, message: String) {
        lastPauseReason = reason
        val record = ChatMessageRecord(
            id = UUID.randomUUID().toString(),
            role = "assistant",
            content = message,
            pauseReason = reason,
        )
        synchronized(lock) {
            session = session.copy(
                messages = session.messages + record,
                updatedAt = System.currentTimeMillis(),
            )
            saveIfNotEmptyLocked()
        }
        emit("messageAdded", buildJsonObject { put("message", messageJson(record)) })
    }

    override suspend fun compactContextIfNeeded(): Boolean {
        val current = snapshot()
        val model = currentModel()
        if (model == AUTO_MODEL || model.isBlank()) return false
        val window = resolveWindow(model)
        val reserve = TokenEstimator.reserveOutputTokens(effectiveMaxOutputTokens(model), window)
        val effectiveWindow = (window - reserve).coerceAtLeast(1)
        val mode = ChatMode.fromId(current.mode)
        val overhead = contextOverheadTokensFor(mode)
        val estimated = overhead + calibratorFor(model).apply(TokenEstimator.estimateMessages(current.messages))
        if (!ContextCompactor.shouldCompact(estimated, effectiveWindow, current.messages.size, current.compactedAtMessageCount, current.messages)) {
            return false
        }
        if (System.currentTimeMillis() - compactionFailedAt < COMPACTION_RETRY_COOLDOWN_MS) return false
        val split = ContextCompactor.split(current.messages) ?: return false
        val transcript = ContextCompactor.buildTranscript(split.prefix)
        val summary = try {
            val client = gatewayClientInternal()
            val content = StringBuilder()
            val listener = object : ChatStreamListener {
                override fun onContentDelta(text: String) {
                    content.append(text)
                }
            }
            val request = ChatCompletionRequest(
                model = model,
                messages = listOf(
                    GatewayMessage("system", ContextCompactor.SYSTEM_PROMPT),
                    GatewayMessage("user", ContextCompactor.buildUserPrompt(transcript)),
                ),
                stream = true,
                streamOptions = StreamOptions(includeUsage = true),
                maxTokens = 4096,
                reasoningEffort = null,
            )
            client.streamChat(request, listener)
            content.toString().trim()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (summary.isNullOrBlank()) {
            // Не поднимаем compactedAtMessageCount: иначе при ошибке сжатие не повторится,
            // пока история не вырастет, и oversized prompt уйдёт в шлюз.
            compactionFailedAt = System.currentTimeMillis()
            return false
        }
        compactionFailedAt = 0L
        val summaryRecord = ContextCompactor.summaryRecord(summary)
        val newMessages = listOf(summaryRecord) + split.tail
        synchronized(lock) {
            if (session.id == current.id) {
                val remainingCheckpoints = newMessages.mapNotNull { it.checkpointId }.toSet()
                session = session.copy(
                    messages = newMessages,
                    compactedAtMessageCount = newMessages.size,
                    acceptedChangeCheckpoints = session.acceptedChangeCheckpoints.filter { it in remainingCheckpoints },
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
        saveSession()
        emit(
            "transcript",
            buildJsonObject {
                put("messages", messagesArray(newMessages))
                put("sessionId", current.id)
            },
        )
        emitRestorable()
        return true
    }

    override suspend fun beforeToolExecution(tool: McpTool, arguments: JsonObject) {
        val checkpointId = activeUserCheckpointId() ?: return
        val touched = CheckpointPaths.touched(tool.name, arguments)
        if (touched.isEmpty()) return
        val sessionId = snapshot().id
        runCatching { checkpointStore.beforeTool(sessionId, checkpointId, touched) }
    }

    override suspend fun afterToolExecution(tool: McpTool, arguments: JsonObject) {
        val checkpointId = activeUserCheckpointId() ?: return
        val touched = CheckpointPaths.touched(tool.name, arguments)
        if (touched.isEmpty()) return
        val sessionId = snapshot().id
        runCatching { checkpointStore.afterTool(sessionId, checkpointId, touched) }
        emitRestorable()
    }

    private fun activeUserCheckpointId(): String? =
        synchronized(lock) {
            session.messages.lastOrNull { it.role == "user" && !it.checkpointId.isNullOrBlank() }?.checkpointId
        }

    override fun isAlwaysAllowed(tool: McpTool): Boolean = alwaysAllowed.contains(tool.exposedName)

    override fun markAlwaysAllowed(tool: McpTool) {
        alwaysAllowed.add(tool.exposedName)
    }

    override fun isAutoApproved(tool: McpTool): Boolean =
        ApprovalPolicy.isAutoApproved(tool, settings.state.autoApproveCategories())

    override fun permissionEffect(tool: McpTool, arguments: JsonObject): PermissionEffect? =
        PermissionPolicy.matchingRule(settings.state.permissionRules, tool, arguments)?.effect

    override fun untrustedContentSeen(): Boolean = untrustedContentInTurn

    override fun toolBlockedReason(tool: McpTool, arguments: JsonObject): String? {
        if (tool.serverId == PlanTools.SERVER_ID || tool.serverId == "builtin") return null
        SecretPaths.blockedReason(tool.name, arguments)?.let { return it }
        if (!settings.state.allowAgentPathsOutsideWorkspace) {
            WorkspacePathGuard.blockedReason(tool.name, arguments, project.basePath)?.let { return it }
        }
        val base = project.basePath
        if (!base.isNullOrBlank()) {
            for ((key, raw) in WorkspacePathGuard.pathArguments(arguments, tool.name)) {
                val relative = IgnoreRules.relativePathFor(base, raw, key) ?: continue
                if (IgnoreRules.isIgnored(base, relative, isDir = false)) {
                    return "Путь исключён файлом .aiignore: $relative"
                }
            }
        }
        PermissionPolicy.matchingRule(settings.state.permissionRules, tool, arguments)
            ?.takeIf { it.effect == PermissionEffect.DENY }
            ?.let { rule -> return "Действие запрещено правилом прав: ${rule.format()}" }
        return null
    }

    override fun setEphemeralNudges(nudges: List<String>, disableTools: Boolean) {
        ephemeralNudges = nudges
    }

    override fun planHasOpenTodos(): Boolean {
        val plan = snapshot().activePlan ?: return false
        if (plan.status != "building") return false
        return plan.totalTodos <= 0 || plan.completedTodos < plan.totalTodos
    }

    override fun hasActivePlan(): Boolean = snapshot().activePlan != null

    override fun verifyUntilGreen(): Boolean =
        currentMode() == ChatMode.AGENT &&
            (settings.state.verifyUntilGreen || VerifyPolicy.userRequestedVerify(currentUserText()))

    override fun verifyMaxFixRounds(): Int = settings.state.verifyMaxFixRounds

    override suspend fun requestApproval(
        messageId: String,
        tool: McpTool,
        toolCall: UiToolCall,
        arguments: JsonObject,
    ): ApprovalDecision {
        val preview = DiffPreview.build(tool, arguments)
        val withPreview = toolCall.copy(
            status = "awaiting_approval",
            approvalTitle = preview.title,
            approvalDiff = preview.diff,
            approvalCommand = preview.command,
            approvalState = "pending",
        )
        onToolUpdated(messageId, withPreview)
        val deferred = CompletableDeferred<ApprovalDecision>()
        pendingApprovals[toolCall.id] = deferred
        pendingApprovalSpecs[toolCall.id] = tool to arguments
        emit(
            "approvalRequest",
            buildJsonObject {
                put("messageId", messageId)
                put("toolCallId", toolCall.id)
                put("toolName", toolCall.exposedName)
                put("serverLabel", toolCall.serverLabel)
                put("title", preview.title)
                preview.diff?.let { put("diff", it) }
                preview.command?.let { put("command", it) }
                put("allowAlways", !untrustedContentInTurn && !ApprovalPolicy.isDeleteTool(tool))
                put("untrustedContent", untrustedContentInTurn)
            },
        )
        return try {
            deferred.await()
        } finally {
            pendingApprovals.remove(toolCall.id)
            pendingApprovalSpecs.remove(toolCall.id)
        }
    }

    /** Открывает нативный diff IDE для ожидающего подтверждения tool-вызова (create_new_file/apply_patch). */
    fun openApprovalDiff(toolCallId: String) {
        val spec = pendingApprovalSpecs[toolCallId]
        if (spec == null) {
            notify("AI Chat", "Подтверждение уже обработано или недоступно.")
            return
        }
        val (tool, arguments) = spec
        val previews = ApprovalNativeDiff.build(tool, arguments, project.basePath)
        if (previews.isEmpty()) {
            notify("AI Chat", "Не удалось построить нативный diff для ${tool.name}: смотрите предпросмотр в чате.")
            return
        }
        ApplicationManager.getApplication().invokeLater({
            previews.firstOrNull()?.let { preview ->
                runCatching { ApprovalDiffPresenter.show(project, preview) }
                    .onFailure { notify("AI Chat", "Не удалось открыть diff: ${it.message ?: it.javaClass.simpleName}") }
            }
        }, ModalityState.any())
    }

    override suspend fun executeTool(tool: McpTool, arguments: JsonObject): McpCallResult =
        executeToolInternal(tool, arguments, markUntrusted = true)

    override fun launchToolInBackground(tool: McpTool, arguments: JsonObject): Deferred<McpCallResult> =
        scope.async(Dispatchers.IO) {
            // Результат фонового вызова в контекст модели не попадает, поэтому untrusted-флаг не трогаем.
            executeToolInternal(tool, arguments, markUntrusted = false)
        }

    override fun onBackgroundToolFinished(
        messageId: String,
        toolCall: UiToolCall,
        deferred: Deferred<McpCallResult>,
    ) {
        scope.launch {
            val outcome = try {
                deferred.await()
            } catch (e: TimeoutCancellationException) {
                McpCallResult("Инструмент не завершился за отведённое время: ${toolCall.rawName}", isError = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                McpCallResult("Ошибка инструмента: ${e.message ?: e.javaClass.simpleName}", isError = true)
            }
            var text = outcome.text
            if (text.length > BACKGROUND_TOOL_RESULT_LIMIT) {
                text = text.take(BACKGROUND_TOOL_RESULT_LIMIT) + "\n...[результат обрезан]"
            }
            onToolUpdated(
                messageId,
                toolCall.copy(
                    status = if (outcome.isError) "error" else "done",
                    result = text.ifBlank { "(пустой результат)" },
                ),
            )
            emitStatus("tool", "Вывод команды получен")
        }
    }

    private suspend fun executeToolInternal(
        tool: McpTool,
        arguments: JsonObject,
        markUntrusted: Boolean,
    ): McpCallResult {
        if (tool.serverId == PlanTools.SERVER_ID && tool.name == MemoryTools.SAVE_MEMORY) {
            return MemoryTools.execute(arguments, memoryRepository)
        }
        if (tool.serverId == PlanTools.SERVER_ID) {
            val current = snapshot().activePlan
            val execution = PlanTools.execute(tool.name, arguments, project.basePath, current)
            execution.plan?.let { plan ->
                val mode = currentMode()
                val status = when {
                    plan.planPath == current?.planPath && current.status == "building" -> "building"
                    mode == ChatMode.PLAN -> "ready"
                    else -> plan.status
                }
                val state = plan.copy(status = status)
                synchronized(lock) {
                    session = session.copy(activePlan = state, updatedAt = System.currentTimeMillis())
                }
                saveSession()
                emit("planState", planStateJson(state))
            }
            return execution.result
        }
        val result = hub.callTool(tool, arguments, toolCallTimeout(tool, arguments))
        if (markUntrusted && result.text.isNotBlank()) {
            val source = UntrustedPolicy.sourceFor(
                serverId = tool.serverId,
                toolName = tool.name,
                arguments = arguments,
                projectBasePath = project.basePath,
            )
            if (source != null) untrustedContentInTurn = true
        }
        return result
    }

    /** Таймаут MCP-запроса: для execute_terminal_command от его параметра timeout с запасом. */
    private fun toolCallTimeout(tool: McpTool, arguments: JsonObject): Duration {
        if (tool.name == "execute_terminal_command") {
            if (LongRunningCommand.isLikelyLongRunning(LongRunningCommand.commandOf(arguments))) {
                return MAX_TERMINAL_TIMEOUT_MS.milliseconds
            }
            val requestedMs = (arguments["timeout"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 60_000L
            val boundedMs = (requestedMs + TOOL_CALL_TIMEOUT_MARGIN_MS)
                .coerceIn(MIN_TERMINAL_TIMEOUT_MS, MAX_TERMINAL_TIMEOUT_MS)
            return boundedMs.milliseconds
        }
        return SdkMcpConnection.DEFAULT_TOOL_CALL_TIMEOUT
    }

    // endregion

    private class StreamingBuffer {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val startedAt: Long = System.currentTimeMillis()
    }

    companion object {
        const val AUTO_ROUTER_TIMEOUT_MS = 8_000L
        const val TOOL_ROUTER_TIMEOUT_MS = 5_000L
        const val TOOL_ROUTER_MAX_TOKENS = 200
        const val NOTIFICATION_GROUP = "AI Chat"
        const val MAX_ATTACHMENTS = 12
        const val MAX_IMAGES = 8
        const val MAX_IMAGE_DATA_URL_CHARS = 14_000_000
        const val COMPACTION_RETRY_COOLDOWN_MS = 30_000L
        const val DELTA_FLUSH_INTERVAL_MS = 32L
        const val WORKFLOW_TIMEOUT_MS = 120_000L
        const val TOOL_CALL_TIMEOUT_MARGIN_MS = 30_000L
        const val MIN_TERMINAL_TIMEOUT_MS = 60_000L
        const val MAX_TERMINAL_TIMEOUT_MS = 15 * 60_000L
        private const val BACKGROUND_TOOL_RESULT_LIMIT = 60_000
        private val WORKFLOW_COMMANDS = setOf("commit", "pr", "issue")

        private fun sha1(value: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
