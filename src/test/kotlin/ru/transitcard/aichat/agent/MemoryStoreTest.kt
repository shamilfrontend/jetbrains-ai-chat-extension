package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryStoreTest {
    private fun ok(mutation: MemoryMutation): MemoryState = (mutation as MemoryMutation.Ok).state

    @Test
    fun `add stores item in bucket and replaces same key`() {
        var state = ok(MemoryStore.add(MemoryState(), MemoryStore.WORKSPACE_LIMITS, "preference", "package-manager", "pnpm"))
        state = ok(MemoryStore.add(state, MemoryStore.WORKSPACE_LIMITS, "decision", "db", "postgres"))
        state = ok(MemoryStore.add(state, MemoryStore.WORKSPACE_LIMITS, "preference", "package-manager", "npm"))

        assertEquals(1, state.preferences.size)
        assertEquals("npm", state.preferences.single().value)
        assertEquals(1, state.decisions.size)
        assertEquals(2, MemoryStore.all(state).size)
    }

    @Test
    fun `refuses secret-like content`() {
        val mutation = MemoryStore.add(
            MemoryState(),
            MemoryStore.USER_LIMITS,
            "context",
            "api_key",
            "sk-1234567890abcdef",
        )
        assertTrue(mutation is MemoryMutation.Error)
        assertTrue((mutation as MemoryMutation.Error).message.contains("secret"))
    }

    @Test
    fun `forget removes known key and errors on missing`() {
        val state = ok(MemoryStore.add(MemoryState(), MemoryStore.WORKSPACE_LIMITS, "context", "lang", "Russian"))
        val removed = ok(MemoryStore.forget(state, "lang", "workspace"))
        assertTrue(MemoryStore.all(removed).isEmpty())
        assertTrue(MemoryStore.forget(state, "missing", "workspace") is MemoryMutation.Error)
    }

    @Test
    fun `limits truncate value and cap bucket size`() {
        var state = MemoryState()
        val longValue = "x".repeat(500)
        state = ok(MemoryStore.add(state, MemoryStore.USER_LIMITS, "context", "long", longValue))
        assertEquals(240, state.context.single().value.length)

        for (i in 1..15) {
            state = ok(MemoryStore.add(state, MemoryStore.USER_LIMITS, "decision", "k$i", "v$i", now = i.toLong()))
        }
        assertEquals(12, state.decisions.size)
        assertTrue(state.decisions.any { it.key == "k15" })
    }

    @Test
    fun `formatPrompt selects relevant memories by query and lists scopes`() {
        var user = MemoryState()
        user = ok(MemoryStore.add(user, MemoryStore.USER_LIMITS, "preference", "language", "Russian", now = 1))
        var workspace = MemoryState()
        workspace = ok(MemoryStore.add(workspace, MemoryStore.WORKSPACE_LIMITS, "decision", "package-manager", "pnpm", now = 1))

        val prompt = MemoryStore.formatPrompt(user, workspace, "какой package-manager в проекте?")
        assertTrue(prompt.contains("scope: user"))
        assertTrue(prompt.contains("language: Russian"))
        assertTrue(prompt.contains("scope: workspace"))
        assertTrue(prompt.contains("package-manager: pnpm"))
        assertTrue(prompt.contains("save_memory"))
    }

    @Test
    fun `looksLikeSecret matches common patterns only`() {
        assertTrue(MemoryStore.looksLikeSecret("token", "Bearer abc"))
        assertTrue(MemoryStore.looksLikeSecret("password", "qwerty"))
        assertTrue(MemoryStore.looksLikeSecret("gh", "ghp_abcdefghijklmnopqrstuvwx"))
        assertFalse(MemoryStore.looksLikeSecret("language", "Russian"))
        assertFalse(MemoryStore.looksLikeSecret("package-manager", "pnpm"))
    }
}
