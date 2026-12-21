package com.tunadownloader.app

import android.annotation.SuppressLint
import android.content.Context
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
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

data class FallbackResult(
    val files: List<File> = emptyList(),
    val streamUrl: String? = null,
    val cookieHeader: String? = null,
    val note: String? = null
)

/**
 * Fallback media downloader when yt-dlp fails (e.g. Instagram photo/carousel posts,
 * Facebook share/photo posts, or sites blocking non-browser TLS fingerprints with 403).
 */
class MediaFallback(private val context: Context) {

    suspend fun download(pageUrl: String, downloadDir: File): FallbackResult {
        val shortcode = extractInstagramShortcode(pageUrl)
        if (shortcode != null) {
            val igResult = tryInstagramApiOrEmbed(shortcode, downloadDir)
            if (igResult.files.isNotEmpty()) return igResult
        }

        val webViewUrls = extractAllViaWebView(pageUrl)
        if (webViewUrls.isNotEmpty()) {
            val wvCookies = CookieManager.getInstance().getCookie(pageUrl)
            val hls = webViewUrls.firstOrNull { isHlsUrl(it) }
            if (hls != null) {
                return FallbackResult(streamUrl = hls, cookieHeader = wvCookies)
            }
            val videoUrls = webViewUrls.filter { isDirectVideoUrl(it) }
            val targets = videoUrls.ifEmpty { webViewUrls }
            val files = downloadFilesParallel(targets, wvCookies, downloadDir)
            if (files.isNotEmpty()) return FallbackResult(files = files)
        }

        val cookieHeader = CookieManager.getInstance().getCookie(pageUrl)
        val directUrls = runCatching {
            extractAllMediaUrlsFromHtml(fetchText(pageUrl, cookieHeader))
        }.getOrDefault(emptyList())
        val hlsDirect = directUrls.firstOrNull { isHlsUrl(it) }
        if (hlsDirect != null) {
            return FallbackResult(streamUrl = hlsDirect, cookieHeader = cookieHeader)
        }
        val directVideos = directUrls.filter { isDirectVideoUrl(it) }
        val files = downloadFilesParallel(directVideos.ifEmpty { directUrls }, cookieHeader, downloadDir)
        if (files.isNotEmpty()) return FallbackResult(files = files)

        return FallbackResult()
    }

    private fun isHlsUrl(url: String): Boolean = url.contains(".m3u8", ignoreCase = true)

    private fun isDirectVideoUrl(url: String): Boolean {
        val clean = url.substringBefore('?').lowercase()
        return clean.endsWith(".mp4") || clean.endsWith(".webm") || clean.endsWith(".mov") || clean.endsWith(".mkv")
    }

