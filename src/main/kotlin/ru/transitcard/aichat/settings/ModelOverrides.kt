package ru.transitcard.aichat.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import ru.transitcard.aichat.llm.ModelReasoningCapabilities

/** Переопределение reasoning-возможностей модели из настроек. */
data class ReasoningOverride(
    val supportsReasoning: Boolean = true,
    val canTurnOffReasoning: Boolean? = null,
    val efforts: List<String>? = null,
    val defaultEffort: String? = null,
)

/** Переопределение параметров модели из настроек (в стиле Sapphire/Cursor). */
data class ModelOverride(
    val contextWindow: Int? = null,
    val reservedOutputTokenSpace: Int? = null,
    val supportsVision: Boolean? = null,
    val reasoningCapabilities: ReasoningOverride? = null,
) {
    fun isEmpty(): Boolean =
        contextWindow == null &&
            reservedOutputTokenSpace == null &&
            supportsVision == null &&
            reasoningCapabilities == null
}

/**
 * Хранит JSON-переопределения параметров моделей в настройках.
 * Формат: {"model-id": {"contextWindow": 1048576, "supportsVision": true, ...}}.
 */
object ModelOverrides {
    const val MIN_CONTEXT_WINDOW = 1_000
    const val MAX_CONTEXT_WINDOW = 2_000_000
    const val MAX_RESERVED_OUTPUT_TOKENS = 131_072

    private const val KEY_CONTEXT_WINDOW = "contextWindow"
    private const val KEY_RESERVED_OUTPUT = "reservedOutputTokenSpace"
    private const val KEY_SUPPORTS_VISION = "supportsVision"
    private const val KEY_REASONING = "reasoningCapabilities"
    private const val KEY_SUPPORTS_REASONING = "supportsReasoning"
    private const val KEY_CAN_TURN_OFF = "canTurnOffReasoning"
    private const val KEY_EFFORTS = "efforts"
    private const val KEY_DEFAULT_EFFORT = "defaultEffort"

