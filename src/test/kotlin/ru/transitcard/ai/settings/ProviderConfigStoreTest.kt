package ru.transitcard.ai.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.ai.llm.ProviderRegistry

class ProviderConfigStoreTest {
    @Test
    fun `parse and encode round trip providers`() {
        val configs = mapOf(
            "deepseek" to ProviderConfig(defaultModel = "deepseek-chat"),
            "openAICompatible" to ProviderConfig(
                endpoint = "https://proxy.local",
                headersJson = """{"X-Token":"t"}""",
                caCertificate = "PEM",
                enabled = false,
            ),
            "ollama" to ProviderConfig(endpoint = "http://127.0.0.1:11434"),
        )
        val encoded = ProviderConfigStore.encode(configs)
        val parsed = ProviderConfigStore.parse(encoded)
        assertEquals(configs.keys, parsed.keys)
        assertEquals("deepseek-chat", parsed["deepseek"]?.defaultModel)
        assertEquals("https://proxy.local", parsed["openAICompatible"]?.endpoint)
        assertEquals("""{"X-Token":"t"}""", parsed["openAICompatible"]?.headersJson)
        assertEquals("PEM", parsed["openAICompatible"]?.caCertificate)
        assertEquals(false, parsed["openAICompatible"]?.enabled)
        assertEquals("http://127.0.0.1:11434", parsed["ollama"]?.endpoint)
    }

    @Test
    fun `unknown and broken entries are ignored`() {
        val parsed = ProviderConfigStore.parse(
            """{"unknown":{"endpoint":"x"},"deepseek":"broken","kimi":{"defaultModel":"kimi-k2"}}""",
        )
        assertEquals(setOf("kimi"), parsed.keys)
        assertTrue(ProviderConfigStore.parse("").isEmpty())
        assertTrue(ProviderConfigStore.parse("not json").isEmpty())
        assertTrue(ProviderConfigStore.parse("[]").isEmpty())
        assertEquals("", ProviderConfigStore.encode(emptyMap()))
    }

    @Test
    fun `normalize drops fields unsupported by provider`() {
        val normalized = ProviderConfigStore.normalize(
            "deepseek",
            ProviderConfig(
                endpoint = "https://ignored",
                headersJson = """{"X":"1"}""",
                caCertificate = "PEM",
                defaultModel = "  deepseek-chat  ",
            ),
        )
        assertEquals("https://ignored", normalized.endpoint)
        assertEquals("{}", normalized.headersJson)
        assertEquals("", normalized.caCertificate)
        assertEquals("deepseek-chat", normalized.defaultModel)
    }

    @Test
    fun `legacy transitcard key creates effective config`() {
        val configs = mapOf("deepseek" to ProviderConfig())
        val keys = mapOf("transitcard" to "tc-key")
        val effective = ProviderRuntime.effectiveConfigs(configs, keys)
        assertTrue("transitcard" in effective)
        assertEquals(ProviderRegistry.DEFAULT_TRANSITCARD_ENDPOINT, effective["transitcard"]?.endpoint)
        assertEquals(effective, ProviderRuntime.effectiveConfigs(effective, keys))
        assertEquals(configs, ProviderRuntime.effectiveConfigs(configs, emptyMap()))
    }
}

class ModelKeysTest {
    @Test
    fun `composite keys use first known provider segment`() {
        assertEquals("deepseek/deepseek-chat", ModelKeys.composite("deepseek", "deepseek-chat"))
        assertEquals("deepseek", ModelKeys.providerIdOf("deepseek/deepseek-chat"))
        assertEquals("deepseek-chat", ModelKeys.modelOf("deepseek/deepseek-chat"))
        // У OpenRouter id модели сам содержит слэш.
        assertEquals("openRouter", ModelKeys.providerIdOf("openRouter/anthropic/claude-opus-4"))
        assertEquals("anthropic/claude-opus-4", ModelKeys.modelOf("openRouter/anthropic/claude-opus-4"))
        // Старый сырой ключ без известного провайдера не считается составным.
        assertNull(ModelKeys.providerIdOf("anthropic/claude-opus-4"))
        assertNull(ModelKeys.providerIdOf("auto"))
        assertNull(ModelKeys.providerIdOf("qwen3.8-27b"))
        assertEquals("qwen3.8-27b", ModelKeys.modelOf("qwen3.8-27b"))
    }

