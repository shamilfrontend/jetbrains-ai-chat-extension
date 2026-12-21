package ru.transitcard.aichat.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

enum class ProviderKind(val label: String) {
    CLOUD("Облачный"),
    LOCAL("Локальный"),
    CUSTOM("Свой endpoint"),
}

/**
 * Описание одного LLM-провайдера в стиле Sapphire.
 * Все поддерживаемые провайдеры говорят на OpenAI-совместимом Chat Completions.
 */
data class ProviderDefinition(
    val id: String,
    val title: String,
    val description: String,
    val kind: ProviderKind,
    /** Фиксированный base URL (облачные API); null - endpoint задаёт пользователь. */
    val fixedBaseUrl: String? = null,
    /** Значение endpoint по умолчанию, если URL редактируемый. */
    val defaultEndpoint: String = "",
    val requiresApiKey: Boolean = false,
    val supportsApiKey: Boolean = true,
    val requiresEndpoint: Boolean = false,
    val supportsHeaders: Boolean = false,
    val supportsCaCertificate: Boolean = false,
    /** Отправлять корпоративные заголовки X-Client / X-Request-Id / X-Feature. */
    val transitcardHeaders: Boolean = false,
    val defaultModels: List<String> = emptyList(),
    val usageUrl: String? = null,
) {
    val editableEndpoint: Boolean get() = fixedBaseUrl == null
    val supportsEndpoint: Boolean get() = fixedBaseUrl == null
}

object ProviderRegistry {
    const val DEEPSEEK_ID = "deepseek"
    const val KIMI_ID = "kimi"
    const val OPENROUTER_ID = "openRouter"
    const val OLLAMA_ID = "ollama"
    const val VLLM_ID = "vLLM"
    const val LMSTUDIO_ID = "lmStudio"
    const val LITELLM_ID = "liteLLM"
    const val OPENAI_COMPATIBLE_ID = "openAICompatible"
    const val TRANSITCARD_ID = "transitcard"

    const val DEFAULT_PROVIDER_ID = DEEPSEEK_ID
    const val DEFAULT_TRANSITCARD_ENDPOINT = "https://llm.transitcard.ru"

    const val DEEPSEEK_USAGE_URL = "https://platform.deepseek.com/usage"
    const val KIMI_USAGE_URL = "https://platform.kimi.ai"

    const val DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1"
    const val KIMI_BASE_URL = "https://api.moonshot.ai/v1"
    const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"

    val openRouterDefaultModels = listOf(
        "anthropic/claude-opus-4",
        "anthropic/claude-sonnet-4",
        "qwen/qwen3-235b-a22b",
        "anthropic/claude-3.7-sonnet",
        "anthropic/claude-3.5-sonnet",
        "deepseek/deepseek-r1",
        "deepseek/deepseek-r1-zero:free",
        "mistralai/devstral-small:free",
    )

    val deepSeekDefaultModels = listOf(
        "deepseek-flash",
        "deepseek-v4-pro",
        "deepseek-chat",
        "deepseek-reasoner",
    )

