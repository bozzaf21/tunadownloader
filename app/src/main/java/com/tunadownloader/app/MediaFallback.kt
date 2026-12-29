package com.tunadownloader.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

data class FallbackResult(
    val files: List<File> = emptyList(),
    val streamUrl: String? = null,
    val cookieHeader: String? = null,
    val referer: String? = null,
    val origin: String? = null,
    val userAgent: String? = null,
    val drmHint: String? = null,
    val note: String? = null,
    val branch: String = "fallback",
    val resolvedUrl: String? = null,
    val allowImageOutput: Boolean = true,
    val trace: String? = null,
    val needsInteractive: Boolean = false
)

private data class SniffOutcome(
    val candidates: List<MediaCandidate> = emptyList(),
    val cookieHeader: String? = null,
    val referer: String? = null,
    val origin: String? = null,
    val userAgent: String? = null,
    val drmHint: String? = null,
    val trace: String? = null,
    val needsInteractive: Boolean = false
)

/**
 * Multi-tier fallback media extractor & downloader when yt-dlp fails:
 * Tier 1: Platform-specific extractors (Instagram API, Pinterest scoped JSON, FxTwitter API, TikWM API)
 * Tier 2: WebView deep sniffer (JS fetch/XHR/video.src/MutationObserver hooks + iframe/JSON-LD/player configs + shouldInterceptRequest)
 * Tier 3: Direct HTTP HTML + JSON-LD extraction with strict video-only filtering when allowImageOutput=false
 */
class MediaFallback(private val context: Context) {

