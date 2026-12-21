package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectStorageTest {
    @Test
    fun `project with basePath keeps exact basePath so storage hashes do not change`() {
        assertEquals(
            "/Users/me/projects/app",
            ProjectStorage.storageId("/Users/me/projects/app", "abc123", "app"),
        )
        assertNotEquals(
            "/Users/me/projects/app",
            ProjectStorage.storageId(null, "abc123", "app"),
        )
    }

    @Test
    fun `project without basePath gets unique location key instead of shared default`() {
        val first = ProjectStorage.storageId(null, "hash-one", "untitled")
        val second = ProjectStorage.storageId(null, "hash-two", "untitled")
        assertEquals("location:hash-one", first)
        assertNotEquals(first, second)
        assertNotEquals("default", first)
        assertNotEquals("default", second)
    }

    @Test
    fun `blank locationHash falls back to project name`() {
        assertEquals("location:my-project", ProjectStorage.storageId(null, "", "my-project"))
    }

    @Test
    fun `blank basePath behaves like missing basePath`() {
        val id = ProjectStorage.storageId("   ", "hash-one", "app")
        assertEquals("location:hash-one", id)
        assertTrue(id != "default")
    }
}
