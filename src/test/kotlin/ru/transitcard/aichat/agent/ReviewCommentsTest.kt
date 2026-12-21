package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ReviewCommentsTest {
    @Test
    fun `parses review block lines with and without line numbers`() {
        val text = """
            Короткий итог.

            ```review
            src/App.kt:12: тут утечка памяти
            ./webview/src/util.ts:3: неверный тип
            README.md: нет описания
            ```
        """.trimIndent()
        val comments = ReviewComments.parse(text)
        assertEquals(3, comments.size)
        assertEquals("src/App.kt", comments[0].path)
        assertEquals(12, comments[0].line)
        assertEquals("тут утечка памяти", comments[0].text)
        assertEquals("webview/src/util.ts", comments[1].path)
        assertEquals(3, comments[1].line)
        assertEquals("README.md", comments[2].path)
        assertNull(comments[2].line)
        assertEquals("нет описания", comments[2].text)
    }

    @Test
    fun `parses multiple blocks deduplicates and skips garbage`() {
        val text = """
            ```review
            src/A.kt:10: первое замечание
            мусорная строка без пути
            src/A.kt:10: первое замечание
            ```

            ```review
            src/B.kt:7: второе замечание
            ```
        """.trimIndent()
        val comments = ReviewComments.parse(text)
        assertEquals(2, comments.size)
        assertEquals("src/A.kt", comments[0].path)
        assertEquals("src/B.kt", comments[1].path)
    }

    @Test
    fun `ignores text without review block or with empty block`() {
        assertTrue(ReviewComments.parse("Обычный ответ без замечаний").isEmpty())
        assertTrue(ReviewComments.parse("```review\n```").isEmpty())
        assertNull(ReviewComments.parseLine(""))
        assertNull(ReviewComments.parseLine("просто текст без двоеточия"))
    }

    @Test
    fun `filterApplicable rejects outside project and secret paths`() {
        val base = Files.createTempDirectory("tc-review").toFile().canonicalPath
        val comments = listOf(
            ReviewComment("src/App.kt", 1, "ok"),
            ReviewComment("/etc/passwd", 1, "outside"),
            ReviewComment("../outside.kt", 1, "outside relative"),
            ReviewComment(".env", 1, "secret"),
            ReviewComment("config/secrets.json", 2, "secret"),
        )
        val (applicable, rejected) = ReviewComments.filterApplicable(comments, base)
        assertEquals(listOf("src/App.kt"), applicable.map { it.path })
        assertEquals(listOf("/etc/passwd", "../outside.kt", ".env", "config/secrets.json"), rejected.map { it.path })
    }

    @Test
    fun `apply prompt includes comments rejected paths and tool names`() {
        val prompt = ReviewComments.buildApplyPrompt(
            selected = listOf(
                ReviewComment("src/App.kt", 12, "утечка памяти"),
                ReviewComment("README.md", null, "нет описания"),
            ),
            rejected = listOf(ReviewComment(".env", 1, "секрет")),
        )
        assertTrue(prompt.contains("apply_patch"))
        assertTrue(prompt.contains("get_file_problems"))
        assertTrue(prompt.contains("1. src/App.kt:12: утечка памяти"))
        assertTrue(prompt.contains("2. README.md: нет описания"))
        assertTrue(prompt.contains("Отклонены до запуска"))
        assertTrue(prompt.contains(".env:1: секрет"))
        assertTrue(prompt.contains("Замечания (2)"))
    }

    @Test
    fun `parseLine strips list markers and quotes`() {
        val comment = ReviewComments.parseLine("- `src/Main.kt`:4: плохо")
        assertEquals("src/Main.kt", comment?.path)
        assertEquals(4, comment?.line)
        assertEquals("плохо", comment?.text)
    }
}
