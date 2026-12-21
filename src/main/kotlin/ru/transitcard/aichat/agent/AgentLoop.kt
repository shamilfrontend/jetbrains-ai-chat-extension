package ru.transitcard.aichat.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import ru.transitcard.aichat.llm.ChatCompletionRequest
import ru.transitcard.aichat.llm.ChatResult
import ru.transitcard.aichat.llm.ChatStreamListener
import ru.transitcard.aichat.llm.GatewayException
import ru.transitcard.aichat.llm.GatewayMessage
import ru.transitcard.aichat.llm.OpenAiGatewayClient
import ru.transitcard.aichat.llm.OpenAiToolDef
import ru.transitcard.aichat.llm.StreamOptions
import ru.transitcard.aichat.llm.StreamedToolCall
import ru.transitcard.aichat.mcp.ApprovalPolicy
import ru.transitcard.aichat.mcp.ChatMode
import ru.transitcard.aichat.mcp.LongRunningCommand
import ru.transitcard.aichat.mcp.McpCallResult
import ru.transitcard.aichat.mcp.McpTool
import ru.transitcard.aichat.mcp.PermissionEffect
import java.util.UUID

enum class ApprovalDecision {
    APPROVE,
    REJECT,
    ALWAYS,
}

interface AgentLoopHost {
    fun maxRunTokens(): Int = 0
    fun currentModel(): String
    fun currentMode(): ChatMode
    fun maxTokens(): Int?
    fun reasoningEffort(): String? = null
    suspend fun gatewayClient(): OpenAiGatewayClient
    fun buildMessages(): List<GatewayMessage>
    fun openAiTools(mode: ChatMode): List<OpenAiToolDef>
    fun toolByExposedName(name: String): McpTool?
    fun prepareArguments(tool: McpTool, arguments: JsonObject): JsonObject
    fun emitStatus(status: String, text: String)
    fun emitError(message: String)
    fun onAssistantStarted(messageId: String)
    fun onContentDelta(messageId: String, delta: String)
    fun onReasoningDelta(messageId: String, delta: String)
    fun onAssistantCompleted(messageId: String, result: ChatResult, toolCalls: List<UiToolCall>): ChatMessageRecord
    fun onToolUpdated(messageId: String, toolCall: UiToolCall)
    fun isAlwaysAllowed(tool: McpTool): Boolean
    fun markAlwaysAllowed(tool: McpTool)
    fun isAutoApproved(tool: McpTool): Boolean = false

    /**
     * Эффект подходящего правила прав (allow/ask/deny) для пары tool + arguments.
     * null - явного правила нет, действует ApprovalPolicy и категории автоодобрения.
     */
    fun permissionEffect(tool: McpTool, arguments: JsonObject): PermissionEffect? = null
    suspend fun requestApproval(
        messageId: String,
        tool: McpTool,
        toolCall: UiToolCall,
        arguments: JsonObject,
    ): ApprovalDecision
    suspend fun executeTool(tool: McpTool, arguments: JsonObject): McpCallResult

    /** Запуск инструмента вне текущего хода: результат можно забрать позже, не блокируя агента. */
    fun launchToolInBackground(tool: McpTool, arguments: JsonObject): Deferred<McpCallResult> =
        CompletableDeferred(McpCallResult("Фоновый запуск инструмента не поддерживается", isError = true))

    /** Позднее обновление карточки инструмента, когда фоновый вызов наконец вернул результат. */
    fun onBackgroundToolFinished(messageId: String, toolCall: UiToolCall, deferred: Deferred<McpCallResult>) {}

    suspend fun compactContextIfNeeded(): Boolean = false
    suspend fun beforeToolExecution(tool: McpTool, arguments: JsonObject) {}
    suspend fun afterToolExecution(tool: McpTool, arguments: JsonObject) {}
    fun onRunPaused(reason: String, message: String) {}

    /** В этом прогоне инструмент уже вернул недоверенный текст (MCP, терминал, файл вне workspace). */
    fun untrustedContentSeen(): Boolean = false

