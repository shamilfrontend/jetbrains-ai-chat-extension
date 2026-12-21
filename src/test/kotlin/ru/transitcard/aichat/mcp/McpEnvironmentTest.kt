package ru.transitcard.aichat.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpEnvironmentTest {
    @Test
    fun `buildEnv keeps allowlisted os variables and proxy tls uv variables`() {
        val process = mapOf(
            "PATH" to "/usr/bin",
            "HOME" to "/Users/me",
            "HTTPS_PROXY" to "http://proxy:8080",
            "SSL_CERT_FILE" to "/etc/ssl/corp.pem",
            "UV_CACHE_DIR" to "/tmp/uv",
            "OPENAI_API_KEY" to "sk-secret",
            "AWS_SECRET_ACCESS_KEY" to "aws-secret",
            "GITHUB_TOKEN" to "ghp_secret",
        )
        val env = McpEnvironment.buildEnv(process, emptyMap())

        assertEquals("/usr/bin", env["PATH"])
        assertEquals("/Users/me", env["HOME"])
        assertEquals("http://proxy:8080", env["HTTPS_PROXY"])
        assertEquals("/etc/ssl/corp.pem", env["SSL_CERT_FILE"])
        assertEquals("/tmp/uv", env["UV_CACHE_DIR"])
        assertFalse(env.containsKey("OPENAI_API_KEY"))
        assertFalse(env.containsKey("AWS_SECRET_ACCESS_KEY"))
        assertFalse(env.containsKey("GITHUB_TOKEN"))
    }

    @Test
    fun `server env overrides os env and adds atlassian tokens`() {
        val env = McpEnvironment.buildEnv(
            mapOf("PATH" to "/usr/bin", "HOME" to "/Users/me"),
            mapOf(
                "PATH" to "/opt/homebrew/bin:/usr/bin",
                "JIRA_URL" to "https://jira.transitcard.ru",
                "JIRA_PERSONAL_TOKEN" to "token",
                "JIRA_SSL_VERIFY" to "false",
            ),
        )
        assertEquals("/opt/homebrew/bin:/usr/bin", env["PATH"])
        assertEquals("https://jira.transitcard.ru", env["JIRA_URL"])
        assertEquals("token", env["JIRA_PERSONAL_TOKEN"])
        assertEquals("false", env["JIRA_SSL_VERIFY"])
    }

    @Test
    fun `allowlist includes corporate network and cache variables`() {
        assertTrue("HTTP_PROXY" in McpEnvironment.allowlist)
        assertTrue("NO_PROXY" in McpEnvironment.allowlist)
        assertTrue("REQUESTS_CA_BUNDLE" in McpEnvironment.allowlist)
        assertTrue("NODE_EXTRA_CA_CERTS" in McpEnvironment.allowlist)
        assertTrue("UV_CACHE_DIR" in McpEnvironment.allowlist)
        assertTrue("XDG_CONFIG_HOME" in McpEnvironment.allowlist)
    }
}
