package com.tunadownloader.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlExtractorTest {

    @Test
    fun extractsUrlFromSharedText() {
        val text = "Xem video này nhé https://vt.tiktok.com/ZSYabc123/ hay lắm!"
        assertEquals("https://vt.tiktok.com/ZSYabc123/", extractUrl(text))
    }

    @Test
    fun trimsTrailingPunctuation() {
        val text = "Link: (https://www.instagram.com/reel/abc123/)."
        assertEquals("https://www.instagram.com/reel/abc123/", extractUrl(text))
    }

    @Test
    fun returnsNullWhenNoUrl() {
        assertNull(extractUrl("Không có link nào ở đây"))
    }

    @Test
    fun convertsCookieHeaderToNetscapeFormat() {
        val netscape = cookiesToNetscape("sessionid=abc123; csrftoken=xyz")
        assertTrue(netscape.contains(".instagram.com\tTRUE\t/\tTRUE\t2147483647\tsessionid\tabc123"))
        assertTrue(netscape.contains(".instagram.com\tTRUE\t/\tTRUE\t2147483647\tcsrftoken\txyz"))
    }

    @Test
    fun extractsInstagramShortcodeAndConvertsToMediaId() {
        val shortcode = extractInstagramShortcode("https://www.instagram.com/p/Dg0BX7YREfb/?igsh=abc")
        assertEquals("Dg0BX7YREfb", shortcode)
        assertEquals("4049868007265290203", instagramShortcodeToMediaId("Dg0BX7YREfb"))
    }

    @Test
    fun extractsOgImageAndUnescapesAmpersand() {
        val html = """<meta property="og:image" content="https://cdn.example.com/a.jpg?x=1&amp;y=2" />"""
        assertEquals("https://cdn.example.com/a.jpg?x=1&y=2", extractMediaUrlFromHtml(html))
    }
}
