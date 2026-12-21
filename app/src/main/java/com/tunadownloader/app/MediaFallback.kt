package com.tunadownloader.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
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
    val note: String? = null
)

private data class SniffOutcome(
    val candidates: List<MediaCandidate> = emptyList(),
    val cookieHeader: String? = null,
    val userAgent: String? = null,
    val drmHint: String? = null
)

/**
 * Multi-tier fallback media extractor & downloader when yt-dlp fails:
 * Tier 1: Instagram API / WebView JSON / embed
 * Tier 2: WebView deep sniffer (JS fetch/XHR/video.src/MutationObserver hooks + iframe/JSON-LD/player configs + shouldInterceptRequest)
 * Tier 3: Direct HTTP HTML + JSON-LD + regex extraction with cookie jar & Referer/Origin forwarding
 */
class MediaFallback(private val context: Context) {

    suspend fun download(pageUrl: String, downloadDir: File): FallbackResult {
        val origin = originFromUrl(pageUrl)

        // Tier 1: Domain-specific Instagram extractor
        val shortcode = extractInstagramShortcode(pageUrl)
        if (shortcode != null) {
            val igResult = tryInstagramApiOrEmbed(shortcode, downloadDir)
            if (igResult.files.isNotEmpty()) return igResult
        }

        // Tier 2: Multi-layer WebView deep sniffer
        val sniff = extractViaWebView(pageUrl)
        if (sniff.candidates.isNotEmpty()) {
            val bestStream = sniff.candidates.firstOrNull { it.score >= 25 }
            if (bestStream != null) {
                val isManifest = bestStream.url.contains(".m3u8", ignoreCase = true) ||
                    bestStream.url.contains(".mpd", ignoreCase = true)
                if (isManifest) {
                    return FallbackResult(
                        streamUrl = bestStream.url,
                        cookieHeader = sniff.cookieHeader,
                        referer = pageUrl,
                        origin = origin,
                        userAgent = sniff.userAgent ?: DEFAULT_USER_AGENT,
                        drmHint = sniff.drmHint
                    )
                }
                val directHeaders = buildHeaders(pageUrl, origin, sniff.userAgent)
                val files = downloadFilesParallel(listOf(bestStream.url), sniff.cookieHeader, downloadDir, directHeaders)
                if (files.isNotEmpty()) {
                    return FallbackResult(
                        files = files,
                        cookieHeader = sniff.cookieHeader,
                        referer = pageUrl,
                        origin = origin,
                        userAgent = sniff.userAgent ?: DEFAULT_USER_AGENT,
                        drmHint = sniff.drmHint
                    )
                }
                // Let DownloadService try yt-dlp with forwarded headers if direct download was blocked
                return FallbackResult(
                    streamUrl = bestStream.url,
                    cookieHeader = sniff.cookieHeader,
                    referer = pageUrl,
                    origin = origin,
                    userAgent = sniff.userAgent ?: DEFAULT_USER_AGENT,
                    drmHint = sniff.drmHint
                )
            }

            val imageUrls = sniff.candidates.map { it.url }
            val files = downloadFilesParallel(
                imageUrls,
                sniff.cookieHeader,
                downloadDir,
                buildHeaders(pageUrl, origin, sniff.userAgent)
            )
            if (files.isNotEmpty()) {
                return FallbackResult(files = files, drmHint = sniff.drmHint)
            }
        }

        // Tier 3: Direct HTTP HTML + JSON-LD + regex extraction with cookie jar
        val cookieHeader = CookieManager.getInstance().getCookie(pageUrl)
        val headers = buildHeaders(pageUrl, origin, DEFAULT_USER_AGENT)
        val html = runCatching { fetchText(pageUrl, cookieHeader, headers) }.getOrNull()
        val htmlDrm = detectDrmHint(html) ?: sniff.drmHint
        if (!html.isNullOrBlank()) {
            val directUrls = extractAllMediaUrlsFromHtml(html)
            val ranked = rankMediaCandidates(directUrls.map { MediaCandidate(it, source = "html") })
            val bestStream = ranked.firstOrNull { it.score >= 25 }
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
                        drmHint = htmlDrm
                    )
                }
                val files = downloadFilesParallel(listOf(bestStream.url), cookieHeader, downloadDir, headers)
                if (files.isNotEmpty()) return FallbackResult(files = files, drmHint = htmlDrm)
                return FallbackResult(
                    streamUrl = bestStream.url,
                    cookieHeader = cookieHeader,
                    referer = pageUrl,
                    origin = origin,
                    userAgent = DEFAULT_USER_AGENT,
                    drmHint = htmlDrm
                )
            }
            val files = downloadFilesParallel(directUrls, cookieHeader, downloadDir, headers)
            if (files.isNotEmpty()) return FallbackResult(files = files, drmHint = htmlDrm)
        }

        return FallbackResult(drmHint = htmlDrm)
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
        maxWaitAfterFinishMs: Long = 5_500L,
        totalTimeoutMs: Long = 20_000L
    ): SniffOutcome = withContext(Dispatchers.Main) {
        withTimeoutOrNull(totalTimeoutMs) {
            suspendCancellableCoroutine { cont ->
                val webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.userAgentString = DEFAULT_USER_AGENT
                }
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(webView, true)

                val intercepted = CopyOnWriteArrayList<MediaCandidate>()
                val handler = Handler(Looper.getMainLooper())
                val ua = webView.settings.userAgentString ?: DEFAULT_USER_AGENT

                val cleanupAndResume = { result: SniffOutcome ->
                    if (cont.isActive) {
                        handler.removeCallbacksAndMessages(null)
                        webView.stopLoading()
                        webView.destroy()
                        cont.resume(result)
                    }
                }

                cont.invokeOnCancellation {
                    handler.post {
                        handler.removeCallbacksAndMessages(null)
                        webView.stopLoading()
                        webView.destroy()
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
                                return origFetch.apply(this, arguments);
                            };
                        }
                        if (window.XMLHttpRequest) {
                            var origOpen = XMLHttpRequest.prototype.open;
                            XMLHttpRequest.prototype.open = function(method, url) {
                                try { record(url); } catch (e) {}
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

                fun finishWithCollected(jsUrls: List<String>, jsDrm: String?) {
                    val cookies = cm.getCookie(pageUrl)
                    val combined = if (preferImagesOnly) {
                        jsUrls.map { MediaCandidate(it, source = "dom") }
                    } else {
                        intercepted + jsUrls.map { MediaCandidate(it, source = "js") }
                    }
                    val ranked = rankMediaCandidates(combined)
                    cleanupAndResume(
                        SniffOutcome(
                            candidates = ranked,
                            cookieHeader = cookies,
                            userAgent = ua,
                            drmHint = detectDrmHint(jsDrm)
                        )
                    )
                }

                var pageFinished = false
                var finishTimeMs = 0L

                val pollRunnable = object : Runnable {
                    override fun run() {
                        if (!cont.isActive) return
                        val bestIntercepted = rankMediaCandidates(intercepted.toList()).firstOrNull()
                        val elapsed = System.currentTimeMillis() - finishTimeMs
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
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        view?.evaluateJavascript(jsHook, null)
                        super.onPageStarted(view, url, favicon)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString()
                        val accept = request?.requestHeaders?.get("Accept").orEmpty()
                        if (reqUrl != null && isVideoStreamUrl(reqUrl, accept)) {
                            intercepted.add(MediaCandidate(reqUrl, contentType = accept, source = "intercept"))
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.evaluateJavascript(jsHook, null)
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
        } ?: SniffOutcome()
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
        extraHeaders: Map<String, String> = emptyMap()
    ): List<File> = coroutineScope {
        urls.map { url ->
            async(Dispatchers.IO) { downloadFile(url, cookieHeader, downloadDir, extraHeaders) }
        }.awaitAll().filterNotNull()
    }

    private fun downloadFile(
        mediaUrl: String,
        cookieHeader: String?,
        downloadDir: File,
        extraHeaders: Map<String, String> = emptyMap()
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
                val header = ByteArray(64)
                val read = input.read(header)
                if (read <= 0) return null
                val slice = if (read == header.size) header else header.copyOf(read)
                val ext = detectMediaExtension(slice, contentType) ?: return null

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
    }
}
