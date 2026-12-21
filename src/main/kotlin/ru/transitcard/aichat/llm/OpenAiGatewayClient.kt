package ru.transitcard.aichat.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

open class OpenAiGatewayClient(
    baseUrl: String,
    private val apiKey: String,
    caCertificatePath: String = "",
    private val feature: String = "Chat",
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val transitcardHeaders: Boolean = false,
    private val httpClient: OkHttpClient = createHttpClient(caCertificatePath),
) {
    private val normalizedBase: String = normalizeBaseUrl(baseUrl)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = true
    }

    open suspend fun listModels(): List<String> = listModelDetails().map { it.id }

    /** Освобождает пул соединений и executor при смене настроек подключения. */
    open fun close() {
        runCatching { httpClient.dispatcher.executorService.shutdown() }
        runCatching { httpClient.connectionPool.evictAll() }
    }

    open suspend fun listModelDetails(): List<GatewayModel> = withContext(Dispatchers.IO) {
        var attempt = 0
        while (true) {
            ensureActive()
            val request = Request.Builder()
                .url(endpoint("models"))
                .get()
                .apply {
                    header("Authorization", "Bearer ${apiKey.ifBlank { "unused" }}")
                    if (transitcardHeaders) {
                        header("X-Client", "transitcard-jetbrains")
                        header("X-Request-Id", UUID.randomUUID().toString())
                        header("X-Feature", feature)
                    }
                    extraHeaders.forEach { (name, value) -> header(name, value) }
                    header("Accept", "application/json")
                }
                .build()

            val call = httpClient.newCall(request)
            val job = currentCoroutineContext()[Job]
            val cancellationHandle = job?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }

            var retryable = false
            var retryAfter: String? = null
            try {
                call.execute().use { response ->
                    val responseBody = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        return@withContext parseModelDetails(responseBody)
                    }
                    if (RetryPolicy.isRetryableStatus(response.code) && attempt < RetryPolicy.MAX_RETRIES) {
                        retryable = true
                        retryAfter = response.header("Retry-After")
                    } else {
                        throw httpError(response.code, responseBody)
                    }
                }
            } catch (e: GatewayException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (!currentCoroutineContext().isActive) throw CancellationException("Запрос отменён", e)
                if (attempt < RetryPolicy.MAX_RETRIES) {
                    retryable = true
                } else {
                    throw GatewayException("Не удалось подключиться к API-провайдеру: ${e.message}", cause = e)
                }
            } finally {
                cancellationHandle?.dispose()
            }

            if (retryable) {
                delay(RetryPolicy.delayMillis(attempt, retryAfter))
                attempt++
                continue
            }
        }
        @Suppress("UNREACHABLE_CODE")
        emptyList()
    }

    open suspend fun streamChat(
        baseRequest: ChatCompletionRequest,
        listener: ChatStreamListener,
    ): ChatResult = withContext(Dispatchers.IO) {
        var attempt = 0
        var includeStreamOptions = baseRequest.streamOptions != null

        while (true) {
            ensureActive()
            val request = baseRequest.copy(
                streamOptions = if (includeStreamOptions) baseRequest.streamOptions else null,
            )
            try {
                return@withContext executeStream(request, listener)
            } catch (e: StreamOptionsUnsupportedException) {
                if (includeStreamOptions) {
                    includeStreamOptions = false
                    continue
                }
                throw GatewayException(e.message ?: "Провайдер отклонил запрос (400)", 400, e)
            } catch (e: RetryableGatewayException) {
                if (!currentCoroutineContext().isActive) throw CancellationException("Запрос отменён", e)
                if (e.original.modelUnavailable) throw e.original
                if (attempt < RetryPolicy.MAX_RETRIES) {
                    delay(RetryPolicy.delayMillis(attempt, e.retryAfter))
                    attempt++
                    continue
                }
                throw e.original
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayException) {
                if (!e.modelUnavailable &&
                    e.status != null &&
                    RetryPolicy.isRetryableStatus(e.status) &&
                    attempt < RetryPolicy.MAX_RETRIES
                ) {
                    delay(RetryPolicy.delayMillis(attempt, null))
                    attempt++
                    continue
                }
                throw e
            } catch (e: IOException) {
                if (!currentCoroutineContext().isActive) throw CancellationException("Запрос отменён", e)
                if (attempt < RetryPolicy.MAX_RETRIES) {
                    delay(RetryPolicy.delayMillis(attempt, null))
                    attempt++
                    continue
                }
                throw GatewayException("Ошибка соединения с API-провайдером: ${e.message}", cause = e)
            }
        }
        @Suppress("UNREACHABLE_CODE")
        ChatResult("", "", emptyList(), null)
    }

    private suspend fun executeStream(
        request: ChatCompletionRequest,
        listener: ChatStreamListener,
    ): ChatResult {
        val body = json.encodeToString(ChatCompletionRequest.serializer(), request)
            .toRequestBody(JSON_MEDIA_TYPE)
        val httpRequest = Request.Builder()
            .url(endpoint("chat/completions"))
            .post(body)
            .apply {
                header("Authorization", "Bearer ${apiKey.ifBlank { "unused" }}")
                if (transitcardHeaders) {
                    header("X-Client", "transitcard-jetbrains")
                    header("X-Request-Id", UUID.randomUUID().toString())
                    header("X-Feature", feature)
                }
                extraHeaders.forEach { (name, value) -> header(name, value) }
                header("Accept", "text/event-stream")
            }
            .build()

        val call = httpClient.newCall(httpRequest)
        val job = currentCoroutineContext()[Job]
        val cancellationHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }

        try {
            val response = try {
                call.execute()
            } catch (e: IOException) {
                if (!currentCoroutineContext().isActive) throw CancellationException("Запрос отменён", e)
                throw RetryableGatewayException(
                    GatewayException("Ошибка соединения с API-провайдером: ${e.message}", cause = e),
                    null,
                )
            }

            response.use { resp ->
                if (!resp.isSuccessful) {
                    val errorBody = resp.body?.string().orEmpty()
                    val error = httpError(resp.code, errorBody)
                    if (resp.code == 400 && request.streamOptions != null) {
                        throw StreamOptionsUnsupportedException(error.message ?: "400")
                    }
                    if (RetryPolicy.isRetryableStatus(resp.code) && !error.modelUnavailable) {
                        throw RetryableGatewayException(error, resp.header("Retry-After"))
                    }
                    throw error
                }

                val source = resp.body?.source()
                    ?: throw GatewayException("Пустой ответ провайдера")
                val accumulator = SseAccumulator()
                val content = StringBuilder()
                val reasoning = StringBuilder()
                val toolCalls = linkedMapOf<Int, ToolAccumulator>()
                var finishReason: String? = null
                var promptTokens: Int? = null
                var completionTokens: Int? = null

                fun processPayload(payload: String) {
                    val trimmed = payload.trim()
                    if (trimmed.isEmpty() || trimmed == "[DONE]") return
                    val element = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return
                    val obj = element as? JsonObject ?: return

                    val errorObject = obj["error"] as? JsonObject
                    if (errorObject != null) {
                        val message = errorObject.string("message") ?: "Ошибка провайдера"
                        throw GatewayException(message)
                    }

                    (obj["usage"] as? JsonObject)?.let { usage ->
                        promptTokens = usage.int("prompt_tokens") ?: promptTokens
                        completionTokens = usage.int("completion_tokens") ?: completionTokens
                    }

                    val choices = obj["choices"] as? JsonArray ?: return
                    val firstChoice = choices.firstOrNull() as? JsonObject ?: return
                    firstChoice.string("finish_reason")?.let { finishReason = it }

                    val delta = firstChoice["delta"] as? JsonObject ?: return
                    delta.string("content")?.let { text ->
                        if (text.isNotEmpty()) {
                            content.append(text)
                            listener.onContentDelta(text)
                        }
                    }
                    delta.string("reasoning_content")?.let { text ->
                        if (text.isNotEmpty()) {
                            reasoning.append(text)
                            listener.onReasoningDelta(text)
                        }
                    }
                    (delta["tool_calls"] as? JsonArray)?.forEach { rawCall ->
                        val callObject = rawCall as? JsonObject ?: return@forEach
                        val index = callObject.int("index") ?: 0
                        val accumulated = toolCalls.getOrPut(index) { ToolAccumulator(index) }
                        callObject.string("id")?.takeIf { it.isNotBlank() }?.let { accumulated.id = it }
                        callObject.string("type")?.takeIf { it.isNotBlank() }?.let { accumulated.type = it }
                        (callObject["function"] as? JsonObject)?.let { function ->
                            function.string("name")?.let { accumulated.name.append(it) }
                            function.string("arguments")?.let { accumulated.arguments.append(it) }
                            listener.onToolCallDelta(
                                StreamedToolCall(
                                    index = index,
                                    id = accumulated.id,
                                    name = accumulated.name.toString(),
                                    arguments = accumulated.arguments.toString(),
                                ),
                            )
                        }
                    }
                }

                try {
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        accumulator.acceptLine(line).forEach(::processPayload)
                    }
                    accumulator.finish().forEach(::processPayload)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    if (!currentCoroutineContext().isActive) throw CancellationException("Запрос отменён", e)
                    throw GatewayException("Поток ответа прерван: ${e.message}", cause = e)
                }

                val resultToolCalls = toolCalls.values
                    .sortedBy { it.index }
                    .map { accumulatedCall ->
                        StreamedToolCall(
                            index = accumulatedCall.index,
                            id = accumulatedCall.id.ifBlank { "call_${accumulatedCall.index}_${UUID.randomUUID()}" },
                            name = accumulatedCall.name.toString(),
                            arguments = accumulatedCall.arguments.toString().ifBlank { "{}" },
                        )
                    }

                return ChatResult(
                    content = content.toString(),
                    reasoningContent = reasoning.toString(),
                    toolCalls = resultToolCalls,
                    finishReason = finishReason,
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                )
            }
        } finally {
            cancellationHandle?.dispose()
        }
    }

    internal fun parseModelDetails(body: String): List<GatewayModel> {
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull()
        val root = element as? JsonObject ?: return emptyList()
        val data = root["data"] as? JsonArray ?: return emptyList()
        return data.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.string("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (!ModelCapabilities.isChatModel(id)) return@mapNotNull null
            GatewayModel(id = id, contextWindow = obj.contextWindowCandidate())
        }
    }

    private fun JsonObject.contextWindowCandidate(): Int? {
        CONTEXT_WINDOW_KEYS.forEach { key ->
            (this[key] as? JsonPrimitive)?.let { primitive ->
                val value = primitive.intOrNull ?: primitive.contentOrNull?.toIntOrNull()
                if (value != null && value > 0) return value
            }
        }
        CONTEXT_WINDOW_NESTED_KEYS.forEach { key ->
            (this[key] as? JsonObject)?.let { nested ->
                CONTEXT_WINDOW_KEYS.forEach { nestedKey ->
                    (nested[nestedKey] as? JsonPrimitive)?.let { primitive ->
                        val value = primitive.intOrNull ?: primitive.contentOrNull?.toIntOrNull()
                        if (value != null && value > 0) return value
                    }
                }
            }
        }
        return null
    }

    private fun endpoint(path: String): String = "$normalizedBase/${path.trimStart('/')}"

    private fun httpError(status: Int, body: String): GatewayException {
        val detail = GatewayErrorMessages.extractDetail(body).ifBlank { body.trim() }.take(800)
        val prefix = when (status) {
            400 -> "Провайдер отклонил запрос (400)"
            401 -> "Неверный API-ключ (401)"
            403 -> "Доступ запрещён (403)"
            404 -> "Метод не найден (404). Проверьте base URL"
            429 -> "Превышен лимит запросов (429)"
            in 500..599 -> "Ошибка провайдера ($status)"
            else -> "Ошибка провайдера ($status)"
        }
        val message = if (detail.isEmpty()) prefix else "$prefix: $detail"
        val modelUnavailable = GatewayErrorMessages.isModelUnavailable(status, body)
        val modelGroup = if (modelUnavailable) GatewayErrorMessages.parseModelGroup(body) else null
        return GatewayException(
            message = message,
            status = status,
            modelUnavailable = modelUnavailable,
            modelGroup = modelGroup,
        )
    }

    private class StreamOptionsUnsupportedException(message: String) : Exception(message)

    private class RetryableGatewayException(
        val original: GatewayException,
        val retryAfter: String?,
    ) : Exception(original.message, original)

    private class ToolAccumulator(val index: Int) {
        var id: String = ""
        var type: String = "function"
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val CONTEXT_WINDOW_KEYS = listOf(
            "context_length",
            "context_window",
            "max_context_length",
            "max_context_tokens",
            "max_model_len",
            "max_input_tokens",
            "n_ctx",
        )
        private val CONTEXT_WINDOW_NESTED_KEYS = listOf("meta", "metadata", "model_info", "architecture")

        fun normalizeBaseUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            require(trimmed.isNotEmpty()) { "Не задан Base URL провайдера" }
            require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                "Base URL провайдера должен начинаться с http:// или https://"
            }
            return if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
        }

        fun createHttpClient(caCertificatePath: String): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(90, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .writeTimeout(90, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)

            val ca = caCertificatePath.trim()
            if (ca.isNotEmpty()) {
                val tls = CaCertificates.loadPem(ca)
                builder.sslSocketFactory(tls.socketFactory, tls.trustManager)
            }
            return builder.build()
        }
    }
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull
