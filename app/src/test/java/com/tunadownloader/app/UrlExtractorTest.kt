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

    @Test
    fun detectsMediaExtensionFromMagicBytesAndRejectsHtml() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val mp4 = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val html = "<!DOCTYPE html>".toByteArray()

        assertEquals("jpg", detectMediaExtension(jpeg, "application/octet-stream"))
        assertEquals("mp4", detectMediaExtension(mp4, "application/octet-stream"))
        assertNull(detectMediaExtension(html, "text/html"))
    }

    @Test
    fun extractsCookieValueByName() {
        val header = "sessionid=abc; csrftoken=tok123; ds_user_id=99"
        assertEquals("tok123", extractCookieValue(header, "csrftoken"))
        assertNull(extractCookieValue(header, "missing"))
    }

    @Test
    fun extractsMultipleOgImagesFromHtml() {
        val html = """
            <meta property="og:image" content="https://cdn.example.com/1.jpg?a=1&amp;b=2" />
            <meta property="og:image" content="https://cdn.example.com/2.jpg" />
        """.trimIndent()
        assertEquals(
            listOf("https://cdn.example.com/1.jpg?a=1&b=2", "https://cdn.example.com/2.jpg"),
            extractAllMediaUrlsFromHtml(html)
        )
    }

    @Test
    fun identifiesVideoStreamUrlsAndIgnoresAdsOrImages() {
        assertTrue(isVideoStreamUrl("https://cdn.example.com/hls/master.m3u8?token=abc"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/video/1080p.mp4"))
        assertEquals(false, isVideoStreamUrl("https://cdn.example.com/thumb.jpg"))
        assertEquals(false, isVideoStreamUrl("https://doubleclick.net/ads/promo.mp4"))
        assertEquals(false, isVideoStreamUrl("https://cdn.exoclick.com/banner/video.mp4"))
        assertEquals(false, isVideoStreamUrl("https://cdn.example.com/preview/clip.mp4"))
    }

    @Test
    fun selectsHlsMasterOverRandomMp4() {
        val picked = selectBestVideoStreamUrl(
            listOf(
                "https://cdn.exoclick.com/banner.mp4",
                "https://cdn.example.com/intro.mp4",
                "https://stream.example.com/hls/master.m3u8?t=1"
            )
        )
        assertEquals("https://stream.example.com/hls/master.m3u8?t=1", picked)
    }

    @Test
    fun detectsFacebookPhotoUrlsWithoutMatchingVideos() {
        assertTrue(isFacebookPhotoUrl("https://www.facebook.com/share/p/18kMUZ8ywW/"))
        assertTrue(isFacebookPhotoUrl("https://www.facebook.com/photo?fbid=123"))
        assertEquals(false, isFacebookPhotoUrl("https://www.facebook.com/share/r/abc123/"))
        assertEquals(false, isFacebookPhotoUrl("https://www.facebook.com/share/v/abc123/"))
        assertEquals(false, isFacebookPhotoUrl("https://www.facebook.com/reel/123456"))
    }

    @Test
    fun stripsFakePngHeadersAcrossMultipleTsSegments() {
        fun makeTsSegment(count: Int, fill: Byte): ByteArray {
            val seg = ByteArray(count * 188)
            for (i in 0 until count) {
                seg[i * 188] = 0x47.toByte()
                seg[i * 188 + 1] = fill
            }
            return seg
        }
        val fakePngWithDecoy = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val seg1 = makeTsSegment(3, 1)
        val seg2 = makeTsSegment(3, 2)
        val combined = fakePngWithDecoy + seg1 + fakePngWithDecoy + seg2

        val out = java.io.ByteArrayOutputStream()
        stripFakeHeadersFromTsStream(combined.inputStream(), out)
        val cleaned = out.toByteArray()

        assertEquals(seg1.size + seg2.size, cleaned.size)
        assertEquals(0x47.toByte(), cleaned[0])
        assertEquals(1.toByte(), cleaned[1])
        assertEquals(2.toByte(), cleaned[seg1.size + 1])
    }
}
