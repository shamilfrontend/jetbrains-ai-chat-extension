package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class IgnoreRulesTest {
    private fun tempProject(): File {
        IgnoreRules.clearCache()
        return Files.createTempDirectory("tc-ignore").toFile().canonicalFile
    }

    private fun write(root: File, relative: String, content: String) {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeText(content)
    }

    @Test
    fun `root aiignore supports comments globs anchors dirs and negation`() {
        val root = tempProject()
        write(
            root,
            ".aiignore",
            """
            # generated and logs
            build/
            *.log
            !keep.log
            secrets/
            /root-only.txt
            docs/**/*.tmp
            """.trimIndent(),
        )

        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "build/out.js"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "sub/build/out.js"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "app.log"))
        assertFalse(IgnoreRules.isIgnored(root.absolutePath, "keep.log"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "secrets/key.txt"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "root-only.txt"))
        assertFalse(IgnoreRules.isIgnored(root.absolutePath, "sub/root-only.txt"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "docs/a/b/x.tmp"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "docs/x.tmp"))
        assertFalse(IgnoreRules.isIgnored(root.absolutePath, "src/Main.kt"))
    }

    @Test
    fun `nested ignore files apply after parent rules`() {
        val root = tempProject()
        write(root, ".aiignore", "*.generated.kt\nbuild/\n")
        write(root, "sub/.aiignore", "!Important.generated.kt\n*.local\n")

        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "Foo.generated.kt"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "sub/Bar.generated.kt"))
        assertFalse(IgnoreRules.isIgnored(root.absolutePath, "sub/Important.generated.kt"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "sub/app.local"))
        assertFalse(IgnoreRules.isIgnored(root.absolutePath, "app.local"))
    }

    @Test
    fun `aichatignore is supported and directory-only pattern does not match files`() {
        val root = tempProject()
        write(root, ".aichatignore", "tmp/\ncache\n")
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "tmp/a.txt"))
        assertTrue(IgnoreRules.isIgnored(root.absolutePath, "cache/a.txt"))
        assertFalse(IgnoreRules.isIgnored(root.absolutePath, "src/tmp"))
        assertTrue(IgnoreRules.discover(root.absolutePath).isNotEmpty())
    }

    @Test
    fun `transitcardignore is no longer read`() {
        val root = tempProject()
        write(root, ".transitcardignore", "tmp/\n")
        assertFalse(IgnoreRules.isIgnored(root.absolutePath, "tmp/a.txt"))
        assertTrue(IgnoreRules.discover(root.absolutePath).isEmpty())
    }

    @Test
    fun `file mention search skips ignored files and dirs`() {
        val root = tempProject()
        write(root, ".aiignore", "build/\n*.log\n")
        write(root, "src/Main.kt", "class Main")
        write(root, "build/out.js", "console.log(1)")
        write(root, "debug.log", "log")
        write(root, "sub/util.kt", "fun util() = 1")

        val results = FileMentionService(root.absolutePath).search("", limit = 50)
        assertTrue(results.any { it == "src/Main.kt" })
        assertTrue(results.any { it == "sub/util.kt" })
        assertFalse(results.any { it.contains(".log") || it.startsWith("build/") })
    }

    @Test
    fun `relativePathFor resolves project paths and rejects outside paths`() {
        val root = tempProject()
        val rootPath = root.absolutePath
        assertEquals("src/Main.kt", IgnoreRules.relativePathFor(rootPath, "src/Main.kt"))
        assertEquals("src/Main.kt", IgnoreRules.relativePathFor(rootPath, File(root, "src/Main.kt").absolutePath))
        assertEquals("src/Main.kt", IgnoreRules.relativePathFor(rootPath, "/src/Main.kt", "pathInProject"))
        assertNull(IgnoreRules.relativePathFor(rootPath, "../outside.txt"))
        assertNull(IgnoreRules.relativePathFor(rootPath, "/etc/passwd"))
        assertNull(IgnoreRules.relativePathFor(rootPath, "https://example.com/a.txt"))
        assertNull(IgnoreRules.relativePathFor(rootPath, "/dev/null"))
    }
}
