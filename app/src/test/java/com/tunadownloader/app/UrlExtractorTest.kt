package com.tunadownloader.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
