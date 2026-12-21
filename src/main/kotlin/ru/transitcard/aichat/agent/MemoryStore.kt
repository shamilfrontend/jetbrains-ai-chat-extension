package ru.transitcard.aichat.agent

import kotlinx.serialization.Serializable

@Serializable
data class MemoryItem(
    val type: String = "context",
    val key: String,
    val value: String,
    val tags: List<String> = emptyList(),
    val updatedAt: Long = 0L,
)

@Serializable
data class MemoryState(
    val decisions: List<MemoryItem> = emptyList(),
    val preferences: List<MemoryItem> = emptyList(),
    val context: List<MemoryItem> = emptyList(),
)

data class MemoryLimits(
    val decisions: Int,
    val preferences: Int,
    val context: Int,
    val maxBytes: Int,
    val valueMax: Int? = null,
)

sealed interface MemoryMutation {
    data class Ok(val state: MemoryState) : MemoryMutation
    data class Error(val message: String) : MemoryMutation
}

/**
 * Память агента по мотивам Sapphire memoryStore.ts:
 * короткие факты со scope user (машина) и workspace (репозиторий),
 * лимиты по числу записей и объёму, запрет секретоподобных значений.
 */
object MemoryStore {
    val USER_LIMITS = MemoryLimits(decisions = 12, preferences = 12, context = 12, maxBytes = 20_000, valueMax = 240)
    val WORKSPACE_LIMITS = MemoryLimits(decisions = 20, preferences = 20, context = 40, maxBytes = 50_000, valueMax = null)

    val TYPES = setOf("decision", "preference", "context")
    private const val USER_PROMPT_LIMIT = 4
    private const val WORKSPACE_PROMPT_LIMIT = 8

    private val secretRegex = Regex(
        """(?:api[_-]?key|secret|password|passwd|private[_-]?key|bearer\s|sk-[a-zA-Z0-9]{10,}|ghp_[a-zA-Z0-9]{20,}|xox[baprs]-)""",
        RegexOption.IGNORE_CASE,
    )

    fun looksLikeSecret(key: String, value: String): Boolean =
        secretRegex.containsMatchIn(key) || secretRegex.containsMatchIn(value)

    fun empty(): MemoryState = MemoryState()

    fun normalizeType(type: String?): String =
        type?.trim()?.lowercase()?.takeIf { it in TYPES } ?: "context"

    fun add(
        state: MemoryState,
        limits: MemoryLimits,
        type: String?,
        key: String,
        value: String,
        tags: List<String> = emptyList(),
        now: Long = System.currentTimeMillis(),
    ): MemoryMutation {
        val cleanKey = key.trim()
        var cleanValue = value.trim()
        if (cleanKey.isEmpty() || cleanValue.isEmpty()) {
            return MemoryMutation.Error("save_memory: key and value are required")
        }
        if (looksLikeSecret(cleanKey, cleanValue)) {
            return MemoryMutation.Error("save_memory: refusing to store secret-like content (api keys, tokens, passwords)")
        }
        val valueMax = limits.valueMax
        if (valueMax != null && cleanValue.length > valueMax) {
            cleanValue = cleanValue.take(valueMax)
        }
        val entry = MemoryItem(
            type = normalizeType(type),
            key = cleanKey,
            value = cleanValue,
            tags = tags.map { it.trim() }.filter { it.isNotEmpty() },
            updatedAt = now,
        )
        val cleared = withoutKey(state, cleanKey)
        val bucket = bucketOf(entry.type)
        val next = when (bucket) {
            "decisions" -> cleared.copy(decisions = (listOf(entry) + cleared.decisions).take(limits.decisions))
            "preferences" -> cleared.copy(preferences = (listOf(entry) + cleared.preferences).take(limits.preferences))
            else -> cleared.copy(context = (listOf(entry) + cleared.context).take(limits.context))
        }
        return MemoryMutation.Ok(shrink(next, limits))
    }

    fun forget(state: MemoryState, key: String, scope: String): MemoryMutation {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return MemoryMutation.Error("save_memory: key is required")
        val next = withoutKey(state, cleanKey)
        val removed = next.decisions.size != state.decisions.size ||
            next.preferences.size != state.preferences.size ||
            next.context.size != state.context.size
        if (!removed) {
            return MemoryMutation.Error("save_memory: no $scope memory with key \"$cleanKey\".")
        }
        return MemoryMutation.Ok(next)
    }

    fun all(state: MemoryState): List<MemoryItem> =
        state.decisions + state.preferences + state.context

    fun selectRelevant(state: MemoryState, query: String, limit: Int): List<MemoryItem> {
        val items = all(state)
        if (items.isEmpty()) return emptyList()
        val tokens = query.lowercase()
            .split(Regex("[^\\p{L}\\p{N}_]+"))
            .filter { it.length >= 3 }
            .distinct()
        if (tokens.isEmpty()) return items.take(limit)
        val scored = items.map { item ->
            val haystack = (item.key + " " + item.value + " " + item.tags.joinToString(" ")).lowercase()
            val score = tokens.count { haystack.contains(it) }
            item to score
        }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<MemoryItem, Int>> { it.second }.thenByDescending { it.first.updatedAt })
            .map { it.first }
        if (scored.isNotEmpty()) return scored.take(limit)
        return items.take(minOf(3, limit))
    }

    fun formatPrompt(user: MemoryState, workspace: MemoryState, query: String): String {
        val userItems = selectRelevant(user, query, USER_PROMPT_LIMIT)
        val workspaceItems = selectRelevant(workspace, query, WORKSPACE_PROMPT_LIMIT)
        if (userItems.isEmpty() && workspaceItems.isEmpty()) return ""
        val parts = mutableListOf<String>()
        if (userItems.isNotEmpty()) {
            parts.add("## О пользователе (scope: user)\n" + userItems.joinToString("\n") { formatItem(it) })
        }
        if (workspaceItems.isNotEmpty()) {
            parts.add("## Этот репозиторий (scope: workspace)\n" + workspaceItems.joinToString("\n") { formatItem(it) })
        }
        parts.add("Используй save_memory, чтобы запомнить новый долгоживущий факт, или forget=true, чтобы удалить старый.")
        return parts.joinToString("\n\n")
    }

    fun formatItem(item: MemoryItem): String = "- [${item.type}] ${item.key}: ${item.value}"

    private fun withoutKey(state: MemoryState, key: String): MemoryState = state.copy(
        decisions = state.decisions.filterNot { it.key.equals(key, ignoreCase = true) },
        preferences = state.preferences.filterNot { it.key.equals(key, ignoreCase = true) },
        context = state.context.filterNot { it.key.equals(key, ignoreCase = true) },
    )

    private fun bucketOf(type: String): String = when (type) {
        "decision" -> "decisions"
        "preference" -> "preferences"
        else -> "context"
    }

    private fun shrink(state: MemoryState, limits: MemoryLimits): MemoryState {
        var current = state
        while (byteSize(current) > limits.maxBytes) {
            val oldest = all(current).minByOrNull { it.updatedAt } ?: break
            val next = withoutKey(current, oldest.key)
            if (next == current) break
            current = next
        }
        return current
    }

    fun byteSize(state: MemoryState): Int = all(state).sumOf { item ->
        item.key.length + item.value.length + item.tags.sumOf { it.length }
    }
}
