package ru.transitcard.ai.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import ru.transitcard.ai.llm.ProviderRegistry
import ru.transitcard.ai.mcp.PermissionPolicy
import ru.transitcard.ai.mcp.ToolPermissionCategory

@State(name = "TransitCardAISettings", storages = [Storage("transitcard-ai.xml")])
class SettingsState : PersistentStateComponent<SettingsState.State> {

    data class State(
        /** Активный провайдер (id из ProviderRegistry). */
        var activeProvider: String = ProviderRegistry.DEFAULT_PROVIDER_ID,
        /** JSON с конфигами провайдеров (ProviderConfigStore). */
        var providerConfigs: String = "",
        var multiProviderMigrated: Boolean = false,
        /** Старые поля одиночного шлюза TransitCard; используются только для миграции. */
        var baseUrl: String = DEFAULT_BASE_URL,
        var defaultModel: String = "",
        var caCertificatePath: String = "",
        var mcpServerUrl: String = "",
        var projectMcpConfigPath: String = ".transitcard/mcp.json",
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
        migrateLegacyProviders()
    }

    /**
     * Однократно переносит старые настройки одиночного шлюза TransitCard в конфиг
     * провайдера `transitcard` и переводит ключи моделей в формат `provider/model`.
     */
    private fun migrateLegacyProviders() {
        if (state.multiProviderMigrated) {
            normalizeActiveProvider()
            return
        }
        state.multiProviderMigrated = true
        val legacyId = ProviderRegistry.TRANSITCARD_ID
        val configs = ProviderConfigStore.parse(state.providerConfigs).toMutableMap()
        val legacyDefaultModel = state.defaultModel.trim()
        val legacyCa = state.caCertificatePath.trim()
        val legacyUrl = state.baseUrl.trim()
        val hasModelKeys = state.disabledModels.isNotBlank() ||
            state.modelOverrides.isNotBlank() ||
            state.modelContextWindows.isNotBlank() ||
            state.modelReasoningEfforts.isNotBlank()
        val hasLegacy = legacyDefaultModel.isNotEmpty() ||
            legacyCa.isNotEmpty() ||
            (legacyUrl.isNotEmpty() && legacyUrl != DEFAULT_BASE_URL) ||
            hasModelKeys
        if ((hasLegacy || hasModelKeys) && legacyId !in configs) {
            configs[legacyId] = ProviderConfig(
                endpoint = legacyUrl.ifBlank { ProviderRegistry.DEFAULT_TRANSITCARD_ENDPOINT },
                caCertificate = legacyCa,
                defaultModel = legacyDefaultModel,
            )
        } else if (legacyId in configs) {
            val existing = configs.getValue(legacyId)
            if (existing.defaultModel.isBlank() && legacyDefaultModel.isNotBlank()) {
                configs[legacyId] = existing.copy(defaultModel = legacyDefaultModel)
            }
        }
        state.providerConfigs = ProviderConfigStore.encode(configs)
        if (hasLegacy || hasModelKeys) {
            migrateModelKeys(legacyId)
            if (state.activeProvider.isBlank() || state.activeProvider == ProviderRegistry.DEFAULT_PROVIDER_ID) {
                state.activeProvider = legacyId
            }
        }
        normalizeActiveProvider()
    }

    private fun migrateModelKeys(legacyProviderId: String) {
        val disabled = ModelDisabledModels.parse(state.disabledModels)
        if (disabled.isNotEmpty()) {
            val migrated = disabled.mapTo(LinkedHashSet()) { ModelKeys.migrateKey(it, legacyProviderId) }
            state.disabledModels = ModelDisabledModels.encode(migrated)
        }
        val windows = ModelContextWindows.parse(state.modelContextWindows)
        if (windows.isNotEmpty()) {
            val migrated = windows.entries.associate { (model, tokens) ->
                ModelKeys.migrateKey(model, legacyProviderId) to tokens
            }
            state.modelContextWindows = ModelContextWindows.encode(migrated)
        }
        val efforts = parseRawEfforts(state.modelReasoningEfforts)
        if (efforts.isNotEmpty()) {
            state.modelReasoningEfforts = efforts.entries.joinToString("\n") { (model, effort) ->
                "${ModelKeys.migrateKey(model, legacyProviderId)}=$effort"
            }
        }
        val overrides = ModelOverrides.parse(state.modelOverrides)
        if (overrides.isNotEmpty()) {
            val migrated = overrides.entries.associate { (model, override) ->
                ModelKeys.migrateKey(model, legacyProviderId) to override
            }
            state.modelOverrides = ModelOverrides.encode(migrated)
        }
    }

    private fun parseRawEfforts(raw: String): Map<String, String> =
        raw.lineSequence().mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            val separator = trimmed.lastIndexOf('=')
            if (separator <= 0 || separator == trimmed.lastIndex) return@mapNotNull null
            val model = trimmed.substring(0, separator).trim()
            val effort = trimmed.substring(separator + 1).trim()
            if (model.isEmpty() || effort.isEmpty()) null else model to effort
        }.toMap()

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
        const val DEFAULT_BASE_URL = "https://llm.transitcard.ru"

        fun getInstance(): SettingsState = ApplicationManager.getApplication().getService(SettingsState::class.java)
    }
}
