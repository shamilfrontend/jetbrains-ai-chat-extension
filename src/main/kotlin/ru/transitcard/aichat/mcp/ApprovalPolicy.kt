package ru.transitcard.aichat.mcp

object ApprovalPolicy {
    private val readOnlyIdeTools = setOf(
        "list_directory_tree",
        "get_all_open_file_paths",
        "open_file_in_editor",
        "search_text",
        "search_regex",
        "search_symbol",
        "search_file",
        "read_file",
        "get_symbol_info",
        "get_run_configurations",
        "get_file_problems",
        "lint_files",
        "analyze_calls",
        "get_project_modules",
        "get_project_dependencies",
        "build_project",
        "simulate_progress",
        "get_repositories",
        "git_status",
    )

    private val externalMutatingTokens = setOf(
        "create", "update", "delete", "remove", "set", "add", "write", "edit", "modify",
        "upload", "send", "post", "push", "merge", "move", "rename", "apply", "execute",
        "run", "open", "save", "copy", "duplicate", "share", "publish", "commit",
        "trigger", "start", "stop", "cancel", "install", "uninstall", "switch", "use",
        "build", "submit", "reply", "assign", "transition", "link", "unlink", "patch",
    )

    private val externalReadingTokens = setOf(
        "get", "read", "list", "search", "find", "query", "fetch", "resolve", "download",
        "describe", "inspect", "view", "show", "lookup", "export",
    )

    /**
     * Слова, которые в названиях читающих инструментов часто являются существительными
     * (`get_link_types`, `get_issue_transitions`), поэтому они не должны однозначно
     * превращать инструмент в изменяющий.
     */
    private val ambiguousMutatingTokens = setOf("link", "transition", "open", "set", "use", "run")

    private val strongMutatingTokens = externalMutatingTokens - ambiguousMutatingTokens

    fun isReadOnly(serverId: String, name: String, annotationsReadOnly: Boolean): Boolean {
        if (serverId == "ide") {
            return name.lowercase() in readOnlyIdeTools
        }
        return annotationsReadOnly || isExternalReadOnlyByName(name)
    }

    /**
     * Эвристика read-only для внешних MCP-серверов (mcp-atlassian, Figma MCP и т.п.),
     * которые не выставляют MCP annotation readOnlyHint.
     *
     * Инструмент считается читающим только если в имени нет изменяющего токена
     * и есть читающий токен (или это whoami).
     */
    fun isExternalReadOnlyByName(name: String): Boolean {
        val tokens = externalNameTokens(name)
        if (tokens.isEmpty()) return false
        if (tokens.size == 1 && tokens[0] == "whoami") return true
        if (tokens.any { it in strongMutatingTokens }) return false
        val firstReadingIndex = tokens.indexOfFirst { it in externalReadingTokens }
        // Неоднозначные глаголы блокируют только если идут до читающего слова
        // (`create_link` — изменяет, `get_link_types` — читает).
        val prefixEnd = if (firstReadingIndex >= 0) firstReadingIndex else tokens.size
        if (tokens.take(prefixEnd).any { it in ambiguousMutatingTokens }) return false
        return firstReadingIndex >= 0
    }

    private fun externalNameTokens(name: String): List<String> =
        name.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }

    fun isReadOnly(tool: McpTool): Boolean =
        isReadOnly(tool.serverId, tool.name, tool.annotationsReadOnly)

    fun requiresApproval(tool: McpTool): Boolean = !isReadOnly(tool)

    /** Удаление не покрывается сессионным «Always allow»: спрашиваем каждый раз отдельно. */
    fun isDeleteTool(tool: McpTool): Boolean {
        val name = tool.name.lowercase()
        return isDeleteFilesTool(name) || name.startsWith("remove") || name.contains("delete")
    }

    fun requiresApproval(tool: McpTool, autoApproved: Set<ToolPermissionCategory>): Boolean =
        requiresApproval(tool) && !isAutoApproved(tool, autoApproved)

    fun isAutoApproved(tool: McpTool, autoApproved: Set<ToolPermissionCategory>): Boolean {
        val category = category(tool) ?: return false
        return category in autoApproved
    }

    fun category(tool: McpTool): ToolPermissionCategory? {
        if (isReadOnly(tool)) return null
        if (tool.serverId != "ide") return ToolPermissionCategory.EXTERNAL_MCP
        return ideCategory(tool.name.lowercase())
    }

    private fun ideCategory(name: String): ToolPermissionCategory = when {
        name == "execute_tool" -> ToolPermissionCategory.EXECUTE_TOOL
        name == "execute_terminal_command" || name.contains("terminal") -> ToolPermissionCategory.TERMINAL_COMMANDS
        name == "execute_run_configuration" || name.contains("run_configuration") -> ToolPermissionCategory.RUN_CONFIGURATIONS
        isDeleteFilesTool(name) -> ToolPermissionCategory.DELETE_FILES
        name.startsWith("git_") -> ToolPermissionCategory.GIT_WRITE
        isRefactoringTool(name) -> ToolPermissionCategory.REFACTORINGS
        isEditFilesTool(name) -> ToolPermissionCategory.EDIT_FILES
        else -> ToolPermissionCategory.OTHER_IDE_TOOLS
    }

    private fun isDeleteFilesTool(name: String): Boolean =
        name.startsWith("delete_") ||
            name.startsWith("remove_file") ||
            name.startsWith("remove_dir") ||
            name.startsWith("remove_path")

    private fun isRefactoringTool(name: String): Boolean =
        name.contains("refactor") ||
            name.contains("reformat") ||
            name == "optimize_imports"

    private fun isEditFilesTool(name: String): Boolean =
        name == "apply_patch" ||
            name == "create_new_file" ||
            name == "create_directory" ||
            name == "create_dir" ||
            name == "save_file" ||
            name.contains("replace_text") ||
            name.contains("write_file") ||
            name.contains("edit_file") ||
            name.contains("modify_file") ||
            name.contains("update_file") ||
            name.contains("insert_text") ||
            name.contains("append_to_file") ||
            name.contains("rename_file")

    fun summary(tool: McpTool): String = when {
        tool.serverId == "ide" -> "IDE MCP"
        else -> "MCP: ${tool.serverLabel}"
    }
}