    /** Resolves HTTP redirects (e.g. pin.it, vt.tiktok.com, vm.tiktok.com) and cleans TikTok tracking params. */
    fun resolveRedirectUrl(rawUrl: String): String {
        var current = rawUrl
        runCatching {
            repeat(6) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("User-Agent", DEFAULT_USER_AGENT)
                }
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (code in 300..399 && !loc.isNullOrBlank()) {
                    current = URL(URL(current), loc).toString()
                } else {
                    return@runCatching
                }
            }
        }
        return when {
            isTikTokUrl(current) -> cleanTikTokUrl(current)
            isPinterestUrl(current) -> normalizePinterestUrl(current).first
            else -> current
        }
    }

    /** Downloads X/Twitter post photos via FxTwitter public API at original resolution (name=orig). */
    suspend fun tryFxTwitterPhotos(pageUrl: String, downloadDir: File): FallbackResult {
        val ref = extractTweetStatusRef(pageUrl) ?: return FallbackResult()
        val apiUrl = "https://api.fxtwitter.com/${ref.username}/status/${ref.tweetId}"
        val json = runCatching {
            fetchText(apiUrl, null, mapOf("User-Agent" to DEFAULT_USER_AGENT))
        }.getOrNull() ?: return FallbackResult()
        val photoUrls = parseFxTwitterPhotosFromJson(json)
        if (photoUrls.isEmpty()) return FallbackResult()
        val files = downloadFilesParallel(
            urls = photoUrls,
            cookieHeader = null,
            downloadDir = downloadDir,
            extraHeaders = mapOf("Referer" to "https://x.com/"),
            allowImageOutput = true
        )
        return if (files.isNotEmpty()) {
            FallbackResult(
                files = files,
                branch = "fxtwitter",
                resolvedUrl = pageUrl,
                allowImageOutput = true
            )
        } else {
            FallbackResult()
        }
    }

    /** Downloads TikTok video (no watermark) or slideshow images via TikWM API fallback. */
    suspend fun tryTikWmApi(pageUrl: String, downloadDir: File): FallbackResult {
        val cleanUrl = cleanTikTokUrl(pageUrl)
        val encoded = java.net.URLEncoder.encode(cleanUrl, "UTF-8")
        val apiUrl = "https://www.tikwm.com/api/?url=$encoded"
        val json = runCatching {
            fetchText(apiUrl, null, mapOf("User-Agent" to DEFAULT_USER_AGENT))
        }.getOrNull() ?: return FallbackResult()
        val parsed = parseTikWmResponse(json)
        if (parsed.imageUrls.isNotEmpty()) {
            val files = downloadFilesParallel(
                urls = parsed.imageUrls,
                cookieHeader = null,
                downloadDir = downloadDir,
                extraHeaders = mapOf("Referer" to "https://www.tiktok.com/"),
                allowImageOutput = true
            )
            if (files.isNotEmpty()) {
                return FallbackResult(
                    files = files,
                    branch = "tikwm-photos",
                    resolvedUrl = cleanUrl,
                    allowImageOutput = true
                )
            }
        }
        val videoUrl = parsed.videoUrl
        if (!videoUrl.isNullOrBlank()) {
            val file = downloadFile(
                mediaUrl = videoUrl,
                cookieHeader = null,
                downloadDir = downloadDir,
                extraHeaders = mapOf("Referer" to "https://www.tiktok.com/"),
                allowImageOutput = false
            )
            if (file != null) {
                return FallbackResult(
                    files = listOf(file),
                    branch = "tikwm-mp4",
                    resolvedUrl = cleanUrl,
                    allowImageOutput = false
                )
            }
            return FallbackResult(
                streamUrl = videoUrl,
                referer = "https://www.tiktok.com/",
                origin = "https://www.tiktok.com",
                userAgent = DEFAULT_USER_AGENT,
                branch = "tikwm-stream",
                resolvedUrl = cleanUrl,
                allowImageOutput = false
            )
        }
        return FallbackResult()
    }

    /**
     * Fetches clean Pin JSON directly from Pinterest's public PinResource/get endpoint.
     * Warms up csrftoken + session cookies from /pin/{id}/ first (bare requests return HTTP 403).
     * Returns Triple(httpCodeOrErr, data, htmlFallback) for PinTrace diagnostics and HTML reuse.
     */
    private fun fetchPinterestPinJson(pinId: String): Triple<String, JSONObject?, String?> {
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val pinUrl = "https://www.pinterest.com/pin/$pinId/"
        var cookieHeader = runCatching { CookieManager.getInstance().getCookie(pinUrl) }.getOrNull()
        var fetchedHtml: String? = null

        // Step 1: Warm up cookies (csrftoken, _pinterest_sess) via GET /pin/{id}/
        runCatching {
            val conn = openConnection(
                pinUrl,
                cookieHeader,
                mapOf("User-Agent" to ua, "Accept-Language" to "en-US,en;q=0.9")
            )
            val code = conn.responseCode
            val setCookies = conn.headerFields.entries
                .filter { it.key != null && it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value.orEmpty() }
            val merged = linkedMapOf<String, String>()
            cookieHeader?.split(';')?.forEach { part ->
                val idx = part.indexOf('=')
                if (idx > 0) merged[part.substring(0, idx).trim()] = part.substring(idx + 1).trim()
            }
            setCookies.forEach { sc ->
                val kv = sc.substringBefore(';')
                val idx = kv.indexOf('=')
                if (idx > 0) merged[kv.substring(0, idx).trim()] = kv.substring(idx + 1).trim()
            }
            if (merged.isNotEmpty()) {
                cookieHeader = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
            }
            if (code in 200..299) {
                fetchedHtml = conn.inputStream.bufferedReader().use { it.readText() }
            }
        }

        val csrf = extractCookieValue(cookieHeader, "csrftoken")
        var status = "0"
        val data = runCatching {
            val dataParam = """{"options":{"id":"$pinId","field_set_key":"unauth_react_main_pin"}}"""
            val apiUrl = "https://www.pinterest.com/resource/PinResource/get/" +
                "?source_url=${java.net.URLEncoder.encode("/pin/$pinId/", "UTF-8")}" +
                "&data=${java.net.URLEncoder.encode(dataParam, "UTF-8")}"
            val apiHeaders = buildMap {
                put("User-Agent", ua)
                put("Accept", "application/json, text/javascript, */*; q=0.01")
                put("X-Requested-With", "XMLHttpRequest")
                put("X-Pinterest-AppState", "active")
                put("X-Pinterest-Source-Url", "/pin/$pinId/")
                put("X-Pinterest-PWS-Handler", "www/pin/[id].js")
                put("Referer", pinUrl)
                if (!csrf.isNullOrBlank()) put("X-CSRFToken", csrf)
            }
            val conn = openConnection(apiUrl, cookieHeader, apiHeaders)
            val code = conn.responseCode
            status = code.toString()
            if (code in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body).optJSONObject("resource_response")?.optJSONObject("data")
            } else {
                null
            }
        }.onFailure {
            status = "err:${it.javaClass.simpleName}"
        }.getOrNull()
        return Triple(status, data, fetchedHtml)
    }

    /** Public widget API fallback (no CSRF required). Returns (httpCodeOrErr, pinJson). */
    private fun fetchPinterestPidgets(pinId: String): Pair<String, JSONObject?> {
        var status = "0"
        val pin = runCatching {
            val apiUrl = "https://api.pinterest.com/v3/pidgets/pins/info/?pin_ids=$pinId"
            val conn = openConnection(
                apiUrl,
                null,
                mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            )
            val code = conn.responseCode
            status = code.toString()
            if (code in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body).optJSONObject("data")?.optJSONArray("pins")?.optJSONObject(0)
            } else {
                null
            }
        }.onFailure {
            status = "err:${it.javaClass.simpleName}"
        }.getOrNull()
        return status to pin
    }

    /**
     * Pinterest extractor: follows pin.it redirects, normalizes /sent/ URLs to /pin/{id}/,
     * tries PinResource/get (with CSRF warmup) -> Pidgets API -> scoped HTML script JSON -> i.pinimg.com og:image.
     * Downloads /originals/ with .png/.webp/original-URL fallback and attaches full PinTrace.
     */
    suspend fun tryPinterest(pageUrl: String, downloadDir: File): FallbackResult {
        val rawResolved = resolveRedirectUrl(pageUrl)
        val (resolved, pinId) = normalizePinterestUrl(rawResolved)
        val isBoard = isPinterestBoardUrl(resolved)

        var warmedHtml: String? = null
        var resourceTrace = "skip"
        var pidgetsTrace = "skip"
        var htmlTrace = "skip"
        var parsed = PinterestMediaResult()

        // 1. Fast-path: PinResource/get JSON API
        if (pinId != null) {
            val (code, apiData, html) = fetchPinterestPinJson(pinId)
            warmedHtml = html
            if (apiData != null) {
                parsed = extractFromPinterestPinNode(apiData).let { res ->
                    res.copy(source = res.source.replace("pinterest-", "pinterest-api-"))
                }
            }
            resourceTrace = "$code(${parsed.mediaUrls.size})"
        }

        // 2. Fallback: public Pidgets widget API
        if (parsed.mediaUrls.isEmpty() && pinId != null) {
            val (code, pidgetPin) = fetchPinterestPidgets(pinId)
            if (pidgetPin != null) {
                parsed = extractFromPinterestPinNode(pidgetPin).let { res ->
                    res.copy(source = res.source.replace("pinterest-", "pinterest-pidgets-"))
                }
            }
            pidgetsTrace = "$code(${parsed.mediaUrls.size})"
        }

        // 3. Fallback: scoped <script> JSON blocks (plus i.pinimg.com og:image last resort) from cleaned HTML
        if (parsed.mediaUrls.isEmpty()) {
            val html = warmedHtml ?: run {
                val cookieHeader = runCatching { CookieManager.getInstance().getCookie(resolved) }.getOrNull()
                val headers = buildHeaders(resolved, originFromUrl(resolved), DEFAULT_USER_AGENT)
                runCatching { fetchText(resolved, cookieHeader, headers) }.getOrNull()
            }
            if (!html.isNullOrBlank()) {
                val blocks = extractPinterestScriptJsonBlocks(html, pinId)
                parsed = extractPinterestMediaFromBlocks(blocks, pinId, isBoard)
                if (parsed.mediaUrls.isEmpty() && !isBoard) {
                    val ogImg = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["'](https://i\.pinimg\.com/[^"']+)["']""", RegexOption.IGNORE_CASE)
                        .find(html)?.groupValues?.getOrNull(1)?.let { normalizeMediaUrl(it) }
                    if (ogImg != null) {
                        parsed = PinterestMediaResult(listOf(ogImg), isVideo = false, source = "pinterest-og")
                    }
                }
                htmlTrace = "ok(${parsed.mediaUrls.size},blk=${blocks.size})"
            } else {
                htmlTrace = "empty"
            }
        }

        if (parsed.mediaUrls.isEmpty()) {
            val trace = "PinTrace: resource=$resourceTrace | pidgets=$pidgetsTrace | html=$htmlTrace | dl=skip"
            return FallbackResult(resolvedUrl = resolved, branch = "pinterest-api", trace = trace)
        }

        if (parsed.isVideo) {
            val stream = parsed.mediaUrls.first()
            val trace = "PinTrace: resource=$resourceTrace | pidgets=$pidgetsTrace | html=$htmlTrace | video=1"
            return FallbackResult(
                streamUrl = stream,
                referer = resolved,
                origin = originFromUrl(resolved),
                userAgent = DEFAULT_USER_AGENT,
                branch = parsed.source,
                resolvedUrl = resolved,
                allowImageOutput = false,
                trace = trace
            )
        }

        // Download /originals/ with automatic .png / .webp / original-URL fallback on HTTP 404
        val dlStatuses = java.util.concurrent.CopyOnWriteArrayList<String>()
        val files = coroutineScope {
            parsed.mediaUrls.distinct().map { originalUrl ->
                async(Dispatchers.IO) {
                    val dlHeaders = buildHeaders("https://www.pinterest.com/", "https://www.pinterest.com", DEFAULT_USER_AGENT)
                    val candidates = buildList {
                        val upgraded = upgradePinterestImageUrl(originalUrl)
                        add(upgraded)
                        if (upgraded.contains("/originals/", true)) {
                            val base = upgraded.substringBefore('?').substringBeforeLast('.')
                            val q = if (upgraded.contains('?')) "?" + upgraded.substringAfter('?') else ""
                            listOf(".png", ".webp", ".jpg").forEach { ext ->
                                val alt = "$base$ext$q"
                                if (alt != upgraded) add(alt)
                            }
                        }
                        if (originalUrl != upgraded) add(originalUrl)
                    }.distinct()

                    var picked: File? = null
                    for (cand in candidates) {
                        val file = downloadFile(cand, null, downloadDir, dlHeaders, allowImageOutput = true)
                        if (file != null) {
                            picked = file
                            dlStatuses.add("ok")
                            break
                        }
                    }
                    if (picked == null) dlStatuses.add("fail")
                    picked
                }
            }.awaitAll().filterNotNull()
        }
        val dlTrace = dlStatuses.joinToString(",")
        val trace = "PinTrace: resource=$resourceTrace | pidgets=$pidgetsTrace | html=$htmlTrace | dl=$dlTrace"
        return if (files.isNotEmpty()) {
            FallbackResult(
                files = files,
                branch = parsed.source,
                resolvedUrl = resolved,
                allowImageOutput = true,
                trace = trace
            )
        } else {
            FallbackResult(resolvedUrl = resolved, branch = parsed.source, trace = trace)
        }
    }

    private fun extractPinterestMediaFromBlocks(blocks: List<String>, pinId: String?, isBoard: Boolean): PinterestMediaResult {
        for (raw in blocks) {
            val root = runCatching { JSONTokener(raw).nextValue() }.getOrNull() ?: continue
            if (pinId != null) {
                val pinNode = findPinterestPinNode(root, pinId)
                if (pinNode != null) {
                    val res = extractFromPinterestPinNode(pinNode)
                    if (res.mediaUrls.isNotEmpty()) return res
                }
            } else if (isBoard) {
                val boardUrls = linkedSetOf<String>()
                collectBoardPinImages(root, boardUrls)
                if (boardUrls.isNotEmpty()) {
                    return PinterestMediaResult(mediaUrls = boardUrls.toList(), isVideo = false, source = "pinterest-board")
                }
            }
        }
        return PinterestMediaResult()
    }

    private fun findPinterestPinNode(node: Any?, pinId: String): JSONObject? {
        when (node) {
            is JSONObject -> {
                val id = node.optString("id")
                val hasMedia = node.has("carousel_data") || node.has("carouselData") ||
                    node.has("story_pin_data") || node.has("videos") ||
                    node.has("images") || node.has("imageSpec_orig")
                if (id == pinId && hasMedia) return node

                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val lower = key.lowercase()
                    if (lower.contains("related") || lower.contains("recommend")) continue
                    val found = findPinterestPinNode(node.opt(key), pinId)
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findPinterestPinNode(node.opt(i), pinId)
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun extractFromPinterestPinNode(pin: JSONObject): PinterestMediaResult {
        // 1. Carousel Pin
        val carouselUrls = linkedSetOf<String>()
        val slots = pin.optJSONObject("carousel_data")?.optJSONArray("carousel_slots")
            ?: pin.optJSONObject("carouselData")?.optJSONArray("carouselSlots")
        if (slots != null && slots.length() > 0) {
            for (i in 0 until slots.length()) {
                val slot = slots.optJSONObject(i) ?: continue
                extractPinterestOrigImage(slot)?.let { carouselUrls.add(it) }
            }
            if (carouselUrls.isNotEmpty()) {
                return PinterestMediaResult(carouselUrls.toList(), isVideo = false, source = "pinterest-carousel")
            }
        }

        // 2. Idea / Story Pin
        val storyImages = linkedSetOf<String>()
        val storyVideos = linkedSetOf<String>()
        val pages = pin.optJSONObject("story_pin_data")?.optJSONArray("pages")
            ?: pin.optJSONObject("storyPinData")?.optJSONArray("pages")
        if (pages != null && pages.length() > 0) {
            for (i in 0 until pages.length()) {
                val page = pages.optJSONObject(i) ?: continue
                val blocks = page.optJSONArray("blocks") ?: continue
                for (j in 0 until blocks.length()) {
                    val block = blocks.optJSONObject(j) ?: continue
                    val vid = extractPinterestBestVideo(block.optJSONObject("video"))
                    if (vid != null) {
                        storyVideos.add(vid)
                    } else {
                        extractPinterestOrigImage(block)?.let { storyImages.add(it) }
                    }
                }
            }
            if (storyVideos.isNotEmpty() && storyImages.isEmpty()) {
                return PinterestMediaResult(storyVideos.toList(), isVideo = true, source = "pinterest-story-video")
            }
            if (storyImages.isNotEmpty()) {
                return PinterestMediaResult(storyImages.toList(), isVideo = false, source = "pinterest-story")
            }
        }

        // 3. Real Pin Video (only inside the matching pin node; prefer V_720P mp4 over V_HLSV4 m3u8)
        extractPinterestBestVideo(pin.optJSONObject("videos"))?.let {
            return PinterestMediaResult(listOf(it), isVideo = true, source = "pinterest-video")
        }

        // 4. Single image Pin
        extractPinterestOrigImage(pin)?.let {
            return PinterestMediaResult(listOf(it), isVideo = false, source = "pinterest-image")
        }
        return PinterestMediaResult()
    }

    private fun extractPinterestBestVideo(videosObj: JSONObject?): String? {
        if (videosObj == null) return null
        val list = videosObj.optJSONObject("video_list") ?: videosObj.optJSONObject("videoList") ?: return null
        val order = listOf("V_720P", "V_1080P", "V_480P", "V_EXP7", "V_EXP6", "V_HLSV4", "V_HLSV3_WEB", "V_HLSV3_MOBILE")
        for (key in order) {
            val url = list.optJSONObject(key)?.optString("url")?.let { normalizeMediaUrl(it) }
            if (!url.isNullOrBlank()) return url
        }
        val keys = list.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val url = list.optJSONObject(k)?.optString("url")?.let { normalizeMediaUrl(it) }
            if (!url.isNullOrBlank()) return url
        }
        return null
    }

    private fun extractPinterestOrigImage(obj: JSONObject): String? {
        val candidates = listOf(
            obj.optJSONObject("images")?.optJSONObject("orig")?.optString("url"),
            obj.optJSONObject("images")?.optJSONObject("originals")?.optString("url"),
            obj.optJSONObject("imageSpec_orig")?.optString("url"),
            obj.optJSONObject("image")?.optJSONObject("images")?.optJSONObject("originals")?.optString("url"),
            obj.optJSONObject("image")?.optJSONObject("images")?.optJSONObject("orig")?.optString("url"),
            obj.optJSONObject("images")?.optJSONObject("1200x")?.optString("url"),
            obj.optJSONObject("images")?.optJSONObject("736x")?.optString("url"),
            obj.optJSONObject("images")?.optJSONObject("564x")?.optString("url"),
            obj.optJSONObject("images")?.optJSONObject("474x")?.optString("url"),
            obj.optJSONObject("images")?.optJSONObject("237x")?.optString("url"),
            obj.optString("image_url"),
            obj.optString("url")
        )
        candidates.firstNotNullOfOrNull { raw ->
            val norm = normalizeMediaUrl(raw) ?: return@firstNotNullOfOrNull null
            if (norm.contains("i.pinimg.com/", ignoreCase = true) && !isAdOrTrackerUrl(norm)) norm else null
        }?.let { return it }

        // Last resort: first valid i.pinimg.com URL under images object
        val images = obj.optJSONObject("images") ?: return null
        val keys = images.keys()
        while (keys.hasNext()) {
            val raw = images.optJSONObject(keys.next())?.optString("url")
            val norm = normalizeMediaUrl(raw) ?: continue
            if (norm.contains("i.pinimg.com/", ignoreCase = true) && !isAdOrTrackerUrl(norm)) return norm
        }
        return null
    }

    private fun collectBoardPinImages(node: Any?, out: MutableSet<String>) {
        when (node) {
            is JSONObject -> {
                if (node.has("images") || node.has("imageSpec_orig")) {
                    extractPinterestOrigImage(node)?.let { out.add(it) }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val lower = key.lowercase()
                    if (lower.contains("related") || lower.contains("recommend")) continue
                    collectBoardPinImages(node.opt(key), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectBoardPinImages(node.opt(i), out)
                }
            }
        }
    }

    suspend fun download(
        pageUrl: String,
        downloadDir: File,
        allowImageOutput: Boolean = true
    ): FallbackResult {
        val origin = originFromUrl(pageUrl)

        // Tier 1: Domain-specific extractors
        val shortcode = extractInstagramShortcode(pageUrl)
        if (shortcode != null) {
            val igResult = tryInstagramApiOrEmbed(shortcode, downloadDir)
            if (igResult.files.isNotEmpty()) return igResult
        }

        if (isPinterestUrl(pageUrl)) {
            val pinRes = tryPinterest(pageUrl, downloadDir)
            if (pinRes.files.isNotEmpty() || pinRes.streamUrl != null) return pinRes
            return pinRes
        }

        val tweetRef = extractTweetStatusRef(pageUrl)
        if (tweetRef != null && (allowImageOutput || tweetRef.isPhotoUrl)) {
            val xRes = tryFxTwitterPhotos(pageUrl, downloadDir)
            if (xRes.files.isNotEmpty()) return xRes
        }

        if (isTikTokUrl(pageUrl)) {
            val tikRes = tryTikWmApi(pageUrl, downloadDir)
            if (tikRes.files.isNotEmpty() || tikRes.streamUrl != null) return tikRes
        }

        // Tier 2: Multi-layer WebView deep sniffer
        val sniff = extractViaWebView(pageUrl, allowImageOutput = allowImageOutput)
        if (sniff.candidates.isNotEmpty()) {
            val bestStream = sniff.candidates.firstOrNull { it.score >= 25 && !isImageOrThumbnailUrl(it.url) }
            if (bestStream != null) {
                val isManifest = bestStream.url.contains(".m3u8", ignoreCase = true) ||
                    bestStream.url.contains(".mpd", ignoreCase = true)
                val ref = sniff.referer ?: pageUrl
                val orig = sniff.origin ?: originFromUrl(ref) ?: origin
                if (isManifest) {
                    return FallbackResult(
                        streamUrl = bestStream.url,
                        cookieHeader = sniff.cookieHeader,
                        referer = ref,
                        origin = orig,
                        userAgent = sniff.userAgent ?: DEFAULT_USER_AGENT,
                        drmHint = sniff.drmHint,
                        branch = "webview-sniffer",
                        resolvedUrl = pageUrl,
                        allowImageOutput = false,
                        trace = sniff.trace
                    )
                }
                val directHeaders = buildHeaders(ref, orig, sniff.userAgent)
                val files = downloadFilesParallel(listOf(bestStream.url), sniff.cookieHeader, downloadDir, directHeaders, allowImageOutput = false)
                if (files.isNotEmpty()) {
                    return FallbackResult(
                        files = files,
                        cookieHeader = sniff.cookieHeader,
                        referer = ref,
                        origin = orig,
                        userAgent = sniff.userAgent ?: DEFAULT_USER_AGENT,
                        drmHint = sniff.drmHint,
                        branch = "webview-direct",
                        resolvedUrl = pageUrl,
                        allowImageOutput = false,
                        trace = sniff.trace
                    )
                }
                // Let DownloadService try yt-dlp with forwarded headers if direct download was blocked
                return FallbackResult(
                    streamUrl = bestStream.url,
                    cookieHeader = sniff.cookieHeader,
                    referer = ref,
                    origin = orig,
                    userAgent = sniff.userAgent ?: DEFAULT_USER_AGENT,
                    drmHint = sniff.drmHint,
                    branch = "webview-sniffer",
                    resolvedUrl = pageUrl,
                    allowImageOutput = false,
                    trace = sniff.trace
                )
            }

            if (allowImageOutput) {
                val imageUrls = sniff.candidates.map { it.url }
                val files = downloadFilesParallel(
                    imageUrls,
                    sniff.cookieHeader,
                    downloadDir,
                    buildHeaders(sniff.referer ?: pageUrl, sniff.origin ?: origin, sniff.userAgent),
                    allowImageOutput = true
                )
                if (files.isNotEmpty()) {
                    return FallbackResult(
                        files = files,
                        drmHint = sniff.drmHint,
                        branch = "webview-images",
                        resolvedUrl = pageUrl,
                        allowImageOutput = true,
                        trace = sniff.trace
                    )
                }
            }
        }

        // Tier 3: Direct HTTP HTML + JSON-LD extraction (strictly blocks images when allowImageOutput=false)
        val cookieHeader = CookieManager.getInstance().getCookie(pageUrl)
        val headers = buildHeaders(pageUrl, origin, DEFAULT_USER_AGENT)
        val html = runCatching { fetchText(pageUrl, cookieHeader, headers) }.getOrNull()
        val htmlDrm = detectDrmHint(html) ?: sniff.drmHint
        if (!html.isNullOrBlank()) {
            val directUrls = extractAllMediaUrlsFromHtml(html, allowImageOutput = allowImageOutput)
            val ranked = rankMediaCandidates(directUrls.map { MediaCandidate(it, source = "html") })
            val bestStream = ranked.firstOrNull { it.score >= 25 && !isImageOrThumbnailUrl(it.url) }
            if (bestStream != null) {
                val isManifest = bestStream.url.contains(".m3u8", ignoreCase = true) ||
                    bestStream.url.contains(".mpd", ignoreCase = true)
                if (isManifest) {
                    return FallbackResult(
                        streamUrl = bestStream.url,
                        cookieHeader = cookieHeader,
                        referer = pageUrl,
                        origin = origin,
                        userAgent = DEFAULT_USER_AGENT,
                        drmHint = htmlDrm,
                        branch = "html-manifest",
                        resolvedUrl = pageUrl,
                        allowImageOutput = false
                    )
                }
                val files = downloadFilesParallel(listOf(bestStream.url), cookieHeader, downloadDir, headers, allowImageOutput = false)
                if (files.isNotEmpty()) {
                    return FallbackResult(
                        files = files,
                        drmHint = htmlDrm,
                        branch = "html-direct",
                        resolvedUrl = pageUrl,
                        allowImageOutput = false
                    )
                }
                return FallbackResult(
                    streamUrl = bestStream.url,
                    cookieHeader = cookieHeader,
                    referer = pageUrl,
                    origin = origin,
                    userAgent = DEFAULT_USER_AGENT,
                    drmHint = htmlDrm,
                    branch = "html-video",
                    resolvedUrl = pageUrl,
                    allowImageOutput = false
                )
            }
            if (allowImageOutput && directUrls.isNotEmpty()) {
                val files = downloadFilesParallel(directUrls, cookieHeader, downloadDir, headers, allowImageOutput = true)
                if (files.isNotEmpty()) {
                    return FallbackResult(
                        files = files,
                        drmHint = htmlDrm,
                        branch = "html-images",
                        resolvedUrl = pageUrl,
                        allowImageOutput = true
                    )
                }
            }
        }

        return FallbackResult(
            drmHint = htmlDrm,
            resolvedUrl = pageUrl,
            allowImageOutput = allowImageOutput,
            trace = sniff.trace,
            needsInteractive = sniff.needsInteractive && !allowImageOutput
        )
    }

    /** Downloads a single direct media URL with forwarded session headers, magic-byte validation, and atomic rename. */
    fun downloadDirectFile(
        mediaUrl: String,
        cookieHeader: String?,
        downloadDir: File,
        referer: String? = null,
        origin: String? = null,
        userAgent: String? = null
    ): File? {
        val headers = buildHeaders(referer, origin, userAgent)
        return downloadFile(mediaUrl, cookieHeader, downloadDir, headers)
    }

    private fun buildHeaders(referer: String?, origin: String?, userAgent: String?): Map<String, String> =
        buildMap {
            if (!referer.isNullOrBlank()) put("Referer", referer)
            if (!origin.isNullOrBlank()) put("Origin", origin)
            if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
        }

    private suspend fun tryInstagramApiOrEmbed(shortcode: String, downloadDir: File): FallbackResult {
        val cookieHeader = CookieManager.getInstance().getCookie("https://www.instagram.com")
        val mediaId = instagramShortcodeToMediaId(shortcode)
        val igHeaders = buildMap {
            put("X-IG-App-ID", "936619743392459")
            put("X-Requested-With", "XMLHttpRequest")
            put("Referer", "https://www.instagram.com/p/$shortcode/")
            put("Origin", "https://www.instagram.com")
            extractCookieValue(cookieHeader, "csrftoken")?.let { put("X-CSRFToken", it) }
        }

        val endpoints = listOf(
            "https://www.instagram.com/api/v1/media/$mediaId/info/",
            "https://i.instagram.com/api/v1/media/$mediaId/info/",
            "https://www.instagram.com/p/$shortcode/?__a=1&__d=dis"
        )
        var apiUrls: List<String> = emptyList()
        for (endpoint in endpoints) {
            apiUrls = runCatching {
                parseInstagramMediaJson(fetchText(endpoint, cookieHeader, igHeaders))
            }.getOrDefault(emptyList())
            if (apiUrls.isNotEmpty()) break
        }

        if (apiUrls.isEmpty()) {
            val wvJson = extractInstagramJsonViaWebView(shortcode, mediaId)
            if (wvJson != null) {
                apiUrls = runCatching { parseInstagramMediaJson(wvJson) }.getOrDefault(emptyList())
            }
        }

        if (apiUrls.isNotEmpty()) {
            val files = downloadFilesParallel(apiUrls, cookieHeader, downloadDir, igHeaders)
            if (files.isNotEmpty()) return FallbackResult(files = files)
        }

        val embedUrl = runCatching {
            val html = fetchText("https://www.instagram.com/p/$shortcode/embed/captioned/", cookieHeader)
            extractMediaUrlFromHtml(html)
        }.getOrNull()
        if (embedUrl != null) {
            downloadFile(embedUrl, cookieHeader, downloadDir)?.let {
                return FallbackResult(files = listOf(it))
            }
        }

        val previewUrl = runCatching {
            val html = fetchText(
                "https://www.instagram.com/p/$shortcode/",
                null,
                mapOf("User-Agent" to "facebookexternalhit/1.1")
            )
            extractMediaUrlFromHtml(html)
        }.getOrNull()
        if (previewUrl != null) {
            downloadFile(previewUrl, null, downloadDir)?.let {
                return FallbackResult(
                    files = listOf(it),
                    note = "Đã tải ảnh xem trước (bị crop 640x640). Hãy bấm 'Đăng nhập (Instagram / Facebook)' -> Instagram để tải ảnh gốc full & đủ bộ!"
                )
            }
        }
        return FallbackResult()
    }

    private fun parseInstagramMediaJson(jsonText: String): List<String> {
        val root = JSONObject(jsonText)
        val urls = mutableListOf<String>()

        val domUrls = root.optJSONArray("dom_urls")
        if (domUrls != null && domUrls.length() > 0) {
            for (i in 0 until domUrls.length()) {
                val u = domUrls.optString(i)
                if (u.isNotBlank()) urls.add(u)
            }
            if (urls.isNotEmpty()) return urls
        }

        val items = root.optJSONArray("items")
        if (items != null && items.length() > 0) {
            val item = items.getJSONObject(0)
            val carousel = item.optJSONArray("carousel_media")
            if (carousel != null && carousel.length() > 0) {
                for (i in 0 until carousel.length()) {
                    extractBestCandidate(carousel.getJSONObject(i))?.let { urls.add(it) }
                }
            } else {
                extractBestCandidate(item)?.let { urls.add(it) }
            }
            if (urls.isNotEmpty()) return urls
        }

        val scMedia = root.optJSONObject("graphql")?.optJSONObject("shortcode_media") ?: return emptyList()
        val edges = scMedia.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
        if (edges != null && edges.length() > 0) {
            for (i in 0 until edges.length()) {
                val node = edges.getJSONObject(i).optJSONObject("node") ?: continue
                val mediaUrl = node.optString("video_url").takeIf { node.optBoolean("is_video") && it.isNotBlank() }
                    ?: node.optString("display_url").takeIf { it.isNotBlank() }
                if (mediaUrl != null) urls.add(mediaUrl)
            }
        } else {
            val mediaUrl = scMedia.optString("video_url").takeIf { scMedia.optBoolean("is_video") && it.isNotBlank() }
                ?: scMedia.optString("display_url").takeIf { it.isNotBlank() }
            if (mediaUrl != null) urls.add(mediaUrl)
        }
        return urls
    }

    private fun extractBestCandidate(mediaObj: JSONObject): String? {
        val videos = mediaObj.optJSONArray("video_versions")
        if (videos != null && videos.length() > 0) {
            var bestUrl: String? = null
            var bestPixels = -1
            for (i in 0 until videos.length()) {
                val v = videos.getJSONObject(i)
                val pixels = v.optInt("width") * v.optInt("height")
                val url = v.optString("url")
                if (url.isNotBlank() && pixels >= bestPixels) {
                    bestPixels = pixels
                    bestUrl = url
                }
            }
            if (bestUrl != null) return bestUrl
        }
        val candidates = mediaObj.optJSONObject("image_versions2")?.optJSONArray("candidates")
        if (candidates != null && candidates.length() > 0) {
            var bestUrl: String? = null
            var bestPixels = -1
            for (i in 0 until candidates.length()) {
                val c = candidates.getJSONObject(i)
                val pixels = c.optInt("width") * c.optInt("height")
                val url = c.optString("url")
                if (url.isNotBlank() && pixels >= bestPixels) {
                    bestPixels = pixels
                    bestUrl = url
                }
            }
            if (bestUrl != null) return bestUrl
        }
        return null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractInstagramJsonViaWebView(shortcode: String, mediaId: String): String? =
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(14_000L) {
                suspendCancellableCoroutine { cont ->
                    val webView = WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                    }
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

                    val cleanupAndResume = { result: String? ->
                        if (cont.isActive) {
                            webView.stopLoading()
                            webView.destroy()
                            cont.resume(result)
                        }
                    }

                    cont.invokeOnCancellation {
                        Handler(Looper.getMainLooper()).post {
                            webView.stopLoading()
                            webView.destroy()
                        }
                    }

                    var settled = false
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (settled) return
                            settled = true
                            val js = """
                                (function() {
                                    var m = document.cookie.match(/csrftoken=([^;]+)/);
                                    var csrf = m ? m[1] : '';
                                    fetch('/api/v1/media/$mediaId/info/', {
                                        headers: { 'X-IG-App-ID': '936619743392459', 'X-CSRFToken': csrf, 'X-Requested-With': 'XMLHttpRequest' },
                                        credentials: 'include'
                                    }).then(function(r) { return r.text(); }).then(function(t) {
                                        window.__igApiRes = t;
                                    }).catch(function() { window.__igApiRes = ''; });
                                })();
                            """.trimIndent()
                            webView.evaluateJavascript(js, null)
                            Handler(Looper.getMainLooper()).postDelayed({
                                if (!cont.isActive) return@postDelayed
                                val collectJs = """
                                    (function() {
                                        if (window.__igApiRes && window.__igApiRes.trim().indexOf('{') === 0) return window.__igApiRes;
                                        var set = {};
                                        document.querySelectorAll('article video[src], main video[src]').forEach(function(v) {
                                            if (v.src && v.src.indexOf('blob:') !== 0) set[v.src] = 1;
                                        });
                                        document.querySelectorAll('article img, main img').forEach(function(img) {
                                            var s = img.src || '';
                                            if (img.naturalWidth >= 200 && (s.indexOf('scontent') !== -1 || s.indexOf('fbcdn') !== -1 || s.indexOf('cdninstagram') !== -1)) {
                                                set[s] = 1;
                                            }
                                        });
                                        var list = Object.keys(set);
                                        return list.length ? JSON.stringify({ dom_urls: list }) : '';
                                    })();
                                """.trimIndent()
                                webView.evaluateJavascript(collectJs) { raw ->
                                    val unescaped = runCatching {
                                        JSONTokener(raw).nextValue()?.toString()
                                    }.getOrNull()?.takeIf { it.startsWith("{") }
                                    cleanupAndResume(unescaped)
                                }
                            }, 3000L)
                        }
                    }
                    webView.loadUrl("https://www.instagram.com/p/$shortcode/")
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractViaWebView(
        pageUrl: String,
        allowImageOutput: Boolean = true,
        maxWaitAfterFinishMs: Long = 6_500L,
        totalTimeoutMs: Long = 12_000L
    ): SniffOutcome = withContext(Dispatchers.Main) {
        // Shared diagnostic state so trace is NEVER lost on timeout or exception
        val totalRequests = AtomicInteger(0)
        val interceptedCount = AtomicInteger(0)
        val foundIframes = CopyOnWriteArrayList<String>()
        val seenHosts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val errors = CopyOnWriteArrayList<String>()
        val lastTitle = AtomicReference("")
        val currentLoadedUrl = AtomicReference(pageUrl)
        val pageHost = runCatching { URL(pageUrl).host?.lowercase() }.getOrNull()

        fun isCloudflareTitle(t: String): Boolean =
            t.contains("just a moment", true) ||
                t.contains("attention required", true) ||
                t.contains("cloudflare", true)

        fun buildDiagnosticTrace(jsCount: Int = 0, topUrl: String? = null, ref: String? = null, note: String? = null): String {
            val titleVal = lastTitle.get()
            val cfHint = if (isCloudflareTitle(titleVal)) " [Cloudflare]" else ""
            val thirdParty = seenHosts.filter { it != pageHost }.take(5).joinToString(",")
            val iframeLog = foundIframes.take(2).joinToString(", ") { it.take(80) }
            val errLog = errors.take(2).joinToString("; ")
            return buildString {
                append("Sniffer: title='${titleVal.take(40)}'$cfHint, reqs=${totalRequests.get()}, intercepted=${interceptedCount.get()}, js=$jsCount, iframes=${foundIframes.size}, hosts=[$thirdParty]")
                if (!note.isNullOrBlank()) append(" ($note)")
                if (iframeLog.isNotBlank()) append("\niframes=[$iframeLog]")
                if (errLog.isNotBlank()) append("\nerr=[$errLog]")
                if (topUrl != null) append("\ntop=${topUrl.take(100)}, referer=${ref ?: currentLoadedUrl.get()}")
            }
        }

        val outcome: SniffOutcome? = runCatching {
            withTimeoutOrNull(totalTimeoutMs) {
                suspendCancellableCoroutine<SniffOutcome> { cont ->
                    val hostGroup = hostViewRef?.get()
                    val webView = WebView(hostGroup?.context ?: context).apply {
                        visibility = View.INVISIBLE // Avoid View.GONE so embedded JS players still initialize
                        alpha = 0f
                        layoutParams = ViewGroup.LayoutParams(360, 640)
                        if (hostGroup == null) {
                            measure(
                                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY)
                            )
                            layout(0, 0, 360, 640)
                        }
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.userAgentString = (settings.userAgentString ?: DEFAULT_USER_AGENT)
                            .replace("; wv", "")
                    }
                    if (hostGroup != null) {
                        runCatching { hostGroup.addView(webView) }.onFailure { errors.add("addView:${it.message}") }
                    }
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(webView, true)

                    val intercepted = CopyOnWriteArrayList<MediaCandidate>()
                    val capturedHeaders = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()
                    val promotedIframe = AtomicBoolean(false)
                    val handler = Handler(Looper.getMainLooper())
                    val ua = webView.settings.userAgentString ?: DEFAULT_USER_AGENT

                    // Register JS bridge so XHR/fetch hooks can report disguised #EXTM3U playlists (.txt/.png/no ext)
                    webView.addJavascriptInterface(object {
                        @JavascriptInterface
                        fun onStreamFound(streamUrl: String?) {
                            val norm = normalizeMediaUrl(streamUrl) ?: return
                            if (isAdOrTrackerUrl(norm) || isImageOrThumbnailUrl(norm)) return
                            val ref = currentLoadedUrl.get()
                            capturedHeaders.putIfAbsent(
                                norm,
                                mapOf(
                                    "Referer" to ref,
                                    "Origin" to (originFromUrl(ref).orEmpty()),
                                    "User-Agent" to ua
                                )
                            )
                            intercepted.add(
                                MediaCandidate(
                                    url = norm,
                                    contentType = "application/vnd.apple.mpegurl",
                                    source = "extm3u-hook",
                                    score = 105
                                )
                            )
                            interceptedCount.incrementAndGet()
                        }
                    }, "AndroidSniffer")

                    val detachAndDestroy = {
                        runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                        runCatching { webView.stopLoading() }
                        runCatching { webView.destroy() }
                    }

                    val cleanupAndResume = { result: SniffOutcome ->
                        if (cont.isActive) {
                            handler.removeCallbacksAndMessages(null)
                            detachAndDestroy()
                            cont.resume(result)
                        }
                    }

                    cont.invokeOnCancellation {
                        handler.post {
                            handler.removeCallbacksAndMessages(null)
                            detachAndDestroy()
                        }
                    }

                val preferImagesOnly = pageUrl.contains("facebook.com", ignoreCase = true) ||
                    pageUrl.contains("fb.com", ignoreCase = true) ||
                    pageUrl.contains("x.com", ignoreCase = true) ||
                    pageUrl.contains("twitter.com", ignoreCase = true)

                // Inject lightweight hooks for fetch, XHR, HTMLMediaElement.src, MutationObserver, and DRM calls
                val jsHook = """
                    (function() {
                        if (window.__tunaHooked) return;
                        window.__tunaHooked = true;
                        window.__tunaMedia = window.__tunaMedia || [];
                        window.__tunaDrm = window.__tunaDrm || '';
                        function record(u) {
                            if (typeof u !== 'string') return;
                            if (u.indexOf('http://') === 0 || u.indexOf('https://') === 0) {
                                if (/\.(m3u8|mpd|mp4|webm|mov|mkv|m4s|ts)(\?|$|#)/i.test(u)) {
                                    window.__tunaMedia.push(u);
                                }
                            }
                        }
                        if (window.fetch) {
                            var origFetch = window.fetch;
                            window.fetch = function(input) {
                                try { record(typeof input === 'string' ? input : (input && input.url)); } catch (e) {}
                                return origFetch.apply(this, arguments).then(function(res) {
                                    try {
                                        var clone = res.clone();
                                        clone.text().then(function(txt) {
                                            if (txt && txt.trim().indexOf('#EXTM3U') === 0 && window.AndroidSniffer) {
                                                window.AndroidSniffer.onStreamFound(res.url || (typeof input === 'string' ? input : (input && input.url)));
                                            }
                                        }).catch(function() {});
                                    } catch (e) {}
                                    return res;
                                });
                            };
                        }
                        if (window.XMLHttpRequest) {
                            var origOpen = XMLHttpRequest.prototype.open;
                            XMLHttpRequest.prototype.open = function(method, url) {
                                this._tunaUrl = url;
                                try { record(url); } catch (e) {}
                                this.addEventListener('load', function() {
                                    try {
                                        if (typeof this.responseText === 'string' && this.responseText.trim().indexOf('#EXTM3U') === 0 && window.AndroidSniffer) {
                                            window.AndroidSniffer.onStreamFound(this.responseURL || this._tunaUrl);
                                        }
                                    } catch (e) {}
                                });
                                return origOpen.apply(this, arguments);
                            };
                        }
                        try {
                            var desc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
                            if (desc && desc.set) {
                                Object.defineProperty(HTMLMediaElement.prototype, 'src', {
                                    get: desc.get,
                                    set: function(v) { try { record(v); } catch (e) {} return desc.set.call(this, v); }
                                });
                            }
                        } catch (e) {}
                        if (navigator.requestMediaKeySystemAccess) {
                            var origDrm = navigator.requestMediaKeySystemAccess.bind(navigator);
                            navigator.requestMediaKeySystemAccess = function(ks) {
                                window.__tunaDrm = String(ks || 'drm');
                                return origDrm.apply(null, arguments);
                            };
                        }
                        try {
                            var obs = new MutationObserver(function(muts) {
                                for (var i = 0; i < muts.length; i++) {
                                    var nodes = muts[i].addedNodes || [];
                                    for (var j = 0; j < nodes.length; j++) {
                                        var el = nodes[j];
                                        if (!el || !el.querySelectorAll) continue;
                                        if (el.tagName === 'VIDEO' || el.tagName === 'SOURCE') record(el.src || el.currentSrc);
                                        var els = el.querySelectorAll('video, source');
                                        for (var k = 0; k < els.length; k++) record(els[k].src || els[k].currentSrc);
                                    }
                                }
                            });
                            if (document.documentElement) {
                                obs.observe(document.documentElement, { childList: true, subtree: true });
                            }
                        } catch (e) {}
                    })();
                """.trimIndent()

                // Collect from hooked streams, DOM, same-origin iframes, JSON-LD, og:video, flashvars_*, ytInitialPlayerResponse, regex
                val jsCollect = """
                    (function() {
                        var urls = [];
                        var seen = {};
                        var drm = window.__tunaDrm || '';
                        function add(u) {
                            if (typeof u !== 'string') return;
                            u = u.replace(/\\\//g, '/').replace(/\\u0026/g, '&').trim();
                            if ((u.indexOf('http://') === 0 || u.indexOf('https://') === 0) && !seen[u]) {
                                seen[u] = 1;
                                urls.push(u);
                            }
                        }
                        function scanDoc(doc) {
                            if (!doc) return;
                            if (!$preferImagesOnly) {
                                doc.querySelectorAll('video, video source').forEach(function(v) {
                                    add(v.currentSrc || v.src);
                                });
                                doc.querySelectorAll('meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"]').forEach(function(m) {
                                    add(m.content);
                                });
                                doc.querySelectorAll('script[type="application/ld+json"]').forEach(function(s) {
                                    try {
                                        var data = JSON.parse(s.textContent || '{}');
                                        var list = Array.isArray(data) ? data : [data];
                                        list.forEach(function(item) {
                                            if (item && item.contentUrl) add(item.contentUrl);
                                            if (item && Array.isArray(item['@graph'])) {
                                                item['@graph'].forEach(function(g) { if (g && g.contentUrl) add(g.contentUrl); });
                                            }
                                        });
                                    } catch (e) {}
                                });
                                var html = (doc.documentElement && doc.documentElement.innerHTML || '').replace(/\\\//g, '/').replace(/\\u0026/g, '&');
                                (html.match(/https?:\/\/[^"'\s<>\\]+\.(?:m3u8|mpd|mp4|webm|mov)(?:\?[^"'\s<>\\]*)?/gi) || []).slice(0, 20).forEach(add);
                            }
                            doc.querySelectorAll('img[src*="pbs.twimg.com/media/"]').forEach(function(img) {
                                add(img.src.replace(/([?&]name=)[^&]+/, '$1large'));
                            });
                            doc.querySelectorAll('img[src*="scontent"]').forEach(function(img) {
                                if (img.naturalWidth >= 250 && img.naturalHeight >= 250) add(img.src);
                            });
                            doc.querySelectorAll('meta[property="og:image"]').forEach(function(m) { add(m.content); });
                        }
                        if (!$preferImagesOnly) {
                            (window.__tunaMedia || []).forEach(add);
                            Object.keys(window).forEach(function(k) {
                                if (k.indexOf('flashvars_') === 0 && window[k] && Array.isArray(window[k].mediaDefinitions)) {
                                    window[k].mediaDefinitions.forEach(function(d) {
                                        if (d && d.videoUrl && d.videoUrl.indexOf('get_media') === -1) add(d.videoUrl);
                                    });
                                }
                            });
                            var yp = window.ytInitialPlayerResponse;
                            if (yp && yp.streamingData) {
                                add(yp.streamingData.hlsManifestUrl);
                                add(yp.streamingData.dashManifestUrl);
                                [].concat(yp.streamingData.formats || [], yp.streamingData.adaptiveFormats || []).forEach(function(f) {
                                    if (f && f.url) add(f.url);
                                });
                            }
                        }
                        scanDoc(document);
                        document.querySelectorAll('iframe').forEach(function(f) {
                            try { if (f.contentDocument) scanDoc(f.contentDocument); } catch (e) {}
                        });
                        return JSON.stringify({ urls: urls, drm: drm });
                    })();
                """.trimIndent()

                // Trigger lazy-loaded iframes and click-to-play overlays so JS players fire .m3u8/.mp4 requests
                val jsClickToPlay = """
                    (function() {
                        try {
                            document.querySelectorAll('iframe[data-src], iframe[data-lazy-src]').forEach(function(f) {
                                var src = f.getAttribute('data-src') || f.getAttribute('data-lazy-src');
                                if (src && (!f.src || f.src === 'about:blank')) f.src = src;
                            });
                            var el = document.querySelector('video, .play-button, .vjs-big-play-button, .jw-display-icon-container, .plyr__control--overlaid, [class*="play"]');
                            if (el && typeof el.click === 'function') el.click();
                            document.querySelectorAll('video').forEach(function(v) {
                                try { v.muted = true; if (v.play) v.play(); } catch (e) {}
                            });
                        } catch (e) {}
                    })();
                """.trimIndent()

                val jsFindIframes = """
                    (function() {
                        var out = [];
                        var seen = {};
                        document.querySelectorAll('iframe').forEach(function(f) {
                            var src = f.src || f.getAttribute('data-src') || f.getAttribute('data-lazy-src') || '';
                            if (src && src.indexOf('http') === 0 && !/ads|banner|doubleclick|google|facebook|comment/i.test(src) && !seen[src]) {
                                seen[src] = 1;
                                out.push(src);
                            }
                        });
                        return JSON.stringify(out.slice(0, 4));
                    })();
                """.trimIndent()

                fun finishWithCollected(jsUrls: List<String>, jsDrm: String?) {
                    val combined = if (preferImagesOnly) {
                        jsUrls.map { MediaCandidate(it, source = "dom") }
                    } else {
                        intercepted + jsUrls.map { MediaCandidate(it, source = "js") }
                    }
                    val filtered = if (allowImageOutput) combined else combined.filterNot { isImageOrThumbnailUrl(it.url) }
                    val ranked = rankMediaCandidates(filtered)
                    val topUrl = ranked.firstOrNull()?.url
                    val reqHeaders = topUrl?.let { capturedHeaders[it] }.orEmpty()
                    val activeUrl = currentLoadedUrl.get()
                    val titleVal = lastTitle.get()
                    val ref = reqHeaders["Referer"] ?: reqHeaders["Origin"] ?: activeUrl
                    val orig = reqHeaders["Origin"] ?: originFromUrl(ref) ?: originFromUrl(pageUrl)
                    val cookies = reqHeaders["Cookie"] ?: topUrl?.let { cm.getCookie(it) } ?: cm.getCookie(activeUrl) ?: cm.getCookie(pageUrl)
                    val noStreamFound = ranked.none { it.score >= 25 && !isImageOrThumbnailUrl(it.url) }
                    val trace = buildDiagnosticTrace(
                        jsCount = jsUrls.size,
                        topUrl = topUrl,
                        ref = ref,
                        note = if (isCloudflareTitle(titleVal)) "cloudflare" else null
                    )
                    cleanupAndResume(
                        SniffOutcome(
                            candidates = ranked,
                            cookieHeader = cookies,
                            referer = ref,
                            origin = orig,
                            userAgent = reqHeaders["User-Agent"] ?: ua,
                            drmHint = detectDrmHint(jsDrm),
                            trace = trace,
                            needsInteractive = noStreamFound && !preferImagesOnly
                        )
                    )
                }

                var pageFinished = false
                var finishTimeMs = 0L
                var retriedClick = false

                val pollRunnable = object : Runnable {
                    override fun run() {
                        if (!cont.isActive) return
                        val bestIntercepted = rankMediaCandidates(intercepted.toList()).firstOrNull()
                        val elapsed = System.currentTimeMillis() - finishTimeMs
                        if (!retriedClick && bestIntercepted == null && elapsed >= 2_500L) {
                            retriedClick = true
                            webView.evaluateJavascript(jsClickToPlay, null)
                        }
                        val hasMasterManifest = !preferImagesOnly && bestIntercepted != null && bestIntercepted.score >= 90
                        if (hasMasterManifest || elapsed >= maxWaitAfterFinishMs) {
                            webView.evaluateJavascript(jsCollect) { raw ->
                                val parsed = runCatching {
                                    val jsonStr = JSONTokener(raw).nextValue()?.toString() ?: "{}"
                                    val obj = JSONObject(jsonStr)
                                    val arr: JSONArray = obj.optJSONArray("urls") ?: JSONArray()
                                    val list = (0 until arr.length()).mapNotNull { i ->
                                        normalizeMediaUrl(arr.optString(i))
                                    }
                                    list to obj.optString("drm").takeIf { it.isNotBlank() }
                                }.getOrDefault(emptyList<String>() to null)
                                finishWithCollected(parsed.first, parsed.second)
                            }
                        } else {
                            handler.postDelayed(this, 500L)
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        // Never block sub-frame (iframe) loads — embedded players live on third-party domains
                        if (request?.isForMainFrame != true) return false
                        val targetHost = request.url?.host?.lowercase().orEmpty()
                        val allowedHost = runCatching { Uri.parse(currentLoadedUrl.get()).host?.lowercase().orEmpty() }.getOrDefault("")
                        return allowedHost.isNotBlank() && targetHost.isNotBlank() && !targetHost.endsWith(allowedHost)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        val scope = if (request?.isForMainFrame == true) "main" else "sub"
                        val host = request?.url?.host.orEmpty()
                        errors.add("$scope:${error?.errorCode}($host)")
                        super.onReceivedError(view, request, error)
                    }

                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?
                    ) {
                        val host = runCatching { Uri.parse(error?.url).host }.getOrNull().orEmpty()
                        errors.add("ssl:${error?.primaryError}($host)")
                        super.onReceivedSslError(view, handler, error)
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        view?.evaluateJavascript(jsHook, null)
                        super.onPageStarted(view, url, favicon)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        totalRequests.incrementAndGet()
                        val reqUrl = request?.url?.toString()
                        if (reqUrl != null) {
                            request.url?.host?.lowercase()?.let { seenHosts.add(it) }
                            val headers = request.requestHeaders.orEmpty()
                            val accept = headers["Accept"].orEmpty()
                            val looksDisguisedHls = !isAdOrTrackerUrl(reqUrl) &&
                                !isImageOrThumbnailUrl(reqUrl) &&
                                (reqUrl.contains("/hls/", true) ||
                                    reqUrl.contains("/manifest", true) ||
                                    reqUrl.contains("/playlist", true) ||
                                    reqUrl.contains("/master", true))
                            if ((isVideoStreamUrl(reqUrl, accept) || looksDisguisedHls) && !isImageOrThumbnailUrl(reqUrl)) {
                                intercepted.add(
                                    MediaCandidate(
                                        reqUrl,
                                        contentType = if (looksDisguisedHls && accept.isBlank()) "application/vnd.apple.mpegurl" else accept,
                                        source = "intercept",
                                        score = if (looksDisguisedHls && !isVideoStreamUrl(reqUrl, accept)) 75 else scoreMediaCandidate(reqUrl, accept)
                                    )
                                )
                                interceptedCount.incrementAndGet()
                                capturedHeaders[normalizeMediaUrl(reqUrl) ?: reqUrl] = headers
                            }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        lastTitle.set(view?.title.orEmpty())
                        view?.evaluateJavascript(jsHook, null)
                        view?.evaluateJavascript(jsClickToPlay, null)

                        // Escape Same-Origin: promote the first non-ad player iframe to top-level with Referer
                        if (!preferImagesOnly && !promotedIframe.get() && view != null) {
                            view.evaluateJavascript(jsFindIframes) { raw ->
                                if (!cont.isActive || promotedIframe.get()) return@evaluateJavascript
                                val frames = runCatching {
                                    val jsonStr = JSONTokener(raw).nextValue()?.toString() ?: "[]"
                                    val arr = JSONArray(jsonStr)
                                    (0 until arr.length()).mapNotNull { normalizeMediaUrl(arr.optString(it)) }
                                }.getOrDefault(emptyList())
                                if (frames.isNotEmpty()) {
                                    foundIframes.addAll(frames.filterNot { foundIframes.contains(it) })
                                    val playerUrl = frames.first()
                                    val iframeHost = runCatching { Uri.parse(playerUrl).host?.lowercase() }.getOrNull()
                                    if (iframeHost != null && iframeHost != pageHost && intercepted.isEmpty()) {
                                        promotedIframe.set(true)
                                        currentLoadedUrl.set(playerUrl)
                                        finishTimeMs = System.currentTimeMillis()
                                        view.loadUrl(playerUrl, mapOf("Referer" to pageUrl))
                                    }
                                }
                            }
                        }

                        if (pageFinished) return
                        pageFinished = true
                        finishTimeMs = System.currentTimeMillis()
                        handler.postDelayed(pollRunnable, 1_500L)
                    }
                }

                if (pageUrl.contains("pornhub.", ignoreCase = true)) {
                    val host = runCatching { URL(pageUrl).host }.getOrNull()
                    if (!host.isNullOrBlank()) {
                        cm.setCookie("https://$host", "accessAgeDisclaimerPH=1; path=/")
                    }
                }
                    webView.loadUrl(pageUrl)
                }
            }
        }.onFailure {
            errors.add("exc:${it.javaClass.simpleName}:${it.message}")
        }.getOrNull()

        outcome ?: SniffOutcome(
            trace = buildDiagnosticTrace(note = "timeout"),
            needsInteractive = true
        )
    }

    private fun fetchText(
        targetUrl: String,
        cookieHeader: String?,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val conn = openConnection(targetUrl, cookieHeader, extraHeaders)
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private suspend fun downloadFilesParallel(
        urls: List<String>,
        cookieHeader: String?,
        downloadDir: File,
        extraHeaders: Map<String, String> = emptyMap(),
        allowImageOutput: Boolean = true
    ): List<File> = coroutineScope {
        urls.map { url ->
            async(Dispatchers.IO) { downloadFile(url, cookieHeader, downloadDir, extraHeaders, allowImageOutput) }
        }.awaitAll().filterNotNull()
    }

    private fun downloadFile(
        mediaUrl: String,
        cookieHeader: String?,
        downloadDir: File,
        extraHeaders: Map<String, String> = emptyMap(),
        allowImageOutput: Boolean = true
    ): File? {
        var partFile: File? = null
        return runCatching {
            val conn = openConnection(mediaUrl, cookieHeader, extraHeaders)
            if (conn.responseCode !in 200..299) return null
            val contentType = conn.contentType.orEmpty()
            if (contentType.startsWith("text/", ignoreCase = true) ||
                contentType.contains("json", ignoreCase = true)
            ) {
                return null
            }

            conn.inputStream.use { input ->
                // Read up to 256 bytes so detectMediaExtension can verify MPEG-TS sync byte at offset 188
                val header = ByteArray(256)
                var read = 0
                while (read < header.size) {
                    val n = input.read(header, read, header.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (read <= 0) return null
                val slice = if (read == header.size) header else header.copyOf(read)
                val ext = detectMediaExtension(slice, contentType) ?: return null
                if (!allowImageOutput && ext in setOf("jpg", "jpeg", "png", "webp")) return null

                val baseName = "media_${System.currentTimeMillis()}_${(100..999).random()}"
                partFile = File(downloadDir, "$baseName.$ext.part")
                val finalFile = File(downloadDir, "$baseName.$ext")
                partFile!!.outputStream().use { output ->
                    output.write(slice)
                    input.copyTo(output)
                }
                if (partFile!!.length() <= 0L) {
                    partFile?.delete()
                    return null
                }
                val committed = if (partFile!!.renameTo(finalFile)) finalFile else partFile!!
                if (!downloadDir.absolutePath.startsWith(context.filesDir.absolutePath)) {
                    MediaScannerConnection.scanFile(context, arrayOf(committed.absolutePath), null, null)
                }
                committed
            }
        }.onFailure {
            partFile?.delete()
        }.getOrNull()
    }

    private fun openConnection(
        targetUrl: String,
        cookieHeader: String?,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        return (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", extraHeaders["User-Agent"] ?: DEFAULT_USER_AGENT)
            if (!cookieHeader.isNullOrBlank()) {
                setRequestProperty("Cookie", cookieHeader)
            }
            extraHeaders.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true)) setRequestProperty(k, v)
            }
        }
    }

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36"

        @Volatile
        private var hostViewRef: WeakReference<ViewGroup>? = null

        /** Registers MainActivity's content view so WebView Sniffer can attach to a real view tree safely. */
        fun attachHostView(group: ViewGroup?) {
            hostViewRef = group?.let { WeakReference(it) }
        }
    }
}
