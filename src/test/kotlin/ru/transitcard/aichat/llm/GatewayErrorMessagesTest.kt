package ru.transitcard.aichat.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayErrorMessagesTest {
    private val litellmBody = """
        {"error":{"message":"litellm.InternalServerError: InternalServerError: Hosted_vllmException - Cannot connect to host machine-learning.transitcard.ru:8077 ssl:<ssl.SSLContext object at 0x7e50e880df90> [Connect call failed ('172.20.151.194', 8077)]. Received Model Group=qwen3-8B\nAvailable Model Group Fallbacks=None","type":null,"param":null,"code":"500"}}
    """.trimIndent()

    @Test
    fun `litellm hosted vllm error is classified as unavailable model`() {
        assertTrue(GatewayErrorMessages.isModelUnavailable(500, litellmBody))
        assertEquals("qwen3-8B", GatewayErrorMessages.parseModelGroup(litellmBody))
        assertFalse(GatewayErrorMessages.isModelUnavailable(400, litellmBody))
        assertFalse(GatewayErrorMessages.isModelUnavailable(500, """{"error":{"message":"boom"}}"""))
    }

    @Test
    fun `extracts error message from json body`() {
        val detail = GatewayErrorMessages.extractDetail(litellmBody)
        assertTrue(detail.startsWith("litellm.InternalServerError: InternalServerError: Hosted_vllmException"))
        assertTrue(detail.contains("Received Model Group=qwen3-8B"))
        assertEquals("plain body", GatewayErrorMessages.extractDetail("plain body"))
    }

    @Test
    fun `friendly message for single unavailable model names the model`() {
        val error = GatewayException(
            "Ошибка шлюза (500): ...",
            status = 500,
            modelUnavailable = true,
            modelGroup = "qwen3-8B",
        )
        assertEquals(
            "Модель qwen3-8B сейчас недоступна. Попробуйте позже или выберите другую модель.",
            GatewayErrorMessages.friendly(error),
        )
    }

    @Test
    fun `friendly message for all unavailable models lists tried models`() {
        val error = GatewayException(
            "Ошибка шлюза (500): ...",
            status = 500,
            modelUnavailable = true,
            failedModels = listOf("qwen3-8B", "glm-5.3-flash"),
        )
        assertEquals(
            "Сейчас нет доступных моделей у провайдера. Пробовали: qwen3-8B (недоступна), glm-5.3-flash (недоступна). Попробуйте позже.",
            GatewayErrorMessages.friendly(error),
        )
    }

    @Test
    fun `friendly message for generic gateway error is short`() {
        val longDetail = "x".repeat(500)
        val error = GatewayException("Ошибка шлюза (500): $longDetail", status = 500)
        val text = GatewayErrorMessages.friendly(error)
        assertTrue(text.startsWith("Ошибка провайдера (500): "))
        assertTrue(text.length <= "Ошибка провайдера (500): ".length + 200)
    }

    @Test
    fun `friendly message keeps auth and validation errors`() {
        assertEquals(
            "Неверный API-ключ (401)",
            GatewayErrorMessages.friendly(GatewayException("Неверный API-ключ (401)", status = 401)),
        )
        assertEquals(
            "Некорректные настройки",
            GatewayErrorMessages.friendly(IllegalArgumentException("Некорректные настройки")),
        )
    }
}
