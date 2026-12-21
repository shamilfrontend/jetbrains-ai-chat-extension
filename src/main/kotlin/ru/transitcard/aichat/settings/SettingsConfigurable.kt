package ru.transitcard.aichat.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import com.intellij.util.ui.UIUtil
import ru.transitcard.aichat.PluginPaths
import ru.transitcard.aichat.agent.MemoryRepository
import ru.transitcard.aichat.agent.MemoryStore
import ru.transitcard.aichat.mcp.PermissionPolicy
import ru.transitcard.aichat.mcp.PermissionPreset
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

class SettingsConfigurable : Configurable {

    private val providerPanel = ProviderSettingsPanel()

    private val mcpServerUrlField = JBTextField(34)
    private val mcpConfigPathField = JBTextField(34)
    private val maxRunTokensField = JBTextField(10)
    private val maxOutputTokensField = JBTextField(10)
    private val contextWindowTokensField = JBTextField(10)
    private val chatFontSizeField = JBTextField(6)
    private val chatScrollSpeedField = JBTextField(6)
    private val personalRulesArea = JBTextArea(6, 60).apply {
        lineWrap = true
        wrapStyleWord = true
        toolTipText = "Личные правила для модели: стиль кода, язык ответа, запреты. Подмешиваются в GUIDELINES. " +
            "По умолчанию подставлены правила подтверждения изменений в Jira/Confluence и запрета отправки; их можно править или очистить."
    }
    private val personalRulesScroll = JBScrollPane(personalRulesArea).apply {
        preferredSize = Dimension(420, 120)
    }
    private val allowOutsideWorkspaceCheck = JBCheckBox("Разрешать агенту пути вне проекта (не рекомендуется)").apply {
        toolTipText = "По умолчанию агенту запрещено читать и менять файлы вне корня открытого проекта"
    }
    private val verifyUntilGreenCheck = JBCheckBox("Довести до зелёного (verify-until-green)").apply {
        toolTipText = "В Agent после проверки агент чинит ошибки, не больше лимита правок; разово доступно /verify"
    }
    private val verifyMaxFixRoundsField = JBTextField(6).apply {
        toolTipText = "Лимит правок после проверки для verify-until-green"
    }
    private val loadProjectMcpCheck = JBCheckBox("Читать проектные .vscode/mcp.json и .cursor/mcp.json").apply {
        toolTipText = "Доверять MCP-серверам из репозитория. По умолчанию выключено"
    }
    private val memoryArea = JBTextArea(6, 60).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        toolTipText = "Факты, записанные агентом через save_memory. Редактируются только агентом, здесь можно посмотреть и очистить."
    }
    private val memoryScroll = JBScrollPane(memoryArea).apply {
        preferredSize = Dimension(420, 110)
    }
    private val jiraTokenField = JPasswordField(34)
    private val confluenceTokenField = JPasswordField(34)

    private val permissionPresetCombo =
        ComboBox<PermissionPreset>(DefaultComboBoxModel(PermissionPreset.entries.toTypedArray())).apply {
            isEditable = false
            renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): java.awt.Component {
                    val preset = value as? PermissionPreset
                    return super.getListCellRendererComponent(list, preset?.label ?: "", index, isSelected, cellHasFocus)
                }
            }
            toolTipText = "Safe - все изменяющие действия спрашивают подтверждение; " +
                "Auto - правки файлов и рефакторинги без подтверждения; " +
                "Brave - все инструменты без подтверждения"
        }
    private val permissionRulesArea = JBTextArea(7, 60).apply {
        toolTipText = "По одному правилу на строку: allow|ask|deny tool|command шаблон. " +
            "Последнее подходящее правило выигрывает."
    }
    private val permissionRulesScroll = JBScrollPane(permissionRulesArea).apply {
        preferredSize = Dimension(420, 140)
    }
    private val permissionErrorLabel = JLabel(" ").apply {
        foreground = UIManager.getColor("Actions.Red") ?: Color.RED
    }
    private var updatingPermissionUi = false

    private val refreshMcpButton = JButton("Переподключить MCP").apply {
        toolTipText = "Заново подключить встроенный и внешние MCP-серверы в открытом чате"
    }

    private var initialJiraToken: String = ""
    private var initialConfluenceToken: String = ""
    private var secretsLoaded: Boolean = false
    private var secretsLoadGeneration: Int = 0
    private var panel: JComponent? = null

    override fun getDisplayName(): String = "AI Chat"

    override fun createComponent(): JComponent {
        jiraTokenField.addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent?) {
                // изменения применяются по кнопке Apply / OK
            }
        })

        refreshMcpButton.addActionListener {
            ApplicationManager.getApplication().messageBus
                .syncPublisher(TransitCardSettingsListener.TOPIC)
                .mcpRefreshRequested()
        }

        val permissionHint = JLabel(
            "<html>Формат: <b>allow|ask|deny tool|command шаблон</b>. Побеждает последнее подходящее правило. " +
                "Без правил read-only разрешены, изменяющие спрашивают подтверждение.<br>" +
                "Примеры: <code>allow tool *:jira_get_*</code>, <code>deny command rm -rf*</code>, " +
                "<code>ask tool ide:apply_patch</code></html>",
        ).apply {
            foreground = UIUtil.getContextHelpForeground()
        }
        permissionPresetCombo.addActionListener {
            if (updatingPermissionUi) return@addActionListener
            val preset = permissionPresetCombo.selectedItem as? PermissionPreset ?: return@addActionListener
            if (preset == PermissionPreset.CUSTOM) return@addActionListener
            updatingPermissionUi = true
            permissionRulesArea.text = PermissionPolicy.encode(PermissionPolicy.presetRules(preset))
            updatingPermissionUi = false
            onPermissionRulesChanged()
        }
        permissionRulesArea.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = onPermissionRulesChanged()
            override fun removeUpdate(e: DocumentEvent?) = onPermissionRulesChanged()
            override fun changedUpdate(e: DocumentEvent?) = onPermissionRulesChanged()
        })

        val memoryButtonsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            add(
                JButton("Очистить память пользователя").apply {
                    addActionListener {
                        val parent = panel ?: return@addActionListener
                        if (Messages.showYesNoDialog(
                                parent,
                                "Удалить все факты о пользователе (scope: user)?",
                                "Память агента",
                                Messages.getQuestionIcon(),
                            ) == Messages.YES
                        ) {
                            MemoryRepository(currentProjectBasePath()).clearUser()
                            refreshMemoryArea()
                        }
                    }
                },
            )
            add(
                JButton("Очистить память проекта").apply {
                    addActionListener {
                        val parent = panel ?: return@addActionListener
                        if (Messages.showYesNoDialog(
                                parent,
                                "Удалить все факты об этом репозитории (scope: workspace)?",
                                "Память агента",
                                Messages.getQuestionIcon(),
                            ) == Messages.YES
                        ) {
                            MemoryRepository(currentProjectBasePath()).clearWorkspace()
                            refreshMemoryArea()
                        }
                    }
                },
            )
        }

        val providerComponent = providerPanel.createComponent()
        val built = panel {
                row { cell(JLabel("<html><b>Провайдеры</b></html>")) }
                row { cell(providerComponent).align(Align.FILL) }
                row("MCP Server URL (override, опционально):") { cell(mcpServerUrlField) }
                row("Файл внешних MCP (относительно проекта):") { cell(mcpConfigPathField) }
                row { cell(loadProjectMcpCheck) }
                row("Jira Personal Token:") { cell(jiraTokenField) }
                row("Confluence Personal Token:") { cell(confluenceTokenField) }
                row("Лимит токенов прогона (0 - без лимита):") { cell(maxRunTokensField) }
                row("Максимум токенов ответа:") { cell(maxOutputTokensField) }
                row("Контекстное окно по умолчанию (токенов):") { cell(contextWindowTokensField) }
                row("Размер текста в чате (px):") { cell(chatFontSizeField) }
                row("Скорость прокрутки ленты чата (%):") { cell(chatScrollSpeedField) }
                row { cell(JLabel("<html><b>Правила и безопасность</b></html>")) }
                row("Личные правила (GUIDELINES):") { cell(personalRulesScroll) }
                row { cell(allowOutsideWorkspaceCheck) }
                row { cell(verifyUntilGreenCheck) }
                row("Лимит правок verify-until-green:") { cell(verifyMaxFixRoundsField) }
                row("Память агента (только чтение):") { cell(memoryScroll) }
                row { cell(memoryButtonsPanel) }
                row { cell(JLabel("<html><b>Правила прав (allow / ask / deny)</b></html>")) }
                row { cell(permissionHint) }
                row("Пресет:") { cell(permissionPresetCombo) }
                row("Правила:") { cell(permissionRulesScroll) }
                row { cell(permissionErrorLabel) }
                row { cell(refreshMcpButton) }
        }

        panel = built
        reset()
        return built
    }

    override fun isModified(): Boolean {
        val state = SettingsState.getInstance().state
        if (providerPanel.isModified()) return true
        return mcpServerUrlField.text.trim() != state.mcpServerUrl ||
            mcpConfigPathField.text.trim() != state.projectMcpConfigPath ||
            maxRunTokensField.text.trim().toIntOrNull() != state.maxRunTokens ||
            maxOutputTokensField.text.trim().toIntOrNull() != state.maxOutputTokens ||
            contextWindowTokensField.text.trim().toIntOrNull() != state.contextWindowTokens ||
            chatFontSizeField.text.trim().toIntOrNull() != state.chatFontSize ||
            chatScrollSpeedField.text.trim().toIntOrNull() != state.chatScrollSpeed ||
            personalRulesArea.text.trim() != state.personalRules.trim() ||
            allowOutsideWorkspaceCheck.isSelected != state.allowAgentPathsOutsideWorkspace ||
            verifyUntilGreenCheck.isSelected != state.verifyUntilGreen ||
            verifyMaxFixRoundsField.text.trim().toIntOrNull() != state.verifyMaxFixRounds ||
            loadProjectMcpCheck.isSelected != state.loadProjectMcpConfigs ||
            permissionRulesArea.text.trim() != SettingsState.getInstance().permissionRulesForDisplay().trim() ||
            String(jiraTokenField.password) != initialJiraToken ||
            String(confluenceTokenField.password) != initialConfluenceToken
    }

    override fun apply() {
        val state = SettingsState.getInstance().state
        val rulesText = permissionRulesArea.text
        val rulesErrors = PermissionPolicy.validate(rulesText)
        if (rulesErrors.isNotEmpty()) {
            throw ConfigurationException("Ошибки в правилах прав:\n" + rulesErrors.joinToString("\n"))
        }
        providerPanel.apply()?.let { throw it }
        state.mcpServerUrl = mcpServerUrlField.text.trim()
        state.projectMcpConfigPath = mcpConfigPathField.text.trim().ifBlank { PluginPaths.PROJECT_MCP_CONFIG }
        state.maxRunTokens = maxRunTokensField.text.trim().toIntOrNull()?.coerceIn(0, 100_000_000) ?: 0
        state.maxOutputTokens = maxOutputTokensField.text.trim().toIntOrNull()?.coerceIn(256, 131_072) ?: 8192
        state.contextWindowTokens = contextWindowTokensField.text.trim().toIntOrNull()?.coerceIn(1_000, 2_000_000) ?: 128_000
        state.chatFontSize = chatFontSizeField.text.trim().toIntOrNull()?.coerceIn(10, 20) ?: 13
        state.chatScrollSpeed = chatScrollSpeedField.text.trim().toIntOrNull()?.coerceIn(10, 150) ?: 40
        state.personalRules = personalRulesArea.text.trim()
        state.allowAgentPathsOutsideWorkspace = allowOutsideWorkspaceCheck.isSelected
        state.verifyUntilGreen = verifyUntilGreenCheck.isSelected
        state.verifyMaxFixRounds = verifyMaxFixRoundsField.text.trim().toIntOrNull()?.coerceIn(1, 20) ?: 5
        state.loadProjectMcpConfigs = loadProjectMcpCheck.isSelected
        state.permissionRules = PermissionPolicy.encode(PermissionPolicy.parse(rulesText))
        SettingsState.getInstance().clearLegacyAutoApprove()
        if (secretsLoaded) {
            val newJiraToken = String(jiraTokenField.password).trim()
            val newConfluenceToken = String(confluenceTokenField.password).trim()
            if (newJiraToken != initialJiraToken || newConfluenceToken != initialConfluenceToken) {
                SecretStore.update(
                    SecretStore.load().copy(
                        jiraToken = newJiraToken,
                        confluenceToken = newConfluenceToken,
                    ),
                )
                initialJiraToken = newJiraToken
                initialConfluenceToken = newConfluenceToken
            }
        }

        ApplicationManager.getApplication().messageBus
            .syncPublisher(TransitCardSettingsListener.TOPIC)
            .settingsChanged()
    }

    override fun reset() {
        val state = SettingsState.getInstance().state
        providerPanel.reset()
        mcpServerUrlField.text = state.mcpServerUrl
        mcpConfigPathField.text = state.projectMcpConfigPath
        maxRunTokensField.text = state.maxRunTokens.toString()
        maxOutputTokensField.text = state.maxOutputTokens.toString()
        contextWindowTokensField.text = state.contextWindowTokens.toString()
        chatFontSizeField.text = state.chatFontSize.toString()
        chatScrollSpeedField.text = state.chatScrollSpeed.toString()
        personalRulesArea.text = state.personalRules
        allowOutsideWorkspaceCheck.isSelected = state.allowAgentPathsOutsideWorkspace
        verifyUntilGreenCheck.isSelected = state.verifyUntilGreen
        verifyMaxFixRoundsField.text = state.verifyMaxFixRounds.toString()
        loadProjectMcpCheck.isSelected = state.loadProjectMcpConfigs
        refreshMemoryArea()
        val rulesText = SettingsState.getInstance().permissionRulesForDisplay()
        updatingPermissionUi = true
        permissionRulesArea.text = rulesText
        permissionPresetCombo.selectedItem = PermissionPolicy.resolvePreset(rulesText)
        updatingPermissionUi = false
        onPermissionRulesChanged()
        val cachedSecrets = SecretStore.cachedOrNull()
        if (cachedSecrets != null) {
            secretsLoadGeneration++
            applySecrets(cachedSecrets)
        } else {
            loadSecretsAsync()
        }
    }

    private fun onPermissionRulesChanged() {
        if (updatingPermissionUi) return
        val errors = PermissionPolicy.validate(permissionRulesArea.text)
        permissionErrorLabel.text = errors.firstOrNull()?.let { "Ошибка: $it" } ?: " "
        val resolved = PermissionPolicy.resolvePreset(permissionRulesArea.text)
        if (permissionPresetCombo.selectedItem != resolved) {
            updatingPermissionUi = true
            permissionPresetCombo.selectedItem = resolved
            updatingPermissionUi = false
        }
    }

    private fun loadSecretsAsync() {
        val generation = ++secretsLoadGeneration
        secretsLoaded = false
        initialJiraToken = ""
        initialConfluenceToken = ""
        jiraTokenField.text = ""
        confluenceTokenField.text = ""
        jiraTokenField.isEnabled = false
        confluenceTokenField.isEnabled = false
        ApplicationManager.getApplication().executeOnPooledThread {
            val secrets = runCatching { SecretStore.load() }.getOrElse { Secrets() }
            ApplicationManager.getApplication().invokeLater {
                if (generation != secretsLoadGeneration || panel == null) return@invokeLater
                applySecrets(secrets)
            }
        }
    }

    private fun applySecrets(secrets: Secrets) {
        initialJiraToken = secrets.jiraToken
        jiraTokenField.text = secrets.jiraToken
        initialConfluenceToken = secrets.confluenceToken
        confluenceTokenField.text = secrets.confluenceToken
        secretsLoaded = true
        jiraTokenField.isEnabled = true
        confluenceTokenField.isEnabled = true
    }

    override fun disposeUIResources() {
        secretsLoadGeneration++
        providerPanel.dispose()
        panel = null
    }

    /**
     * Проект для операций с памятью. Настройки общие для IDE, поэтому берём последний
     * открытый проект (не disposed и с корнем), а не просто первый - он может быть пустым окном.
     */
    private fun currentProjectBasePath(): String? =
        ProjectManager.getInstance().openProjects
            .lastOrNull { !it.isDisposed && !it.basePath.isNullOrBlank() }
            ?.basePath

    private fun refreshMemoryArea() {
        val repository = MemoryRepository(currentProjectBasePath())
        val user = MemoryStore.all(repository.loadUser())
        val workspace = MemoryStore.all(repository.loadWorkspace())
        memoryArea.text = buildString {
            appendLine("Пользователь (scope: user):")
            if (user.isEmpty()) appendLine("  (пусто)") else user.forEach { appendLine("  ${MemoryStore.formatItem(it)}") }
            appendLine()
            appendLine("Этот репозиторий (scope: workspace):")
            if (workspace.isEmpty()) appendLine("  (пусто)") else workspace.forEach { appendLine("  ${MemoryStore.formatItem(it)}") }
        }.trim()
        memoryArea.caretPosition = 0
    }
}
