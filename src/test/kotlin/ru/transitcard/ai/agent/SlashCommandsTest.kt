package ru.transitcard.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SlashCommandsTest {
    private fun tempProject(): File {
        SlashCommands.clearCache()
        return Files.createTempDirectory("tc-commands").toFile().canonicalFile
    }

    private fun write(root: File, relative: String, content: String) {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeText(content)
    }

    @Test
    fun `parseInvocation detects command and args`() {
        assertEquals("commit" to "", SlashCommands.parseInvocation("/commit"))
        assertEquals("review" to "src/Main.kt focus", SlashCommands.parseInvocation("  /review   src/Main.kt focus  "))
        assertEquals("issue" to "ABC-123", SlashCommands.parseInvocation("/issue ABC-123"))
        assertNull(SlashCommands.parseInvocation("/usr/bin/env"))
        assertNull(SlashCommands.parseInvocation("обычный текст"))
        assertNull(SlashCommands.parseInvocation("/"))
    }

    @Test
    fun `expand substitutes arguments and positional variables`() {
        val template = "Review $1 and $2. Full args: \$ARGUMENTS. Missing: [$4]"
        assertEquals(
            "Review src/A.kt and src/B.kt. Full args: src/A.kt src/B.kt --strict. Missing: []",
            SlashCommands.expand(template, "src/A.kt src/B.kt --strict"),
        )
        assertEquals("", SlashCommands.expand("\$ARGUMENTS", ""))
    }

    @Test
    fun `parseCommandMarkdown parses frontmatter and falls back to filename`() {
        val command = SlashCommands.parseCommandMarkdown(
            "---\nname: Code Review\ndescription: Review changes\n---\nCheck $1 carefully",
            "fallback",
            ".claude/commands/review.md",
        )
        assertNotNull(command)
        assertEquals("code-review", command!!.name)
        assertEquals("Review changes", command.description)
        assertEquals("Check \$1 carefully", command.template)
        assertEquals(".claude/commands/review.md", command.source)

        val plain = SlashCommands.parseCommandMarkdown("Do the thing", "My Command")
        assertNotNull(plain)
        assertEquals("my-command", plain!!.name)
        assertEquals("Do the thing", plain.description)
        assertNull(SlashCommands.parseCommandMarkdown("   ", "empty"))
    }

    @Test
    fun `discovers project commands and transitcard overrides claude`() {
        val root = tempProject()
        write(
            root,
            ".cursor/commands/cursor-only.md",
            "---\ndescription: Cursor command\n---\nCursor body",
        )
        write(
            root,
            ".claude/commands/review.md",
            "---\ndescription: Review from claude\n---\nClaude review body",
        )
        write(
            root,
            ".transitcard/commands/review.md",
            "---\ndescription: Review from transitcard\n---\nTransitcard review body",
        )
        write(root, ".claude/commands/nested/deep.md", "Nested command body")
        write(root, ".claude/commands/commit.md", "Should not override builtin")
        write(root, "node_modules/pkg/.claude/commands/nope.md", "No")

        val commands = SlashCommands.discover(root.absolutePath)
        val byName = commands.associateBy { it.name }
        assertTrue("cursor-only" in byName)
        assertTrue("deep" in byName)
        assertFalse("nope" in byName)
        assertFalse("commit" in byName)
        assertEquals("Review from transitcard", byName.getValue("review").description)
        assertTrue(byName.getValue("review").template.contains("Transitcard review body"))
    }

    @Test
    fun `expandMessage expands custom command at start and keeps builtins intact`() {
        val root = tempProject()
        write(
            root,
            ".transitcard/commands/fix.md",
            "---\ndescription: Fix bug\n---\nFix bug: \$ARGUMENTS in \$1",
        )

        assertEquals(
            "Fix bug: login flow in login",
            SlashCommands.expandMessage(root.absolutePath, "/fix login flow"),
        )
        assertEquals("/verify", SlashCommands.expandMessage(root.absolutePath, "/verify"))
        assertEquals("/commit msg", SlashCommands.expandMessage(root.absolutePath, "/commit msg"))
        assertEquals("hello /fix", SlashCommands.expandMessage(root.absolutePath, "hello /fix"))
        assertEquals("/unknown x", SlashCommands.expandMessage(root.absolutePath, "/unknown x"))
    }

    @Test
    fun `collectBlock lists builtins and custom commands and inlines mentioned body`() {
        val root = tempProject()
        write(
            root,
            ".transitcard/commands/ship.md",
            "---\ndescription: Ship release\n---\nShip the changes step by step",
        )
        val block = SlashCommands.collectBlock(root.absolutePath, "поехали /ship")
        assertTrue(block.contains("/commit (built-in):"))
        assertTrue(block.contains("/pr (built-in):"))
        assertTrue(block.contains("/issue (built-in):"))
        assertTrue(block.contains("/verify (built-in):"))
        assertTrue(block.contains("/ship: Ship release"))
        assertTrue(block.contains("## Command /ship"))
        assertTrue(block.contains("Ship the changes step by step"))
        assertFalse(block.contains("## Command /commit"))
        assertTrue(SlashCommands.collectBlock(null, "hi").contains("/commit (built-in):"))
    }
}
