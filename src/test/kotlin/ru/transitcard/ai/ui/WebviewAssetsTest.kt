package ru.transitcard.ai.ui

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebviewAssetsTest {
    @Test
    fun `serves separate html js and css assets from classpath`() {
        val html = WebviewAssets.indexHtml("<script>window.__tcSend=function(){}</script>")
        assertTrue("Built webview should be present", html.contains("id=\"app\""))
        assertTrue("HTML should keep external JS", html.contains("src=\"./assets/app.js\""))
        assertTrue("HTML should keep external CSS", html.contains("href=\"./assets/index.css\""))
        assertTrue("Bridge script should be injected", html.contains("window.__tcSend"))

        assertNotNull("app.js should be on classpath", WebviewAssets.bytes("assets/app.js"))
        assertNotNull("index.css should be on classpath", WebviewAssets.bytes("assets/index.css"))
        assertTrue(WebviewAssets.hasAsset("assets/app.js"))
        assertTrue(WebviewAssets.hasAsset("assets/index.css"))
    }

    @Test
    fun `authority is unique per project and safe for url`() {
        val first = WebviewAssets.authorityFor("/Users/me/projects/one")
        val second = WebviewAssets.authorityFor("/Users/me/projects/two")
        assertNotEquals(first, second)
        assertTrue(first, Regex("""transitcard-ai-[0-9a-f]{16}""").matches(first))
        assertNotEquals(first, WebviewAssets.authorityFor(""))
    }

    @Test
    fun `page path is unique per instance and index url resolves under project authority`() {
        val authority = WebviewAssets.authorityFor("/Users/me/projects/one")
        val firstPage = WebviewAssets.pagePath()
        val secondPage = WebviewAssets.pagePath()
        assertNotEquals(firstPage, secondPage)
        assertTrue(firstPage.startsWith("/index-"))
        assertTrue(firstPage.endsWith(".html"))
        val url = WebviewAssets.indexUrl(authority, firstPage)
        assertTrue(url.startsWith("http://$authority/index-"))
        assertTrue(url.endsWith(".html"))
    }
}
