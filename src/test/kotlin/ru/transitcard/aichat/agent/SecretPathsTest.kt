package ru.transitcard.aichat.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretPathsTest {
    @Test
    fun `detects secret files and directories`() {
        listOf(
            ".env",
            ".env.local",
            "config/.env.prod",
            "certs/server.pem",
            "deploy/prod.key",
            "keys/store.p12",
            "id_rsa",
            "ssh/id_ed25519.pub",
            "credentials",
            "config/secrets.json",
            ".ssh/config",
            "sub/.aws/credentials",
            ".gnupg/private-keys-v1.d/key",
        ).forEach { assertTrue(it, SecretPaths.isSecretPath(it)) }
    }

    @Test
    fun `does not treat regular source files as secrets`() {
        listOf(
            "README.md",
            ".envrc",
            "src/credentialsService.kt",
            "src/SecretsManager.kt",
            "src/kube/deploy.ts",
            "webview/src/utils/context.ts",
        ).forEach { assertFalse(it, SecretPaths.isSecretPath(it)) }
    }

    @Test
    fun `referencesHomeSecret matches only home secret segments`() {
        assertTrue(SecretPaths.referencesHomeSecret("~/.netrc"))
        assertTrue(SecretPaths.referencesHomeSecret("/Users/me/.kube/config"))
        assertTrue(SecretPaths.referencesHomeSecret("~/Library/Keychains/login.keychain-db"))
        assertTrue(SecretPaths.referencesHomeSecret("/home/me/.git-credentials"))
        assertFalse(SecretPaths.referencesHomeSecret("src/kube/config.ts"))
        assertFalse(SecretPaths.referencesHomeSecret("src/netrc.ts"))
    }

    @Test
    fun `shell command referencing secret path is detected`() {
        assertEquals(".env", SecretPaths.secretPathReferencedByShellCommand("cat .env"))
        assertNotNull(SecretPaths.secretPathReferencedByShellCommand("cat ./config/.env.prod"))
        assertNotNull(SecretPaths.secretPathReferencedByShellCommand("export KEY=\$(cat ~/.ssh/id_rsa)"))
        assertNotNull(SecretPaths.secretPathReferencedByShellCommand("rm -f /Users/me/.aws/credentials"))
        assertNull(SecretPaths.secretPathReferencedByShellCommand("git status --short"))
        assertNull(SecretPaths.secretPathReferencedByShellCommand("npm test"))
    }

    @Test
    fun `blockedReason catches secret path and command`() {
        val readEnv = buildJsonObject { put("pathInProject", ".env") }
        assertNotNull(SecretPaths.blockedReason("read_file", readEnv))

        val readSafe = buildJsonObject { put("pathInProject", "src/main.kt") }
        assertNull(SecretPaths.blockedReason("read_file", readSafe))

        val shell = buildJsonObject { put("command", "cat .env") }
        assertNotNull(SecretPaths.blockedReason("execute_terminal_command", shell))

        val safeShell = buildJsonObject { put("command", "git diff") }
        assertNull(SecretPaths.blockedReason("execute_terminal_command", safeShell))
    }
}