    private val topLevelKeys = setOf(
        KEY_CONTEXT_WINDOW,
        KEY_RESERVED_OUTPUT,
        KEY_SUPPORTS_VISION,
        KEY_REASONING,
    )
    private val reasoningKeys = setOf(
        KEY_SUPPORTS_REASONING,
        KEY_CAN_TURN_OFF,
        KEY_EFFORTS,
        KEY_DEFAULT_EFFORT,
    )

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = false
        explicitNulls = false
    }

    fun parse(raw: String): Map<String, ModelOverride> {
        if (raw.isBlank()) return emptyMap()
        val root = runCatching { prettyJson.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return emptyMap()
        val result = LinkedHashMap<String, ModelOverride>()
        root.forEach { (rawModel, element) ->
            val model = rawModel.trim()
            if (model.isEmpty()) return@forEach
            val obj = element as? JsonObject ?: return@forEach
            val override = runCatching { validateObject(obj) }.getOrNull() ?: return@forEach
            if (!override.isEmpty()) result[model] = override
        }
        return result
    }

    fun encode(overrides: Map<String, ModelOverride>): String {
        val normalized = overrides.entries
            .mapNotNull { (model, override) ->
                val key = model.trim()
                if (key.isEmpty() || override.isEmpty()) null else key to override
            }
            .sortedBy { it.first }
        if (normalized.isEmpty()) return ""
        val root = buildJsonObject {
            normalized.forEach { (model, override) -> put(model, toJsonObject(override)) }
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    fun get(raw: String, model: String): ModelOverride? = parse(raw)[model.trim()]

    fun withOverride(raw: String, model: String, override: ModelOverride?): String {
        val key = model.trim()
        if (key.isEmpty()) return raw
        val overrides = parse(raw).toMutableMap()
        if (override == null || override.isEmpty()) {
            overrides.remove(key)
        } else {
            overrides[key] = override
        }
        return encode(overrides)
    }

    /** Разбирает и строго валидирует JSON одного override-объекта. */
    fun parseOverride(raw: String): Result<ModelOverride> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "JSON не может быть пустым" }
        val element = prettyJson.parseToJsonElement(trimmed)
        val obj = element as? JsonObject ?: throw IllegalArgumentException("Ожидается JSON-объект")
        validateObject(obj)
    }

    fun format(override: ModelOverride): String =
        prettyJson.encodeToString(JsonObject.serializer(), toJsonObject(override))

    /** Значения по умолчанию для шаблона диалога настройки модели. */
    fun defaultsFor(
        detectedContextWindow: Int?,
        globalMaxOutputTokens: Int,
        supportsVision: Boolean,
        reasoningCapabilities: ModelReasoningCapabilities?,
    ): ModelOverride = ModelOverride(
        contextWindow = detectedContextWindow,
        reservedOutputTokenSpace = globalMaxOutputTokens.takeIf { it > 0 },
        supportsVision = supportsVision,
        reasoningCapabilities = reasoningCapabilities?.let {
            ReasoningOverride(
                supportsReasoning = true,
                canTurnOffReasoning = it.canTurnOff,
                efforts = it.efforts,
                defaultEffort = it.default,
            )
        } ?: ReasoningOverride(supportsReasoning = false),
    )

    fun effectiveVision(override: ModelOverride?, heuristic: Boolean): Boolean =
        override?.supportsVision ?: heuristic

    fun effectiveReasoningCapabilities(
        override: ModelOverride?,
        heuristic: ModelReasoningCapabilities?,
    ): ModelReasoningCapabilities? {
        val reasoning = override?.reasoningCapabilities ?: return heuristic
        if (!reasoning.supportsReasoning) return null
        val canTurnOff = reasoning.canTurnOffReasoning ?: heuristic?.canTurnOff ?: false
        val efforts = reasoning.efforts ?: heuristic?.efforts ?: emptyList()
        val requestedDefault = reasoning.defaultEffort ?: heuristic?.default
        val default = requestedDefault?.takeIf { efforts.isEmpty() || it in efforts }
        return ModelReasoningCapabilities(
            canTurnOff = canTurnOff,
            efforts = efforts,
            default = default,
        )
    }

    private fun validateObject(obj: JsonObject): ModelOverride {
        val unknown = obj.keys - topLevelKeys
        if (unknown.isNotEmpty()) {
            throw IllegalArgumentException("Неизвестные поля: ${unknown.sorted().joinToString(", ")}")
        }
        val contextWindow = obj[KEY_CONTEXT_WINDOW].readInt(
            KEY_CONTEXT_WINDOW,
            MIN_CONTEXT_WINDOW,
            MAX_CONTEXT_WINDOW,
        )
        val reservedOutput = obj[KEY_RESERVED_OUTPUT].readInt(
            KEY_RESERVED_OUTPUT,
            0,
            MAX_RESERVED_OUTPUT_TOKENS,
        )
        val supportsVision = obj[KEY_SUPPORTS_VISION].readBoolean(KEY_SUPPORTS_VISION)
        val reasoning = obj[KEY_REASONING]?.let { element ->
            if (element is JsonNull) null else validateReasoning(element, KEY_REASONING)
        }
        return ModelOverride(
            contextWindow = contextWindow,
            reservedOutputTokenSpace = reservedOutput,
            supportsVision = supportsVision,
            reasoningCapabilities = reasoning,
        )
    }

    private fun validateReasoning(element: JsonElement, path: String): ReasoningOverride {
        val obj = element as? JsonObject
            ?: throw IllegalArgumentException("$path должен быть JSON-объектом")
        val unknown = obj.keys - reasoningKeys
        if (unknown.isNotEmpty()) {
            throw IllegalArgumentException("Неизвестные поля в $path: ${unknown.sorted().joinToString(", ")}")
        }
        val supportsReasoning = obj[KEY_SUPPORTS_REASONING].readBoolean("$path.$KEY_SUPPORTS_REASONING")
            ?: true
        val canTurnOff = obj[KEY_CAN_TURN_OFF].readBoolean("$path.$KEY_CAN_TURN_OFF")
        val efforts = obj[KEY_EFFORTS]?.let { value ->
            if (value is JsonNull) null else readEfforts(value, "$path.$KEY_EFFORTS")
        }
        val defaultEffort = obj[KEY_DEFAULT_EFFORT]?.let { value ->
            if (value is JsonNull) null else readNonBlankString(value, "$path.$KEY_DEFAULT_EFFORT")
        }
        if (defaultEffort != null && efforts != null && defaultEffort !in efforts) {
            throw IllegalArgumentException(
                "$path.$KEY_DEFAULT_EFFORT должен быть одним из значений $KEY_EFFORTS",
            )
        }
        return ReasoningOverride(
            supportsReasoning = supportsReasoning,
            canTurnOffReasoning = canTurnOff,
            efforts = efforts,
            defaultEffort = defaultEffort,
        )
    }

    private fun readEfforts(element: JsonElement, path: String): List<String> {
        val array = element as? JsonArray
            ?: throw IllegalArgumentException("$path должен быть массивом строк")
        val result = LinkedHashSet<String>()
        array.forEachIndexed { index, item ->
            result.add(readNonBlankString(item, "$path[$index]"))
        }
        return result.toList()
    }

    private fun readNonBlankString(element: JsonElement, path: String): String {
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || !primitive.isString) {
            throw IllegalArgumentException("$path должен быть строкой")
        }
        val value = primitive.contentOrNull?.trim().orEmpty()
        if (value.isEmpty()) throw IllegalArgumentException("$path не может быть пустым")
        return value
    }

    private fun JsonElement?.readInt(path: String, min: Int, max: Int): Int? {
        if (this == null || this is JsonNull) return null
        val primitive = this as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw IllegalArgumentException("$path должен быть целым числом")
        }
        val value = primitive.intOrNull
            ?: throw IllegalArgumentException("$path должен быть целым числом")
        if (value < min || value > max) {
            throw IllegalArgumentException("$path должен быть в диапазоне $min..$max")
        }
        return value
    }

    private fun JsonElement?.readBoolean(path: String): Boolean? {
        if (this == null || this is JsonNull) return null
        val primitive = this as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || primitive.isString) {
            throw IllegalArgumentException("$path должен быть true или false")
        }
        return primitive.booleanOrNull
            ?: throw IllegalArgumentException("$path должен быть true или false")
    }

    private fun toJsonObject(override: ModelOverride): JsonObject = buildJsonObject {
        override.contextWindow?.let { put(KEY_CONTEXT_WINDOW, it) }
        override.reservedOutputTokenSpace?.let { put(KEY_RESERVED_OUTPUT, it) }
        override.supportsVision?.let { put(KEY_SUPPORTS_VISION, it) }
        override.reasoningCapabilities?.let { reasoning ->
            put(
                KEY_REASONING,
                buildJsonObject {
                    put(KEY_SUPPORTS_REASONING, reasoning.supportsReasoning)
                    reasoning.canTurnOffReasoning?.let { put(KEY_CAN_TURN_OFF, it) }
                    reasoning.efforts?.let { efforts ->
                        put(KEY_EFFORTS, buildJsonArray { efforts.forEach { add(JsonPrimitive(it)) } })
                    }
                    reasoning.defaultEffort?.let { put(KEY_DEFAULT_EFFORT, it) }
                },
            )
        }
    }
}

