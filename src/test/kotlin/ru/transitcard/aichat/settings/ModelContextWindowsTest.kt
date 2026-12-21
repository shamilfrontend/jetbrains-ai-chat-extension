package ru.transitcard.aichat.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelContextWindowsTest {
    @Test
    fun `parses encoded limits and ignores malformed lines`() {
        val raw = """
            gpt-oss-120b=131072

            vendor/model.name=200000
            bad-line
            =1000
            zero=0
            not-a-number=abc
        """.trimIndent()

        val parsed = ModelContextWindows.parse(raw)

        assertEquals(mapOf("gpt-oss-120b" to 131072, "vendor/model.name" to 200000), parsed)
    }

    @Test
    fun `withLimit adds and removes override and clamps values`() {
        val withOne = ModelContextWindows.withLimit("", "model-a", 50)
        assertEquals("model-a=${ModelContextWindows.MIN_TOKENS}", withOne)
        assertEquals(ModelContextWindows.MIN_TOKENS, ModelContextWindows.parse(withOne)["model-a"])

        val withTwo = ModelContextWindows.withLimit(withOne, "model-b", 200000)
        val parsed = ModelContextWindows.parse(withTwo)
        assertEquals(2, parsed.size)
        assertEquals(200000, parsed["model-b"])

        val removed = ModelContextWindows.withLimit(withTwo, "model-a", null)
        assertEquals(mapOf("model-b" to 200000), ModelContextWindows.parse(removed))
        assertTrue(ModelContextWindows.parse(removed)["model-a"] == null)
    }

    @Test
    fun `resolve prefers manual override then detected limit then default`() {
        val manual = mapOf("m1" to 9000)
        val detected = mapOf("m1" to 1000, "m2" to 32000)

        assertEquals(9000, ModelContextWindows.resolve("m1", manual, detected, 128000))
        assertEquals(32000, ModelContextWindows.resolve("m2", manual, detected, 128000))
        assertEquals(128000, ModelContextWindows.resolve("m3", manual, detected, 128000))
    }
}
