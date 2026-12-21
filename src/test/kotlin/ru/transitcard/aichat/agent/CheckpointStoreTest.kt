package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CheckpointStoreTest {
    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test
    fun `snapshot and restore revert edited and created files`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        File(project, "src").mkdirs()
        val file = File(project, "src/a.txt")
        file.writeText("one")
        val store = CheckpointStore(root, project.path)
        val touched = listOf(TouchedPath("src/a.txt"), TouchedPath("src/new.txt"))

        store.beforeTool("session-1", "cp-1", touched)
        assertTrue(store.hasEntries("session-1", "cp-1"))
        file.writeText("changed")
        File(project, "src/new.txt").writeText("created")
        store.afterTool("session-1", "cp-1", touched)

        val plan = store.planRestore("session-1", listOf("cp-1"), "cp-1")
        assertTrue(plan.conflicts.isEmpty())
        val actions = plan.files.associate { it.relativePath to it.action }
        assertEquals("restore", actions["src/a.txt"])
        assertEquals("delete", actions["src/new.txt"])

        val outcome = store.applyRestore("session-1", listOf("cp-1"), "cp-1")
        assertEquals(listOf("src/a.txt"), outcome.restored)
        assertEquals(listOf("src/new.txt"), outcome.deleted)
        assertEquals("one", file.readText())
        assertFalse(File(project, "src/new.txt").exists())
    }

    @Test
    fun `restore detects conflict when file changed after snapshot`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "a.txt")
        file.writeText("one")
        val store = CheckpointStore(root, project.path)
        val touched = listOf(TouchedPath("a.txt"))
        store.beforeTool("s", "cp-1", touched)
        file.writeText("agent")
        store.afterTool("s", "cp-1", touched)
        file.writeText("manual edit")

        val plan = store.planRestore("s", listOf("cp-1"), "cp-1")
        assertEquals(listOf("a.txt"), plan.conflicts)
        val outcome = store.applyRestore("s", listOf("cp-1"), "cp-1")
        assertEquals(listOf("a.txt"), outcome.conflicts)
        assertEquals("manual edit", file.readText())
    }

    @Test
    fun `restore multiple checkpoints uses earliest snapshot and latest hash`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "a.txt")
        file.writeText("v0")
        val store = CheckpointStore(root, project.path)

        store.beforeTool("s", "cp-1", listOf(TouchedPath("a.txt")))
        file.writeText("v1")
        store.afterTool("s", "cp-1", listOf(TouchedPath("a.txt")))
        store.beforeTool("s", "cp-2", listOf(TouchedPath("a.txt")))
        file.writeText("v2")
        store.afterTool("s", "cp-2", listOf(TouchedPath("a.txt")))

        val plan = store.planRestore("s", listOf("cp-1", "cp-2"), "cp-1")
        assertTrue(plan.conflicts.isEmpty())
        assertEquals(1, plan.files.size)
        val outcome = store.applyRestore("s", listOf("cp-1", "cp-2"), "cp-1")
        assertEquals(listOf("a.txt"), outcome.restored)
        assertEquals("v0", file.readText())
    }

    @Test
    fun `snapshot rejects sibling prefix and paths outside project`() {
        val parent = tempDir("parent")
        val project = File(parent, "project").apply { mkdirs() }
        val secretDir = File(parent, "project-secret").apply { mkdirs() }
        val secret = File(secretDir, "secret.txt")
        secret.writeText("secret")
        val root = tempDir("checkpoints")
        val store = CheckpointStore(root, project.path)

        store.beforeTool("s", "cp-1", listOf(TouchedPath("../project-secret/secret.txt")))
        store.beforeTool("s", "cp-1", listOf(TouchedPath(secret.absolutePath)))

        assertFalse(store.hasEntries("s", "cp-1"))
    }

    @Test
    fun `snapshot normalizes absolute path inside project to relative`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "src/a.txt").apply {
            parentFile.mkdirs()
            writeText("one")
        }
        val store = CheckpointStore(root, project.path)

        store.beforeTool("s", "cp-1", listOf(TouchedPath(file.absolutePath)))

        assertTrue(store.hasEntries("s", "cp-1"))
        val manifest = store.loadManifest("s", "cp-1")
        assertEquals(listOf("src/a.txt"), manifest?.entries?.map { it.relativePath })
    }

    @Test
    fun `changedFiles reports added modified deleted and skips untouched`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val modified = File(project, "a.txt").apply { writeText("one") }
        val deleted = File(project, "b.txt").apply { writeText("two") }
        val unchanged = File(project, "c.txt").apply { writeText("three") }
        val store = CheckpointStore(root, project.path)
        val touched = listOf(TouchedPath("a.txt"), TouchedPath("b.txt"), TouchedPath("c.txt"), TouchedPath("new.txt"))

        store.beforeTool("s", "cp-1", touched)
        modified.writeText("one edited")
        deleted.delete()
        File(project, "new.txt").writeText("created")
        store.afterTool("s", "cp-1", touched)

        val changed = store.changedFiles("s", listOf("cp-1"))
        val byPath = changed.associateBy { it.relativePath }
        assertEquals(setOf("a.txt", "b.txt", "new.txt"), byPath.keys)
        assertEquals("modified", byPath["a.txt"]?.status)
        assertEquals("deleted", byPath["b.txt"]?.status)
        assertEquals("added", byPath["new.txt"]?.status)
        assertTrue(changed.none { it.conflicted })
        assertTrue(unchanged.isFile)
    }

    @Test
    fun `changedFiles aggregates checkpoints and skips net no-change`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "a.txt").apply { writeText("v0") }
        val created = File(project, "new.txt")
        val store = CheckpointStore(root, project.path)

        store.beforeTool("s", "cp-1", listOf(TouchedPath("a.txt"), TouchedPath("new.txt")))
        file.writeText("v1")
        created.writeText("temp")
        store.afterTool("s", "cp-1", listOf(TouchedPath("a.txt"), TouchedPath("new.txt")))
        store.beforeTool("s", "cp-2", listOf(TouchedPath("a.txt"), TouchedPath("new.txt")))
        file.writeText("v2")
        created.delete()
        store.afterTool("s", "cp-2", listOf(TouchedPath("a.txt"), TouchedPath("new.txt")))

        val changed = store.changedFiles("s", listOf("cp-1", "cp-2"))
        assertEquals(listOf("a.txt"), changed.map { it.relativePath })
        assertEquals("modified", changed.first().status)
    }

    @Test
    fun `changedFiles marks manual edit as conflicted and drops rolled back file`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "a.txt").apply { writeText("before") }
        val store = CheckpointStore(root, project.path)
        val touched = listOf(TouchedPath("a.txt"))

        store.beforeTool("s", "cp-1", touched)
        file.writeText("agent")
        store.afterTool("s", "cp-1", touched)
        file.writeText("manual edit")

        val conflicted = store.changedFiles("s", listOf("cp-1"))
        assertEquals(1, conflicted.size)
        assertTrue(conflicted.first().conflicted)

        store.applyRestore("s", listOf("cp-1"), "cp-1")
        // Ручная правка остаётся конфликтом: файл по-прежнему в списке.
        assertTrue(store.changedFiles("s", listOf("cp-1")).first().conflicted)

        file.writeText("agent")
        val clean = store.changedFiles("s", listOf("cp-1"))
        assertEquals(1, clean.size)
        assertFalse(clean.first().conflicted)
    }

    @Test
    fun `changedFiles returns empty after files rolled back to before state`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "a.txt").apply { writeText("one") }
        val store = CheckpointStore(root, project.path)
        val touched = listOf(TouchedPath("a.txt"))

        store.beforeTool("s", "cp-1", touched)
        file.writeText("changed")
        store.afterTool("s", "cp-1", touched)
        store.applyRestore("s", listOf("cp-1"), "cp-1")

        assertTrue(store.changedFiles("s", listOf("cp-1")).isEmpty())
    }

    @Test
    fun `beforeSnapshot returns original bytes for modified file`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "a.txt").apply { writeText("one") }
        val store = CheckpointStore(root, project.path)

        store.beforeTool("s", "cp-1", listOf(TouchedPath("a.txt")))
        file.writeText("changed")
        store.afterTool("s", "cp-1", listOf(TouchedPath("a.txt")))

        val snapshot = store.beforeSnapshot("s", listOf("cp-1"), "a.txt")
        assertTrue(snapshot != null)
        assertTrue(snapshot!!.existed)
        assertEquals("one", String(snapshot.bytes ?: ByteArray(0), Charsets.UTF_8))
    }

    @Test
    fun `beforeSnapshot marks added file as not existed and unknown path as null`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val store = CheckpointStore(root, project.path)

        store.beforeTool("s", "cp-1", listOf(TouchedPath("new.txt")))
        File(project, "new.txt").writeText("created")
        store.afterTool("s", "cp-1", listOf(TouchedPath("new.txt")))

        val snapshot = store.beforeSnapshot("s", listOf("cp-1"), "new.txt")
        assertTrue(snapshot != null)
        assertFalse(snapshot!!.existed)
        assertEquals(null, snapshot.bytes)
        assertEquals(null, store.beforeSnapshot("s", listOf("cp-1"), "missing.txt"))
    }

    @Test
    fun `beforeSnapshot uses earliest checkpoint snapshot across multiple checkpoints`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        val file = File(project, "a.txt").apply { writeText("v0") }
        val store = CheckpointStore(root, project.path)

        store.beforeTool("s", "cp-1", listOf(TouchedPath("a.txt")))
        file.writeText("v1")
        store.afterTool("s", "cp-1", listOf(TouchedPath("a.txt")))
        store.beforeTool("s", "cp-2", listOf(TouchedPath("a.txt")))
        file.writeText("v2")
        store.afterTool("s", "cp-2", listOf(TouchedPath("a.txt")))

        val snapshot = store.beforeSnapshot("s", listOf("cp-1", "cp-2"), "a.txt")
        assertTrue(snapshot != null)
        assertEquals("v0", String(snapshot!!.bytes ?: ByteArray(0), Charsets.UTF_8))
    }

    @Test
    fun `retain and delete checkpoints clean directories`() {
        val project = tempDir("project")
        val root = tempDir("checkpoints")
        File(project, "a.txt").writeText("one")
        val store = CheckpointStore(root, project.path)
        store.beforeTool("s", "cp-1", listOf(TouchedPath("a.txt")))
        store.beforeTool("s", "cp-2", listOf(TouchedPath("a.txt")))

        store.retainCheckpoints("s", listOf("cp-2"))
        assertFalse(store.hasEntries("s", "cp-1"))
        assertTrue(store.hasEntries("s", "cp-2"))
        store.deleteSession("s")
        assertFalse(store.hasEntries("s", "cp-2"))
    }
}
