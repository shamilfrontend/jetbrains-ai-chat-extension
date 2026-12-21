package ru.transitcard.ai.ui

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

object WebviewAssets {
    const val PROTOCOL = "http"
    private const val AUTHORITY_PREFIX = "transitcard-ai"

    /**
     * Уникальный для проекта authority: origin webview разных проектов не совпадает,
     * поэтому общий профиль Chromium не смешивает их cache/localStorage/cookies.
     */
    fun authorityFor(projectKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((projectKey.ifBlank { "default" }).toByteArray(StandardCharsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(16)
        return "$AUTHORITY_PREFIX-$hex"
    }

    /**
     * Уникальный путь страницы на каждый экземпляр webview: закешированный HTML
     * с мостом `window.__tcSend` другого окна не может быть переиспользован.
     */
    fun pagePath(): String = "/index-${UUID.randomUUID()}.html"

    fun indexUrl(authority: String, pagePath: String): String =
        "$PROTOCOL://$authority/${pagePath.trimStart('/')}"

    fun indexHtml(bridgeScript: String): String {
        val index = readText("index.html")
            ?: return fallbackHtml("Webview не собран: выполните npm install && npm run build в каталоге webview/.")
        if (!hasAsset("assets/app.js") || !hasAsset("assets/index.css")) {
            return fallbackHtml("Не удалось загрузить ассеты webview из ресурсов плагина.")
        }
        return if (index.contains("</head>")) {
            index.replaceFirst("</head>", "$bridgeScript</head>")
        } else {
            bridgeScript + index
        }
    }

    fun openStream(path: String): InputStream? {
        val normalized = "/webview/${path.trimStart('/')}"
        return WebviewAssets::class.java.getResourceAsStream(normalized)
    }

    fun bytes(path: String): ByteArray? =
        openStream(path)?.use { it.readBytes() }

    fun readText(path: String): String? =
        bytes(path)?.toString(StandardCharsets.UTF_8)

    fun hasAsset(path: String): Boolean =
        openStream(path)?.use { true } ?: false

    fun streamOf(bytes: ByteArray): InputStream =
        ByteArrayInputStream(bytes)

    fun fallbackHtml(message: String): String = """
        <!doctype html>
        <html>
        <head><meta charset="utf-8"><style>
          body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; padding: 16px; color: #d4d4d4; background: #2b2b2b; }
        </style></head>
        <body><h3>AI Chat</h3><p>$message</p></body>
        </html>
    """.trimIndent()
}
