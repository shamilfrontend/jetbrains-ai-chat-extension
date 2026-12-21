package ru.transitcard.aichat.agent

import ru.transitcard.aichat.llm.ModelCapabilities
import ru.transitcard.aichat.llm.ModelReasoning
import ru.transitcard.aichat.llm.ModelReasoningCapabilities

const val AUTO_MODEL = "auto"
const val STRONG_CONTEXT_THRESHOLD = 512_000

data class AutoPoolEntry(
    val model: String,
    val contextWindow: Int,
    val supportsVision: Boolean,
    val hasReasoning: Boolean,
    val canTurnOffReasoning: Boolean,
)

object AutoModelRouter {
    private val speedPattern = Regex("highspeed|flash|fast|mini|nano", RegexOption.IGNORE_CASE)

    fun enrich(
        models: List<String>,
        visionOf: (String) -> Boolean = { ModelCapabilities.supportsVision(it) },
        reasoningOf: (String) -> ModelReasoningCapabilities? = { ModelReasoning.capabilitiesFor(it) },
        windowOf: (String) -> Int,
    ): List<AutoPoolEntry> = models
        .filter { it.isNotBlank() && it != AUTO_MODEL && ModelCapabilities.isChatModel(it) }
        .distinct()
        .map { model ->
            val reasoning = reasoningOf(model)
            AutoPoolEntry(
                model = model,
                contextWindow = windowOf(model),
                supportsVision = visionOf(model),
                hasReasoning = reasoning != null,
                canTurnOffReasoning = reasoning?.let { it.canTurnOff || it.default == null } ?: true,
            )
        }

    fun isSpeedModel(model: String): Boolean = speedPattern.containsMatchIn(model)

    private fun isStrong(entry: AutoPoolEntry): Boolean = entry.contextWindow >= STRONG_CONTEXT_THRESHOLD

    /**
     * Модель, которой можно задать короткий вопрос-роутер: reasoning можно выключить или его нет.
     * null — в пуле нет такой модели, LLM-роутер вызывать не нужно (сразу fallback).
     */
    fun pickRouterModel(pool: List<AutoPoolEntry>): AutoPoolEntry? {
        val responsive = pool.filter { !it.hasReasoning || it.canTurnOffReasoning }
        if (responsive.isEmpty()) return null
        val strong = responsive.filter(::isStrong)
        val tier = if (strong.isNotEmpty()) strong else responsive
        return tier.minWithOrNull(
            compareByDescending<AutoPoolEntry> { it.contextWindow }
                .thenByDescending { if (isSpeedModel(it.model)) 1 else 0 }
                .thenBy { it.model },
        )
    }

    fun pickFallbackModel(
        pool: List<AutoPoolEntry>,
        requireVision: Boolean = false,
    ): AutoPoolEntry? {
        var candidates = pool
        if (requireVision) {
            val withVision = pool.filter { it.supportsVision }
            if (withVision.isNotEmpty()) candidates = withVision
        }
        if (candidates.isEmpty()) return null
        val strong = candidates.filter(::isStrong)
        val tier = if (strong.isNotEmpty()) strong else candidates
        return tier.minWithOrNull(
            compareByDescending<AutoPoolEntry> { it.contextWindow }
                .thenByDescending { if (isSpeedModel(it.model)) 0 else 1 }
                .thenBy { it.model },
        )
    }

    /** Отсеять модели, которые не влезут в текущий тред, и при необходимости — без vision. */
    fun filterCandidates(
        pool: List<AutoPoolEntry>,
        threadTokens: Int = 0,
        requireVision: Boolean = false,
    ): List<AutoPoolEntry> {
        var candidates = pool
        if (requireVision) {
            val withVision = pool.filter { it.supportsVision }
            if (withVision.isNotEmpty()) candidates = withVision
        }
        if (threadTokens > 0) {
            val fitting = candidates.filter { it.contextWindow >= threadTokens }
            if (fitting.isNotEmpty()) candidates = fitting
        }
        return candidates
    }

    fun buildRouterPrompt(
        task: String,
        candidates: List<String>,
        userTurns: Int = 0,
        recentTools: List<String> = emptyList(),
        hasImage: Boolean = false,
        windows: Map<String, Int> = emptyMap(),
        threadTokens: Int = 0,
    ): String = buildString {
        appendLine("You are a model router. Choose the best model id from the list for the user's task.")
        appendLine("Answer with JSON only: {\"modelName\": \"<id>\"}.")
        appendLine()
        appendLine("Available model ids:")
        candidates.forEach { id ->
            val window = windows[id]
            if (window != null && window > 0) {
                appendLine("- $id (context window: $window tokens)")
            } else {
                appendLine("- $id")
            }
        }
        if (userTurns > 0 || recentTools.isNotEmpty() || hasImage || threadTokens > 0) {
            appendLine()
            if (userTurns > 0) appendLine("User turns in this thread: $userTurns")
            if (recentTools.isNotEmpty()) appendLine("Recent tools: ${recentTools.take(6).joinToString(", ")}")
            appendLine("Last user message has an image: ${if (hasImage) "yes" else "no"}")
            if (threadTokens > 0) appendLine("Current thread size: about $threadTokens tokens")
        }
        appendLine()
        appendLine("Task:")
        appendLine(task.take(4000))
    }

    /** Первый JSON-объект ответа роутера, чей modelName есть в пуле. */
    fun parseRouterReply(reply: String, candidates: List<String>): String? {
        val allowed = candidates.toSet()
        if (allowed.isEmpty()) return null
        val modelNameRegex = Regex("\"modelName\"\\s*:\\s*\"([^\"]+)\"")
        var cursor = 0
        while (true) {
            val start = reply.indexOf('{', cursor)
            if (start < 0) return null
            var depth = 0
            var end = -1
            var i = start
            while (i < reply.length) {
                when (reply[i]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            end = i
                            break
                        }
                    }
                }
                i++
            }
            if (end > start) {
                val segment = reply.substring(start, end + 1)
                val match = modelNameRegex.find(segment)
                val id = match?.groupValues?.get(1)?.trim()
                if (id != null && id in allowed) return id
            }
            cursor = start + 1
        }
    }
}
