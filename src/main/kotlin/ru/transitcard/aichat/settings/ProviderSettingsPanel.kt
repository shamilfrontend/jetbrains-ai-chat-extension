package ru.transitcard.aichat.settings

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import ru.transitcard.aichat.llm.GatewayModel
import ru.transitcard.aichat.llm.ModelCapabilities
import ru.transitcard.aichat.llm.ModelReasoning
import ru.transitcard.aichat.llm.ProviderDefinition
import ru.transitcard.aichat.llm.ProviderRegistry
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JPopupMenu
import javax.swing.ScrollPaneConstants
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Секция настроек «Провайдеры»: добавление/удаление провайдеров, поля подключения,
 * проверка соединения и список моделей выбранного провайдера.
 */
class ProviderSettingsPanel {
    private val settingsState: SettingsState get() = SettingsState.getInstance()
    private val state get() = settingsState.state

    private var configsUi: LinkedHashMap<String, ProviderConfig> = LinkedHashMap()
    private var initialConfigs: Map<String, ProviderConfig> = emptyMap()
    private var apiKeysUi: LinkedHashMap<String, String> = LinkedHashMap()
    private var initialApiKeys: Map<String, String> = emptyMap()
    private var activeProviderUi: String = ProviderRegistry.DEFAULT_PROVIDER_ID
    private var initialActiveProvider: String = ProviderRegistry.DEFAULT_PROVIDER_ID
    private var selectedProviderId: String? = null

    private val disabledModelsUi = LinkedHashSet<String>()
    private var modelOverridesUi: MutableMap<String, ModelOverride> = LinkedHashMap()

    private val fetchedModels = LinkedHashMap<String, LinkedHashMap<String, Int?>>()
    private val modelCatalog = LinkedHashMap<String, Int?>()
    private val modelCheckboxes = mutableMapOf<String, JBCheckBox>()

    private var secretsLoaded = false
    private var secretsGeneration = 0
    private var modelsLoadGeneration = 0
    private var updatingProviderCombo = false
    private var updatingModelCombo = false
    private var panel: JComponent? = null
    private var detailsHost: JPanel? = null