/**
 * Список выключенных моделей: id по одной на строку.
 * Инвариант: если известные модели есть, хотя бы одна из них должна остаться включённой.
 */
object ModelDisabledModels {
    fun parse(raw: String): Set<String> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())

    fun encode(models: Set<String>): String =
        models.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .joinToString("\n")

    fun enabled(allModels: List<String>, disabled: Set<String>): List<String> {
        if (allModels.isEmpty()) return emptyList()
        val enabled = allModels.filterNot { it in disabled }
        return enabled.ifEmpty { allModels }
    }

    fun enable(raw: String, model: String): String {
        val key = model.trim()
        if (key.isEmpty()) return raw
        val disabled = parse(raw).toMutableSet()
        disabled.remove(key)
        return encode(disabled)
    }

    fun disable(raw: String, model: String, knownModels: Collection<String>): String {
        val key = model.trim()
        if (key.isEmpty()) return raw
        val disabled = parse(raw).toMutableSet()
        val known = knownModels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (known.isNotEmpty() && key in known) {
            val after = known.filterNot { it in disabled || it == key }
            if (after.isEmpty()) return raw
        }
        disabled.add(key)
        return encode(disabled)
    }

    fun sanitize(disabled: Set<String>, knownModels: Collection<String>): Set<String> {
        val known = knownModels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val normalized = disabled.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (known.isEmpty()) return normalized
        val knownSet = known.toSet()
        val effective = normalized.intersect(knownSet).toMutableSet()
        if (effective.size >= knownSet.size) {
            val keep = known.sorted().firstOrNull() ?: return effective
            effective.remove(keep)
        }
        return effective
    }
}
