package ru.transitcard.aichat.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import ru.transitcard.aichat.llm.ModelReasoning
import ru.transitcard.aichat.llm.ModelReasoningCapabilities

class ModelSettingsCompositeTest {
    @Test
    fun `context windows keep provider model keys`() {
        val raw = ModelContextWindows.encode(
            mapOf(
                "deepseek/deepseek-chat" to 64000,
                "openRouter/anthropic/claude-opus-4" to 200000,
            ),
        )
        val parsed = ModelContextWindows.parse(raw)
        assertEquals(64000, parsed["deepseek/deepseek-chat"])
        assertEquals(200000, parsed["openRouter/anthropic/claude-opus-4"])
        assertEquals(64000, ModelContextWindows.resolve("deepseek/deepseek-chat", parsed, emptyMap(), 128000))
    }

    @Test
    fun `overrides keep provider model keys`() {
        val override = ModelOverride(contextWindow = 128000, supportsVision = true)
        val raw = ModelOverrides.withOverride("", "deepseek/deepseek-chat", override)
        assertNotNull(ModelOverrides.get(raw, "deepseek/deepseek-chat"))
        assertEquals(128000, ModelOverrides.get(raw, "deepseek/deepseek-chat")?.contextWindow)
        assertNull(ModelOverrides.get(raw, "transitcard/deepseek-chat"))
    }

    @Test
    fun `reasoning efforts validate composite keys by raw model name`() {
        val capabilitiesOf: (String) -> ModelReasoningCapabilities? = { key ->
            ModelReasoning.capabilitiesFor(ModelKeys.modelOf(key))
        }
        val raw = ModelReasoningEfforts.withEffort("", "deepseek/deepseek-v4-pro", "high", capabilitiesOf)
        assertEquals("deepseek/deepseek-v4-pro=high", raw)
        val parsed = ModelReasoningEfforts.parse(raw, capabilitiesOf)
        assertEquals(mapOf("deepseek/deepseek-v4-pro" to "high"), parsed)

        val unknown = ModelReasoningEfforts.withEffort(raw, "deepseek/unknown", "high", capabilitiesOf)
        assertEquals(raw, unknown)
    }

    @Test
    fun `disabled models are filtered per provider`() {
        val disabled = ModelDisabledModels.parse("deepseek/deepseek-chat\nopenRouter/anthropic/claude-opus-4")
        val all = listOf("deepseek-chat", "deepseek-reasoner")
        val disabledDeepSeek = disabled
            .filter { ModelKeys.providerIdOf(it) == "deepseek" }
            .mapTo(HashSet()) { ModelKeys.modelOf(it) }
        assertEquals(listOf("deepseek-reasoner"), ModelDisabledModels.enabled(all, disabledDeepSeek))
        val disabledOpenRouter = disabled
            .filter { ModelKeys.providerIdOf(it) == "openRouter" }
            .mapTo(HashSet()) { ModelKeys.modelOf(it) }
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), ModelDisabledModels.enabled(all, disabledOpenRouter))
    }
}
