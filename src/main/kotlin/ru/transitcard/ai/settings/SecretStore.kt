package ru.transitcard.ai.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.Executor
import java.util.concurrent.Executors

@Serializable
data class Secrets(
    val jiraToken: String = "",
    val confluenceToken: String = "",
    /** API-ключи провайдеров: id провайдера -> ключ. */
    val apiKeys: Map<String, String> = emptyMap(),
    /** Старое поле с единственным ключом TransitCard; при чтении переносится в apiKeys["transitcard"]. */
    val apiKey: String = "",
) {
    fun normalized(): Secrets {
        val keys = LinkedHashMap<String, String>()
        apiKeys.forEach { (rawId, rawKey) ->
            val providerId = rawId.trim()
            val key = rawKey.trim()
            if (providerId.isNotEmpty() && key.isNotEmpty()) keys[providerId] = key
        }
        val legacy = apiKey.trim()
        if (legacy.isNotEmpty() && keys[ru.transitcard.ai.llm.ProviderRegistry.TRANSITCARD_ID].isNullOrBlank()) {
            keys[ru.transitcard.ai.llm.ProviderRegistry.TRANSITCARD_ID] = legacy
        }
        return Secrets(
            jiraToken = jiraToken.trim(),
            confluenceToken = confluenceToken.trim(),
            apiKeys = keys,
            apiKey = "",
        )
    }

    fun isNotEmpty(): Boolean =
        apiKey.isNotBlank() || apiKeys.values.any { it.isNotBlank() } ||
            jiraToken.isNotBlank() || confluenceToken.isNotBlank()
}

/**
 * Имена записей в PasswordSafe намеренно не совпадают со старыми ("TransitCard AI",
 * "TransitCard AI Jira Token", "TransitCard AI Confluence Token"): их когда-то создал
 * другой IDE (WebStorm), и в их ACL нет текущего приложения, поэтому macOS просила пароль
 * при каждом запуске. Новую запись создаёт сам IDE — с продуктом в имени, чтобы разные
 * IDE не делили один item и не мешали друг другу в ACL связки ключей.
 */
internal const val SECRET_ENTRY_REVISION = 2
internal const val SECRET_ENTRY_BASE = "TransitCard AI"
internal const val SECRET_USERNAME = "transitcard"

internal fun secretEntryName(productCode: String?): String {
    val scope = productCode?.trim()?.takeIf { it.isNotEmpty() }
    return if (scope == null) {
        "$SECRET_ENTRY_BASE v$SECRET_ENTRY_REVISION"
    } else {
        "$SECRET_ENTRY_BASE v$SECRET_ENTRY_REVISION ($scope)"
    }
}

internal fun currentSecretEntryName(): String =
    secretEntryName(
        runCatching { ApplicationInfo.getInstance().build.productCode }.getOrNull(),
    )

internal interface SecretBackend {
    fun get(name: String): String?
    fun set(name: String, value: String?)
}

internal class PasswordSafeBackend : SecretBackend {
    override fun get(name: String): String? =
        PasswordSafe.instance.getPassword(attributes(name))

    override fun set(name: String, value: String?) {
        val current = attributes(name)
        if (value == null) {
            PasswordSafe.instance.set(current, null)
            return
        }
        PasswordSafe.instance.set(current, Credentials(SECRET_USERNAME, value))
    }

    private fun attributes(name: String): CredentialAttributes =
        CredentialAttributes(name, SECRET_USERNAME)
}

/**
 * Хранит API-ключ и Jira/Confluence токены одной записью PasswordSafe в формате JSON.
 * Читает связку ключей один раз и кэширует результат в памяти; записи уходят в фоновый поток.
 */
internal class SecretRepository(
    private val backend: SecretBackend,
    private val saveExecutor: Executor = DEFAULT_SAVE_EXECUTOR,
    private val entryName: () -> String = ::currentSecretEntryName,
) {
    private val lock = Any()

    @Volatile
    private var cached: Secrets? = null

    fun cachedOrNull(): Secrets? = cached

    fun current(): Secrets = cached ?: Secrets()

    fun load(): Secrets {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            val raw = backend.get(entryName()).orEmpty().trim()
            val parsed = if (raw.startsWith("{")) {
                runCatching { JSON.decodeFromString(Secrets.serializer(), raw) }.getOrNull()
            } else {
                null
            }
            val loaded = parsed?.normalized() ?: Secrets()
            cached = loaded
            return loaded
        }
    }

    /** Обновляет кэш синхронно и возвращает true, если секреты изменились. */
    fun update(newSecrets: Secrets): Boolean {
        val normalized = newSecrets.normalized()
        synchronized(lock) {
            val previous = cached ?: Secrets()
            if (previous == normalized) return false
            cached = normalized
        }
        scheduleSave(normalized)
        return true
    }

    private fun scheduleSave(secrets: Secrets) {
        saveExecutor.execute {
            runCatching { persist(secrets) }
        }
    }

    private fun persist(secrets: Secrets) {
        if (secrets.isNotEmpty()) {
            backend.set(entryName(), JSON.encodeToString(Secrets.serializer(), secrets))
        } else {
            backend.set(entryName(), null)
        }
    }

    companion object {
        private val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        private val DEFAULT_SAVE_EXECUTOR: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "transitcard-secrets-save").apply { isDaemon = true }
        }
    }
}

object SecretStore {
    private val repository = SecretRepository(PasswordSafeBackend())

    /** Секреты из кэша; если кэш ещё не загружен - пустые значения, без обращения к связке ключей. */
    fun current(): Secrets = repository.current()

    /** Секреты из кэша или null, если они ещё не загружены. */
    fun cachedOrNull(): Secrets? = repository.cachedOrNull()

    /** Читает секреты из PasswordSafe один раз и дальше отдаёт их из кэша. Не вызывать на EDT. */
    fun load(): Secrets = repository.load()

    /** Обновляет кэш сразу, а запись в PasswordSafe уводит в фоновый поток. */
    fun update(secrets: Secrets): Boolean = repository.update(secrets)
}