    /** Причина запретить вызов до подтверждения (секретный путь, путь вне workspace), либо null. */
    fun toolBlockedReason(tool: McpTool, arguments: JsonObject): String? = null

    /** Скрытые сообщения-подсказки на следующий запрос (в ленту и историю не попадают). */
    fun setEphemeralNudges(nudges: List<String>, disableTools: Boolean) {}

    fun planHasOpenTodos(): Boolean = false
    fun hasActivePlan(): Boolean = false

    /** Verify-until-green активен в текущем прогоне (настройка или /verify). */
    fun verifyUntilGreen(): Boolean = false
    fun verifyMaxFixRounds(): Int = VerifyPolicy.DEFAULT_MAX_FIX_ROUNDS

    /**
     * Модель не смогла ответить (недоступна на шлюзе). Возвращает следующую включённую модель
     * или null, если пробовать больше некого. Вызывается не чаще одного раза на модель за прогон.
     */
    suspend fun fallbackModelAfterFailure(failedModel: String, error: GatewayException): String? = null

    /** Убрать пустое сообщение-заглушку перед повтором с другой моделью. */
    fun onAssistantRetry(messageId: String) {}

    /** Модель [failedModel] недоступна — дальнейший запрос пойдёт через [nextModel]. */
    fun onModelFallback(failedModel: String, nextModel: String) {}
}

