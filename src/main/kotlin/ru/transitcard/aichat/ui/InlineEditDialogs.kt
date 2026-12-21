package ru.transitcard.aichat.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.DiffRequestPanel
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent
import javax.swing.JLabel

/** Диалог запроса инструкции для «Edit with AI». */
class InlineEditDialog(
    project: Project,
    private val fileLabel: String,
    private val hasSelection: Boolean,
    private val selectedText: String,
) : DialogWrapper(project, true) {

    private val instructionArea = JBTextArea(3, 46).apply {
        lineWrap = true
        wrapStyleWord = true
    }

    init {
        title = "Edit with AI"
        setOKButtonText("Сгенерировать")
        setCancelButtonText("Отмена")
    }

    fun instruction(): String = instructionArea.text.trim()

    override fun getPreferredFocusedComponent(): JComponent = instructionArea

    override fun createCenterPanel(): JComponent {
        val scopeLabel = if (hasSelection) {
            val preview = selectedText.lineSequence().firstOrNull()?.trim()?.take(80).orEmpty()
            "Выделение: ${selectedText.length} симв." + if (preview.isNotEmpty()) " ($preview)" else ""
        } else {
            "Без выделения: результат будет вставлен в позицию курсора"
        }
        return FormBuilder.createFormBuilder()
            .addComponent(JLabel("Файл: $fileLabel"))
            .addComponent(JLabel(scopeLabel))
            .addLabeledComponent("Что сделать:", JBScrollPane(instructionArea))
            .panel
    }
}

/** Показывает нативный diff до/после и применяет замену после подтверждения. */
class InlineEditPreviewDialog(
    project: Project,
    fileLabel: String,
    virtualFile: VirtualFile,
    beforeText: String,
    afterText: String,
) : DialogWrapper(project, true) {

    private val diffPanel: DiffRequestPanel = DiffManager.getInstance().createRequestPanel(project, disposable, null)

    init {
        title = "Edit with AI: $fileLabel"
        setOKButtonText("Применить")
        setCancelButtonText("Отмена")
        val request = SimpleDiffRequest(
            "Edit with AI: $fileLabel",
            DiffContentFactory.getInstance().create(project, beforeText, virtualFile),
            DiffContentFactory.getInstance().create(project, afterText, virtualFile),
            "До",
            "После",
        )
        diffPanel.setRequest(request)
    }

    override fun createCenterPanel(): JComponent = diffPanel.component

    override fun getPreferredFocusedComponent(): JComponent? = diffPanel.preferredFocusedComponent

    override fun getDimensionServiceKey(): String? = null
}
