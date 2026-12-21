package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LongRunningCommandTest {
    @Test
    fun `extracts command from tool arguments and grace exceeds short mcp timeout`() {
        assertEquals(
            "npm run dev",
            LongRunningCommand.commandOf(buildJsonObject { put("command", "  npm run dev  ") }),
        )
        assertEquals("", LongRunningCommand.commandOf(JsonObject(emptyMap())))
        assertTrue(LongRunningCommand.EARLY_RETURN_GRACE_MS > LongRunningCommand.LONG_RUNNING_TIMEOUT_MS)
    }

    @Test
    fun `detects dev servers and watchers`() {
        listOf(
            "npm run dev",
            "npm run dev -- --host",
            "cd web && npm run dev",
            "pnpm dev",
            "yarn start",
            "bun run serve",
            "npx vite",
            "vite --port 5173",
            "vite preview",
            "next dev",
            "nuxt dev",
            "ng serve",
            "tsc --watch",
            "nodemon server.js",
            "python3 -m http.server 8000",
            "flask run",
            "php artisan serve",
            "docker compose up",
        ).forEach { command ->
            assertTrue("$command should be long-running", LongRunningCommand.isLikelyLongRunning(command))
        }
    }

    @Test
    fun `does not treat one-shot commands as long-running`() {
        listOf(
            "",
            "ls -la",
            "npm test",
            "npm run build",
            "npm install",
            "npm install --save-dev vite",
            "vite build",
            "tsc --noEmit",
            "git status",
            "curl http://localhost:5173",
        ).forEach { command ->
            assertFalse("$command should not be long-running", LongRunningCommand.isLikelyLongRunning(command))
        }
    }
}
