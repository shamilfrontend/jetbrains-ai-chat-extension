package ru.transitcard.aichat.agent

data class McpSettingsSnapshot(
    val mcpServerUrl: String,
    val projectMcpConfigPath: String,
    val jiraToken: String,
    val confluenceToken: String,
    val loadProjectMcpConfigs: Boolean = false,
)