    private val providerCombo = ComboBox<String>(DefaultComboBoxModel()).apply {
        isEditable = false
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): java.awt.Component {
                val id = value?.toString().orEmpty()
                return super.getListCellRendererComponent(
                    list,
                    if (id.isBlank()) "" else ProviderRegistry.titleOf(id),
                    index,
                    isSelected,
                    cellHasFocus,
                )
            }
        }
        toolTipText = "Выберите провайдера для настройки"
    }
    private val addProviderButton = JButton("Добавить провайдера…")
    private val removeProviderButton = JButton("Удалить")
    private val activeProviderLabel = JLabel(" ")
    private val makeActiveButton = JButton("Сделать активным")
    private val enabledCheck = JBCheckBox("Провайдер включён")

    private val endpointField = JBTextField(34)
    private val apiKeyField = JPasswordField(34)
    private val headersField = JBTextField(34).apply {
        toolTipText = "Дополнительные HTTP-заголовки в виде JSON-объекта, например {\"X-Api-Key\":\"...\"}"
    }
    private val caCertificateField = JBTextField(34).apply {
        toolTipText = "Путь к .pem файлу или вставьте содержимое PEM (-----BEGIN CERTIFICATE-----)"
    }

    private val defaultModelCombo = ComboBox<String>(DefaultComboBoxModel(arrayOf(PLACEHOLDER_NEED_KEY))).apply {
        isEditable = false
        prototypeDisplayValue = "gpt-oss-120b-high-reasoning"
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): java.awt.Component {
                val raw = value?.toString().orEmpty()
                val text = when {
                    raw.isBlank() -> PLACEHOLDER_NEED_KEY
                    isPlaceholder(raw) -> raw
                    else -> raw
                }
                val component = super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
                if (isPlaceholder(text)) {
                    foreground = UIUtil.getContextHelpForeground()
                }
                return component
            }
        }
    }
    private val refreshModelsButton = JButton("Обновить").apply {
        toolTipText = "Запросить модели у провайдера по текущим Base URL и API-ключу"
    }
    private val modelSearchField = JBTextField(30).apply {
        toolTipText = "Поиск модели по id"
    }
    private val modelListPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
    }
    private val modelListScroll = JBScrollPane(modelListPanel).apply {
        preferredSize = Dimension(420, 180)
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
    }
    private val modelHintLabel = JLabel(" ").apply {
        foreground = UIUtil.getContextHelpForeground()
    }
    private val testButton = JButton("Проверить подключение")
    private val testResultLabel = JLabel(" ")

    fun createComponent(): JComponent {
        val providerRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            add(JLabel("Провайдер:"))
            add(providerCombo)
            add(addProviderButton)
            add(removeProviderButton)
        }
        val activeRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            add(activeProviderLabel)
            add(makeActiveButton)
            add(enabledCheck)
        }
        val top = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(providerRow)
            add(activeRow)
        }
        detailsHost = JPanel(BorderLayout())
        val root = JPanel(BorderLayout(0, 8)).apply {
            isOpaque = false
            add(top, BorderLayout.NORTH)
            add(detailsHost, BorderLayout.CENTER)
        }

        providerCombo.addActionListener {
            if (updatingProviderCombo) return@addActionListener
            onProviderComboChanged()
        }
        addProviderButton.addActionListener { showAddMenu() }
        removeProviderButton.addActionListener { removeSelectedProvider() }
        makeActiveButton.addActionListener {
            val id = selectedProviderId ?: return@addActionListener
            activeProviderUi = id
            updateActiveLabel()
        }
        enabledCheck.addActionListener {
            captureSelectedFields()
        }
        defaultModelCombo.addActionListener {
            if (updatingModelCombo) return@addActionListener
            val id = selectedProviderId ?: return@addActionListener
            val current = configsUi[id] ?: return@addActionListener
            val chosen = selectedModel()
            if (!isPlaceholder(chosen)) {
                configsUi[id] = current.copy(defaultModel = chosen)
            }
        }
        testButton.addActionListener {
            captureSelectedFields()
            runConnectionTest(showDialogOnError = true)
        }
        refreshModelsButton.addActionListener {
            captureSelectedFields()
            runConnectionTest(showDialogOnError = true)
        }
        modelSearchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = rebuildModelList()
            override fun removeUpdate(e: DocumentEvent?) = rebuildModelList()
            override fun changedUpdate(e: DocumentEvent?) = rebuildModelList()
        })

        panel = root
        reset()
        return root
    }

    fun isModified(): Boolean {
        captureSelectedFields()
        val currentConfigs = normalizedConfigs(configsUi)
        val initial = normalizedConfigs(initialConfigs)
        if (currentConfigs != initial) return true
        if (normalizedKeys(apiKeysUi) != normalizedKeys(initialApiKeys)) return true
        if (activeProviderUi != initialActiveProvider) return true
        if (disabledModelsUi != ModelDisabledModels.parse(state.disabledModels)) return true
        if (modelOverridesUi != ModelOverrides.parse(state.modelOverrides)) return true
        return false
    }

    fun apply(): ConfigurationException? {
        captureSelectedFields()
        val selectedId = selectedProviderId
        if (selectedId != null) {
            val current = configsUi[selectedId]
            val chosen = selectedModel()
            if (current != null && chosen.isNotBlank() && !isPlaceholder(chosen)) {
                configsUi[selectedId] = current.copy(defaultModel = chosen)
            }
        }
        configsUi.forEach { (providerId, config) ->
            if (!ProviderRegistry.isValidHeadersJson(config.headersJson)) {
                return ConfigurationException(
                    "Некорректный JSON дополнительных заголовков у провайдера ${ProviderRegistry.titleOf(providerId)}.",
                )
            }
        }
        val normalized = normalizedConfigs(configsUi)
        state.providerConfigs = ProviderConfigStore.encode(normalized)
        if (ProviderRegistry.isKnown(activeProviderUi)) {
            state.activeProvider = activeProviderUi
        }
        state.disabledModels = ModelDisabledModels.encode(disabledModelsUi)
        state.modelOverrides = ModelOverrides.encode(modelOverridesUi)
        if (secretsLoaded) {
            val keys = normalizedKeys(apiKeysUi).filterValues { it.isNotBlank() }
            val secrets = SecretStore.load()
            SecretStore.update(secrets.copy(apiKeys = keys))
            initialApiKeys = LinkedHashMap(keys)
        }
        configsUi = LinkedHashMap(normalized)
        initialConfigs = normalizedConfigs(normalized)
        initialActiveProvider = activeProviderUi
        return null
    }

    fun reset() {
        modelsLoadGeneration++
        val cached = SecretStore.cachedOrNull()
        if (cached != null) {
            secretsGeneration++
            applySecrets(cached, enabled = true)
        } else {
            applySecrets(Secrets(), enabled = false)
            loadSecretsAsync()
        }
        resetModelDraftFromState()
        resetProviderDraftFromState()
        refreshProviderCombo(selectedProviderId)
        rebuildDetails()
        updateActiveLabel()
        if (cached != null) maybeAutoTest()
    }

    fun dispose() {
        modelsLoadGeneration++
        secretsGeneration++
        panel = null
    }

    private fun applySecrets(secrets: Secrets, enabled: Boolean) {
        val keys = LinkedHashMap<String, String>()
        secrets.apiKeys.forEach { (id, value) ->
            if (value.isNotBlank()) keys[id.trim()] = value.trim()
        }
        apiKeysUi = keys
        initialApiKeys = LinkedHashMap(keys)
        secretsLoaded = enabled
        apiKeyField.isEnabled = enabled
    }

    private fun loadSecretsAsync() {
        val generation = ++secretsGeneration
        secretsLoaded = false
        apiKeyField.isEnabled = false
        ApplicationManager.getApplication().executeOnPooledThread {
            val secrets = runCatching { SecretStore.load() }.getOrElse { Secrets() }
            ApplicationManager.getApplication().invokeLater {
                if (generation != secretsGeneration || panel == null) return@invokeLater
                applySecrets(secrets, enabled = true)
                resetProviderDraftFromState()
                refreshProviderCombo(selectedProviderId)
                rebuildDetails()
                updateActiveLabel()
                maybeAutoTest()
            }
        }
    }

    private fun resetModelDraftFromState() {
        disabledModelsUi.clear()
        disabledModelsUi.addAll(ModelDisabledModels.parse(state.disabledModels))
        modelOverridesUi = ModelOverrides.parse(state.modelOverrides).toMutableMap()
        fetchedModels.clear()
    }

    private fun resetProviderDraftFromState() {
        val parsed = ProviderConfigStore.parse(state.providerConfigs)
        val effective = ProviderRuntime.effectiveConfigs(parsed, apiKeysUi)
        configsUi = LinkedHashMap(
            effective.entries.associate { (id, config) -> id to ProviderConfigStore.normalize(id, config) },
        )
        initialConfigs = configsUi.mapValues { it.value.copy() }.toMap()
        activeProviderUi = state.activeProvider.takeIf { it in configsUi }
            ?: configsUi.keys.firstOrNull()
            ?: state.activeProvider.takeIf { ProviderRegistry.isKnown(it) }
            ?: ProviderRegistry.DEFAULT_PROVIDER_ID
        initialActiveProvider = activeProviderUi
        if (selectedProviderId == null || selectedProviderId !in configsUi) {
            selectedProviderId = activeProviderUi.takeIf { it in configsUi } ?: configsUi.keys.firstOrNull()
        }
    }

    private fun normalizedConfigs(configs: Map<String, ProviderConfig>): Map<String, ProviderConfig> {
        val result = LinkedHashMap<String, ProviderConfig>()
        ProviderRegistry.ids.forEach { id ->
            configs[id]?.let { result[id] = ProviderConfigStore.normalize(id, it) }
        }
        return result
    }

    private fun normalizedKeys(keys: Map<String, String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        ProviderRegistry.ids.forEach { id ->
            val value = keys[id].orEmpty().trim()
            if (value.isNotEmpty()) result[id] = value
        }
        return result
    }

    private fun refreshProviderCombo(selectId: String?) {
        updatingProviderCombo = true
        val model = DefaultComboBoxModel<String>()
        ProviderRegistry.ids.forEach { id ->
            if (id in configsUi) model.addElement(id)
        }
        providerCombo.model = model
        if (selectId != null && selectId in configsUi) {
            providerCombo.selectedItem = selectId
            selectedProviderId = selectId
        } else if (model.size > 0) {
            providerCombo.selectedIndex = 0
            selectedProviderId = model.getElementAt(0)
        } else {
            selectedProviderId = null
        }
        updatingProviderCombo = false
        removeProviderButton.isEnabled = selectedProviderId != null
    }

    private fun updateActiveLabel() {
        activeProviderLabel.text = "Активный провайдер: ${ProviderRegistry.titleOf(activeProviderUi)}"
        makeActiveButton.isEnabled = selectedProviderId != null && selectedProviderId != activeProviderUi
    }

    private fun onProviderComboChanged() {
        val next = providerCombo.selectedItem as? String ?: return
        if (next == selectedProviderId) return
        captureSelectedFields()
        selectedProviderId = next
        rebuildDetails()
        updateActiveLabel()
    }

    private fun captureSelectedFields() {
        val id = selectedProviderId ?: return
        val current = configsUi[id] ?: return
        val provider = ProviderRegistry.find(id) ?: return
        val updated = current.copy(
            endpoint = if (provider.supportsEndpoint) endpointField.text.trim() else current.endpoint,
            headersJson = if (provider.supportsHeaders) headersField.text.trim().ifBlank { "{}" } else "{}",
            caCertificate = if (provider.supportsCaCertificate) caCertificateField.text.trim() else "",
            enabled = enabledCheck.isSelected,
        )
        configsUi[id] = ProviderConfigStore.normalize(id, updated)
        if (provider.supportsApiKey) {
            apiKeysUi[id] = String(apiKeyField.password).trim()
        } else {
            apiKeysUi.remove(id)
        }
    }

    private fun rebuildDetails() {
        val host = detailsHost ?: return
        host.removeAll()
        val id = selectedProviderId
        if (id == null) {
            host.add(
                JLabel("Провайдеры не добавлены — нажмите «Добавить провайдера…»").apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
            host.revalidate()
            host.repaint()
            return
        }
        val provider = ProviderRegistry.find(id) ?: return
        val config = configsUi[id] ?: ProviderConfig()
        loadFields(provider, id, config)
        rebuildProviderCatalog(id)
        rebuildModelList()
        updateModelHint()
        val preferred = config.defaultModel.trim()
        if (preferred.isNotBlank()) {
            if (preferred == ModelKeys.AUTO_MODEL_ID) {
                populateModelCombo(listOf(ModelKeys.AUTO_MODEL_ID) + enabledModelIds(), preferred)
            } else {
                seedModelCombo(preferred)
            }
        } else if (enabledModelIds().isNotEmpty()) {
            refreshDefaultModelCombo()
        } else {
            seedModelCombo("")
        }
        host.add(buildForm(provider), BorderLayout.CENTER)
        host.revalidate()
        host.repaint()
    }

    private fun loadFields(provider: ProviderDefinition, id: String, config: ProviderConfig) {
        endpointField.text = config.endpoint
        endpointField.isEnabled = provider.supportsEndpoint
        headersField.text = config.headersJson
        caCertificateField.text = config.caCertificate
        apiKeyField.text = apiKeysUi[id].orEmpty()
        enabledCheck.isSelected = config.enabled
        testResultLabel.text = " "
        testResultLabel.foreground = UIUtil.getLabelForeground()
    }

    private fun buildForm(provider: ProviderDefinition): JPanel {
        val form = JPanel(GridBagLayout()).apply { isOpaque = false }
        var row = 0
        fun addRow(label: String, component: JComponent) {
            val constraints = GridBagConstraints().apply {
                gridx = 0
                gridy = row
                anchor = GridBagConstraints.WEST
                insets = Insets(3, 0, 3, 8)
            }
            form.add(JLabel(label), constraints)
            val valueConstraints = GridBagConstraints().apply {
                gridx = 1
                gridy = row
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.WEST
                insets = Insets(3, 0, 3, 0)
            }
            form.add(component, valueConstraints)
            row++
        }

        if (provider.supportsEndpoint) {
            addRow("Base URL:", endpointField)
        } else if (provider.fixedBaseUrl != null) {
            addRow("Base URL:", JLabel(provider.fixedBaseUrl))
        }
        if (provider.supportsApiKey) {
            addRow("API-ключ:", apiKeyField)
        }
        if (provider.supportsHeaders) {
            addRow("Доп. заголовки (JSON):", headersField)
        }
        if (provider.supportsCaCertificate) {
            val caPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                isOpaque = false
                add(caCertificateField)
                add(
                    JButton("Обзор...").apply {
                        addActionListener {
                            val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor()
                            val chosen = FileChooser.chooseFile(descriptor, null, null)
                            if (chosen != null) caCertificateField.text = chosen.path
                        }
                    },
                )
            }
            addRow("CA-сертификат (путь или PEM):", caPanel)
        }
        provider.usageUrl?.let { url ->
            val usagePanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                isOpaque = false
                add(JLabel(url))
                add(
                    JButton("Ключ и расход").apply {
                        addActionListener { runCatching { BrowserUtil.browse(url) } }
                    },
                )
            }
            addRow("Ключ и расход:", usagePanel)
        }

        val modelPanel = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(defaultModelCombo, BorderLayout.CENTER)
            add(refreshModelsButton, BorderLayout.EAST)
        }
        addRow("Модель по умолчанию:", modelPanel)

        val modelSearchPanel = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(JLabel("Поиск:"), BorderLayout.WEST)
            add(modelSearchField, BorderLayout.CENTER)
        }
        val modelSectionPanel = JPanel(BorderLayout(0, 6)).apply {
            isOpaque = false
            add(modelSearchPanel, BorderLayout.NORTH)
            add(modelListScroll, BorderLayout.CENTER)
            add(modelHintLabel, BorderLayout.SOUTH)
        }
        addRow("Модели провайдера:", modelSectionPanel)

        val testPanel = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            add(testButton)
            add(testResultLabel)
        }
        addRow("Подключение:", testPanel)
        return form
    }

    private fun showAddMenu() {
        captureSelectedFields()
        val available = ProviderRegistry.providers.filter { it.id !in configsUi }
        if (available.isEmpty()) {
            val parent = panel ?: return
            Messages.showInfoMessage(parent, "Все провайдеры уже добавлены.", "AI Chat")
            return
        }
        val menu = JPopupMenu()
        available.forEach { provider ->
            val item = JMenuItem("${provider.title} — ${provider.description}")
            item.addActionListener { addProvider(provider.id) }
            menu.add(item)
        }
        menu.show(addProviderButton, 0, addProviderButton.height)
    }

    private fun addProvider(providerId: String) {
        val provider = ProviderRegistry.require(providerId)
        configsUi[providerId] = ProviderConfig(
            endpoint = if (provider.supportsEndpoint) provider.defaultEndpoint else "",
            enabled = true,
        )
        if (apiKeysUi[providerId] == null) apiKeysUi[providerId] = ""
        if (activeProviderUi !in configsUi) {
            activeProviderUi = providerId
        }
        selectedProviderId = providerId
        refreshProviderCombo(providerId)
        rebuildDetails()
        updateActiveLabel()
    }

    private fun removeSelectedProvider() {
        captureSelectedFields()
        val id = selectedProviderId ?: return
        val title = ProviderRegistry.titleOf(id)
        val parent = panel ?: return
        if (Messages.showYesNoDialog(
                parent,
                "Удалить провайдера $title и его API-ключ?",
                "AI Chat",
                Messages.getQuestionIcon(),
            ) != Messages.YES
        ) {
            return
        }
        configsUi.remove(id)
        apiKeysUi.remove(id)
        fetchedModels.remove(id)
        if (activeProviderUi == id) {
            activeProviderUi = configsUi.keys.firstOrNull() ?: ProviderRegistry.DEFAULT_PROVIDER_ID
        }
        selectedProviderId = activeProviderUi.takeIf { it in configsUi } ?: configsUi.keys.firstOrNull()
        refreshProviderCombo(selectedProviderId)
        rebuildDetails()
        updateActiveLabel()
    }

    private fun maybeAutoTest() {
        if (!secretsLoaded) return
        val id = selectedProviderId ?: return
        val config = configsUi[id] ?: return
        if (ProviderRuntime.isReady(id, config, apiKeysUi[id].orEmpty())) {
            runConnectionTest(showDialogOnError = false)
        }
    }

    private fun selectedModel(): String {
        val value = (defaultModelCombo.selectedItem as? String)?.trim().orEmpty()
        return if (isPlaceholder(value)) "" else value
    }

    private fun keyFor(providerId: String, model: String): String = ModelKeys.composite(providerId, model)

    private fun savedModelIds(providerId: String): List<String> {
        val ids = LinkedHashSet<String>()
        fun add(raw: String?) {
            val trimmed = raw.orEmpty().trim()
            if (trimmed.isBlank() || trimmed == ModelKeys.AUTO_MODEL_ID) return
            val model = if (ModelKeys.providerIdOf(trimmed) == providerId) ModelKeys.modelOf(trimmed) else trimmed
            if (model.isNotBlank()) ids.add(model)
        }
        add(configsUi[providerId]?.defaultModel)
        ProviderRegistry.defaultModelsOf(providerId).forEach { add(it) }
        disabledModelsUi.filter { ModelKeys.providerIdOf(it) == providerId }.forEach { add(ModelKeys.modelOf(it)) }
        modelOverridesUi.keys.filter { ModelKeys.providerIdOf(it) == providerId }.forEach { add(ModelKeys.modelOf(it)) }
        ModelContextWindows.parse(state.modelContextWindows).keys
            .filter { ModelKeys.providerIdOf(it) == providerId }
            .forEach { add(it) }
        ModelReasoningEfforts.parse(state.modelReasoningEfforts).keys
            .filter { ModelKeys.providerIdOf(it) == providerId }
            .forEach { add(it) }
        return ids.toList()
    }

    private fun rebuildProviderCatalog(providerId: String, details: List<GatewayModel>? = null) {
        modelCatalog.clear()
        ProviderRegistry.defaultModelsOf(providerId)
            .filter { ModelCapabilities.isChatModel(it) }
            .forEach { modelCatalog[it] = null }
        fetchedModels[providerId]?.forEach { (model, contextWindow) ->
            if (ModelCapabilities.isChatModel(model)) modelCatalog[model] = contextWindow
        }
        details?.forEach { model ->
            if (ModelCapabilities.isChatModel(model.id)) modelCatalog[model.id] = model.contextWindow
        }
        savedModelIds(providerId).forEach { id ->
            if (id !in modelCatalog) modelCatalog[id] = null
        }
    }

    private fun seedModelCombo(preferred: String, emptyHint: String = emptyHintForProvider()) {
        updatingModelCombo = true
        try {
            val model = DefaultComboBoxModel<String>()
            if (preferred.isNotBlank() && !isPlaceholder(preferred)) {
                model.addElement(preferred)
                defaultModelCombo.model = model
                defaultModelCombo.selectedItem = preferred
            } else {
                model.addElement(emptyHint)
                defaultModelCombo.model = model
                defaultModelCombo.selectedItem = emptyHint
            }
        } finally {
            updatingModelCombo = false
        }
    }

    private fun emptyHintForProvider(): String {
        val id = selectedProviderId
        val provider = ProviderRegistry.find(id)
        val key = id?.let { apiKeysUi[it] }.orEmpty()
        val needsKey = provider == null || (provider.supportsApiKey && key.isBlank())
        return if (needsKey) PLACEHOLDER_NEED_KEY else PLACEHOLDER_NEED_REFRESH
    }

    private fun showLoadingPlaceholder() {
        updatingModelCombo = true
        try {
            val model = DefaultComboBoxModel<String>()
            model.addElement(PLACEHOLDER_LOADING)
            defaultModelCombo.model = model
            defaultModelCombo.selectedItem = PLACEHOLDER_LOADING
        } finally {
            updatingModelCombo = false
        }
    }

    private fun populateModelCombo(models: List<String>, preferred: String) {
        updatingModelCombo = true
        try {
            val model = DefaultComboBoxModel<String>()
            if (models.isEmpty()) {
                if (preferred.isNotBlank() && !isPlaceholder(preferred)) {
                    model.addElement(preferred)
                    defaultModelCombo.model = model
                    defaultModelCombo.selectedItem = preferred
                } else {
                    model.addElement(PLACEHOLDER_EMPTY_PROVIDER)
                    defaultModelCombo.model = model
                    defaultModelCombo.selectedItem = PLACEHOLDER_EMPTY_PROVIDER
                }
                return
            }
            models.forEach { model.addElement(it) }
            defaultModelCombo.model = model
            when {
                preferred.isNotBlank() && !isPlaceholder(preferred) && models.contains(preferred) ->
                    defaultModelCombo.selectedItem = preferred
                else -> defaultModelCombo.selectedItem = models.first()
            }
        } finally {
            updatingModelCombo = false
        }
    }

    private fun runConnectionTest(showDialogOnError: Boolean) {
        captureSelectedFields()
        val providerId = selectedProviderId ?: return
        val config = configsUi[providerId] ?: return
        val key = apiKeysUi[providerId].orEmpty()
        val provider = ProviderRegistry.find(providerId) ?: return
        val preferred = selectedModel()
        val generation = ++modelsLoadGeneration

        showLoadingPlaceholder()
        refreshModelsButton.isEnabled = false
        testButton.isEnabled = false
        testResultLabel.foreground = UIUtil.getLabelForeground()
        testResultLabel.text = "Загружаю модели..."

        ApplicationManager.getApplication().executeOnPooledThread {
            val result = ConnectionTester.test(providerId, config, key)
            ApplicationManager.getApplication().invokeLater {
                if (generation != modelsLoadGeneration) return@invokeLater
                if (panel == null) return@invokeLater
                refreshModelsButton.isEnabled = true
                testButton.isEnabled = true
                result.fold(
                    onSuccess = { details ->
                        val fetched = LinkedHashMap<String, Int?>()
                        details.forEach { fetched[it.id] = it.contextWindow }
                        fetchedModels[providerId] = fetched
                        if (selectedProviderId == providerId) {
                            rebuildProviderCatalog(providerId, details)
                            rebuildModelList()
                            updateModelHint()
                            refreshDefaultModelCombo(preferred)
                            val preview = details.take(5).joinToString(", ") { it.id }
                            testResultLabel.foreground = UIUtil.getLabelForeground()
                            testResultLabel.text = if (details.isEmpty()) {
                                "Подключение успешно, но провайдер не вернул моделей"
                            } else {
                                "OK: моделей ${details.size}" + if (preview.isNotBlank()) " ($preview)" else ""
                            }
                        }
                    },
                    onFailure = { error ->
                        val message = error.message ?: error.javaClass.simpleName
                        if (selectedProviderId == providerId) {
                            seedModelCombo(preferred, "Ошибка загрузки — нажмите Обновить")
                            showStatusError(message)
                        }
                        if (showDialogOnError) {
                            val parent = panel
                            if (parent != null) {
                                runCatching {
                                    Messages.showErrorDialog(parent, message, "Проверка подключения ${provider.title}")
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    private fun showStatusError(message: String) {
        testResultLabel.foreground = UIManager.getColor("Actions.Red") ?: Color.RED
        testResultLabel.text = "Ошибка: ${message.take(220)}"
    }

    private fun enabledModelIds(): List<String> {
        val providerId = selectedProviderId ?: return emptyList()
        return modelCatalog.keys.filter { keyFor(providerId, it) !in disabledModelsUi }
    }

    private fun refreshDefaultModelCombo(preferredOverride: String? = null) {
        val providerId = selectedProviderId ?: return
        val enabled = enabledModelIds()
        if (enabled.isEmpty()) {
            val preferred = preferredOverride ?: selectedModel()
            seedModelCombo(preferred, emptyHintForProvider())
            return
        }
        val current = preferredOverride ?: selectedModel()
        val savedDefault = configsUi[providerId]?.defaultModel.orEmpty().trim()
        val preferred = current.takeIf { it.isNotBlank() && !isPlaceholder(it) && it in enabled }
            ?: savedDefault.takeIf { it.isNotBlank() && (it == ModelKeys.AUTO_MODEL_ID || it in enabled) }
            ?: enabled.first()
        val items = if (preferred == ModelKeys.AUTO_MODEL_ID) listOf(ModelKeys.AUTO_MODEL_ID) + enabled else enabled
        populateModelCombo(items, preferred)
    }

    private fun rebuildModelList() {
        modelListPanel.removeAll()
        modelCheckboxes.clear()
        val providerId = selectedProviderId
        if (providerId == null) {
            modelListPanel.revalidate()
            modelListPanel.repaint()
            return
        }
        val query = modelSearchField.text.trim().lowercase()
        val ids = modelCatalog.keys.filter { query.isEmpty() || it.lowercase().contains(query) }
        val enabled = enabledModelIds()
        val enabledSet = enabled.toSet()
        val lastEnabled = enabled.size <= 1
        if (modelCatalog.isEmpty()) {
            modelListPanel.add(JLabel("Список моделей пуст — нажмите «Обновить»").apply {
                foreground = UIUtil.getContextHelpForeground()
            })
        } else if (ids.isEmpty()) {
            modelListPanel.add(JLabel("Ничего не найдено").apply {
                foreground = UIUtil.getContextHelpForeground()
            })
        } else {
            ids.forEach { id ->
                val key = keyFor(providerId, id)
                val label = if (key in modelOverridesUi) "$id  ·  параметры переопределены" else id
                val check = JBCheckBox(label).apply {
                    isSelected = id in enabledSet
                    val locked = id in enabledSet && lastEnabled
                    isEnabled = !locked
                    toolTipText = if (locked) {
                        "Должна остаться хотя бы одна модель"
                    } else {
                        "Включить или выключить модель в чате"
                    }
                    addActionListener { onToggleModel(id, this) }
                }
                modelCheckboxes[id] = check
                val gear = JButton(AllIcons.General.GearPlain).apply {
                    toolTipText = "Настроить параметры модели"
                    isFocusable = false
                    isContentAreaFilled = false
                    isBorderPainted = false
                    preferredSize = Dimension(26, 26)
                    addActionListener { openModelOverrideDialog(id) }
                }
                val row = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    maximumSize = Dimension(Int.MAX_VALUE, 28)
                    add(check, BorderLayout.CENTER)
                    add(gear, BorderLayout.EAST)
                }
                modelListPanel.add(row)
            }
        }
        modelListPanel.revalidate()
        modelListPanel.repaint()
    }

    private fun onToggleModel(id: String, check: JBCheckBox) {
        val providerId = selectedProviderId ?: return
        val key = keyFor(providerId, id)
        val wantEnabled = check.isSelected
        if (!wantEnabled) {
            val enabled = enabledModelIds()
            if (id in enabled && enabled.size <= 1) {
                check.isSelected = true
                updateModelHint("Должна остаться хотя бы одна модель")
                return
            }
            disabledModelsUi.add(key)
        } else {
            disabledModelsUi.remove(key)
        }
        updateModelCheckboxes()
        refreshDefaultModelCombo()
        updateModelHint()
    }

    private fun updateModelCheckboxes() {
        val providerId = selectedProviderId ?: return
        val enabled = enabledModelIds()
        val enabledSet = enabled.toSet()
        val lastEnabled = enabled.size <= 1
        modelCheckboxes.forEach { (id, check) ->
            val isEnabled = id in enabledSet
            check.isSelected = isEnabled
            val locked = isEnabled && lastEnabled
            check.isEnabled = !locked
            check.toolTipText = if (locked) {
                "Должна остаться хотя бы одна модель"
            } else {
                "Включить или выключить модель в чате"
            }
            val key = keyFor(providerId, id)
            val label = if (key in modelOverridesUi) "$id  ·  параметры переопределены" else id
            check.text = label
        }
    }

    private fun updateModelHint(message: String? = null) {
        val rule = modelCatalog.isNotEmpty() && enabledModelIds().size <= 1
        modelHintLabel.text = message ?: if (rule) {
            "Должна остаться хотя бы одна модель"
        } else {
            "Выключенные модели скрываются из меню чата, Auto и выбора модели по умолчанию"
        }
        modelHintLabel.foreground = if (message != null) {
            UIManager.getColor("Actions.Red") ?: Color.RED
        } else {
            UIUtil.getContextHelpForeground()
        }
    }

    private fun openModelOverrideDialog(id: String) {
        val providerId = selectedProviderId ?: return
        val key = keyFor(providerId, id)
        val defaults = ModelOverrides.defaultsFor(
            detectedContextWindow = modelCatalog[id],
            globalMaxOutputTokens = state.maxOutputTokens,
            supportsVision = ModelCapabilities.supportsVision(id),
            reasoningCapabilities = ModelReasoning.capabilitiesFor(id),
        )
        val dialog = ModelOverrideDialog(id, modelOverridesUi[key], defaults)
        if (!dialog.showAndGet()) return
        val result = dialog.overrideResult()
        if (result == null || result.isEmpty()) {
            modelOverridesUi.remove(key)
        } else {
            modelOverridesUi[key] = result
        }
        rebuildModelList()
        updateModelHint()
    }

    private fun isPlaceholder(value: String): Boolean =
        value == PLACEHOLDER_NEED_KEY ||
            value == PLACEHOLDER_NEED_REFRESH ||
            value == PLACEHOLDER_EMPTY_PROVIDER ||
            value == PLACEHOLDER_LOADING ||
            value.startsWith("Ошибка загрузки")

    companion object {
        private const val PLACEHOLDER_NEED_KEY = "Укажите API-ключ"
        private const val PLACEHOLDER_NEED_REFRESH = "Нажмите Обновить"
        private const val PLACEHOLDER_EMPTY_PROVIDER = "Провайдер не вернул моделей"
        private const val PLACEHOLDER_LOADING = "Загрузка моделей..."
    }
}
