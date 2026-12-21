package ru.transitcard.ai.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import ru.transitcard.ai.llm.ProviderConnection
import ru.transitcard.ai.llm.ProviderRegistry

/**
 * Настройки одного провайдера. Само наличие записи в карте означает, что провайдер
 * добавлен пользователем в настройках.
 */
@Serializable
data class ProviderConfig(
    val endpoint: String = "",
    val headersJson: String = "{}",
    val caCertificate: String = "",
    /** Модель по умолчанию для этого провайдера (сырой id модели). */
    val defaultModel: String = "",
    val enabled: Boolean = true,
)

/** Хранит конфиги провайдеров в одной JSON-строке настроек. */
object ProviderConfigStore {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    fun parse(raw: String): Map<String, ProviderConfig> {
        if (raw.isBlank()) return emptyMap()
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return emptyMap()
        val obj = root as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, ProviderConfig>()
        obj.forEach { (rawId, element) ->
            val providerId = rawId.trim()
            if (!ProviderRegistry.isKnown(providerId)) return@forEach
            val config = runCatching {
                json.decodeFromJsonElement(ProviderConfig.serializer(), element)
            }.getOrNull() ?: return@forEach
            result[providerId] = normalize(providerId, config)
        }
        return result
    }

    fun encode(configs: Map<String, ProviderConfig>): String {
        val normalized = LinkedHashMap<String, ProviderConfig>()
        ProviderRegistry.ids.forEach { providerId ->
            configs[providerId]?.let { normalized[providerId] = normalize(providerId, it) }
        }
        if (normalized.isEmpty()) return ""
        val root = JsonObject(
            normalized.mapValues { (_, config) ->
                json.encodeToJsonElement(ProviderConfig.serializer(), config)
            },
        )
        return json.encodeToString(JsonObject.serializer(), root)
    }

    fun normalize(providerId: String, config: ProviderConfig): ProviderConfig {
        val provider = ProviderRegistry.find(providerId) ?: return config
        return config.copy(
            endpoint = config.endpoint.trim(),
            headersJson = if (provider.supportsHeaders) config.headersJson.trim().ifBlank { "{}" } else "{}",
            caCertificate = if (provider.supportsCaCertificate) config.caCertificate.trim() else "",
            defaultModel = config.defaultModel.trim(),
        )
    }
}

/** Составные ключи моделей вида `provider/model` для переопределений и настроек моделей. */
object ModelKeys {
    const val SEPARATOR = "/"
    const val AUTO_MODEL_ID = "auto"

    fun composite(providerId: String, model: String): String = "$providerId$SEPARATOR${model.trim()}"

    fun providerIdOf(key: String): String? {
        val trimmed = key.trim()
        if (trimmed == AUTO_MODEL_ID) return null
        val separator = trimmed.indexOf(SEPARATOR)
        if (separator <= 0) return null
        val candidate = trimmed.substring(0, separator)
        return if (ProviderRegistry.isKnown(candidate)) candidate else null
    }

    fun isComposite(key: String): Boolean = providerIdOf(key) != null

    fun modelOf(key: String): String {
        val trimmed = key.trim()
        return if (isComposite(trimmed)) trimmed.substringAfter(SEPARATOR) else trimmed
    }

    fun providerOr(key: String, fallback: String): String = providerIdOf(key) ?: fallback

    /** Ключ для записи в настройки: уже составной оставляем, старый сырой получает указанного провайдера. */
    fun migrateKey(key: String, legacyProviderId: String): String {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return ""
        if (ProviderRegistry.isKnown(trimmed)) return trimmed
        return if (isComposite(trimmed)) trimmed else composite(legacyProviderId, trimmed)
    }
}

/** Сборка подключения и проверка готовности провайдера. */
object ProviderRuntime {
    /**
     * Старая установка могла хранить только ключ TransitCard (без конфига провайдера):
     * считаем такой провайдер добавленным с endpoint по умолчанию.
     */
    fun effectiveConfigs(configs: Map<String, ProviderConfig>, apiKeys: Map<String, String>): Map<String, ProviderConfig> {
        if (configs.containsKey(ProviderRegistry.TRANSITCARD_ID)) return configs
        val legacyKey = apiKeys[ProviderRegistry.TRANSITCARD_ID].orEmpty()
        if (legacyKey.isBlank()) return configs
        return configs + (
            ProviderRegistry.TRANSITCARD_ID to ProviderConfig(
                endpoint = ProviderRegistry.DEFAULT_TRANSITCARD_ENDPOINT,
            )
        )
    }

    fun connection(providerId: String, config: ProviderConfig?, apiKey: String): ProviderConnection? {
        val provider = ProviderRegistry.find(providerId) ?: return null
        val baseUrl = ProviderRegistry.resolveBaseUrl(providerId, config?.endpoint.orEmpty())
        if (baseUrl.isBlank()) return null
        return ProviderConnection(
            providerId = providerId,
            title = provider.title,
            baseUrl = baseUrl,
            apiKey = if (provider.supportsApiKey) apiKey.trim() else "",
            headers = if (provider.supportsHeaders) {
                ProviderRegistry.parseHeaders(config?.headersJson.orEmpty())
            } else {
                emptyMap()
            },
            caCertificate = if (provider.supportsCaCertificate) config?.caCertificate.orEmpty().trim() else "",
            transitcardHeaders = provider.transitcardHeaders,
        )
    }

    fun isReady(providerId: String, config: ProviderConfig?, apiKey: String): Boolean {
        val provider = ProviderRegistry.find(providerId) ?: return false
        if (config == null || !config.enabled) return false
        if (provider.requiresApiKey && apiKey.isBlank()) return false
        if (provider.requiresEndpoint && ProviderRegistry.resolveBaseUrl(providerId, config.endpoint).isBlank()) {
            return false
        }
        return true
    }

    fun readyProviders(configs: Map<String, ProviderConfig>, apiKeys: Map<String, String>): List<String> =
        ProviderRegistry.ids.filter { providerId ->
            isReady(providerId, configs[providerId], apiKeys[providerId].orEmpty())
        }

    fun readinessProblem(providerId: String, config: ProviderConfig?, apiKey: String): String? {
        val provider = ProviderRegistry.find(providerId) ?: return "Неизвестный провайдер: $providerId"
        if (config == null) return "Провайдер ${provider.title} не добавлен в настройках."
        if (!config.enabled) return "Провайдер ${provider.title} выключен в настройках."
        if (provider.requiresApiKey && apiKey.isBlank()) return "Не задан API-ключ провайдера ${provider.title}."
        if (provider.requiresEndpoint && ProviderRegistry.resolveBaseUrl(providerId, config.endpoint).isBlank()) {
            return "Не задан Base URL провайдера ${provider.title}."
        }
        return null
    }
}
