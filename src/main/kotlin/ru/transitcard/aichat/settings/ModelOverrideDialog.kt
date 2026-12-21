package ru.transitcard.aichat.settings

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/** Диалог настройки одной модели: галочка override и JSON-редактор параметров. */
class ModelOverrideDialog(
    model: String,
    current: ModelOverride?,
    private val defaults: ModelOverride,
) : DialogWrapper(true) {

    private val overrideCheck = JBCheckBox("Переопределить параметры по умолчанию").apply {
        isSelected = current != null
    }
    private val jsonArea = JBTextArea(14, 62).apply {
        lineWrap = false
        text = ModelOverrides.format(current ?: defaults)
        isEnabled = current != null
    }
    private val jsonScroll = JBScrollPane(jsonArea).apply {
        preferredSize = Dimension(560, 260)
    }

    init {
        title = "Параметры модели $model"
        overrideCheck.addActionListener {
            jsonArea.isEnabled = overrideCheck.isSelected
            if (overrideCheck.isSelected && jsonArea.text.isBlank()) {
                jsonArea.text = ModelOverrides.format(defaults)
            }
        }
        init()
    }

    override fun createCenterPanel(): JComponent {
        val hint = JLabel(
            "<html><div style='width:540px'>" +
                "Поддерживаемые поля: <b>contextWindow</b> (1000..2000000), " +
                "<b>reservedOutputTokenSpace</b> (0..131072), <b>supportsVision</b> (true/false), " +
                "<b>reasoningCapabilities</b>: <b>supportsReasoning</b>, <b>canTurnOffReasoning</b>, " +
                "<b>efforts</b> (массив строк), <b>defaultEffort</b>." +
                "</div></html>",
        )
        val panel = JPanel(BorderLayout(0, 8)).apply {
            add(overrideCheck, BorderLayout.NORTH)
            add(jsonScroll, BorderLayout.CENTER)
            add(hint, BorderLayout.SOUTH)
        }
        return panel
    }

    override fun doValidate(): ValidationInfo? {
        if (!overrideCheck.isSelected) return null
        val result = ModelOverrides.parseOverride(jsonArea.text)
        val error = result.exceptionOrNull()
        if (error != null) {
            return ValidationInfo(error.message ?: "Некорректный JSON", jsonArea)
        }
        return null
    }

    fun overrideResult(): ModelOverride? {
        if (!overrideCheck.isSelected) return null
        return ModelOverrides.parseOverride(jsonArea.text).getOrNull()
    }
}
