package ru.transitcard.aichat.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.agent.AutoModelRouter
import ru.transitcard.aichat.llm.ModelReasoningCapabilities

class ModelOverridesTest {
    @Test
    fun `parse and encode round trip`() {
        val overrides = mapOf(
            "deepseek-flash" to ModelOverride(
                contextWindow = 1_048_576,
                reservedOutputTokenSpace = 131_072,
                supportsVision = true,
                reasoningCapabilities = ReasoningOverride(
                    supportsReasoning = true,
                    canTurnOffReasoning = true,
                    efforts = listOf("low", "high", "max"),
                    defaultEffort = "high",
                ),
            ),
            "plain-model" to ModelOverride(supportsVision = false),
        )

        val encoded = ModelOverrides.encode(overrides)
        assertTrue(encoded.contains("\"deepseek-flash\""))
        assertEquals(overrides, ModelOverrides.parse(encoded))
        assertEquals(encoded, ModelOverrides.encode(ModelOverrides.parse(encoded)))
        assertEquals("", ModelOverrides.encode(emptyMap()))
    }

    @Test
    fun `parse ignores malformed entries`() {
        val raw = """
            {
              "valid": {"supportsVision": true},
              "wrong-type": {"contextWindow": "big"},
              "unknown-key": {"foo": 1},
              "not-object": "value",
              "range": {"reservedOutputTokenSpace": 999999}
            }
        """.trimIndent()
        assertEquals(mapOf("valid" to ModelOverride(supportsVision = true)), ModelOverrides.parse(raw))
    }

    @Test
    fun `parseOverride validates fields strictly`() {
        val valid = ModelOverrides.parseOverride(
            """{"contextWindow": 200000, "reservedOutputTokenSpace": 0, "supportsVision": false}""",
        ).getOrThrow()
        assertEquals(200000, valid.contextWindow)
        assertEquals(0, valid.reservedOutputTokenSpace)
        assertEquals(false, valid.supportsVision)

        assertTrue(ModelOverrides.parseOverride("""{"unknown": 1}""").isFailure)
        assertTrue(ModelOverrides.parseOverride("""{"contextWindow": 999}""").isFailure)
        assertTrue(ModelOverrides.parseOverride("""{"contextWindow": 2000001}""").isFailure)
        assertTrue(ModelOverrides.parseOverride("""{"supportsVision": "yes"}""").isFailure)
        assertTrue(ModelOverrides.parseOverride("""{"reasoningCapabilities": {"supportsReasoning": true, "efforts": ["low"], "defaultEffort": "high"}}""").isFailure)
        assertTrue(ModelOverrides.parseOverride("""{"reasoningCapabilities": {"bogus": true}}""").isFailure)
        assertTrue(ModelOverrides.parseOverride("[]").isFailure)
        assertTrue(ModelOverrides.parseOverride("not json").isFailure)
    }

    @Test
    fun `withOverride adds and removes override`() {
        val one = ModelOverrides.withOverride("", "m1", ModelOverride(contextWindow = 100_000))
        assertEquals(mapOf("m1" to ModelOverride(contextWindow = 100_000)), ModelOverrides.parse(one))
        assertEquals(ModelOverride(contextWindow = 100_000), ModelOverrides.get(one, "m1"))

        val two = ModelOverrides.withOverride(one, "m2", ModelOverride(supportsVision = true))
        assertEquals(2, ModelOverrides.parse(two).size)

        val removed = ModelOverrides.withOverride(two, "m1", null)
        assertEquals(mapOf("m2" to ModelOverride(supportsVision = true)), ModelOverrides.parse(removed))
        assertNull(ModelOverrides.get(removed, "m1"))
    }

