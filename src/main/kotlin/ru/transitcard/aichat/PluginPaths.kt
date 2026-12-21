package ru.transitcard.aichat

/**
 * Уникальные пути AI Chat, не пересекающиеся с TransitCard AI.
 */
object PluginPaths {
    const val SYSTEM_DIR = "ai-chat"
    const val PROJECT_DIR = ".aichat"
    const val IGNORE_FILE = ".aichatignore"
    const val GLOBAL_MCP_CONFIG = ".aichat/mcp.json"
    const val PROJECT_MCP_CONFIG = ".aichat/mcp.json"

    const val SESSIONS_DIR = "$SYSTEM_DIR/sessions"
    const val MEMORY_DIR = "$SYSTEM_DIR/memory"
    const val CHECKPOINTS_DIR = "$SYSTEM_DIR/checkpoints"
    const val PLANS_DIR = "$PROJECT_DIR/plans"
    const val RULES_DIR = "$PROJECT_DIR/rules"
    const val COMMANDS_DIR = "$PROJECT_DIR/commands"
}
