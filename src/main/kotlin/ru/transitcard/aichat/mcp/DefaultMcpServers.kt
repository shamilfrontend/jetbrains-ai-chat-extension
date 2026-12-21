package ru.transitcard.aichat.mcp

import java.io.File

object DefaultMcpServers {
    const val ATLASSIAN_SERVER_ID = "mcp-atlassian"
    const val MISSING_TOKENS_MESSAGE =
        "Укажите токены Jira/Confluence в Settings | Tools | AI Chat"

    private val UVX_CANDIDATES = listOf(
        "uvx",
        "/opt/homebrew/bin/uvx",
        "/usr/local/bin/uvx",
    )

    fun atlassian(
        jiraToken: String,
        confluenceToken: String,
        uvxCandidates: List<String> = UVX_CANDIDATES,
    ): ExternalServerConfig? {
        val jira = jiraToken.trim()
        val confluence = confluenceToken.trim()
        if (jira.isEmpty() && confluence.isEmpty()) return null

        val env = linkedMapOf(
            "JIRA_URL" to "https://jira.transitcard.ru",
            "JIRA_SSL_VERIFY" to "false",
            "CONFLUENCE_URL" to "https://wiki.transitcard.ru",
            "CONFLUENCE_SSL_VERIFY" to "false",
        )
        if (jira.isNotEmpty()) env["JIRA_PERSONAL_TOKEN"] = jira
        if (confluence.isNotEmpty()) env["CONFLUENCE_PERSONAL_TOKEN"] = confluence

        return ExternalServerConfig(
            name = ATLASSIAN_SERVER_ID,
            command = resolveUvx(uvxCandidates),
            args = listOf("mcp-atlassian"),
            env = env,
        )
    }

    fun resolveUvx(candidates: List<String> = UVX_CANDIDATES): String {
        for (candidate in candidates) {
            if (candidate == "uvx") {
                val fromPath = findOnPath("uvx")
                if (fromPath != null) return fromPath
                continue
            }
            if (File(candidate).canExecute()) return candidate
        }
        return candidates.firstOrNull { it != "uvx" } ?: "uvx"
    }

    fun findOnPath(executable: String): String? {
        val path = System.getenv("PATH") ?: return null
        return path.split(File.pathSeparator)
            .asSequence()
            .map { File(it, executable) }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.absolutePath
    }
}