    val providers: List<ProviderDefinition> = listOf(
        ProviderDefinition(
            id = DEEPSEEK_ID,
            title = "DeepSeek",
            description = DEEPSEEK_BASE_URL,
            kind = ProviderKind.CLOUD,
            fixedBaseUrl = DEEPSEEK_BASE_URL,
            requiresApiKey = true,
            defaultModels = deepSeekDefaultModels,
            usageUrl = DEEPSEEK_USAGE_URL,
        ),
        ProviderDefinition(
            id = KIMI_ID,
            title = "Kimi",
            description = KIMI_BASE_URL,
            kind = ProviderKind.CLOUD,
            fixedBaseUrl = KIMI_BASE_URL,
            requiresApiKey = true,
            usageUrl = KIMI_USAGE_URL,
        ),
        ProviderDefinition(
            id = OPENROUTER_ID,
            title = "OpenRouter",
            description = OPENROUTER_BASE_URL,
            kind = ProviderKind.CLOUD,
            fixedBaseUrl = OPENROUTER_BASE_URL,
            requiresApiKey = true,
            defaultModels = openRouterDefaultModels,
        ),
        ProviderDefinition(
            id = TRANSITCARD_ID,
            title = "TransitCard LLM",
            description = DEFAULT_TRANSITCARD_ENDPOINT,
            kind = ProviderKind.CUSTOM,
            defaultEndpoint = DEFAULT_TRANSITCARD_ENDPOINT,
            requiresApiKey = true,
            requiresEndpoint = true,
            supportsCaCertificate = true,
            transitcardHeaders = true,
        ),
        ProviderDefinition(
            id = OLLAMA_ID,
            title = "Ollama",
            description = "Локальный сервер",
            kind = ProviderKind.LOCAL,
            defaultEndpoint = "http://127.0.0.1:11434",
            requiresEndpoint = true,
            supportsApiKey = false,
        ),
        ProviderDefinition(
            id = VLLM_ID,
            title = "vLLM",
            description = "Локальный OpenAI-совместимый сервер",
            kind = ProviderKind.LOCAL,
            defaultEndpoint = "http://localhost:8000",
            requiresEndpoint = true,
            supportsApiKey = false,
        ),
        ProviderDefinition(
            id = LMSTUDIO_ID,
            title = "LM Studio",
            description = "Локальный сервер",
            kind = ProviderKind.LOCAL,
            defaultEndpoint = "http://localhost:1234",
            requiresEndpoint = true,
            supportsApiKey = false,
        ),
        ProviderDefinition(
            id = LITELLM_ID,
            title = "LiteLLM",
            description = "Прокси OpenAI-совместимого API",
            kind = ProviderKind.LOCAL,
            defaultEndpoint = "",
            requiresEndpoint = true,
            supportsApiKey = false,
        ),
        ProviderDefinition(
            id = OPENAI_COMPATIBLE_ID,
            title = "OpenAI Compatible",
            description = "Свой base URL, ключ и заголовки",
            kind = ProviderKind.CUSTOM,
            defaultEndpoint = "",
            requiresApiKey = false,
            requiresEndpoint = true,
            supportsHeaders = true,
            supportsCaCertificate = true,
        ),
    )

    private val byId: Map<String, ProviderDefinition> = providers.associateBy { it.id }

    /** Порядок отображения провайдеров в UI. */
    val ids: List<String> = providers.map { it.id }

    fun find(providerId: String?): ProviderDefinition? = byId[providerId?.trim().orEmpty()]

    fun require(providerId: String): ProviderDefinition =
        find(providerId) ?: error("Неизвестный провайдер: $providerId")

    fun isKnown(providerId: String?): Boolean = find(providerId) != null

    fun titleOf(providerId: String?): String = find(providerId)?.title ?: providerId?.takeIf { it.isNotBlank() } ?: "Провайдер"

    /**
     * Итоговый OpenAI-совместимый base URL: фиксированный у облачных, у остальных -
     * endpoint из настроек (или дефолт) с нормализованным `/v1`.
     */
    fun resolveBaseUrl(providerId: String, endpoint: String): String {
        val provider = require(providerId)
        provider.fixedBaseUrl?.let { return it }
        val raw = endpoint.trim().ifBlank { provider.defaultEndpoint }.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        return if (raw.endsWith("/v1", ignoreCase = true)) raw else "$raw/v1"
    }

    fun parseHeaders(headersJson: String): Map<String, String> {
        val trimmed = headersJson.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val element = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
            ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        element.forEach { (key, value) ->
            val text = (value as? JsonPrimitive)?.contentOrNull
            if (text != null) result[key] = text
        }
        return result
    }

    fun isValidHeadersJson(headersJson: String): Boolean {
        val trimmed = headersJson.trim()
        if (trimmed.isEmpty()) return true
        val element = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject ?: return false
        return element.values.all { it is JsonPrimitive }
    }

    /** Модели, которые провайдер показывает до/вместо ответа `GET /v1/models`. */
    fun defaultModelsOf(providerId: String): List<String> = find(providerId)?.defaultModels.orEmpty()
}

/**
 * Собранные настройки подключения одного провайдера: готовы к созданию клиента.
 */
data class ProviderConnection(
    val providerId: String,
    val title: String,
    val baseUrl: String,
    val apiKey: String,
    val headers: Map<String, String> = emptyMap(),
    val caCertificate: String = "",
    val transitcardHeaders: Boolean = false,
) {
    val cacheKey: String
        get() = listOf(
            providerId,
            baseUrl,
            apiKey,
            headers.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" },
            caCertificate,
        ).joinToString("|")

    fun createClient(feature: String = "Chat"): OpenAiGatewayClient = OpenAiGatewayClient(
        baseUrl = baseUrl,
        apiKey = apiKey,
        caCertificatePath = caCertificate,
        feature = feature,
        extraHeaders = headers,
        transitcardHeaders = transitcardHeaders,
    )
}
