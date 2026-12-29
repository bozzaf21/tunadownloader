package com.tunadownloader.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    fun normalizesAndUnescapesMediaUrls() {
        assertEquals(
            "https://cdn.example.com/v/1.m3u8?a=1&b=2",
            normalizeMediaUrl("""https:\/\/cdn.example.com\/v\/1.m3u8?a\u003d1\u0026b=2""")
        )
        assertNull(normalizeMediaUrl("blob:https://example.com/abc-123"))
        assertNull(normalizeMediaUrl("data:video/mp4;base64,AAAA"))
    }

    @Test
    fun extractsOriginFromUrl() {
        assertEquals("https://example.com", originFromUrl("https://example.com/watch?v=1"))
        assertEquals("http://localhost:8080", originFromUrl("http://localhost:8080/video"))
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
    fun extractsJsonLdVideoObjectContentUrl() {
        val html = """
            <html><head>
            <script type="application/ld+json">
            {"@context":"https://schema.org","@type":"VideoObject","contentUrl":"https:\/\/cdn.example.com\/movie.mp4?t=1\u0026q=hd"}
            </script>
            </head></html>
        """.trimIndent()
        val urls = extractJsonLdMediaUrls(html)
        assertEquals(listOf("https://cdn.example.com/movie.mp4?t=1&q=hd"), urls)
        assertEquals(listOf("https://cdn.example.com/movie.mp4?t=1&q=hd"), extractAllMediaUrlsFromHtml(html))
    }

    @Test
    fun detectsMediaExtensionFromMagicBytesAndRejectsHtmlOrJson() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)
        val gif89 = "GIF89a\u0001\u0000\u0001\u0000".toByteArray(Charsets.ISO_8859_1)
        val gif87 = "GIF87a\u0001\u0000\u0001\u0000".toByteArray(Charsets.ISO_8859_1)
        val mp4 = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x00, 0x00, 0x00)
        val ts = ByteArray(189).apply {
            this[0] = 0x47
            this[188] = 0x47
        }
        val html = "<!DOCTYPE html>".toByteArray()
        val json = """{"error":"forbidden"}""".toByteArray()

        assertEquals("jpg", detectMediaExtension(jpeg, "application/octet-stream"))
        assertEquals("png", detectMediaExtension(png, "application/octet-stream"))
        assertEquals("webp", detectMediaExtension(webp, "application/octet-stream"))
        assertEquals("gif", detectMediaExtension(gif89, "application/octet-stream"))
        assertEquals("gif", detectMediaExtension(gif87, "application/octet-stream"))
        assertEquals("gif", detectMediaExtension(byteArrayOf(0x01, 0x02), "image/gif"))
        assertEquals("mp4", detectMediaExtension(mp4, "application/octet-stream"))
        assertEquals("webm", detectMediaExtension(webm, "application/octet-stream"))
        assertEquals("ts", detectMediaExtension(ts, "application/octet-stream"))
        assertNull(detectMediaExtension(html, "text/html"))
        assertNull(detectMediaExtension(json, "application/json"))
        assertNull(detectMediaExtension(json, "application/octet-stream"))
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
    fun identifiesVideoStreamUrlsAndFiltersAdsAndTrackers() {
        assertTrue(isVideoStreamUrl("https://cdn.example.com/hls/master.m3u8?token=abc"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/dash/stream.mpd"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/video/1080p.mp4"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/video/clip.webm"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/video/clip.mov"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/video/seg.m4s"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/video/seg.ts"))
        assertTrue(isVideoStreamUrl("https://cdn.example.com/stream", "application/vnd.apple.mpegurl"))

        assertFalse(isVideoStreamUrl("https://cdn.example.com/thumb.jpg"))
        assertFalse(isVideoStreamUrl("https://doubleclick.net/ads/promo.mp4"))
        assertFalse(isVideoStreamUrl("https://cdn.exoclick.com/banner/video.mp4"))
        assertFalse(isVideoStreamUrl("https://cdn.example.com/preview/clip.mp4"))
        assertFalse(isVideoStreamUrl("https://cdn.example.com/vast/midroll.mp4"))
        assertFalse(isVideoStreamUrl("https://cdn.example.com/analytics/beacon.mp4"))
    }

    @Test
    fun ranksCandidatesMasterHlsOverDashOverVariantOverDirectOverImage() {
        val ranked = rankMediaCandidates(
            listOf(
                MediaCandidate("https://cdn.example.com/photo.jpg"),
                MediaCandidate("https://cdn.exoclick.com/banner.mp4"),
                MediaCandidate("https://cdn.example.com/seg1.ts"),
                MediaCandidate("https://cdn.example.com/video.webm"),
                MediaCandidate("https://cdn.example.com/video.mp4"),
                MediaCandidate("https://cdn.example.com/720p.m3u8"),
                MediaCandidate("https://cdn.example.com/stream.mpd"),
                MediaCandidate("https://cdn.example.com/master.m3u8")
            )
        )
        assertEquals(
            listOf(
                "https://cdn.example.com/master.m3u8",
                "https://cdn.example.com/stream.mpd",
                "https://cdn.example.com/720p.m3u8",
                "https://cdn.example.com/video.mp4",
                "https://cdn.example.com/video.webm",
                "https://cdn.example.com/seg1.ts",
                "https://cdn.example.com/photo.jpg"
            ),
            ranked.map { it.url }
        )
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
    fun detectsDrmHintsForCommonSystems() {
        assertNotNull(detectDrmHint("ERROR: This video uses Widevine DRM"))
        assertNotNull(detectDrmHint("urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95"))
        assertNotNull(detectDrmHint("skd://key.example.com/fairplay"))
        assertNotNull(detectDrmHint("#EXT-X-KEY:METHOD=SAMPLE-AES"))
        assertNull(detectDrmHint("HTTP Error 403: Forbidden"))
    }

    @Test
    fun detectsFacebookPhotoUrlsWithoutMatchingVideos() {
        assertTrue(isFacebookPhotoUrl("https://www.facebook.com/share/p/18kMUZ8ywW/"))
        assertTrue(isFacebookPhotoUrl("https://www.facebook.com/photo?fbid=123"))
        assertFalse(isFacebookPhotoUrl("https://www.facebook.com/share/r/abc123/"))
        assertFalse(isFacebookPhotoUrl("https://www.facebook.com/share/v/abc123/"))
        assertFalse(isFacebookPhotoUrl("https://www.facebook.com/reel/123456"))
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

    @Test
    fun mapsDomainScopedCookieFilesWithoutCrossDomainLeakage() {
        assertEquals("ig_cookies.txt", resolveCookieFileNameForUrl("https://www.instagram.com/reel/abc/"))
        assertEquals("fb_cookies.txt", resolveCookieFileNameForUrl("https://m.facebook.com/watch/?v=1"))
        assertEquals("tiktok_cookies.txt", resolveCookieFileNameForUrl("https://vt.tiktok.com/ZSGcGU51Y/"))
        assertEquals("x_cookies.txt", resolveCookieFileNameForUrl("https://x.com/user/status/123/photo/1"))
        assertEquals("x_cookies.txt", resolveCookieFileNameForUrl("https://twitter.com/user/status/123"))
        assertNull(resolveCookieFileNameForUrl("https://pin.it/4zLDBJMYA"))
        assertNull(resolveCookieFileNameForUrl("https://viet69.be/video/123"))
    }

    @Test
    fun classifiesHttp400AndBotBlockWithoutMislabelingAsDrm() {
        assertNull(detectDrmHint("HTTP Error 400: Bad Request (no impersonate target is available)"))
        val botMsg = classifyDownloadError("WARNING: no impersonate target is available\nERROR: HTTP Error 400: Bad Request")
        assertNotNull(botMsg)
        assertFalse(botMsg!!.contains("DRM"))
        assertTrue(classifyDownloadError("ERROR: No video could be found in this tweet")!!.contains("không chứa video"))
        assertTrue(classifyDownloadError("ERROR: Requested format is not available")!!.contains("định dạng"))
        assertTrue(classifyDownloadError("ERROR: This video is DRM protected")!!.contains("DRM"))
    }

    @Test
    fun cleansTikTokTrackingQueryParams() {
        assertEquals(
            "https://www.tiktok.com/@creator/video/7400000000000000000",
            cleanTikTokUrl("https://www.tiktok.com/@creator/video/7400000000000000000/?_r=1&_t=abc123")
        )
    }

    @Test
    fun parsesTikWmResponseForVideoAndSlideshow() {
        val videoJson = """{"code":0,"data":{"hdplay":"https:\/\/cdn.tikwm.com\/hd.mp4","play":"https:\/\/cdn.tikwm.com\/sd.mp4"}}"""
        val vRes = parseTikWmResponse(videoJson)
        assertEquals("https://cdn.tikwm.com/hd.mp4", vRes.videoUrl)
        assertTrue(vRes.imageUrls.isEmpty())

        val slideJson = """{"code":0,"data":{"images":["https:\/\/cdn.tikwm.com\/1.jpg","https:\/\/cdn.tikwm.com\/2.jpg"]}}"""
        val sRes = parseTikWmResponse(slideJson)
        assertEquals(listOf("https://cdn.tikwm.com/1.jpg", "https://cdn.tikwm.com/2.jpg"), sRes.imageUrls)
    }

    @Test
    fun extractsTweetPhotoRefAndParsesFxTwitterPhotosAsOrig() {
        val ref = extractTweetStatusRef("https://x.com/alice/status/123456789/photo/1")
        assertNotNull(ref)
        assertEquals("alice", ref!!.username)
        assertEquals("123456789", ref.tweetId)
        assertTrue(ref.isPhotoUrl)

        val fxJson = """{"tweet":{"media":{"photos":[{"url":"https://pbs.twimg.com/media/AbCdEf.jpg?name=large"}]}}}"""
        assertEquals(
            listOf("https://pbs.twimg.com/media/AbCdEf.jpg?name=orig"),
            parseFxTwitterPhotosFromJson(fxJson)
        )
        assertEquals(
            "https://pbs.twimg.com/media/XyZ.jpg?name=orig",
            normalizeTwitterImageUrl("https://pbs.twimg.com/media/XyZ.jpg")
        )
    }

    @Test
    fun handlesPinterestUrlsUpgradesToOriginalsAndScopesRelayJson() {
        assertTrue(isPinterestUrl("https://pin.it/4zLDBJMYA"))
        assertEquals("987654321", extractPinterestPinId("https://www.pinterest.com/pin/987654321/"))
        assertEquals(
            "https://www.pinterest.com/pin/1112741020465095001/" to "1112741020465095001",
            normalizePinterestUrl("https://www.pinterest.com/pin/1112741020465095001/sent/?invite_code=abc&sender=999")
        )
        assertEquals(
            "https://www.pinterest.com/alice/decor-ideas/" to null,
            normalizePinterestUrl("https://www.pinterest.com/alice/decor-ideas/?sfo=1")
        )
        assertTrue(isPinterestBoardUrl("https://www.pinterest.com/alice/decor-ideas/"))
        assertFalse(isPinterestBoardUrl("https://www.pinterest.com/pin/987654321/"))
        assertEquals(
            "https://i.pinimg.com/originals/ab/cd/ef.jpg",
            upgradePinterestImageUrl("https://i.pinimg.com/736x/ab/cd/ef.jpg")
        )

        val html = """
            <script data-relay-response="true">{"data":{"id":"111","url":"https://related.example/a.m3u8"}}</script>
            <script data-relay-response="true">{"data":{"id":"987654321","images":{"orig":{"url":"https://i.pinimg.com/originals/1/2/3.jpg"}}}}</script>
        """.trimIndent()
        val blocks = extractPinterestScriptJsonBlocks(html, "987654321")
        assertEquals(1, blocks.size)
        assertTrue(blocks[0].contains("987654321"))
        assertFalse(blocks[0].contains("related.example"))
    }

    @Test
    fun blocksWordpressThumbnailsAndImagesInVideoOnlyHtmlExtraction() {
        val html = """
            <meta property="og:image" content="https://viet69.be/wp-content/uploads/2026/01/thumb.jpg" />
            <img src="https://viet69.be/wp-content/uploads/2026/01/poster.webp" />
        """.trimIndent()
        assertTrue(isImageOrThumbnailUrl("https://viet69.be/wp-content/uploads/2026/01/thumb.jpg"))
        assertTrue(extractAllMediaUrlsFromHtml(html, allowImageOutput = false).isEmpty())
    }
}
