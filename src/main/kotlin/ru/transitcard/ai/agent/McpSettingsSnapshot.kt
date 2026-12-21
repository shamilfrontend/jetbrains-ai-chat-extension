package ru.transitcard.ai.agent

data class McpSettingsSnapshot(
    val mcpServerUrl: String,
    val projectMcpConfigPath: String,
    val jiraToken: String,
    val confluenceToken: String,
    val loadProjectMcpConfigs: Boolean = false,
)
