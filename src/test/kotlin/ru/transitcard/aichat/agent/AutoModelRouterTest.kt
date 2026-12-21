package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoModelRouterTest {
    private fun pool() = AutoModelRouter.enrich(
        listOf("kimi-k3", "deepseek-v4-pro", "deepseek-flash", "qwen3-8B", "glm-5.3-flash"),
    ) { model ->
        when (model) {
            "kimi-k3", "deepseek-v4-pro", "deepseek-flash" -> 1_000_000
            "glm-5.3-flash" -> 128_000
            else -> 32_000
        }
    }

    @Test
    fun `router model prefers model with turn-off reasoning and speed marker on tie`() {
        val router = AutoModelRouter.pickRouterModel(pool())
        assertEquals("deepseek-flash", router?.model)
    }

    @Test
    fun `fallback picks strong model and prefers non-speed on tie`() {
        val fallback = AutoModelRouter.pickFallbackModel(pool())
        assertEquals("deepseek-v4-pro", fallback?.model)
    }

    @Test
    fun `fallback respects vision requirement when available`() {
        val entries = AutoModelRouter.enrich(listOf("deepseek-v4-pro", "glm-5.3-flash")) { model ->
            if (model.startsWith("deepseek")) 1_000_000 else 128_000
        }
        assertEquals("glm-5.3-flash", AutoModelRouter.pickFallbackModel(entries, requireVision = true)?.model)
        assertEquals("deepseek-v4-pro", AutoModelRouter.pickFallbackModel(entries, requireVision = false)?.model)
    }

    @Test
    fun `parseRouterReply returns only known id`() {
        val candidates = listOf("glm-5.3-flash", "deepseek-flash")
        assertEquals(
            "glm-5.3-flash",
            AutoModelRouter.parseRouterReply("prefix {\"modelName\": \"glm-5.3-flash\"} suffix", candidates),
        )
        assertNull(AutoModelRouter.parseRouterReply("{\"modelName\": \"unknown\"}", candidates))
        assertNull(AutoModelRouter.parseRouterReply("no json", candidates))
    }

    @Test
    fun `parseRouterReply skips earlier objects without a valid model and checks later ones`() {
        val candidates = listOf("deepseek-v4-pro", "deepseek-flash")
        val reply = """First {"note": "thinking"} then {"modelName": "deepseek-v4-pro"} done"""
        assertEquals("deepseek-v4-pro", AutoModelRouter.parseRouterReply(reply, candidates))

        val nested = """{"outer": {"modelName": "deepseek-flash"}}"""
        assertEquals("deepseek-flash", AutoModelRouter.parseRouterReply(nested, candidates))
    }

    @Test
    fun `pickRouterModel returns null when no model can turn off reasoning`() {
        val entries = AutoModelRouter.enrich(listOf("kimi-k3", "o3-mini")) { 1_000_000 }
        assertNull(AutoModelRouter.pickRouterModel(entries))
        assertTrue(AutoModelRouter.pickRouterModel(entries) == null)
    }

    @Test
    fun `filterCandidates drops models whose window is smaller than the thread`() {
        val entries = AutoModelRouter.enrich(listOf("small", "big")) { model ->
            if (model == "small") 32_000 else 512_000
        }
        val filtered = AutoModelRouter.filterCandidates(entries, threadTokens = 100_000)
        assertEquals(listOf("big"), filtered.map { it.model })

        val fallbackWhenNoneFit = AutoModelRouter.filterCandidates(entries, threadTokens = 2_000_000)
        assertEquals(setOf("small", "big"), fallbackWhenNoneFit.map { it.model }.toSet())
    }

    @Test
    fun `router prompt includes thread context and model windows`() {
        val prompt = AutoModelRouter.buildRouterPrompt(
            task = "почини тесты",
            candidates = listOf("deepseek-flash"),
            userTurns = 3,
            recentTools = listOf("read_file", "apply_patch"),
            hasImage = true,
            windows = mapOf("deepseek-flash" to 1_000_000),
            threadTokens = 12_000,
        )
        assertTrue(prompt.contains("deepseek-flash (context window: 1000000 tokens)"))
        assertTrue(prompt.contains("User turns in this thread: 3"))
        assertTrue(prompt.contains("Recent tools: read_file, apply_patch"))
        assertTrue(prompt.contains("has an image: yes"))
        assertTrue(prompt.contains("12000 tokens"))
    }

    @Test
    fun `enrich never includes embedding or rerank models`() {
        val entries = AutoModelRouter.enrich(
            listOf("deepseek-v4-pro", "embeddinggemma-2", "qwen3-embedding-0.6b", "bge-reranker-v2"),
        ) { model ->
            if (model == "embeddinggemma-2") 512_000 else 32_000
        }
        assertEquals(listOf("deepseek-v4-pro"), entries.map { it.model })
        assertEquals("deepseek-v4-pro", AutoModelRouter.pickFallbackModel(entries)?.model)
    }

    @Test
    fun `speed model detection`() {
        assertTrue(AutoModelRouter.isSpeedModel("deepseek-flash"))
        assertTrue(AutoModelRouter.isSpeedModel("kimi-k3.1-pro-highspeed"))
        assertTrue(!AutoModelRouter.isSpeedModel("deepseek-v4-pro"))
    }
}
