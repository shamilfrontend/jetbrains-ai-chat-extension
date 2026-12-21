package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProjectRulesTest {
    private fun tempProject(): File {
        ProjectRules.clearCache()
        return Files.createTempDirectory("tc-rules").toFile().canonicalFile
    }

    private fun write(root: File, relative: String, content: String) {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeText(content)
    }

    @Test
    fun `discovers root nested and cursor rules but skips node_modules`() {
        val root = tempProject()
        write(root, "AGENTS.md", "Root agents rules")
        write(root, "CLAUDE.md", "Root claude rules")
        write(root, ".rules", "Root .rules body")
        write(root, "packages/app/AGENTS.md", "App agents rules")
        write(
            root,
            ".cursor/rules/style.mdc",
            "---\ndescription: Style rules\nglobs: [\"**/*.ts\"]\nalwaysApply: false\n---\nUse strict TypeScript",
        )
        write(root, ".aichat/rules/always.md", "Always apply aichat rule")
        write(root, ".transitcard/rules/legacy.md", "Old transitcard rule")
        write(root, "node_modules/pkg/AGENTS.md", "Should be skipped")

        val rules = ProjectRules.discover(root.absolutePath)
        val paths = rules.map { it.relativePath }.toSet()

        assertTrue("AGENTS.md" in paths)
        assertTrue("CLAUDE.md" in paths)
        assertTrue(".rules" in paths)
        assertTrue("packages/app/AGENTS.md" in paths)
        assertTrue(".cursor/rules/style.mdc" in paths)
        assertTrue(".aichat/rules/always.md" in paths)
        assertFalse(".transitcard/rules/legacy.md" in paths)
        assertFalse(paths.any { it.contains("node_modules") })

        val nested = rules.first { it.relativePath == "packages/app/AGENTS.md" }
        assertEquals("packages/app", nested.directory)

        val style = rules.first { it.relativePath == ".cursor/rules/style.mdc" }
        assertEquals("glob", style.kind)
        assertEquals(listOf("**/*.ts"), style.globs)
        assertFalse(style.alwaysApply)
        assertEquals("Style rules", style.description)
        assertEquals("Use strict TypeScript", style.body)
    }

    @Test
    fun `select activates nested and glob rules by context paths and catalogs the rest`() {
        val root = tempProject()
        write(root, "AGENTS.md", "Root rule")
        write(root, "packages/app/AGENTS.md", "App rule")
        write(
            root,
            ".cursor/rules/ts.mdc",
            "---\ndescription: TS style\nglobs:\n  - \"**/*.ts\"\nalwaysApply: false\n---\nTS body",
        )
        write(
            root,
            ".cursor/rules/python.mdc",
            "---\ndescription: Python style\nglobs:\n  - \"**/*.py\"\nalwaysApply: false\n---\nPython body",
        )
        write(
            root,
            ".cursor/rules/always.md",
            "---\ndescription: Always\nalwaysApply: true\n---\nAlways body",
        )

        val rules = ProjectRules.discover(root.absolutePath)
        val (included, catalog) = ProjectRules.select(rules, listOf("packages/app/src/main.ts"))

        val includedPaths = included.map { it.relativePath }.toSet()
        assertTrue("AGENTS.md" in includedPaths)
        assertTrue("packages/app/AGENTS.md" in includedPaths)
        assertTrue(".cursor/rules/ts.mdc" in includedPaths)
        assertTrue(".cursor/rules/always.md" in includedPaths)
        assertFalse(".cursor/rules/python.mdc" in includedPaths)
        assertTrue(catalog.any { it.relativePath == ".cursor/rules/python.mdc" })
    }

    @Test
    fun `format includes personal rules and catalog`() {
        val rule = ProjectRule(
            relativePath = "AGENTS.md",
            directory = "",
            kind = "agents",
            body = "Be concise",
            description = "Be concise",
            globs = emptyList(),
            alwaysApply = true,
        )
        val catalogRule = ProjectRule(
            relativePath = ".cursor/rules/py.mdc",
            directory = "",
            kind = "glob",
            body = "Python body",
            description = "Python style",
            globs = listOf("**/*.py"),
            alwaysApply = false,
        )
        val text = ProjectRules.format(listOf(rule), listOf(catalogRule), "Always answer in Russian")
        assertTrue(text.contains("## Personal rules (Settings)\nAlways answer in Russian"))
        assertTrue(text.contains("## AGENTS.md (always)\nBe concise"))
        assertTrue(text.contains("Other project rules were not inlined"))
        assertTrue(text.contains("Python style"))
        assertTrue(text.contains("globs: **/*.py"))
    }

    @Test
    fun `contextPathsFromText extracts backticks and mentions`() {
        val paths = ProjectRules.contextPathsFromText(
            "Проверь `packages/app/src/index.ts` и @webview/src/App.vue, а также https://example.com/a.b",
        )
        assertEquals(listOf("packages/app/src/index.ts", "webview/src/app.vue"), paths)
    }

    @Test
    fun `globMatches supports double star and bare filename`() {
        assertTrue(ProjectRules.globMatches("**/*.ts", "src/a.ts"))
        assertTrue(ProjectRules.globMatches("**/*.ts", "a.ts"))
        assertFalse(ProjectRules.globMatches("**/*.ts", "src/a.vue"))
        assertTrue(ProjectRules.globMatches("*.vue", "src/App.vue"))
        assertTrue(ProjectRules.globMatches("src/**/*.{ts,tsx}", "src/components/a.tsx"))
        assertFalse(ProjectRules.globMatches("src/*.ts", "src/nested/a.ts"))
    }

    @Test
    fun `collectBlock returns empty for blank project and includes personal rules`() {
        val root = tempProject()
        assertEquals("Only personal", ProjectRules.collectBlock(root.absolutePath, "hi", "Only personal"))
        write(root, "AGENTS.md", "Project rule")
        ProjectRules.clearCache()
        val block = ProjectRules.collectBlock(root.absolutePath, "hi", "Personal")
        assertNotNull(block)
        assertTrue(block.contains("Personal"))
        assertTrue(block.contains("Project rule"))
    }
}
