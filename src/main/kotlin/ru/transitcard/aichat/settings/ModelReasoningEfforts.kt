package ru.transitcard.aichat.settings

import ru.transitcard.aichat.llm.ModelReasoning
import ru.transitcard.aichat.llm.ModelReasoningCapabilities

/**
 * Ручные переопределения reasoning effort по моделям.
 * Хранятся в настройках одной строкой в формате "model=effort", по одной записи на строку.
 * Значение "off" означает выключенный reasoning (если модель это позволяет).
 */
object ModelReasoningEfforts {
    const val OFF = "off"

    fun parse(
        raw: String,
        capabilitiesOf: (String) -> ModelReasoningCapabilities? = ModelReasoning::capabilitiesFor,
    ): Map<String, String> =
        raw.lineSequence()
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                val separator = trimmed.lastIndexOf('=')
                if (separator <= 0 || separator == trimmed.lastIndex) return@mapNotNull null
                val model = trimmed.substring(0, separator).trim()
                val effort = trimmed.substring(separator + 1).trim()
                if (model.isEmpty() || !isValid(model, effort, capabilitiesOf)) null else model to effort
            }
            .toMap()

    fun encode(efforts: Map<String, String>): String =
        efforts.entries.joinToString("\n") { (model, effort) -> "$model=$effort" }

    fun isValid(
        model: String,
        effort: String,
        capabilitiesOf: (String) -> ModelReasoningCapabilities? = ModelReasoning::capabilitiesFor,
    ): Boolean {
        val capabilities = capabilitiesOf(model) ?: return false
        if (effort == OFF) return capabilities.canTurnOff
        return effort in capabilities.efforts
    }

    fun withEffort(
        raw: String,
        model: String,
        effort: String?,
        capabilitiesOf: (String) -> ModelReasoningCapabilities? = ModelReasoning::capabilitiesFor,
    ): String {
        val key = model.trim()
        if (key.isEmpty()) return raw
        val efforts = parse(raw, capabilitiesOf).toMutableMap()
        if (effort == null || !isValid(key, effort, capabilitiesOf)) {
            efforts.remove(key)
        } else {
            efforts[key] = effort
        }
        return encode(efforts)
    }

    /** Значение reasoning_effort для запроса к шлюзу; null - не отправлять. */
    fun requestEffort(
        model: String,
        manual: Map<String, String>,
        capabilitiesOf: (String) -> ModelReasoningCapabilities? = ModelReasoning::capabilitiesFor,
    ): String? {
        val capabilities = capabilitiesOf(model) ?: return null
        val stored = manual[model]
        if (stored == OFF) {
            if (capabilities.canTurnOff) return null
            return capabilities.default
        }
        if (stored != null && stored in capabilities.efforts) return stored
        return capabilities.default
    }
}
