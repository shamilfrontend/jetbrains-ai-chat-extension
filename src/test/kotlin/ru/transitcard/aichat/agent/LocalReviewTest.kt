package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalReviewTest {
    @Test
    fun `clip keeps short text and truncates long text`() {
        val (shortText, shortTruncated) = LocalReview.clip("hello", 10)
        assertEquals("hello", shortText)
        assertFalse(shortTruncated)

        val (longText, longTruncated) = LocalReview.clip("0123456789abcdef", 5)
        assertTrue(longTruncated)
        assertTrue(longText.startsWith("01234"))
        assertTrue(longText.endsWith("…[truncated]"))
    }

    @Test
    fun `prompt for working tree mentions scope files block and truncation`() {
        val prompt = LocalReview.buildPrompt(
            ReviewPacket(
                kind = "working-tree",
                branch = "feature/x",
                base = "HEAD",
                stat = "src/a.kt | 2 +-",
                diff = "+val a = 1",
                truncated = true,
            ),
        )
        assertTrue(prompt.contains("незакоммиченные изменения"))
        assertTrue(prompt.contains("feature/x"))
        assertTrue(prompt.contains("src/a.kt"))
        assertTrue(prompt.contains("```review"))
        assertTrue(prompt.contains("path/to/file.ts:12"))
        assertTrue(prompt.contains("Diff обрезан"))
        assertTrue(prompt.contains("Не правь файлы"))
    }

    @Test
    fun `prompt for branch diff without base shows placeholder`() {
        val prompt = LocalReview.buildPrompt(
            ReviewPacket(kind = "branch", branch = "", base = null, stat = "", diff = "", truncated = false),
        )
        assertTrue(prompt.contains("коммиты ветки"))
        assertTrue(prompt.contains("(detached)"))
        assertTrue(prompt.contains("(нет)"))
        assertFalse(prompt.contains("Diff обрезан"))
    }
}
