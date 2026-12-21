package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentSkillsTest {
    private fun tempProject(): File {
        AgentSkills.clearCache()
        return Files.createTempDirectory("tc-skills").toFile().canonicalFile
    }

    private fun write(root: File, relative: String, content: String) {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeText(content)
    }

    @Test
    fun `parses skill markdown with frontmatter`() {
        val skill = AgentSkills.parseSkillMarkdown(
            "---\nname: Code Review\ndescription: Review code changes\n---\n# Review steps\nDo it",
            "fallback",
        )
        assertNotNull(skill)
        assertEquals("code-review", skill!!.slug)
        assertEquals("Code Review", skill.name)
        assertEquals("Review code changes", skill.description)
        assertTrue(skill.body.contains("Review steps"))

        val withoutFrontmatter = AgentSkills.parseSkillMarkdown("Just instructions", "My Skill")
        assertNotNull(withoutFrontmatter)
        assertEquals("my-skill", withoutFrontmatter!!.slug)
        assertEquals("Just instructions", withoutFrontmatter.description)
        assertNull(AgentSkills.parseSkillMarkdown("  ", "empty"))
    }

    @Test
    fun `discovers claude and agents skills and skips node_modules`() {
        val root = tempProject()
        write(root, ".claude/skills/review/SKILL.md", "---\nname: review\ndescription: Review diff\n---\nReview body")
        write(root, ".agents/skills/migrate/SKILL.md", "---\nname: migrate\ndescription: Migration guide\n---\nMigrate body")
        write(root, "node_modules/pkg/.claude/skills/nope/SKILL.md", "---\nname: nope\n---\nNo")

        val skills = AgentSkills.discover(root.absolutePath)
        val slugs = skills.map { it.slug }.toSet()
        assertTrue("review" in slugs)
        assertTrue("migrate" in slugs)
        assertTrue(skills.none { it.slug == "nope" })

        val catalog = AgentSkills.formatCatalog(skills)
        assertTrue(catalog.contains("/review: Review diff"))
        assertTrue(catalog.contains("/migrate: Migration guide"))
    }

    @Test
    fun `resolves bodies only for slash tokens in user text`() {
        val root = tempProject()
        write(root, ".claude/skills/review/SKILL.md", "---\nname: review\ndescription: Review diff\n---\nReview body")
        write(root, ".claude/skills/migrate/SKILL.md", "---\nname: migrate\ndescription: Migration guide\n---\nMigrate body")

        val skills = AgentSkills.discover(root.absolutePath)
        assertEquals(setOf("review"), AgentSkills.slashTokens("сделай /review этого PR"))
        assertEquals(emptySet<String>(), AgentSkills.slashTokens("просто вопрос"))

        val bodies = AgentSkills.resolveBodies(skills, "сделай /review")
        assertEquals(1, bodies.size)
        assertEquals("review", bodies.single().first.slug)
        assertTrue(bodies.single().second.contains("Review body"))

        val block = AgentSkills.collectBlock(root.absolutePath, "запусти /migrate")
        assertTrue(block.contains("Available skills"))
        assertTrue(block.contains("## Skill /migrate"))
        assertTrue(block.contains("Migrate body"))
        assertTrue(!block.contains("## Skill /review"))
    }

    @Test
    fun `collectBlock is empty when no skills exist`() {
        val root = tempProject()
        assertEquals("", AgentSkills.collectBlock(root.absolutePath, "/review"))
        assertEquals("", AgentSkills.collectBlock(null, "/review"))
    }
}