    @Test
    fun `migrates legacy raw keys once`() {
        assertEquals("transitcard/qwen3.8-27b", ModelKeys.migrateKey("qwen3.8-27b", "transitcard"))
        assertEquals("transitcard/glm-5.3-flash", ModelKeys.migrateKey("transitcard/glm-5.3-flash", "transitcard"))
        assertEquals("deepseek/deepseek-chat", ModelKeys.migrateKey("deepseek/deepseek-chat", "transitcard"))
        assertEquals("openRouter/anthropic/claude-opus-4", ModelKeys.migrateKey("openRouter/anthropic/claude-opus-4", "transitcard"))
        assertEquals("transitcard/anthropic/claude-opus-4", ModelKeys.migrateKey("anthropic/claude-opus-4", "transitcard"))
        assertEquals("", ModelKeys.migrateKey("  ", "transitcard"))
    }
}

class SettingsStateMigrationTest {
    @Test
    fun `legacy transitcard settings migrate to provider config and composite model keys`() {
        val settings = SettingsState()
        settings.loadState(
            SettingsState.State(
                baseUrl = "https://custom.transitcard.ru",
                defaultModel = "qwen3.8-27b",
                caCertificatePath = "CA-PEM",
                disabledModels = "qwen3-8B\nglm-5.3-flash",
                modelContextWindows = "qwen3.8-27b=64000",
                modelReasoningEfforts = "qwen3.8-27b=high",
                modelOverrides = """{"qwen3.8-27b":{"supportsVision":false}}""",
                multiProviderMigrated = false,
                defaultPersonalRulesSeeded = true,
            ),
        )
        val state = settings.state
        val configs = ProviderConfigStore.parse(state.providerConfigs)
        assertEquals(setOf("transitcard"), configs.keys)
        assertEquals("https://custom.transitcard.ru", configs["transitcard"]?.endpoint)
        assertEquals("CA-PEM", configs["transitcard"]?.caCertificate)
        assertEquals("qwen3.8-27b", configs["transitcard"]?.defaultModel)
        assertEquals("transitcard", state.activeProvider)
        assertTrue(state.multiProviderMigrated)
        assertEquals(
            setOf("transitcard/qwen3-8B", "transitcard/glm-5.3-flash"),
            ModelDisabledModels.parse(state.disabledModels),
        )
        assertEquals(64000, ModelContextWindows.parse(state.modelContextWindows)["transitcard/qwen3.8-27b"])
        assertTrue("transitcard/qwen3.8-27b=high" in state.modelReasoningEfforts)
        assertFalse(ModelOverrides.parse(state.modelOverrides)["transitcard/qwen3.8-27b"]?.supportsVision ?: true)
    }

    @Test
    fun `new install keeps deepseek default without transitcard config`() {
        val settings = SettingsState()
        settings.loadState(
            SettingsState.State(
                defaultPersonalRulesSeeded = true,
                multiProviderMigrated = false,
            ),
        )
        val state = settings.state
        assertEquals("deepseek", state.activeProvider)
        assertTrue(ProviderConfigStore.parse(state.providerConfigs).isEmpty())
        assertTrue(state.multiProviderMigrated)
    }

    @Test
    fun `migration does not run twice`() {
        val settings = SettingsState()
        val already = ProviderConfigStore.encode(
            mapOf("deepseek" to ProviderConfig(defaultModel = "deepseek-chat")),
        )
        settings.loadState(
            SettingsState.State(
                baseUrl = "https://custom.transitcard.ru",
                defaultModel = "old-model",
                providerConfigs = already,
                activeProvider = "deepseek",
                multiProviderMigrated = true,
                defaultPersonalRulesSeeded = true,
            ),
        )
        val state = settings.state
        assertEquals(setOf("deepseek"), ProviderConfigStore.parse(state.providerConfigs).keys)
        assertEquals("deepseek", state.activeProvider)
        assertEquals("", state.modelOverrides)
    }
}
