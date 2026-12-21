package ru.transitcard.aichat.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.settings.ProviderConfig
import ru.transitcard.aichat.settings.ProviderRuntime

class ProviderRegistryTest {
    @Test
    fun `registry contains sapphire providers and transitcard`() {
        val ids = ProviderRegistry.ids
        assertTrue("deepseek" in ids)
        assertTrue("kimi" in ids)
        assertTrue("openRouter" in ids)
        assertTrue("ollama" in ids)
        assertTrue("vLLM" in ids)
        assertTrue("lmStudio" in ids)
        assertTrue("liteLLM" in ids)
        assertTrue("openAICompatible" in ids)
        assertTrue("transitcard" in ids)
        assertEquals("deepseek", ProviderRegistry.DEFAULT_PROVIDER_ID)
    }

    @Test
    fun `fixed cloud base urls ignore endpoint field`() {
        assertEquals("https://api.deepseek.com/v1", ProviderRegistry.resolveBaseUrl("deepseek", "https://example.com"))
        assertEquals("https://api.moonshot.ai/v1", ProviderRegistry.resolveBaseUrl("kimi", ""))
        assertEquals("https://openrouter.ai/api/v1", ProviderRegistry.resolveBaseUrl("openRouter", ""))
    }

    @Test
    fun `editable endpoints get normalized v1 suffix`() {
        assertEquals("http://127.0.0.1:11434/v1", ProviderRegistry.resolveBaseUrl("ollama", ""))
        assertEquals("http://localhost:8000/v1", ProviderRegistry.resolveBaseUrl("vLLM", "http://localhost:8000/"))
        assertEquals("http://localhost:1234/custom/v1", ProviderRegistry.resolveBaseUrl("lmStudio", "http://localhost:1234/custom"))
        assertEquals("https://gateway.local/v1", ProviderRegistry.resolveBaseUrl("transitcard", "https://gateway.local/v1/"))
        assertEquals("https://llm.transitcard.ru/v1", ProviderRegistry.resolveBaseUrl("transitcard", ""))
    }

    @Test
    fun `empty endpoint resolves to blank when no default`() {
        assertEquals("", ProviderRegistry.resolveBaseUrl("openAICompatible", "  "))
        assertEquals("", ProviderRegistry.resolveBaseUrl("liteLLM", ""))
    }

    @Test
    fun `default models match sapphire for deepseek and openrouter`() {
        assertEquals(
            listOf("deepseek-flash", "deepseek-v4-pro", "deepseek-chat", "deepseek-reasoner"),
            ProviderRegistry.defaultModelsOf("deepseek"),
        )
        assertTrue("anthropic/claude-opus-4" in ProviderRegistry.defaultModelsOf("openRouter"))
        assertTrue(ProviderRegistry.defaultModelsOf("transitcard").isEmpty())
    }

    @Test
    fun `parses extra headers json`() {
        val headers = ProviderRegistry.parseHeaders("""{"X-Api-Key":"secret","X-Test":"value","n":1}""")
        assertEquals(mapOf("X-Api-Key" to "secret", "X-Test" to "value", "n" to "1"), headers)
        assertEquals(emptyMap<String, String>(), ProviderRegistry.parseHeaders(""))
        assertEquals(emptyMap<String, String>(), ProviderRegistry.parseHeaders("not json"))
        assertEquals(emptyMap<String, String>(), ProviderRegistry.parseHeaders("[1,2]"))
    }

    @Test
    fun `validates extra headers json shape`() {
        assertTrue(ProviderRegistry.isValidHeadersJson(""))
        assertTrue(ProviderRegistry.isValidHeadersJson("{}"))
        assertTrue(ProviderRegistry.isValidHeadersJson("""{"X-A":"b"}"""))
        assertFalse(ProviderRegistry.isValidHeadersJson("{"))
        assertFalse(ProviderRegistry.isValidHeadersJson("""{"X":{"nested":true}}"""))
        assertFalse(ProviderRegistry.isValidHeadersJson("[1]"))
    }

    @Test
    fun `connection assembles url key headers and ca`() {
        val config = ProviderConfig(
            endpoint = "https://proxy.local",
            headersJson = """{"X-Token":"t"}""",
            caCertificate = "-----BEGIN CERTIFICATE-----",
        )
        val connection = ProviderRuntime.connection("openAICompatible", config, "sk-key")
        assertNotNull(connection)
        assertEquals("https://proxy.local/v1", connection?.baseUrl)
        assertEquals("sk-key", connection?.apiKey)
        assertEquals(mapOf("X-Token" to "t"), connection?.headers)
        assertEquals("-----BEGIN CERTIFICATE-----", connection?.caCertificate)
        assertFalse(connection?.transitcardHeaders == true)

        val transitcard = ProviderRuntime.connection(
            "transitcard",
            ProviderConfig(endpoint = "https://llm.transitcard.ru", headersJson = """{"X-Other":"x"}""", caCertificate = "CA"),
            "tc-key",
        )
        assertEquals("https://llm.transitcard.ru/v1", transitcard?.baseUrl)
        assertTrue(transitcard?.transitcardHeaders == true)
        // У transitcard нет пользовательских доп. заголовков, только X-Client / X-Request-Id / X-Feature.
        assertEquals(emptyMap<String, String>(), transitcard?.headers)

        val ollama = ProviderRuntime.connection("ollama", ProviderConfig(endpoint = "http://127.0.0.1:11434"), "ignored")
        assertEquals("http://127.0.0.1:11434/v1", ollama?.baseUrl)
        assertEquals("", ollama?.apiKey)
    }

    @Test
    fun `readiness checks key and endpoint requirements`() {
        assertFalse(ProviderRuntime.isReady("deepseek", ProviderConfig(), ""))
        assertTrue(ProviderRuntime.isReady("deepseek", ProviderConfig(), "sk"))
        assertFalse(ProviderRuntime.isReady("deepseek", ProviderConfig(enabled = false), "sk"))
        assertFalse(ProviderRuntime.isReady("deepseek", null, "sk"))

        assertTrue(ProviderRuntime.isReady("ollama", ProviderConfig(endpoint = "http://127.0.0.1:11434"), ""))
        assertFalse(ProviderRuntime.isReady("liteLLM", ProviderConfig(endpoint = ""), ""))
        assertTrue(ProviderRuntime.isReady("liteLLM", ProviderConfig(endpoint = "http://litellm:4000"), ""))
        assertFalse(ProviderRuntime.isReady("openAICompatible", ProviderConfig(endpoint = ""), "key"))
        assertTrue(ProviderRuntime.isReady("transitcard", ProviderConfig(endpoint = "https://llm.transitcard.ru"), "tc"))
    }

    @Test
    fun `readiness problem describes what is missing`() {
        assertTrue(ProviderRuntime.readinessProblem("deepseek", null, "")?.contains("не добавлен") == true)
        assertTrue(ProviderRuntime.readinessProblem("deepseek", ProviderConfig(), "")?.contains("API-ключ") == true)
        assertTrue(ProviderRuntime.readinessProblem("deepseek", ProviderConfig(enabled = false), "k")?.contains("выключен") == true)
        assertTrue(ProviderRuntime.readinessProblem("liteLLM", ProviderConfig(), "")?.contains("Base URL") == true)
        assertEquals(null, ProviderRuntime.readinessProblem("deepseek", ProviderConfig(), "sk"))
    }
}