    @Test
    fun `effective reasoning supports disabling and overriding heuristics`() {
        val heuristic = ModelReasoningCapabilities(
            canTurnOff = false,
            efforts = listOf("low", "medium", "high"),
            default = "medium",
        )
        val disabled = ModelOverride(
            reasoningCapabilities = ReasoningOverride(supportsReasoning = false),
        )
        assertNull(ModelOverrides.effectiveReasoningCapabilities(disabled, heuristic))

        val custom = ModelOverride(
            reasoningCapabilities = ReasoningOverride(
                supportsReasoning = true,
                canTurnOffReasoning = true,
                efforts = listOf("low", "max"),
                defaultEffort = "max",
            ),
        )
        val capabilities = ModelOverrides.effectiveReasoningCapabilities(custom, heuristic)
        assertEquals(ModelReasoningCapabilities(true, listOf("low", "max"), "max"), capabilities)

        val partial = ModelOverride(
            reasoningCapabilities = ReasoningOverride(supportsReasoning = true, canTurnOffReasoning = true),
        )
        assertEquals(
            ModelReasoningCapabilities(true, listOf("low", "medium", "high"), "medium"),
            ModelOverrides.effectiveReasoningCapabilities(partial, heuristic),
        )

        val added = ModelOverride(
            reasoningCapabilities = ReasoningOverride(
                supportsReasoning = true,
                efforts = listOf("low", "high"),
                defaultEffort = "low",
            ),
        )
        assertEquals(
            ModelReasoningCapabilities(false, listOf("low", "high"), "low"),
            ModelOverrides.effectiveReasoningCapabilities(added, null),
        )
        assertEquals(
            heuristic,
            ModelOverrides.effectiveReasoningCapabilities(ModelOverride(), heuristic),
        )
    }

    @Test
    fun `effective vision override beats heuristic`() {
        assertTrue(ModelOverrides.effectiveVision(ModelOverride(supportsVision = true), false))
        assertFalse(ModelOverrides.effectiveVision(ModelOverride(supportsVision = false), true))
        assertTrue(ModelOverrides.effectiveVision(ModelOverride(), true))
        assertFalse(ModelOverrides.effectiveVision(null, false))
    }

    @Test
    fun `defaultsFor builds template from detected values`() {
        val defaults = ModelOverrides.defaultsFor(
            detectedContextWindow = 131_072,
            globalMaxOutputTokens = 8192,
            supportsVision = true,
            reasoningCapabilities = ModelReasoningCapabilities(true, listOf("low", "high"), "low"),
        )
        assertEquals(131_072, defaults.contextWindow)
        assertEquals(8192, defaults.reservedOutputTokenSpace)
        assertEquals(true, defaults.supportsVision)
        assertEquals(
            ReasoningOverride(
                supportsReasoning = true,
                canTurnOffReasoning = true,
                efforts = listOf("low", "high"),
                defaultEffort = "low",
            ),
            defaults.reasoningCapabilities,
        )

        val noReasoning = ModelOverrides.defaultsFor(null, 0, false, null)
        assertNull(noReasoning.contextWindow)
        assertNull(noReasoning.reservedOutputTokenSpace)
        assertEquals(ReasoningOverride(supportsReasoning = false), noReasoning.reasoningCapabilities)
    }

    @Test
    fun `disabled models keep at least one enabled model`() {
        val known = listOf("a", "b")
        assertTrue(ModelDisabledModels.parse("  ").isEmpty())
        assertEquals("a", ModelDisabledModels.disable("", "a", known))
        assertEquals("a", ModelDisabledModels.disable("a", "b", known))
        assertEquals("a\nb", ModelDisabledModels.encode(setOf("b", "a")))

        assertEquals("a", ModelDisabledModels.enable("a\nb", "b"))
        assertEquals(setOf("b"), ModelDisabledModels.sanitize(setOf("a", "b"), known))
        assertEquals(setOf("b"), ModelDisabledModels.sanitize(setOf("a", "b", "old"), known))
        assertEquals(setOf("a", "b", "old"), ModelDisabledModels.sanitize(setOf("a", "b", "old"), emptyList()))

        assertEquals(listOf("b"), ModelDisabledModels.enabled(listOf("a", "b"), setOf("a")))
        assertEquals(listOf("a"), ModelDisabledModels.enabled(listOf("a"), setOf("a")))
        assertEquals(emptyList<String>(), ModelDisabledModels.enabled(emptyList(), setOf("a")))
    }

    @Test
    fun `auto pool uses overridden vision and reasoning capabilities`() {
        val entries = AutoModelRouter.enrich(
            models = listOf("custom-model"),
            windowOf = { 128_000 },
            visionOf = { false },
            reasoningOf = { null },
        )
        assertEquals(1, entries.size)
        assertFalse(entries.first().supportsVision)
        assertFalse(entries.first().hasReasoning)
        assertTrue(entries.first().canTurnOffReasoning)

        val overrideEntries = AutoModelRouter.enrich(
            models = listOf("custom-model"),
            windowOf = { 128_000 },
            visionOf = { true },
            reasoningOf = { ModelReasoningCapabilities(false, listOf("low"), "low") },
        )
        assertTrue(overrideEntries.first().supportsVision)
        assertTrue(overrideEntries.first().hasReasoning)
        assertFalse(overrideEntries.first().canTurnOffReasoning)
    }
}