    private suspend fun tryInstagramApiOrEmbed(shortcode: String, downloadDir: File): FallbackResult {
        val cookieHeader = CookieManager.getInstance().getCookie("https://www.instagram.com")
        val mediaId = instagramShortcodeToMediaId(shortcode)
        val igHeaders = buildMap {
            put("X-IG-App-ID", "936619743392459")
            put("X-Requested-With", "XMLHttpRequest")
            put("Referer", "https://www.instagram.com/p/$shortcode/")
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
            val files = downloadFilesParallel(apiUrls, cookieHeader, downloadDir)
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
                                        org.json.JSONTokener(raw).nextValue()?.toString()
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
    private suspend fun extractAllViaWebView(pageUrl: String): List<String> = withContext(Dispatchers.Main) {
        withTimeoutOrNull(18_000L) {
            suspendCancellableCoroutine { cont ->
                val webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                }
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

                val interceptedVideos = java.util.concurrent.CopyOnWriteArrayList<String>()

                val cleanupAndResume = { result: List<String> ->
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

                val preferImagesOnly = pageUrl.contains("facebook.com", ignoreCase = true) ||
                    pageUrl.contains("fb.com", ignoreCase = true) ||
                    pageUrl.contains("x.com", ignoreCase = true) ||
                    pageUrl.contains("twitter.com", ignoreCase = true)

                val jsExtract = """
                    (function() {
                        if (!$preferImagesOnly) {
                            var fvKey = Object.keys(window).find(function(k) { return k.indexOf('flashvars_') === 0 && window[k] && window[k].mediaDefinitions; });
                            if (fvKey) {
                                var defs = window[fvKey].mediaDefinitions.filter(function(d) { return d.videoUrl; });
                                var directMp4 = defs.filter(function(d) { return d.format === 'mp4' && d.videoUrl.indexOf('get_media') === -1 && d.videoUrl.indexOf('.mp4') !== -1; });
                                var hls = defs.filter(function(d) { return d.format === 'hls' || d.videoUrl.indexOf('.m3u8') !== -1; });
                                var pick = directMp4.length ? directMp4[directMp4.length - 1] : (hls.length ? hls[hls.length - 1] : null);
                                if (pick && pick.videoUrl) return JSON.stringify([pick.videoUrl]);
                            }
                            var v = document.querySelector('video source[src], video[src]');
                            if (v && v.src && v.src.indexOf('blob:') !== 0) return JSON.stringify([v.src]);
                            var ogV = document.querySelector('meta[property="og:video"], meta[property="og:video:secure_url"]');
                            if (ogV && ogV.content) return JSON.stringify([ogV.content]);
                            var html = document.documentElement.innerHTML.replace(/\\\//g, '/').replace(/\\u0026/g, '&');
                            var mp4 = html.match(/https?:\/\/[^"'\s<>]+\.mp4[^"'\s<>]*/i);
                            if (mp4) return JSON.stringify([mp4[0]]);
                            var m3u8 = html.match(/https?:\/\/[^"'\s<>]+\.m3u8[^"'\s<>]*/i);
                            if (m3u8) return JSON.stringify([m3u8[0]]);
                        }

                        var set = {};
                        document.querySelectorAll('img[src*="pbs.twimg.com/media/"]').forEach(function(img) {
                            var u = img.src.replace(/([?&]name=)[^&]+/, '$1large');
                            set[u] = 1;
                        });
                        document.querySelectorAll('img[src*="scontent"]').forEach(function(img) {
                            if (img.naturalWidth >= 250 && img.naturalHeight >= 250) {
                                set[img.src] = 1;
                            }
                        });
                        var imgs = Object.keys(set);
                        if (imgs.length > 0) return JSON.stringify(imgs);

                        var ogImgs = [];
                        document.querySelectorAll('meta[property="og:image"]').forEach(function(m) {
                            if (m.content) ogImgs.push(m.content);
                        });
                        return ogImgs.length ? JSON.stringify(ogImgs) : '[]';
                    })();
                """.trimIndent()

                var settled = false
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString()
                        if (reqUrl != null && isVideoStreamUrl(reqUrl)) {
                            interceptedVideos.add(reqUrl)
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (settled) return
                        settled = true
                        Handler(Looper.getMainLooper()).postDelayed({
                            if (!cont.isActive) return@postDelayed
                            val sniffed = selectBestVideoStreamUrl(interceptedVideos)
                            webView.evaluateJavascript(jsExtract) { raw ->
                                val jsUrls = runCatching {
                                    val jsonStr = org.json.JSONTokener(raw).nextValue()?.toString() ?: "[]"
                                    val arr = org.json.JSONArray(jsonStr)
                                    (0 until arr.length()).mapNotNull { i ->
                                        arr.optString(i).takeIf { it.startsWith("http") }
                                    }
                                }.getOrDefault(emptyList())

                                val jsHasVideo = jsUrls.firstOrNull()?.let { isVideoStreamUrl(it) } == true
                                val finalUrls = when {
                                    preferImagesOnly -> jsUrls
                                    pageUrl.contains("pornhub.", ignoreCase = true) && jsHasVideo -> jsUrls
                                    sniffed != null -> listOf(sniffed)
                                    else -> jsUrls
                                }
                                cleanupAndResume(finalUrls)
                            }
                        }, 4000L)
                    }
                }
                if (pageUrl.contains("pornhub.", ignoreCase = true)) {
                    val host = runCatching { URL(pageUrl).host }.getOrNull()
                    if (!host.isNullOrBlank()) {
                        CookieManager.getInstance().setCookie("https://$host", "accessAgeDisclaimerPH=1; path=/")
                    }
                }
                webView.loadUrl(pageUrl)
            }
        } ?: emptyList()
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
        downloadDir: File
    ): List<File> = coroutineScope {
        urls.map { url ->
            async(Dispatchers.IO) { downloadFile(url, cookieHeader, downloadDir) }
        }.awaitAll().filterNotNull()
    }

    private fun downloadFile(mediaUrl: String, cookieHeader: String?, downloadDir: File): File? {
        return runCatching {
            val conn = openConnection(mediaUrl, cookieHeader)
            if (conn.responseCode !in 200..299) return null
            val contentType = conn.contentType.orEmpty()
            if (contentType.startsWith("text/", ignoreCase = true)) return null

            conn.inputStream.use { input ->
                val header = ByteArray(16)
                val read = input.read(header)
                if (read <= 0) return null
                val slice = if (read == header.size) header else header.copyOf(read)
                val ext = detectMediaExtension(slice, contentType) ?: return null

                val outFile = File(downloadDir, "media_${System.currentTimeMillis()}_${(100..999).random()}.$ext")
                outFile.outputStream().use { output ->
                    output.write(slice)
                    input.copyTo(output)
                }
                if (!downloadDir.absolutePath.startsWith(context.filesDir.absolutePath)) {
                    MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), null, null)
                }
                outFile
            }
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
            readTimeout = 15_000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36"
            )
            if (!cookieHeader.isNullOrBlank()) {
                setRequestProperty("Cookie", cookieHeader)
            }
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
    }
}
