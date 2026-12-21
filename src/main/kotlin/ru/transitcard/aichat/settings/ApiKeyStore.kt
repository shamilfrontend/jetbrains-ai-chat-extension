package ru.transitcard.aichat.settings

import ru.transitcard.aichat.llm.ProviderRegistry

object ApiKeyStore {
    /** Ключ конкретного провайдера; для неизвестного провайдера - пустая строка. */
    fun getKey(providerId: String = ProviderRegistry.DEFAULT_PROVIDER_ID): String =
        SecretStore.load().apiKeys[providerId.trim()].orEmpty()

    fun getAll(): Map<String, String> = SecretStore.load().apiKeys

    fun setKey(providerId: String, value: String) {
        val id = providerId.trim()
        if (id.isEmpty()) return
        val keys = SecretStore.load().apiKeys.toMutableMap()
        val trimmed = value.trim()
        if (trimmed.isEmpty()) keys.remove(id) else keys[id] = trimmed
        SecretStore.update(SecretStore.load().copy(apiKeys = keys))
    }

    fun setKeys(values: Map<String, String>) {
        val keys = LinkedHashMap<String, String>()
        values.forEach { (rawId, rawValue) ->
            val id = rawId.trim()
            val value = rawValue.trim()
            if (id.isNotEmpty() && value.isNotEmpty()) keys[id] = value
        }
        SecretStore.update(SecretStore.load().copy(apiKeys = keys))
    }

    fun removeKey(providerId: String) {
        val id = providerId.trim()
        if (id.isEmpty()) return
        val keys = SecretStore.load().apiKeys.toMutableMap()
        if (keys.remove(id) != null) {
            SecretStore.update(SecretStore.load().copy(apiKeys = keys))
        }
    }
}
