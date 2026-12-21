package ru.transitcard.aichat.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ThreeComponentsSplitter
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.jcef.JBCefApp
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

private const val MIN_TOOL_WINDOW_WIDTH = 360

class ChatToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        if (System.getProperty("ide.browser.jcef.resize_delay_ms") == null) {
            System.setProperty("ide.browser.jcef.resize_delay_ms", "0")
        }
        val contentFactory = ContentFactory.getInstance()

        val chatContent: ChatToolWindowContent? = if (JBCefApp.isSupported()) {
            ChatToolWindowContent(project).also { message ->
                Disposer.register(project, message)
            }
        } else {
            null
        }

        val component = chatContent?.component ?: JLabel(
            "<html><body style='padding:12px'>JCEF недоступен в этой IDE.<br/>AI Chat требует встроенный браузер (Web Browser / JCEF).</body></html>",
            SwingConstants.CENTER,
        ).apply {
            border = JBUI.Borders.empty(12)
        }

        val content = contentFactory.createContent(component, "", false)
        toolWindow.contentManager.addContent(content)
        enforceMinimumWidth(toolWindow, component)
    }

    /**
     * Ограничивает ширину панели снизу значением [MIN_TOOL_WINDOW_WIDTH].
     *
     * Основное ограничение ставится на уровне [ThreeComponentsSplitter]: это не даёт
     * пользователю утащить разделитель левее минимальной ширины, без борьбы с drag-событиями.
     * Компонентный listener оставлен как страховка для случаев, когда панель всё же
     * оказалась уже минимума (восстановленное состояние, ресайз окна IDE, плавающий режим).
     */
    private fun enforceMinimumWidth(toolWindow: ToolWindow, component: JComponent) {
        val targetWidth = JBUI.scale(MIN_TOOL_WINDOW_WIDTH)
        var adjusting = false

        fun clampWidth() {
            if (adjusting || toolWindow.isDisposed || !component.isShowing) return
            val width = component.width
            if (width <= 0 || width >= targetWidth) return
            adjusting = true
            SwingUtilities.invokeLater {
                try {
                    if (toolWindow.isDisposed || !component.isShowing) return@invokeLater
                    val current = component.width
                    if (current <= 0 || current >= targetWidth) return@invokeLater
                    val ex = toolWindow as? ToolWindowEx ?: return@invokeLater
                    ex.stretchWidth(targetWidth - current)
                } finally {
                    SwingUtilities.invokeLater { adjusting = false }
                }
            }
        }

        component.addHierarchyListener(object : HierarchyListener {
            override fun hierarchyChanged(e: HierarchyEvent?) {
                if (e == null) return
                if ((e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong()) == 0L) return
                if (!component.isShowing) return
                applySplitterMinWidth(component, targetWidth)
                clampWidth()
            }
        })

        component.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                if (!component.isShowing) return
                applySplitterMinWidth(component, targetWidth)
                clampWidth()
            }
        })

        if (component.isShowing) {
            applySplitterMinWidth(component, targetWidth)
            clampWidth()
        }
    }

    /**
     * Настраивает ближайший горизонтальный сплиттер так, чтобы он учитывал minimumSize
     * декоратора панели. Для остальных компонентов сплиттера явно фиксирует прежний
     * минимум ([ThreeComponentsSplitter.getMinSize]), чтобы их поведение не изменилось.
     */
    private fun applySplitterMinWidth(component: JComponent, targetWidth: Int) {
        var child: Component = component
        var parent: Component? = child.parent
        while (parent != null && parent !is ThreeComponentsSplitter) {
            child = parent
            parent = parent.parent
        }
        val splitter = parent ?: return
        val decorator = child as? JComponent ?: return
        // Вертикальный сплиттер управляет высотой, а не шириной.
        if (splitter.orientation) return

        val baseMin = splitter.minSize
        val parts = listOfNotNull(splitter.firstComponent, splitter.innerComponent, splitter.lastComponent)
        for (part in parts) {
            if (part === decorator) continue
            val current = part.minimumSize
            if (current.width != baseMin || current.height != baseMin) {
                part.minimumSize = Dimension(baseMin, baseMin)
            }
        }

        val chrome = if (component.width > 0 && decorator.width >= component.width) {
            decorator.width - component.width
        } else {
            0
        }
        val desiredWidth = maxOf(baseMin, targetWidth + chrome)
        val currentMin = decorator.minimumSize
        val desiredHeight = maxOf(baseMin, currentMin.height)
        if (currentMin.width != desiredWidth || currentMin.height != desiredHeight) {
            decorator.minimumSize = Dimension(desiredWidth, desiredHeight)
        }
        splitter.setHonorComponentsMinimumSize(true)
    }
}
