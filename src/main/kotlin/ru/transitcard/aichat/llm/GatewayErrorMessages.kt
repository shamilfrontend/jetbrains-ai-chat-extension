package ru.transitcard.aichat.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Разбор и человекочитаемое форматирование ошибок шлюза.
 * Технические подробности остаются в message исключения и пишутся в лог,
 * а пользователю показывается короткий понятный текст.
 */
object GatewayErrorMessages {
    private val UNAVAILABLE_MARKERS = listOf(
        "Hosted_vllmException",
        "Cannot connect to host",
        "APIConnectionError",
        "Connection refused",
        "Received Model Group=",
    )

    private val MODEL_GROUP_REGEX = Regex("""Received Model Group=([^\s\\",}]+)""")
    private val ERROR_MESSAGE_REGEX = Regex(""""message"\s*:\s*"((?:[^"\\]|\\.)*)"""")

    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    private const val DETAIL_LIMIT = 200

    fun isModelUnavailable(status: Int?, body: String): Boolean =
        status != null && status in 500..599 && UNAVAILABLE_MARKERS.any { marker ->
            body.contains(marker, ignoreCase = true)
        }

    fun parseModelGroup(body: String): String? =
        MODEL_GROUP_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** Достаёт `error.message` из JSON-тела ответа шлюза или возвращает обрезанное тело как есть. */
    fun extractDetail(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val fromJson = runCatching {
            val root = json.parseToJsonElement(trimmed) as? JsonObject ?: return@runCatching null
            val error = root["error"]
            val message = when (error) {
                is JsonObject -> (error["message"] as? JsonPrimitive)?.content
                is JsonPrimitive -> error.content
                else -> (root["message"] as? JsonPrimitive)?.content
            }
            message?.takeIf { it.isNotBlank() }
        }.getOrNull()
        if (!fromJson.isNullOrBlank()) return fromJson.trim()
        val fromRegex = ERROR_MESSAGE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
            ?.replace("\\\"", "\"")
            ?.replace("\\n", " ")
            ?.trim()
        if (!fromRegex.isNullOrBlank()) return fromRegex
        return trimmed
    }

    fun friendly(error: Throwable): String = when (error) {
        is GatewayException -> friendlyGateway(error)
        is IllegalArgumentException -> error.message ?: "Некорректные настройки"
        else -> error.message?.takeIf { it.isNotBlank() }?.let { "${error.javaClass.simpleName}: $it" }
            ?: error.javaClass.simpleName
    }

    fun allModelsUnavailable(failedModels: List<String>): String {
        val tried = failedModels.filter { it.isNotBlank() }.distinct()
        if (tried.isEmpty()) {
            return "Сейчас нет доступных моделей у провайдера. Попробуйте позже."
        }
        return "Сейчас нет доступных моделей у провайдера. Пробовали: " +
            tried.joinToString(", ") { "$it (недоступна)" } +
            ". Попробуйте позже."
    }

    private fun friendlyGateway(error: GatewayException): String {
        if (error.failedModels.isNotEmpty()) {
            return allModelsUnavailable(error.failedModels)
        }
        val status = error.status
        if (error.modelUnavailable || (status != null && status in 500..599 && looksUnavailableMessage(error.message))) {
            val model = error.modelGroup?.takeIf { it.isNotBlank() } ?: extractModelGroupFromMessage(error.message)
            return if (model != null) {
                "Модель $model сейчас недоступна. Попробуйте позже или выберите другую модель."
            } else {
                "Модель сейчас недоступна. Попробуйте позже или выберите другую модель."
            }
        }
        if (status != null && status in 500..599) {
            val detail = error.message.orEmpty().trim().take(DETAIL_LIMIT)
            return if (detail.isBlank()) "Ошибка провайдера ($status)" else "Ошибка провайдера ($status): $detail"
        }
        return error.message?.takeIf { it.isNotBlank() } ?: "Ошибка провайдера"
    }

    private fun looksUnavailableMessage(message: String?): Boolean =
        message != null && UNAVAILABLE_MARKERS.any { message.contains(it, ignoreCase = true) }

    private fun extractModelGroupFromMessage(message: String?): String? =
        message?.let { parseModelGroup(it) }
}