class AgentLoop(
    private val host: AgentLoopHost,
    private val longRunningGraceMs: Long = LongRunningCommand.EARLY_RETURN_GRACE_MS,
) {
    private val json = Json { isLenient = true }

    private class VerifyTracker(enabled: Boolean, rawMaxRounds: Int) {
        val enabled: Boolean = enabled
        val maxRounds: Int = if (rawMaxRounds <= 0) VerifyPolicy.DEFAULT_MAX_FIX_ROUNDS else rawMaxRounds
        var state: VerifyRoundState = VerifyRoundState()
        var limitHit: Boolean = false
    }

    suspend fun run() {
        val mode = host.currentMode()
        val maxRunTokens = host.maxRunTokens()
        val verify = VerifyTracker(host.verifyUntilGreen(), host.verifyMaxFixRounds())
        var step = 0
        var runTokens = 0
        var toolsRanInRun = false
        var summaryNudged = false
        var consecutiveLengthContinues = 0
        var pendingNudges: List<String> = if (verify.enabled) listOf(VerifyPolicy.prompt(verify.maxRounds)) else emptyList()
        var disableToolsForStep = false
        val failedModels = LinkedHashSet<String>()

        while (true) {
            currentCoroutineContext().ensureActive()
            if (maxRunTokens > 0 && runTokens >= maxRunTokens) {
                host.setEphemeralNudges(emptyList(), false)
                host.onRunPaused("stop_tokens", "Достигнут лимит токенов прогона ($maxRunTokens). Нажмите «Продолжить», чтобы продолжить.")
                return
            }
            ignoringFailure { host.compactContextIfNeeded() }
            host.setEphemeralNudges(pendingNudges, disableToolsForStep)
            pendingNudges = emptyList()
            val toolsDisabledThisStep = disableToolsForStep
            disableToolsForStep = false
            step++

            val tools = if (toolsDisabledThisStep) emptyList() else host.openAiTools(mode)
            var messageId = UUID.randomUUID().toString()
            host.onAssistantStarted(messageId)
            host.emitStatus(
                "thinking",
                if (step == 1) "Думаю..." else "Обрабатываю результаты инструментов...",
            )

            var result: ChatResult? = null
            while (result == null) {
                val model = host.currentModel()
                val request = ChatCompletionRequest(
                    model = model,
                    messages = host.buildMessages(),
                    stream = true,
                    streamOptions = StreamOptions(includeUsage = true),
                    tools = tools.ifEmpty { null },
                    maxTokens = host.maxTokens(),
                    reasoningEffort = host.reasoningEffort(),
                )
                val currentMessageId = messageId
                var receivedAny = false
                val listener = object : ChatStreamListener {
                    private var streamingStarted = false

                    override fun onContentDelta(text: String) {
                        if (text.isNotEmpty()) receivedAny = true
                        if (!streamingStarted) {
                            streamingStarted = true
                            host.emitStatus("streaming", "Пишу ответ...")
                        }
                        host.onContentDelta(currentMessageId, text)
                    }

                    override fun onReasoningDelta(text: String) {
                        if (text.isNotEmpty()) receivedAny = true
                        host.onReasoningDelta(currentMessageId, text)
                    }

                    override fun onToolCallDelta(toolCall: StreamedToolCall) {
                        receivedAny = true
                    }
                }

                val client = host.gatewayClient()
                try {
                    result = client.streamChat(request, listener)
                } catch (e: GatewayException) {
                    val modelFailure = e.failedModels.isEmpty() && (e.modelUnavailable || e.status == null)
                    if (!modelFailure || receivedAny || model in failedModels) throw e
                    failedModels.add(model)
                    val next = host.fallbackModelAfterFailure(model, e)
                    if (next == null || next == model || next in failedModels) {
                        throw GatewayException(
                            message = e.message ?: "Модель $model недоступна",
                            status = e.status,
                            cause = e,
                            modelUnavailable = true,
                            modelGroup = e.modelGroup ?: model,
                            failedModels = failedModels.toList(),
                        )
                    }
                    host.onAssistantRetry(messageId)
                    host.onModelFallback(model, next)
                    messageId = UUID.randomUUID().toString()
                    host.onAssistantStarted(messageId)
                    host.emitStatus("thinking", "Модель $model недоступна — пробую $next...")
                }
            }
            runTokens += (result.promptTokens ?: 0) + (result.completionTokens ?: 0)
            val toolCalls = result.toolCalls.map { call ->
                val tool = host.toolByExposedName(call.name)
                UiToolCall(
                    id = call.id,
                    exposedName = call.name,
                    rawName = tool?.name ?: call.name,
                    serverId = tool?.serverId ?: "unknown",
                    serverLabel = tool?.serverLabel ?: "",
                    arguments = call.arguments,
                    status = "pending",
                )
            }
            host.onAssistantCompleted(messageId, result, toolCalls)

            if (mode == ChatMode.CHAT) {
                return
            }

            if (result.toolCalls.isNotEmpty()) {
                if (verify.limitHit && summaryNudged) {
                    toolCalls.forEach { call ->
                        host.onToolUpdated(
                            messageId,
                            call.copy(status = "error", result = VerifyPolicy.limitMessage(verify.maxRounds)),
                        )
                    }
                    host.setEphemeralNudges(emptyList(), false)
                    return
                }
                executeToolCalls(messageId, toolCalls, verify)
                toolsRanInRun = true

                if (verify.limitHit && !summaryNudged) {
                    summaryNudged = true
                    pendingNudges = listOf(VerifyPolicy.limitNudge(verify.maxRounds))
                    disableToolsForStep = true
                    continue
                }

                val planOpen = host.planHasOpenTodos()
                val truncated = result.finishReason == "length" && hasTruncatedToolCall(result.toolCalls)
                if (result.finishReason == "length" &&
                    (planOpen || truncated) &&
                    consecutiveLengthContinues < AgentLoopPolicy.MAX_CONSECUTIVE_LENGTH_CONTINUES
                ) {
                    pendingNudges = listOf(AgentLoopPolicy.LENGTH_CONTINUE_NUDGE)
                    consecutiveLengthContinues++
                }
                continue
            }

            // Нет вызовов инструментов: решаем, нужен ли скрытый nudge или это конец хода.
            if (AgentLoopPolicy.asksUserToChoose(result.content)) {
                host.setEphemeralNudges(emptyList(), false)
                return
            }

            val planOpen = host.planHasOpenTodos()
            val truncated = false // без tool_calls обрезанного JSON нет; проверка ниже по finishReason
            if (result.finishReason == "length" &&
                (planOpen || truncated) &&
                consecutiveLengthContinues < AgentLoopPolicy.MAX_CONSECUTIVE_LENGTH_CONTINUES
            ) {
                pendingNudges = listOf(AgentLoopPolicy.LENGTH_CONTINUE_NUDGE)
                consecutiveLengthContinues++
                continue
            }

            if (mode == ChatMode.PLAN && !host.hasActivePlan() && !summaryNudged) {
                summaryNudged = true
                pendingNudges = listOf(AgentLoopPolicy.DRAFT_PLAN_NUDGE)
                continue
            }

            if (mode == ChatMode.AGENT &&
                toolsRanInRun &&
                !summaryNudged &&
                result.content.isBlank() &&
                !planOpen
            ) {
                summaryNudged = true
                pendingNudges = listOf(AgentLoopPolicy.WRAP_UP_NUDGE)
                disableToolsForStep = true
                continue
            }

            host.setEphemeralNudges(emptyList(), false)
            return
        }
    }

    private suspend fun executeToolCalls(messageId: String, toolCalls: List<UiToolCall>, verify: VerifyTracker) {
        var index = 0
        while (index < toolCalls.size) {
            currentCoroutineContext().ensureActive()
            val call = toolCalls[index]
            val tool = host.toolByExposedName(call.exposedName)
            if (tool != null && isReadOnlyBatchTool(tool) && !needsExplicitApprovalInBatch(tool, call)) {
                val group = mutableListOf<Pair<UiToolCall, McpTool>>()
                while (index < toolCalls.size) {
                    val next = toolCalls[index]
                    val nextTool = host.toolByExposedName(next.exposedName)
                    if (nextTool == null || !isReadOnlyBatchTool(nextTool) || needsExplicitApprovalInBatch(nextTool, next)) break
                    group.add(next to nextTool)
                    index++
                }
                executeReadOnlyGroup(messageId, group, verify)
                continue
            }
            executeSingleTool(messageId, call, tool, verify)
            index++
        }
    }

    private suspend fun executeReadOnlyGroup(
        messageId: String,
        group: List<Pair<UiToolCall, McpTool>>,
        verify: VerifyTracker,
    ) {
        if (group.isEmpty()) return
        val prepared = group.map { (call, tool) ->
            val parsedArguments = runCatching {
                json.parseToJsonElement(call.arguments) as? JsonObject
            }.getOrNull()
            if (parsedArguments == null) {
                host.onToolUpdated(
                    messageId,
                    call.copy(
                        status = "error",
                        result = "Некорректный JSON аргументов: ${call.arguments.take(500)}",
                    ),
                )
                null
            } else {
                val preparedArguments = host.prepareArguments(tool, parsedArguments)
                val blockedReason = host.toolBlockedReason(tool, preparedArguments)
                if (blockedReason != null) {
                    host.onToolUpdated(
                        messageId,
                        call.copy(
                            rawName = tool.name,
                            serverId = tool.serverId,
                            serverLabel = tool.serverLabel,
                            arguments = preparedArguments.toString(),
                            status = "error",
                            result = blockedReason,
                        ),
                    )
                    null
                } else {
                    val running = call.copy(
                        rawName = tool.name,
                        serverId = tool.serverId,
                        serverLabel = tool.serverLabel,
                        arguments = preparedArguments.toString(),
                        status = "running",
                    )
                    host.onToolUpdated(messageId, running)
                    Triple(running, tool, preparedArguments)
                }
            }
        }.filterNotNull()
        if (prepared.isEmpty()) return
        host.emitStatus("tool", "Выполняю ${prepared.joinToString(", ") { it.second.name }}...")
        val outcomes = coroutineScope {
            prepared.map { (running, tool, arguments) ->
                async(Dispatchers.IO) {
                    val outcome = try {
                        host.executeTool(tool, arguments)
                    } catch (e: TimeoutCancellationException) {
                        McpCallResult("Инструмент не завершился за отведённое время: ${tool.name}", isError = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        McpCallResult("Ошибка инструмента: ${e.message ?: e.javaClass.simpleName}", isError = true)
                    }
                    running to outcome
                }
            }.awaitAll()
        }
        outcomes.forEach { (running, outcome) ->
            var text = outcome.text
            if (text.length > TOOL_RESULT_LIMIT) {
                text = text.take(TOOL_RESULT_LIMIT) + "\n...[результат обрезан]"
            }
            host.onToolUpdated(
                messageId,
                running.copy(
                    status = if (outcome.isError) "error" else "done",
                    result = text.ifBlank { "(пустой результат)" },
                ),
            )
        }
        if (verify.enabled && prepared.isNotEmpty()) {
            verify.state = VerifyPolicy.advance(verify.state, prepared.map { it.second })
        }
    }

    private suspend fun executeSingleTool(
        messageId: String,
        initialCall: UiToolCall,
        tool: McpTool?,
        verify: VerifyTracker,
    ) {
        if (tool == null) {
            host.onToolUpdated(
                messageId,
                initialCall.copy(
                    status = "error",
                    result = "Неизвестный инструмент: ${initialCall.exposedName}",
                ),
            )
            return
        }

        val parsedArguments = runCatching {
            json.parseToJsonElement(initialCall.arguments) as? JsonObject
        }.getOrNull()
        if (parsedArguments == null) {
            host.onToolUpdated(
                messageId,
                initialCall.copy(
                    status = "error",
                    result = "Некорректный JSON аргументов: ${initialCall.arguments.take(500)}",
                ),
            )
            return
        }

        val preparedArguments = host.prepareArguments(tool, parsedArguments)
        var current = initialCall.copy(
            rawName = tool.name,
            serverId = tool.serverId,
            serverLabel = tool.serverLabel,
            arguments = preparedArguments.toString(),
        )

        host.toolBlockedReason(tool, preparedArguments)?.let { reason ->
            host.onToolUpdated(messageId, current.copy(status = "error", result = reason))
            return
        }

        if (verify.enabled && VerifyPolicy.wouldExceed(verify.state, tool, verify.maxRounds)) {
            verify.limitHit = true
            host.onToolUpdated(
                messageId,
                current.copy(status = "error", result = VerifyPolicy.limitMessage(verify.maxRounds)),
            )
            return
        }

        val untrusted = host.untrustedContentSeen()
        val escalated = untrusted && UntrustedPolicy.isEscalationCategory(tool)
        val deleteTool = UntrustedPolicy.isDeleteTool(tool)
        val explicit = host.permissionEffect(tool, preparedArguments)
        if (explicit == PermissionEffect.DENY) {
            host.onToolUpdated(
                messageId,
                current.copy(status = "error", result = "Действие запрещено правилом прав"),
            )
            return
        }
        val explicitAllow = explicit == PermissionEffect.ALLOW
        val explicitAsk = explicit == PermissionEffect.ASK
        // Явный allow не снимает эскалацию после недоверенного текста (как и автоодобрение).
        val autoApproved = !explicitAsk && !escalated && (explicitAllow || host.isAutoApproved(tool))
        val sessionAllowed = !explicitAsk && host.isAlwaysAllowed(tool) && !deleteTool && !untrusted
        val needsApproval = explicitAsk || (ApprovalPolicy.requiresApproval(tool) && !autoApproved && !sessionAllowed)
        if (needsApproval) {
            current = current.copy(status = "awaiting_approval")
            host.onToolUpdated(messageId, current)
            val decision = host.requestApproval(messageId, tool, current, preparedArguments)
            when (decision) {
                ApprovalDecision.REJECT -> {
                    val rejected = current.copy(
                        status = "rejected",
                        approvalState = "rejected",
                        result = "Tool call rejected by user.",
                    )
                    host.onToolUpdated(messageId, rejected)
                    return
                }
                ApprovalDecision.ALWAYS -> {
                    if (!untrusted && !deleteTool) host.markAlwaysAllowed(tool)
                    current = current.copy(approvalState = "approved")
                }
                ApprovalDecision.APPROVE -> {
                    current = current.copy(approvalState = "approved")
                }
            }
        }

        val mutating = ApprovalPolicy.requiresApproval(tool) && CheckpointPaths.isMutatingTool(tool)
        if (mutating) {
            ignoringFailure { host.beforeToolExecution(tool, preparedArguments) }
        }

        val running = current.copy(status = "running")
        host.onToolUpdated(messageId, running)
        host.emitStatus("tool", "Выполняю ${tool.name}...")

        val command = LongRunningCommand.commandOf(preparedArguments)
        val earlyReturnable = tool.serverId == "ide" &&
            tool.name == "execute_terminal_command" &&
            LongRunningCommand.isLikelyLongRunning(command)

        val immediateOutcome: McpCallResult?
        if (earlyReturnable) {
            val deferred = host.launchToolInBackground(tool, preparedArguments)
            val awaited = try {
                withTimeoutOrNull(longRunningGraceMs) { deferred.await() }
            } catch (e: TimeoutCancellationException) {
                McpCallResult("Инструмент не завершился за отведённое время: ${tool.name}", isError = true)
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                McpCallResult("Ошибка инструмента: ${e.message ?: e.javaClass.simpleName}", isError = true)
            } catch (e: Exception) {
                McpCallResult("Ошибка инструмента: ${e.message ?: e.javaClass.simpleName}", isError = true)
            }
            if (awaited == null) {
                val early = running.copy(status = "done", result = EARLY_RETURN_RESULT)
                host.onToolUpdated(messageId, early)
                host.emitStatus("tool", "Команда запущена в терминале IDE")
                host.onBackgroundToolFinished(messageId, early, deferred)
                if (mutating) {
                    ignoringFailure { host.afterToolExecution(tool, preparedArguments) }
                }
                if (verify.enabled) {
                    verify.state = VerifyPolicy.advance(verify.state, listOf(tool))
                }
                return
            }
            immediateOutcome = awaited
        } else {
            immediateOutcome = null
        }

        val finished = try {
            val outcome = immediateOutcome ?: host.executeTool(tool, preparedArguments)
            var text = outcome.text
            val truncated = text.length > TOOL_RESULT_LIMIT
            if (truncated) {
                text = text.take(TOOL_RESULT_LIMIT) + "\n...[результат обрезан]"
            }
            running.copy(
                status = if (outcome.isError) "error" else "done",
                result = text.ifBlank { "(пустой результат)" },
            )
        } catch (e: TimeoutCancellationException) {
            running.copy(
                status = "error",
                result = "Инструмент не завершился за отведённое время: ${tool.name}",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            running.copy(
                status = "error",
                result = "Ошибка инструмента: ${e.message ?: e.javaClass.simpleName}",
            )
        }

        if (mutating) {
            ignoringFailure { host.afterToolExecution(tool, preparedArguments) }
        }
        host.onToolUpdated(messageId, finished)
        if (verify.enabled) {
            verify.state = VerifyPolicy.advance(verify.state, listOf(tool))
        }
    }

    private fun isReadOnlyBatchTool(tool: McpTool): Boolean =
        ApprovalPolicy.isReadOnly(tool) &&
            tool.serverId != PlanTools.SERVER_ID &&
            tool.serverId != "builtin"

    /** Read-only инструмент с явным ask/deny в правилах прав выполняется через одиночный путь. */
    private fun needsExplicitApprovalInBatch(tool: McpTool, call: UiToolCall): Boolean {
        val parsed = runCatching { json.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull() ?: return false
        val prepared = host.prepareArguments(tool, parsed)
        val effect = host.permissionEffect(tool, prepared) ?: return false
        return effect == PermissionEffect.ASK || effect == PermissionEffect.DENY
    }

    private fun hasTruncatedToolCall(calls: List<StreamedToolCall>): Boolean =
        calls.any { call ->
            runCatching { json.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull() == null
        }

    private inline fun <T> ignoringFailure(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val TOOL_RESULT_LIMIT = 60_000
        private const val EARLY_RETURN_RESULT =
            "Команда запущена в терминале IDE и продолжает работать в фоне. " +
                "Не жди её завершения: вывод и адрес/порт появятся во вкладке Terminal и в карточке инструмента позже. " +
                "Сообщи пользователю, что процесс запущен."
    }
}
