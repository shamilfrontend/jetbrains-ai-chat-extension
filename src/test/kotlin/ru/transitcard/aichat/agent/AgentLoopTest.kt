package ru.transitcard.aichat.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.llm.ChatCompletionRequest
import ru.transitcard.aichat.llm.ChatResult
import ru.transitcard.aichat.llm.ChatStreamListener
import ru.transitcard.aichat.llm.GatewayErrorMessages
import ru.transitcard.aichat.llm.GatewayException
import ru.transitcard.aichat.llm.GatewayMessage
import ru.transitcard.aichat.llm.OpenAiGatewayClient
import ru.transitcard.aichat.llm.OpenAiToolDef
import ru.transitcard.aichat.llm.StreamedToolCall
import ru.transitcard.aichat.mcp.ChatMode
import ru.transitcard.aichat.mcp.McpCallResult
import ru.transitcard.aichat.mcp.McpTool
import ru.transitcard.aichat.mcp.PermissionEffect
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class AgentLoopTest {

    private class FakeGateway(
        private val results: MutableList<ChatResult>,
        private val failures: Map<String, GatewayException> = emptyMap(),
    ) : OpenAiGatewayClient("http://localhost:1", "test") {
        var requests = 0
        val captured = mutableListOf<ChatCompletionRequest>()
        override suspend fun streamChat(
            baseRequest: ChatCompletionRequest,
            listener: ChatStreamListener,
        ): ChatResult {
            requests++
            captured.add(baseRequest)
            failures[baseRequest.model]?.let { throw it }
            val next = results.removeAt(0)
            if (next.content.isNotEmpty()) listener.onContentDelta(next.content)
            return next
        }
    }

    private class FakeHost(
        private val gateway: FakeGateway,
        private val mode: ChatMode,
        private val decision: ApprovalDecision = ApprovalDecision.APPROVE,
        private val tool: McpTool? = null,
        private val executeResult: McpCallResult = McpCallResult("ok"),
        private val autoApproved: Boolean = false,
        private val permissionEffectValue: PermissionEffect? = null,
        private val reasoningEffortValue: String? = null,
        private val maxRunTokensValue: Int = 0,
        private val delayMs: Long = 0,
        private val compactException: Throwable? = null,
        private val beforeHookException: Throwable? = null,
        private val planActive: Boolean = true,
        private val openTodos: Boolean = false,
        private val untrustedSeen: Boolean = false,
        private val blockedReason: String? = null,
        private val verifyEnabled: Boolean = false,
        private val verifyRounds: Int = 5,
        private val tools: List<McpTool> = emptyList(),
        private val fallbackProvider: ((String, GatewayException) -> String?)? = null,
        private val backgroundDeferred: CompletableDeferred<McpCallResult>? = null,
    ) : AgentLoopHost {
        val started = mutableListOf<String>()
        val updated = mutableListOf<UiToolCall>()
        val completed = mutableListOf<Pair<String, List<UiToolCall>>>()
        val completedContents = mutableListOf<String>()
        val executed = CopyOnWriteArrayList<String>()
        val statuses = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val paused = mutableListOf<String>()
        val nudges = mutableListOf<List<String>>()
        val disabledTools = mutableListOf<Boolean>()
        val backgroundLaunched = CopyOnWriteArrayList<String>()
        val backgroundFinished = CopyOnWriteArrayList<Pair<String, Deferred<McpCallResult>>>()
        val lateUpdated = CopyOnWriteArrayList<UiToolCall>()
        private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var approvalRequests = 0
        var alwaysAllowed = false
        var beforeHooks = 0
        var afterHooks = 0
        var compactCalls = 0
        private val active = AtomicInteger(0)
        @Volatile
        var maxActive = 0

        override fun maxRunTokens(): Int = maxRunTokensValue
        override suspend fun compactContextIfNeeded(): Boolean {
            compactCalls++
            compactException?.let { throw it }
            return false
        }
        override suspend fun beforeToolExecution(tool: McpTool, arguments: JsonObject) {
            beforeHooks++
            beforeHookException?.let { throw it }
        }
        override suspend fun afterToolExecution(tool: McpTool, arguments: JsonObject) {
            afterHooks++
        }
        override fun onRunPaused(reason: String, message: String) {
            paused.add(reason)
        }
        override fun untrustedContentSeen(): Boolean = untrustedSeen
        override fun toolBlockedReason(tool: McpTool, arguments: JsonObject): String? = blockedReason
        override fun setEphemeralNudges(nudges: List<String>, disableTools: Boolean) {
            this.nudges.add(nudges)
            disabledTools.add(disableTools)
        }
        override fun planHasOpenTodos(): Boolean = openTodos
        override fun hasActivePlan(): Boolean = planActive
        override fun verifyUntilGreen(): Boolean = verifyEnabled
        override fun verifyMaxFixRounds(): Int = verifyRounds
        private var activeModel: String = "model"
        val retriedIds = mutableListOf<String>()
        val modelFallbacks = mutableListOf<Pair<String, String>>()
        override fun currentModel(): String = activeModel
        override suspend fun fallbackModelAfterFailure(failedModel: String, error: GatewayException): String? =
            fallbackProvider?.invoke(failedModel, error)
        override fun onAssistantRetry(messageId: String) {
            retriedIds.add(messageId)
        }
        override fun onModelFallback(failedModel: String, nextModel: String) {
            modelFallbacks.add(failedModel to nextModel)
            activeModel = nextModel
        }
        override fun currentMode(): ChatMode = mode
        override fun maxTokens(): Int? = 512
        override fun reasoningEffort(): String? = reasoningEffortValue
        override suspend fun gatewayClient(): OpenAiGatewayClient = gateway
        override fun buildMessages(): List<GatewayMessage> = listOf(GatewayMessage("user", "hi"))
        override fun openAiTools(mode: ChatMode): List<OpenAiToolDef> = emptyList()
        override fun toolByExposedName(name: String): McpTool? =
            tools.firstOrNull { it.exposedName == name } ?: tool?.takeIf { it.exposedName == name }
        override fun prepareArguments(tool: McpTool, arguments: JsonObject): JsonObject = arguments
        override fun emitStatus(status: String, text: String) {
            statuses.add(status)
        }
        override fun emitError(message: String) {
            errors.add(message)
        }
        override fun onAssistantStarted(messageId: String) {
            started.add(messageId)
        }
        override fun onContentDelta(messageId: String, delta: String) {
            statuses.add("delta")
        }
        override fun onReasoningDelta(messageId: String, delta: String) {
            statuses.add("reasoning")
        }
        override fun onAssistantCompleted(
            messageId: String,
            result: ChatResult,
            toolCalls: List<UiToolCall>,
        ): ChatMessageRecord {
            completed.add(messageId to toolCalls)
            completedContents.add(result.content)
            return ChatMessageRecord(id = messageId, role = "assistant", content = result.content, toolCalls = toolCalls)
        }
        override fun onToolUpdated(messageId: String, toolCall: UiToolCall) {
            updated.add(toolCall)
        }
        override fun isAlwaysAllowed(tool: McpTool): Boolean = alwaysAllowed
        override fun markAlwaysAllowed(tool: McpTool) {
            alwaysAllowed = true
        }
        override fun isAutoApproved(tool: McpTool): Boolean = autoApproved
        override fun permissionEffect(tool: McpTool, arguments: JsonObject): PermissionEffect? = permissionEffectValue
        override suspend fun requestApproval(
            messageId: String,
            tool: McpTool,
            toolCall: UiToolCall,
            arguments: JsonObject,
        ): ApprovalDecision {
            approvalRequests++
            return decision
        }
        override suspend fun executeTool(tool: McpTool, arguments: JsonObject): McpCallResult {
            val current = active.incrementAndGet()
            if (current > maxActive) maxActive = current
            try {
                if (delayMs > 0) delay(delayMs)
                executed.add(tool.name)
                return executeResult
            } finally {
                active.decrementAndGet()
            }
        }
        override fun launchToolInBackground(tool: McpTool, arguments: JsonObject): Deferred<McpCallResult> {
            backgroundLaunched.add(tool.name)
            return backgroundDeferred ?: CompletableDeferred(McpCallResult("background", isError = true))
        }
        override fun onBackgroundToolFinished(
            messageId: String,
            toolCall: UiToolCall,
            deferred: Deferred<McpCallResult>,
        ) {
            backgroundFinished.add(messageId to deferred)
            backgroundScope.launch {
                val outcome = deferred.await()
                lateUpdated.add(
                    toolCall.copy(
                        status = if (outcome.isError) "error" else "done",
                        result = outcome.text,
                    ),
                )
            }
        }
    }

    private fun ideTool(name: String) = McpTool(
        serverId = "ide",
        serverLabel = "JetBrains IDE",
        name = name,
        exposedName = name,
        description = name,
        inputSchema = JsonObject(emptyMap()),
    )

    @Test
    fun `unavailable model falls back to another enabled model and removes placeholder`() = runBlocking {
        val gateway = FakeGateway(
            mutableListOf(ChatResult("4+6=10", "", emptyList(), "stop")),
            failures = mapOf(
                "model" to GatewayException(
                    "Ошибка провайдера (500): Hosted_vllmException - Cannot connect to host",
                    status = 500,
                    modelUnavailable = true,
                    modelGroup = "qwen3-8B",
                ),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.CHAT,
            fallbackProvider = { failed, _ -> if (failed == "model") "backup" else null },
        )

        AgentLoop(host).run()

        assertEquals(listOf("model", "backup"), gateway.captured.map { it.model })
        assertEquals(2, host.started.size)
        assertEquals(1, host.retriedIds.size)
        assertEquals(listOf("model" to "backup"), host.modelFallbacks)
        assertEquals(1, host.completed.size)
        assertEquals("4+6=10", host.completedContents.single())
    }

    @Test
    fun `all unavailable models produce aggregated no models error`() = runBlocking {
        val gateway = FakeGateway(
            mutableListOf(),
            failures = mapOf(
                "model" to GatewayException(
                    "Ошибка провайдера (500): Hosted_vllmException",
                    status = 500,
                    modelUnavailable = true,
                    modelGroup = "qwen3-8B",
                ),
                "backup" to GatewayException(
                    "Ошибка провайдера (503): Cannot connect to host",
                    status = 503,
                    modelUnavailable = true,
                    modelGroup = "glm-5.3-flash",
                ),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.CHAT,
            fallbackProvider = { failed, _ -> if (failed == "model") "backup" else null },
        )

        var thrown: GatewayException? = null
        try {
            AgentLoop(host).run()
        } catch (e: GatewayException) {
            thrown = e
        }

        assertEquals(listOf("model", "backup"), gateway.captured.map { it.model })
        assertEquals(listOf("model", "backup"), thrown!!.failedModels)
        assertTrue(host.completed.isEmpty())
        assertEquals(
            "Сейчас нет доступных моделей у провайдера. Пробовали: model (недоступна), backup (недоступна). Попробуйте позже.",
            GatewayErrorMessages.friendly(thrown!!),
        )
    }

    @Test
    fun `approval rejection skips tool and continues to final answer`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val tool = ideTool("create_new_file")
        val host = FakeHost(gateway, ChatMode.AGENT, ApprovalDecision.REJECT, tool)

        AgentLoop(host).run()

        assertEquals(2, gateway.requests)
        assertEquals(1, host.approvalRequests)
        assertTrue(host.executed.isEmpty())
        assertEquals("rejected", host.updated.last().status)
        assertEquals(2, host.completed.size)
        assertEquals("Готово", host.completedContents.last())
        assertTrue(host.errors.isEmpty())
    }

    @Test
    fun `approved mutating tool executes and always allow skips next approval`() = runBlocking {
        val call1 = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val call2 = StreamedToolCall(0, "call_2", "create_new_file", "{\"pathInProject\":\"b.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call1), "tool_calls"),
                ChatResult("", "", listOf(call2), "tool_calls"),
                ChatResult("Все создано", "", emptyList(), "stop"),
            ),
        )
        val tool = ideTool("create_new_file")
        val host = FakeHost(gateway, ChatMode.AGENT, ApprovalDecision.ALWAYS, tool)

        AgentLoop(host).run()

        assertEquals(1, host.approvalRequests)
        assertTrue(host.alwaysAllowed)
        assertEquals(listOf("create_new_file", "create_new_file"), host.executed)
        assertEquals("done", host.updated.last().status)
        assertEquals(3, host.started.size)
    }

    @Test
    fun `auto-approved by settings mutating tool runs without approval`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            ApprovalDecision.REJECT,
            tool = ideTool("create_new_file"),
            autoApproved = true,
        )

        AgentLoop(host).run()

        assertEquals(0, host.approvalRequests)
        assertEquals(listOf("create_new_file"), host.executed)
        assertEquals("done", host.updated.last().status)
    }

    @Test
    fun `permission policy allow ask and deny drive tool approval`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")

        val allowedGateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val allowedHost = FakeHost(
            allowedGateway,
            ChatMode.AGENT,
            ApprovalDecision.REJECT,
            tool = ideTool("create_new_file"),
            permissionEffectValue = PermissionEffect.ALLOW,
        )
        AgentLoop(allowedHost).run()
        assertEquals(0, allowedHost.approvalRequests)
        assertEquals(listOf("create_new_file"), allowedHost.executed)

        val readCall = StreamedToolCall(0, "call_2", "read_file", "{\"pathInProject\":\"a.ts\"}")
        val askedGateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(readCall), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val askedHost = FakeHost(
            askedGateway,
            ChatMode.AGENT,
            ApprovalDecision.REJECT,
            tool = ideTool("read_file"),
            permissionEffectValue = PermissionEffect.ASK,
        )
        AgentLoop(askedHost).run()
        assertEquals(1, askedHost.approvalRequests)
        assertTrue(askedHost.executed.isEmpty())

        val deniedGateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val deniedHost = FakeHost(
            deniedGateway,
            ChatMode.AGENT,
            ApprovalDecision.APPROVE,
            tool = ideTool("create_new_file"),
            permissionEffectValue = PermissionEffect.DENY,
        )
        AgentLoop(deniedHost).run()
        assertEquals(0, deniedHost.approvalRequests)
        assertTrue(deniedHost.executed.isEmpty())
        assertEquals("error", deniedHost.updated.last().status)
    }

    @Test
    fun `read-only tool runs without approval and error result is reported`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "read_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Ошибка прочитана", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.PLAN,
            tool = ideTool("read_file"),
            executeResult = McpCallResult("boom", isError = true),
        )

        AgentLoop(host).run()

        assertEquals(0, host.approvalRequests)
        assertEquals(listOf("read_file"), host.executed)
        assertEquals("error", host.updated.last().status)
        assertTrue(host.updated.last().result!!.contains("boom"))
        assertFalse(host.started.isEmpty())
    }

    @Test
    fun `reasoning effort is passed to request when enabled and omitted when null`() = runBlocking {
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("ok", "", emptyList(), "stop"),
                ChatResult("ok", "", emptyList(), "stop"),
            ),
        )
        AgentLoop(FakeHost(gateway, ChatMode.CHAT, reasoningEffortValue = "high")).run()
        AgentLoop(FakeHost(gateway, ChatMode.CHAT, reasoningEffortValue = null)).run()

        assertEquals("high", gateway.captured[0].reasoningEffort)
        assertNull(gateway.captured[1].reasoningEffort)
    }

    @Test
    fun `read-only tools from one batch execute concurrently`() = runBlocking {
        val call1 = StreamedToolCall(0, "call_1", "read_file", "{\"pathInProject\":\"a.ts\"}")
        val call2 = StreamedToolCall(0, "call_2", "read_file", "{\"pathInProject\":\"b.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call1, call2), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("read_file"),
            delayMs = 80,
        )

        AgentLoop(host).run()

        assertEquals(2, host.executed.size)
        assertTrue("read-only calls should run in parallel", host.maxActive >= 2)
    }

    @Test
    fun `pauses when run token limit is reached`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "read_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls", promptTokens = 80, completionTokens = 40),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("read_file"),
            maxRunTokensValue = 100,
        )

        AgentLoop(host).run()

        assertEquals(listOf("stop_tokens"), host.paused)
    }

    @Test
    fun `checkpoint hooks wrap mutating tools only and compaction is attempted`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("create_new_file"),
            autoApproved = true,
        )

        AgentLoop(host).run()

        assertEquals(1, host.beforeHooks)
        assertEquals(1, host.afterHooks)
        assertEquals(2, host.compactCalls)
    }

    @Test
    fun `cancellation from hook is rethrown and mutating tool is not executed`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("create_new_file"),
            autoApproved = true,
            beforeHookException = kotlinx.coroutines.CancellationException("stop"),
        )

        var thrown = false
        try {
            AgentLoop(host).run()
        } catch (e: kotlinx.coroutines.CancellationException) {
            thrown = true
        }

        assertTrue(thrown)
        assertTrue(host.executed.isEmpty())
    }

    @Test
    fun `cancellation from compaction stops the run before the request`() = runBlocking {
        val gateway = FakeGateway(mutableListOf(ChatResult("ok", "", emptyList(), "stop")))
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            compactException = kotlinx.coroutines.CancellationException("stop"),
        )

        var thrown = false
        try {
            AgentLoop(host).run()
        } catch (e: kotlinx.coroutines.CancellationException) {
            thrown = true
        }

        assertTrue(thrown)
        assertEquals(0, gateway.requests)
    }

    @Test
    fun `untrusted content escalates auto-approval and always is not remembered`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            ApprovalDecision.ALWAYS,
            tool = ideTool("create_new_file"),
            autoApproved = true,
            untrustedSeen = true,
        )

        AgentLoop(host).run()

        assertEquals(1, host.approvalRequests)
        assertFalse(host.alwaysAllowed)
        assertEquals(listOf("create_new_file"), host.executed)
    }

    @Test
    fun `delete tool is not covered by session approval`() = runBlocking {
        val call1 = StreamedToolCall(0, "call_1", "delete_file", "{\"pathInProject\":\"a.ts\"}")
        val call2 = StreamedToolCall(0, "call_2", "delete_file", "{\"pathInProject\":\"b.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call1), "tool_calls"),
                ChatResult("", "", listOf(call2), "tool_calls"),
                ChatResult("Удалено", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(gateway, ChatMode.AGENT, ApprovalDecision.ALWAYS, tool = ideTool("delete_file"))

        AgentLoop(host).run()

        assertEquals(2, host.approvalRequests)
        assertFalse(host.alwaysAllowed)
        assertEquals(listOf("delete_file", "delete_file"), host.executed)
    }

    @Test
    fun `wrap up nudge is added after tools with empty reply and disables tools`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("", "", emptyList(), "stop"),
                ChatResult("Итог", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("create_new_file"),
            autoApproved = true,
        )

        AgentLoop(host).run()

        assertEquals(3, gateway.requests)
        assertTrue(host.nudges.any { it == listOf(AgentLoopPolicy.WRAP_UP_NUDGE) })
        assertTrue(host.disabledTools.any { it })
        assertEquals("Итог", host.completedContents.last())
    }

    @Test
    fun `plan mode nudges create_plan when model replies with text only`() = runBlocking {
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("Вот план текстом", "", emptyList(), "stop"),
                ChatResult("План создан", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(gateway, ChatMode.PLAN, planActive = false)

        AgentLoop(host).run()

        assertEquals(2, gateway.requests)
        assertTrue(host.nudges.any { it == listOf(AgentLoopPolicy.DRAFT_PLAN_NUDGE) })
    }

    @Test
    fun `question from model stops nudges`() = runBlocking {
        val gateway = FakeGateway(
            mutableListOf(ChatResult("Какой вариант выбрать: A или B?", "", emptyList(), "stop")),
        )
        val host = FakeHost(gateway, ChatMode.PLAN, planActive = false)

        AgentLoop(host).run()

        assertEquals(1, gateway.requests)
        assertFalse(host.nudges.any { it.isNotEmpty() })
    }

    @Test
    fun `length continue nudge is repeated at most three times while plan has open todos`() = runBlocking {
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("часть 1", "", emptyList(), "length"),
                ChatResult("часть 2", "", emptyList(), "length"),
                ChatResult("часть 3", "", emptyList(), "length"),
                ChatResult("часть 4", "", emptyList(), "length"),
            ),
        )
        val host = FakeHost(gateway, ChatMode.AGENT, planActive = true, openTodos = true)

        AgentLoop(host).run()

        assertEquals(4, gateway.requests)
        assertEquals(3, host.nudges.count { it == listOf(AgentLoopPolicy.LENGTH_CONTINUE_NUDGE) })
    }

    @Test
    fun `blocked tool is reported as error without approval or execution`() = runBlocking {
        val call = StreamedToolCall(0, "call_1", "create_new_file", "{\"pathInProject\":\".env\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            decision = ApprovalDecision.APPROVE,
            tool = ideTool("create_new_file"),
            blockedReason = "Доступ к секретному пути запрещён",
        )

        AgentLoop(host).run()

        assertEquals(0, host.approvalRequests)
        assertTrue(host.executed.isEmpty())
        assertEquals("error", host.updated.last().status)
        assertTrue(host.updated.last().result!!.contains("запрещён"))
    }

    @Test
    fun `verify until green injects prompt and blocks fix after round limit`() = runBlocking {
        val verifyCall = StreamedToolCall(0, "call_1", "get_file_problems", "{}")
        val fixCall1 = StreamedToolCall(0, "call_2", "create_new_file", "{\"pathInProject\":\"a.ts\"}")
        val fixCall2 = StreamedToolCall(0, "call_3", "create_new_file", "{\"pathInProject\":\"b.ts\"}")
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(verifyCall), "tool_calls"),
                ChatResult("", "", listOf(fixCall1), "tool_calls"),
                ChatResult("", "", listOf(fixCall2), "tool_calls"),
                ChatResult("Осталась ошибка в b.ts", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("get_file_problems"),
            autoApproved = true,
            verifyEnabled = true,
            verifyRounds = 1,
            tools = listOf(ideTool("get_file_problems"), ideTool("create_new_file")),
        )

        AgentLoop(host).run()

        assertEquals(4, gateway.requests)
        assertTrue(host.nudges.first().singleOrNull()?.contains("VERIFY-UNTIL-GREEN") == true)
        assertTrue(host.nudges.any { it == listOf(VerifyPolicy.limitNudge(1)) })
        assertEquals(listOf("get_file_problems", "create_new_file"), host.executed)
        assertEquals("error", host.updated.last().status)
        assertTrue(host.updated.last().result!!.contains("лимит"))
    }

    @Test
    fun `verify nudge is not sent when disabled`() = runBlocking {
        val gateway = FakeGateway(mutableListOf(ChatResult("ok", "", emptyList(), "stop")))
        val host = FakeHost(gateway, ChatMode.AGENT, verifyEnabled = false)
        AgentLoop(host).run()
        assertTrue(host.nudges.none { it.any { nudge -> nudge.contains("VERIFY-UNTIL-GREEN") } })
    }

    @Test
    fun `long-running terminal command returns early and card gets late output`() = runBlocking {
        val call = StreamedToolCall(
            0,
            "call_1",
            "execute_terminal_command",
            "{\"command\":\"npm run dev\",\"timeout\":60000}",
        )
        val deferred = CompletableDeferred<McpCallResult>()
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Сервер запущен", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("execute_terminal_command"),
            autoApproved = true,
            backgroundDeferred = deferred,
        )

        AgentLoop(host, longRunningGraceMs = 30).run()

        assertEquals(listOf("execute_terminal_command"), host.backgroundLaunched)
        assertEquals("done", host.updated.last().status)
        assertTrue(host.updated.last().result!!.contains("фоне"))
        assertEquals(1, host.backgroundFinished.size)
        assertEquals(2, gateway.requests)

        deferred.complete(McpCallResult("VITE v8.4.4 ready\nLocal: http://localhost:5173/"))
        withTimeout(2_000) {
            while (host.lateUpdated.isEmpty()) delay(5)
        }
        assertEquals("done", host.lateUpdated.single().status)
        assertTrue(host.lateUpdated.single().result!!.contains("http://localhost:5173/"))
    }

    @Test
    fun `long-running terminal command uses immediate error when it returns before grace`() = runBlocking {
        val call = StreamedToolCall(
            0,
            "call_1",
            "execute_terminal_command",
            "{\"command\":\"npm run dev\",\"timeout\":60000}",
        )
        val deferred = CompletableDeferred(McpCallResult("command not found", isError = true))
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("execute_terminal_command"),
            autoApproved = true,
            backgroundDeferred = deferred,
        )

        AgentLoop(host, longRunningGraceMs = 1_000).run()

        assertEquals(1, host.backgroundLaunched.size)
        assertTrue(host.backgroundFinished.isEmpty())
        assertEquals("error", host.updated.last().status)
        assertTrue(host.updated.last().result!!.contains("command not found"))
    }

    @Test
    fun `short terminal command executes synchronously`() = runBlocking {
        val call = StreamedToolCall(
            0,
            "call_1",
            "execute_terminal_command",
            "{\"command\":\"npm test\"}",
        )
        val deferred = CompletableDeferred<McpCallResult>()
        val gateway = FakeGateway(
            mutableListOf(
                ChatResult("", "", listOf(call), "tool_calls"),
                ChatResult("Готово", "", emptyList(), "stop"),
            ),
        )
        val host = FakeHost(
            gateway,
            ChatMode.AGENT,
            tool = ideTool("execute_terminal_command"),
            executeResult = McpCallResult("tests passed"),
            autoApproved = true,
            backgroundDeferred = deferred,
        )

        AgentLoop(host, longRunningGraceMs = 30).run()

        assertTrue(host.backgroundLaunched.isEmpty())
        assertTrue(host.backgroundFinished.isEmpty())
        assertEquals(listOf("execute_terminal_command"), host.executed)
        assertEquals("done", host.updated.last().status)
        assertEquals("tests passed", host.updated.last().result)
    }
}
