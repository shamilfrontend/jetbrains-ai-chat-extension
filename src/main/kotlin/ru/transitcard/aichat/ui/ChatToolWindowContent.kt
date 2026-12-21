package ru.transitcard.aichat.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefJSQuery
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import com.intellij.ui.jcef.utils.JBCefLocalRequestHandler
import com.intellij.ui.jcef.utils.JBCefStreamResourceHandler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import ru.transitcard.aichat.agent.ChatController
import ru.transitcard.aichat.agent.ProjectStorage
import ru.transitcard.aichat.agent.UiBridge
import ru.transitcard.aichat.settings.SettingsConfigurable
import java.awt.AWTEvent
import java.awt.BorderLayout
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelListener
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

class ChatToolWindowContent(
    private val project: Project,
) : Disposable, UiBridge {

    private val logger = Logger.getInstance(ChatToolWindowContent::class.java)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val browser = JBCefBrowser.createBuilder()
        .setWindowlessFramerate(60)
        .build()
    private val jsQuery = JBCefJSQuery.create(browser)
    private val controller = ChatController(project, this)
    private val projectKey = ProjectStorage.storageId(project)
    private val webviewAuthority = WebviewAssets.authorityFor(projectKey)
    private val pagePath = WebviewAssets.pagePath()
    private val requestHandler = JBCefLocalRequestHandler(WebviewAssets.PROTOCOL, webviewAuthority)
    private val internalPageUrl = WebviewAssets.indexUrl(webviewAuthority, pagePath)

    /**
     * Защита от ухода webview на внешние сайты (клик по ссылке, target=_blank, редирект):
     * пропускаем только внутреннюю страницу чата, остальные URL открываем в браузере IDE/системы.
     */
    private val externalNavigationHandler = object : CefRequestHandlerAdapter() {
        override fun onBeforeBrowse(
            browser: CefBrowser?,
            frame: CefFrame?,
            request: CefRequest?,
            userGesture: Boolean,
            isRedirect: Boolean,
        ): Boolean {
            val url = request?.getURL() ?: return false
            if (isInternalUrl(url)) return false
            openExternalUrl(url)
            return true
        }
    }

    private var wheelTarget: Component? = null
    private var wheelRetryTimer: Timer? = null

    private val rootPanel = object : JPanel(BorderLayout()) {
        override fun addNotify() {
            super.addNotify()
            scheduleWheelInterceptorInstall()
            SwingUtilities.getWindowAncestor(this)?.addWindowFocusListener(windowFocusListener)
        }

        override fun removeNotify() {
            SwingUtilities.getWindowAncestor(this)?.removeWindowFocusListener(windowFocusListener)
            super.removeNotify()
        }
    }.apply {
        add(browser.component, BorderLayout.CENTER)
    }

    val component: JComponent get() = rootPanel

    /**
     * Клик мимо панели (в редактор, другое окно инструментов и т.п.) не доставляет
     * событий mousedown в webview, поэтому открытые дропдауны остаются висеть.
     * Ловим нажатия мыши вне панели (включая нефокусируемые области на macOS),
     * а также потерю фокуса и просим webview закрыть оверлеи.
     */
    private val mouseClickListener = AWTEventListener { event ->
        if (event !is MouseEvent || event.id != MouseEvent.MOUSE_PRESSED) return@AWTEventListener
        val source = event.source as? Component ?: return@AWTEventListener
        if (!SwingUtilities.isDescendingFrom(source, rootPanel)) {
            notifyWebviewBlur()
        }
    }

    private val focusOwnerListener = PropertyChangeListener { event ->
        if (event.propertyName != "focusOwner") return@PropertyChangeListener
        val oldInside = isInsideBrowser(event.oldValue as? Component)
        val newInside = isInsideBrowser(event.newValue as? Component)
        if (!newInside && oldInside) {
            notifyWebviewBlur()
        }
    }

    private val windowFocusListener = object : WindowFocusListener {
        override fun windowGainedFocus(event: WindowEvent?) {
            // no-op
        }

        override fun windowLostFocus(event: WindowEvent?) {
            notifyWebviewBlur()
        }
    }

    private fun notifyWebviewBlur() {
        post("windowBlur", JsonObject(emptyMap()))
    }

    /**
     * JCEF OSR умножает preciseWheelRotation на 40 (ide.browser.jcef.osr.wheelRotation.factor)
     * и округляет до целого wheelRotation, из-за чего прокрутка становится дёрганой и
     * нелинейной. Перехватываем колесо на AWT-компоненте до этой обработки и передаём
     * в webview точные дельты; скролл выполняет JS (utils/wheelScroll.ts).
     */
    private val wheelListener = MouseWheelListener { event ->
        if (event.isControlDown || event.isMetaDown) return@MouseWheelListener
        val rotation = event.preciseWheelRotation
        if (rotation == 0.0) return@MouseWheelListener
        // AWT: положительная rotation — прокрутка вниз (scrollTop растёт), как и в webview.
        event.consume()
        val deltaX = if (event.isShiftDown) rotation else 0.0
        val deltaY = if (event.isShiftDown) 0.0 else rotation
        val script = "window.__tcWheel && window.__tcWheel($deltaX, $deltaY, ${event.x}, ${event.y});"
        runCatching {
            browser.cefBrowser.executeJavaScript(script, browser.cefBrowser.url, 0)
        }.onFailure { logger.debug("Failed to forward wheel event", it) }
    }

    private fun installWheelInterceptor(): Boolean {
        val target = browser.cefBrowser.getUIComponent() ?: return false
        if (target === wheelTarget) return true
        wheelTarget?.removeMouseWheelListener(wheelListener)
        target.addMouseWheelListener(wheelListener)
        wheelTarget = target
        wheelRetryTimer?.stop()
        wheelRetryTimer = null
        return true
    }

    private fun scheduleWheelInterceptorInstall() {
        SwingUtilities.invokeLater {
            if (installWheelInterceptor()) return@invokeLater
            if (wheelRetryTimer != null) return@invokeLater
            wheelRetryTimer = Timer(150) {
                if (installWheelInterceptor()) {
                    wheelRetryTimer?.stop()
                    wheelRetryTimer = null
                }
            }.also { it.start() }
        }
    }

    init {
        jsQuery.addHandler { request ->
            ApplicationManager.getApplication().invokeLater { handleJsMessage(request) }
            JBCefJSQuery.Response("ok")
        }
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
            .addPropertyChangeListener("focusOwner", focusOwnerListener)
        Toolkit.getDefaultToolkit()
            .addAWTEventListener(mouseClickListener, AWTEvent.MOUSE_EVENT_MASK)
        installResizeForwarder()
        loadUi()
        scheduleWheelInterceptorInstall()
    }

    /**
     * Немедленно передаёт CEF новый размер при ресайзе, не дожидаясь платформенного
     * debounce JBCefOsrComponent (ide.browser.jcef.resize_delay_ms).
     */
    private fun installResizeForwarder() {
        browser.component.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                runCatching {
                    browser.cefBrowser.wasResized(0, 0)
                    browser.cefBrowser.invalidate()
                }.onFailure { logger.debug("Failed to resize CEF browser", it) }
            }
        })
    }

    private fun isInsideBrowser(component: Component?): Boolean {
        if (component == null) return false
        if (component === browser.component) return true
        return SwingUtilities.isDescendingFrom(component, browser.component) ||
            SwingUtilities.isDescendingFrom(component, rootPanel)
    }

    private fun loadUi() {
        val bridgeScript = buildString {
            append("<script>")
            append("window.__tcSend = function(payloadString) { try { ")
            append(jsQuery.inject("payloadString"))
            append(" } catch (e) {} };")
            append("</script>")
        }
        val htmlBytes = WebviewAssets.indexHtml(bridgeScript).toByteArray(Charsets.UTF_8)
        val jsBytes = WebviewAssets.bytes("assets/app.js")
        val cssBytes = WebviewAssets.bytes("assets/index.css")
        val noStore = mapOf("Cache-Control" to "no-store")

        requestHandler.addResource(pagePath) {
            JBCefStreamResourceHandler(WebviewAssets.streamOf(htmlBytes), "text/html", this, noStore)
        }
        if (jsBytes != null) {
            requestHandler.addResource("/assets/app.js") {
                JBCefStreamResourceHandler(WebviewAssets.streamOf(jsBytes), "application/javascript", this, noStore)
            }
        }
        if (cssBytes != null) {
            requestHandler.addResource("/assets/index.css") {
                JBCefStreamResourceHandler(WebviewAssets.streamOf(cssBytes), "text/css", this, noStore)
            }
        }

        browser.jbCefClient.addRequestHandler(requestHandler, browser.cefBrowser)
        browser.jbCefClient.addRequestHandler(externalNavigationHandler, browser.cefBrowser)
        browser.loadURL(internalPageUrl)
    }

    private fun isInternalUrl(url: String): Boolean =
        url == internalPageUrl ||
            url.startsWith("$internalPageUrl?") ||
            url.startsWith("$internalPageUrl#")

    private fun openExternalUrl(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isEmpty()) return
        val lower = url.lowercase()
        val allowed = lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")
        if (!allowed) return
        runCatching { BrowserUtil.browse(url) }
            .onFailure { logger.warn("Failed to open external URL: $url", it) }
    }

    override fun post(event: String, payload: JsonElement) {
        val envelope = buildJsonObject {
            put("type", event)
            put("payload", payload)
        }
        val encoded = json.encodeToString(JsonObject.serializer(), envelope)
        val jsString = JsonPrimitive(encoded).toString()
        val script = "window.__tcReceive && window.__tcReceive($jsString);"
        SwingUtilities.invokeLater {
            runCatching {
                browser.cefBrowser.executeJavaScript(script, browser.cefBrowser.url, 0)
            }.onFailure { logger.debug("Failed to post event to webview", it) }
        }
    }

    override fun theme(): JsonObject = ThemeColors.toJson()

    private fun handleJsMessage(raw: String) {
        val obj = runCatching {
            json.parseToJsonElement(raw) as? JsonObject
        }.getOrNull()
        if (obj == null) {
            logger.warn("Invalid webview message: ${raw.take(300)}")
            return
        }
        val type = obj.string("type") ?: return
        runCatching {
            when (type) {
                "ready" -> controller.onReady()
                "send" -> controller.send(
                    text = obj.string("text").orEmpty(),
                    modeId = obj.string("mode"),
                    model = obj.string("model"),
                    provider = obj.string("provider"),
                )
                "stop" -> controller.stop()
                "approve" -> controller.approve(
                    toolCallId = obj.string("toolCallId").orEmpty(),
                    decisionRaw = obj.string("decision") ?: "approve",
                )
                "openApprovalDiff" -> controller.openApprovalDiff(obj.string("toolCallId").orEmpty())
                "attachContext" -> controller.attachContext()
                "clearContext" -> controller.clearContext()
                "newChat" -> controller.newChat()
                "loadSession" -> controller.loadSession(obj.string("id").orEmpty())
                "deleteSession" -> controller.deleteSession(obj.string("id").orEmpty())
                "setMode" -> controller.setMode(obj.string("mode") ?: "AGENT")
                "setModel" -> controller.setModel(
                    obj.string("model").orEmpty(),
                    obj.string("provider"),
                )
                "setModelEffort" -> {
                    val model = obj.string("model").orEmpty()
                    controller.setModelEffort(model, obj.string("effort"), obj.string("provider"))
                }
                "removeAttachment" -> controller.removeAttachment(obj.string("id").orEmpty())
                "attachPath" -> controller.attachPath(
                    path = obj.string("path").orEmpty(),
                    isDirectory = obj.bool("isDirectory") == true,
                )
                "attachInline" -> controller.attachInline(
                    kind = obj.string("kind") ?: "file",
                    label = obj.string("label").orEmpty(),
                    content = obj.string("content"),
                    dataUrl = obj.string("dataUrl"),
                    mediaType = obj.string("mediaType"),
                )
                "attachImage" -> controller.attachImage(
                    name = obj.string("name") ?: obj.string("label").orEmpty(),
                    mediaType = obj.string("mediaType"),
                    dataUrl = obj.string("dataUrl"),
                )
                "pickFiles" -> controller.pickFiles()
                "searchFiles" -> controller.searchFiles(
                    requestId = obj.string("requestId").orEmpty(),
                    query = obj.string("query").orEmpty(),
                )
                "setMessageUseful" -> controller.setMessageUseful(
                    messageId = obj.string("messageId").orEmpty(),
                    useful = obj.bool("useful") ?: false,
                )
                "editMessage" -> controller.editMessage(
                    messageId = obj.string("messageId").orEmpty(),
                    newText = obj.string("text").orEmpty(),
                )
                "exportSession" -> controller.exportSession(obj.string("format") ?: "md")
                "steerQueued" -> controller.steerQueued(obj.string("id").orEmpty())
                "removeQueued" -> controller.removeQueued(
                    id = obj.string("id").orEmpty(),
                    toDraft = obj.bool("toDraft") ?: false,
                )
                "prepareRestore" -> controller.prepareRestore(obj.string("messageId").orEmpty())
                "applyRestore" -> controller.applyRestore(obj.string("messageId").orEmpty())
                "acceptChanges" -> controller.acceptChanges()
                "rejectChanges" -> controller.rejectChanges()
                "buildPlan" -> controller.buildPlan()
                "openPlan" -> controller.openPlan(obj.string("path").orEmpty())
                "openExternal" -> openExternalUrl(obj.string("url").orEmpty())
                "reviewChanges" -> controller.reviewChanges()
                "applyReview" -> controller.applyReview(
                    messageId = obj.string("messageId").orEmpty(),
                    indices = obj.intArray("indices"),
                )
                "openFile" -> controller.openFile(
                    path = obj.string("path").orEmpty(),
                    line = obj.string("line")?.toIntOrNull(),
                )
                "openChangedFileDiff" -> controller.openChangedFileDiff(obj.string("path").orEmpty())
                "applyCode" -> controller.applyCode(
                    code = obj.string("code").orEmpty(),
                    language = obj.string("language"),
                )
                "createFolder" -> controller.createFolder(obj.string("name").orEmpty())
                "renameFolder" -> controller.renameFolder(
                    id = obj.string("id").orEmpty(),
                    name = obj.string("name").orEmpty(),
                )
                "deleteFolder" -> controller.deleteFolder(obj.string("id").orEmpty())
                "setSessionFolder" -> controller.setSessionFolder(
                    sessionId = obj.string("sessionId").orEmpty(),
                    folderId = obj.string("folderId"),
                )
                "togglePin" -> controller.togglePin(obj.string("sessionId").orEmpty())
                "openSettings" -> ShowSettingsUtil.getInstance().showSettingsDialog(project, SettingsConfigurable::class.java)
                "jsError" -> logger.warn("Webview JS error: ${obj.string("message").orEmpty()}")
                else -> logger.debug("Unknown webview message type: $type")
            }
        }.onFailure { logger.warn("Error handling webview message '$type'", it) }
    }

    override fun dispose() {
        runCatching {
            wheelRetryTimer?.stop()
            wheelRetryTimer = null
            wheelTarget?.removeMouseWheelListener(wheelListener)
            wheelTarget = null
        }
        runCatching {
            KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removePropertyChangeListener("focusOwner", focusOwnerListener)
        }
        runCatching {
            Toolkit.getDefaultToolkit()
                .removeAWTEventListener(mouseClickListener)
        }
        runCatching { browser.jbCefClient.removeRequestHandler(requestHandler, browser.cefBrowser) }
        runCatching { browser.jbCefClient.removeRequestHandler(externalNavigationHandler, browser.cefBrowser) }
        runCatching { controller.dispose() }
        runCatching { jsQuery.dispose() }
        runCatching { browser.dispose() }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.intArray(key: String): List<Int> =
        (this[key] as? JsonArray)?.mapNotNull { element ->
            (element as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
        } ?: emptyList()
}
