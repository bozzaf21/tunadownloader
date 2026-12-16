package com.tunadownloader.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/**
 * Fallback media downloader when yt-dlp fails (e.g. Instagram photo/carousel posts,
 * Facebook share/photo posts, or sites blocking non-browser TLS fingerprints with 403).
 */
class MediaFallback(private val context: Context) {

    suspend fun download(pageUrl: String, downloadDir: File): List<File> {
        val shortcode = extractInstagramShortcode(pageUrl)
        if (shortcode != null) {
            val igFiles = tryInstagramApiOrEmbed(shortcode, downloadDir)
            if (igFiles.isNotEmpty()) return igFiles
        }

        val cookieHeader = CookieManager.getInstance().getCookie(pageUrl)
        val directUrl = runCatching {
            val html = fetchText(pageUrl, cookieHeader)
            extractMediaUrlFromHtml(html)
        }.getOrNull()

        if (directUrl != null) {
            downloadFile(directUrl, cookieHeader, downloadDir)?.let { return listOf(it) }
        }

        val webViewMediaUrl = extractViaWebView(pageUrl)
        if (webViewMediaUrl != null) {
            val wvCookies = CookieManager.getInstance().getCookie(pageUrl)
            downloadFile(webViewMediaUrl, wvCookies, downloadDir)?.let { return listOf(it) }
        }

        return emptyList()
    }

    private fun tryInstagramApiOrEmbed(shortcode: String, downloadDir: File): List<File> {
        val cookieHeader = CookieManager.getInstance().getCookie("https://www.instagram.com")
        val mediaId = instagramShortcodeToMediaId(shortcode)

        // 1) Try Instagram web API (supports carousels & high-res images/videos when logged in)
        val apiUrls = runCatching {
            val apiUrl = "https://www.instagram.com/api/v1/media/$mediaId/info/"
            val jsonText = fetchText(apiUrl, cookieHeader, mapOf("X-IG-App-ID" to "936619743392459"))
            parseInstagramMediaJson(jsonText)
        }.getOrDefault(emptyList())

        if (apiUrls.isNotEmpty()) {
            return apiUrls.mapNotNull { mediaUrl -> downloadFile(mediaUrl, cookieHeader, downloadDir) }
        }

        // 2) Fallback to public embed HTML (works without login for many public posts)
        val embedUrl = runCatching {
            val html = fetchText("https://www.instagram.com/p/$shortcode/embed/captioned/", cookieHeader)
            extractMediaUrlFromHtml(html)
        }.getOrNull()

        if (embedUrl != null) {
            downloadFile(embedUrl, cookieHeader, downloadDir)?.let { return listOf(it) }
        }
        return emptyList()
    }

    private fun parseInstagramMediaJson(jsonText: String): List<String> {
        val root = JSONObject(jsonText)
        val items = root.optJSONArray("items") ?: return emptyList()
        if (items.length() == 0) return emptyList()
        val item = items.getJSONObject(0)

        val urls = mutableListOf<String>()
        val carousel = item.optJSONArray("carousel_media")
        if (carousel != null && carousel.length() > 0) {
            for (i in 0 until carousel.length()) {
                extractBestCandidate(carousel.getJSONObject(i))?.let { urls.add(it) }
            }
        } else {
            extractBestCandidate(item)?.let { urls.add(it) }
        }
        return urls
    }

    private fun extractBestCandidate(mediaObj: JSONObject): String? {
        val videos = mediaObj.optJSONArray("video_versions")
        if (videos != null && videos.length() > 0) {
            val url = videos.getJSONObject(0).optString("url")
            if (url.isNotBlank()) return url
        }
        val candidates = mediaObj.optJSONObject("image_versions2")?.optJSONArray("candidates")
        if (candidates != null && candidates.length() > 0) {
            val url = candidates.getJSONObject(0).optString("url")
            if (url.isNotBlank()) return url
        }
        return null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractViaWebView(pageUrl: String): String? = withContext(Dispatchers.Main) {
        withTimeoutOrNull(12_000L) {
            suspendCancellableCoroutine { cont ->
                val webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = true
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

                val jsExtract = """
                    (function() {
                        var v = document.querySelector('video source[src], video[src]');
                        if (v && v.src && v.src.indexOf('blob:') !== 0) return v.src;
                        var ogV = document.querySelector('meta[property="og:video"], meta[property="og:video:secure_url"]');
                        if (ogV && ogV.content) return ogV.content;
                        var html = document.documentElement.innerHTML;
                        var mp4 = html.match(/https?:\/\/[^"'\\\s]+\.mp4[^"'\\\s]*/i);
                        if (mp4) return mp4[0].replace(/\\u0026/g, '&').replace(/\\\//g, '/');
                        var ogI = document.querySelector('meta[property="og:image"]');
                        if (ogI && ogI.content) return ogI.content;
                        var imgs = Array.from(document.querySelectorAll('img[src*="scontent"]'));
                        imgs.sort(function(a, b) { return (b.naturalWidth * b.naturalHeight) - (a.naturalWidth * a.naturalHeight); });
                        if (imgs.length > 0) return imgs[0].src;
                        return '';
                    })();
                """.trimIndent()

                var settled = false
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (settled) return
                        settled = true
                        Handler(Looper.getMainLooper()).postDelayed({
                            if (!cont.isActive) return@postDelayed
                            webView.evaluateJavascript(jsExtract) { raw ->
                                val cleaned = raw?.trim()?.removeSurrounding("\"")
                                    ?.takeIf { it.startsWith("http") }
                                cleanupAndResume(cleaned)
                            }
                        }, 2000L)
                    }
                }
                webView.loadUrl(pageUrl)
            }
        }
    }

    private fun fetchText(
        targetUrl: String,
        cookieHeader: String?,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val conn = openConnection(targetUrl, cookieHeader, extraHeaders)
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun downloadFile(mediaUrl: String, cookieHeader: String?, downloadDir: File): File? {
        return runCatching {
            val conn = openConnection(mediaUrl, cookieHeader)
            val contentType = conn.contentType.orEmpty()
            val ext = when {
                contentType.contains("video") || mediaUrl.contains(".mp4", ignoreCase = true) -> "mp4"
                contentType.contains("png") -> "png"
                contentType.contains("webp") -> "webp"
                else -> "jpg"
            }
            val outFile = File(downloadDir, "media_${System.currentTimeMillis()}_${(100..999).random()}.$ext")
            conn.inputStream.use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
            MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), null, null)
            outFile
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
