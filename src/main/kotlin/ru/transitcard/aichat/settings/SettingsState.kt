package ru.transitcard.aichat.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import ru.transitcard.aichat.PluginPaths
import ru.transitcard.aichat.llm.ProviderRegistry
import ru.transitcard.aichat.mcp.PermissionPolicy
import ru.transitcard.aichat.mcp.ToolPermissionCategory

@State(name = "AiChatSettings", storages = [Storage("ai-chat.xml")])
class SettingsState : PersistentStateComponent<SettingsState.State> {

    data class State(
        /** Активный провайдер (id из ProviderRegistry). */
        var activeProvider: String = ProviderRegistry.DEFAULT_PROVIDER_ID,
        /** JSON с конфигами провайдеров (ProviderConfigStore). */
        var providerConfigs: String = "",
        var mcpServerUrl: String = "",
        var projectMcpConfigPath: String = PluginPaths.PROJECT_MCP_CONFIG,
        var maxRunTokens: Int = 0,
        var maxOutputTokens: Int = 8192,
        var contextWindowTokens: Int = 128_000,
        var modelContextWindows: String = "",
        var modelReasoningEfforts: String = "",
        var disabledModels: String = "",
        var modelOverrides: String = "",
        var chatFontSize: Int = 13,
        var chatScrollSpeed: Int = 40,
        var allowAgentPathsOutsideWorkspace: Boolean = false,
        var personalRules: String = DefaultPersonalRules.DEFAULT_PERSONAL_RULES,
        /** Дефолтные личные правила уже подставлены в эту установку (однократно). */
        var defaultPersonalRulesSeeded: Boolean = false,
        var verifyUntilGreen: Boolean = false,
        var verifyMaxFixRounds: Int = 5,
        var loadProjectMcpConfigs: Boolean = false,
        var autoApproveEditFiles: Boolean = false,
        var autoApproveDeleteFiles: Boolean = false,
        var autoApproveTerminalCommands: Boolean = false,
        var autoApproveRunConfigurations: Boolean = false,
        var autoApproveRefactorings: Boolean = false,
        var autoApproveGitWrite: Boolean = false,
        var autoApproveExecuteTool: Boolean = false,
        var autoApproveExternalMcp: Boolean = false,
        var autoApproveOtherIdeTools: Boolean = false,
        /** Правила прав allow/ask/deny, по одному на строку. Заменяют булевы категории автоодобрения. */
        var permissionRules: String = "",
    ) {
        fun autoApproveCategories(): Set<ToolPermissionCategory> =
            ToolPermissionCategory.entries.filterTo(LinkedHashSet()) { isAutoApproved(it) }

        fun isAutoApproved(category: ToolPermissionCategory): Boolean = when (category) {
            ToolPermissionCategory.EDIT_FILES -> autoApproveEditFiles
            ToolPermissionCategory.DELETE_FILES -> autoApproveDeleteFiles
            ToolPermissionCategory.TERMINAL_COMMANDS -> autoApproveTerminalCommands
            ToolPermissionCategory.RUN_CONFIGURATIONS -> autoApproveRunConfigurations
            ToolPermissionCategory.REFACTORINGS -> autoApproveRefactorings
            ToolPermissionCategory.GIT_WRITE -> autoApproveGitWrite
            ToolPermissionCategory.EXECUTE_TOOL -> autoApproveExecuteTool
            ToolPermissionCategory.EXTERNAL_MCP -> autoApproveExternalMcp
            ToolPermissionCategory.OTHER_IDE_TOOLS -> autoApproveOtherIdeTools
        }

        fun setAutoApprove(category: ToolPermissionCategory, enabled: Boolean) {
            when (category) {
                ToolPermissionCategory.EDIT_FILES -> autoApproveEditFiles = enabled
                ToolPermissionCategory.DELETE_FILES -> autoApproveDeleteFiles = enabled
                ToolPermissionCategory.TERMINAL_COMMANDS -> autoApproveTerminalCommands = enabled
                ToolPermissionCategory.RUN_CONFIGURATIONS -> autoApproveRunConfigurations = enabled
                ToolPermissionCategory.REFACTORINGS -> autoApproveRefactorings = enabled
                ToolPermissionCategory.GIT_WRITE -> autoApproveGitWrite = enabled
                ToolPermissionCategory.EXECUTE_TOOL -> autoApproveExecuteTool = enabled
                ToolPermissionCategory.EXTERNAL_MCP -> autoApproveExternalMcp = enabled
                ToolPermissionCategory.OTHER_IDE_TOOLS -> autoApproveOtherIdeTools = enabled
            }
        }
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
        seedDefaultPersonalRules()
        migrateLegacyAutoApprove()
        normalizeActiveProvider()
    }

    private fun normalizeActiveProvider() {
        if (!ProviderRegistry.isKnown(state.activeProvider)) {
            state.activeProvider = ProviderRegistry.DEFAULT_PROVIDER_ID
        }
    }

    /** Один раз заполняет пустое поле личных правил дефолтом; дальнейшая очистка пользователем сохраняется. */
    private fun seedDefaultPersonalRules() {
        if (state.defaultPersonalRulesSeeded) return
        if (state.personalRules.isBlank()) {
            state.personalRules = DefaultPersonalRules.DEFAULT_PERSONAL_RULES
        }
        state.defaultPersonalRulesSeeded = true
    }

    /**
     * Правила для показа в настройках: если новые правила пусты, а старые категории
     * были отмечены, возвращает мигрированные правила (их же применит apply).
     */
    fun permissionRulesForDisplay(): String {
        val raw = state.permissionRules
        if (raw.isNotBlank()) return raw
        val enabled = state.autoApproveCategories()
        if (enabled.isEmpty()) return ""
        return PermissionPolicy.encode(PermissionPolicy.migrateAutoApprove(enabled))
    }

    /** Очищает старые булевы категории после переноса в правила. */
    fun clearLegacyAutoApprove() {
        ToolPermissionCategory.entries.forEach { state.setAutoApprove(it, false) }
    }

    private fun migrateLegacyAutoApprove() {
        if (state.permissionRules.isNotBlank()) return
        val enabled = state.autoApproveCategories()
        if (enabled.isEmpty()) return
        state.permissionRules = PermissionPolicy.encode(PermissionPolicy.migrateAutoApprove(enabled))
        clearLegacyAutoApprove()
    }

    companion object {
        fun getInstance(): SettingsState = ApplicationManager.getApplication().getService(SettingsState::class.java)
    }
}
