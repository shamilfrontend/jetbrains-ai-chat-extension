package ru.transitcard.aichat.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class SecretStoreTest {
    private class FakeBackend(initial: Map<String, String> = emptyMap()) : SecretBackend {
        val values = initial.toMutableMap()
        val gets = mutableListOf<String>()
        val sets = mutableListOf<Pair<String, String?>>()

        override fun get(name: String): String? {
            gets += name
            return values[name]
        }

        override fun set(name: String, value: String?) {
            sets += name to value
            if (value == null) values.remove(name) else values[name] = value
        }
    }

    private val directExecutor = Executor { it.run() }
    private val entry = "AI Chat v2 (IC)"

    private fun repository(backend: SecretBackend) =
        SecretRepository(backend, directExecutor, entryName = { entry })

    private val legacyNames = listOf(
        "TransitCard AI",
        "TransitCard AI Jira Token",
        "TransitCard AI Confluence Token",
        "TransitCard AI v2 (IC)",
    )

    @Test
    fun `entry names are versioned and scoped per product`() {
        val openIde = secretEntryName("IC")
        val webStorm = secretEntryName("WS")
        assertEquals("AI Chat v2 (IC)", openIde)
        assertEquals("AI Chat v2 (WS)", webStorm)
        assertNotEquals(openIde, webStorm)
        assertTrue(legacyNames.none { it == openIde || it == webStorm })
        assertEquals("AI Chat v2", secretEntryName(null))
        assertEquals("AI Chat v2", secretEntryName("  "))
    }

    @Test
    fun `does not read or touch legacy keychain entries`() {
        val backend = FakeBackend(
            mapOf(
                "TransitCard AI" to "legacy-key",
                "TransitCard AI Jira Token" to "jira",
                "TransitCard AI Confluence Token" to "conf",
            ),
        )
        val repository = repository(backend)

        assertEquals(Secrets(), repository.load())
        assertEquals(listOf(entry), backend.gets)
        assertTrue(backend.sets.isEmpty())
    }

    @Test
    fun `loads saved json record and caches it`() {
        val backend = FakeBackend(
            mapOf(entry to """{"apiKeys":{"transitcard":"k"},"jiraToken":"j","confluenceToken":"c"}"""),
        )
        val repository = repository(backend)

        val expected = Secrets(jiraToken = "j", confluenceToken = "c", apiKeys = mapOf("transitcard" to "k"))
        assertEquals(expected, repository.load())
        assertEquals(expected, repository.load())
        assertEquals(expected, repository.current())
        assertEquals(listOf(entry), backend.gets)
        assertTrue(backend.sets.isEmpty())
    }

    @Test
    fun `legacy single apiKey field is ignored`() {
        val backend = FakeBackend(
            mapOf(entry to """{"apiKey":"old-key","jiraToken":"j"}"""),
        )
        val repository = repository(backend)

        assertEquals(Secrets(jiraToken = "j"), repository.load())
        assertTrue(backend.sets.isEmpty())
    }

    @Test
    fun `loads per provider api keys`() {
        val backend = FakeBackend(
            mapOf(entry to """{"apiKeys":{"deepseek":"d","openRouter":"r"},"jiraToken":"j"}"""),
        )
        val repository = repository(backend)

        val expected = Secrets(
            jiraToken = "j",
            apiKeys = mapOf("deepseek" to "d", "openRouter" to "r"),
        )
        assertEquals(expected, repository.load())
        assertEquals("d", repository.current().apiKeys["deepseek"])
        assertEquals("r", repository.current().apiKeys["openRouter"])
    }

    @Test
    fun `broken json is treated as empty secrets`() {
        val backend = FakeBackend(mapOf(entry to "not-json"))
        val repository = repository(backend)

        assertEquals(Secrets(), repository.load())
        assertTrue(backend.sets.isEmpty())
    }

    @Test
    fun `empty vault does not write record`() {
        val backend = FakeBackend()
        val repository = repository(backend)

        assertEquals(Secrets(), repository.load())
        assertTrue(backend.sets.isEmpty())
    }

    @Test
    fun `update writes only when secrets change`() {
        val backend = FakeBackend(mapOf(entry to """{"apiKeys":{"transitcard":"k"}}"""))
        val repository = repository(backend)
        repository.load()
        backend.sets.clear()

        assertFalse(repository.update(Secrets(apiKeys = mapOf("transitcard" to "k"))))
        assertTrue(backend.sets.isEmpty())

        assertTrue(repository.update(Secrets(apiKeys = mapOf("transitcard" to "k2"))))
        assertEquals(1, backend.sets.size)
        assertTrue(backend.values[entry].orEmpty().contains("\"transitcard\":\"k2\""))

        assertFalse(repository.update(Secrets(apiKeys = mapOf("transitcard" to "k2"))))
        assertEquals(1, backend.sets.size)
    }

    @Test
    fun `update removes record when all secrets cleared`() {
        val backend = FakeBackend(mapOf(entry to """{"apiKeys":{"transitcard":"k"},"jiraToken":"j"}"""))
        val repository = repository(backend)
        repository.load()
        backend.sets.clear()

        assertTrue(repository.update(Secrets()))
        assertEquals(listOf<Pair<String, String?>>(entry to null), backend.sets)
        assertFalse(backend.values.containsKey(entry))
    }
}
