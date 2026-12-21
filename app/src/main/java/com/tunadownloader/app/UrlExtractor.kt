package com.tunadownloader.app

import java.math.BigInteger

private val URL_REGEX = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""")
private val OG_VIDEO_REGEX = Regex("""<meta[^>]+property=["']og:video(?::url|:secure_url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val OG_IMAGE_REGEX = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val DISPLAY_URL_REGEX = Regex(""""display_url"\s*:\s*"([^"]+)"""")
private val EMBED_IMAGE_REGEX = Regex("""class=["']EmbeddedMediaImage["'][^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val IG_SHORTCODE_REGEX = Regex("""instagram\.com/(?:p|reel|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
private const val IG_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

/** Extracts the first http/https URL from shared text, trimming trailing punctuation. */
fun extractUrl(text: String): String? {
    val match = URL_REGEX.find(text) ?: return null
    return match.value.trimEnd('.', ',', ';', ')', ']', '!')
}

/** Converts an HTTP Cookie header string into Netscape cookies.txt format for yt-dlp. */
fun cookiesToNetscape(cookieHeader: String, domain: String = ".instagram.com"): String {
    val sb = StringBuilder("# Netscape HTTP Cookie File\n")
    cookieHeader.split(';').forEach { part ->
        val idx = part.indexOf('=')
        if (idx > 0) {
            val name = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim()
            if (name.isNotEmpty()) {
                sb.append("$domain\tTRUE\t/\tTRUE\t2147483647\t$name\t$value\n")
            }
        }
    }
    return sb.toString()
}

/** Extracts a specific cookie value (e.g. csrftoken) from an HTTP Cookie header string. */
fun extractCookieValue(cookieHeader: String?, name: String): String? {
    if (cookieHeader.isNullOrBlank()) return null
    for (part in cookieHeader.split(';')) {
        val idx = part.indexOf('=')
        if (idx > 0 && part.substring(0, idx).trim() == name) {
            return part.substring(idx + 1).trim().takeIf { it.isNotEmpty() }
        }
    }
    return null
}

/** Returns true for Facebook photo/post URLs where yt-dlp may mistakenly grab unrelated feed/comment videos. */
fun isFacebookPhotoUrl(url: String): Boolean {
    val lower = url.lowercase()
    if (!lower.contains("facebook.com/") && !lower.contains("fb.com/")) return false
    return lower.contains("/share/p/") ||
        lower.contains("/photo.php") ||
        lower.contains("/photo/") ||
        lower.contains("/photo?") ||
        lower.contains("/photos/")
}

/** Extracts an Instagram post/reel shortcode from a URL. */
fun extractInstagramShortcode(url: String): String? =
    IG_SHORTCODE_REGEX.find(url)?.groupValues?.getOrNull(1)

/** Converts an Instagram shortcode to its numeric media ID for the web API. */
fun instagramShortcodeToMediaId(shortcode: String): String {
    var id = BigInteger.ZERO
    val base = BigInteger.valueOf(64)
    for (ch in shortcode) {
        val idx = IG_ALPHABET.indexOf(ch)
        if (idx < 0) break
        id = id.multiply(base).add(BigInteger.valueOf(idx.toLong()))
    }
    return id.toString()
}

/** Extracts a video or image URL from HTML metadata or Instagram embed markup. */
fun extractMediaUrlFromHtml(html: String): String? =
    extractAllMediaUrlsFromHtml(html).firstOrNull()

/** Extracts all video or image URLs from HTML metadata or Instagram embed markup. */
fun extractAllMediaUrlsFromHtml(html: String): List<String> {
    val video = OG_VIDEO_REGEX.find(html)?.groupValues?.getOrNull(1)
    if (video != null) {
        return listOf(video.replace("&amp;", "&").replace("\\u0026", "&"))
    }
    val urls = linkedSetOf<String>()
    EMBED_IMAGE_REGEX.findAll(html).forEach { m ->
        m.groupValues.getOrNull(1)?.let { urls.add(it.replace("&amp;", "&").replace("\\u0026", "&")) }
    }
    OG_IMAGE_REGEX.findAll(html).forEach { m ->
        m.groupValues.getOrNull(1)?.let { urls.add(it.replace("&amp;", "&").replace("\\u0026", "&")) }
    }
    if (urls.isEmpty()) {
        DISPLAY_URL_REGEX.findAll(html).forEach { m ->
            m.groupValues.getOrNull(1)?.let { urls.add(it.replace("&amp;", "&").replace("\\u0026", "&")) }
        }
    }
    return urls.toList()
}

private val AD_OR_PREVIEW_KEYWORDS = listOf(
    "doubleclick", "googlesyndication", "/ads/", "/ad/", "adserver", "adnxs",
    "exoclick", "trafficjunky", "juicyads", "tsyndicate", "realsrv", "popads",
    "banner", "preroll", "pre-roll", "vast", "promo", "preview", "teaser", "thumb"
)

/** Returns true if a network request URL looks like a direct video or HLS manifest (ignoring ads/previews). */
fun isVideoStreamUrl(url: String): Boolean {
    val lower = url.lowercase()
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
    if (AD_OR_PREVIEW_KEYWORDS.any { lower.contains(it) }) return false
    val path = lower.substringBefore('?')
    return path.endsWith(".m3u8") || path.endsWith(".mp4") || lower.contains(".m3u8?") || lower.contains(".mp4?")
}

/** Picks the most likely main video stream from intercepted URLs (prefers HLS .m3u8 over ad/banner .mp4). */
fun selectBestVideoStreamUrl(urls: List<String>): String? {
    val valid = urls.filter { isVideoStreamUrl(it) }.distinct()
    if (valid.isEmpty()) return null
    val hls = valid.filter { it.contains(".m3u8", ignoreCase = true) }
    if (hls.isNotEmpty()) {
        return hls.firstOrNull {
            val l = it.lowercase()
            l.contains("master.m3u8") || l.contains("index.m3u8") || l.contains("playlist.m3u8")
        } ?: hls.last()
    }
    return valid.last()
}

/**
 * Copies valid 188-byte MPEG-TS packets from [input] to [output], skipping any fake
 * image headers (e.g. PNG/JPG prepended to each HLS segment) by resyncing on 3
 * consecutive 0x47 sync bytes spaced 188 bytes apart.
 */
fun stripFakeHeadersFromTsStream(input: java.io.InputStream, output: java.io.OutputStream) {
    val pkt = 188
    val minSync = pkt * 2 + 1 // need i, i+188, i+376
    val sync = 0x47.toByte()
    val buf = ByteArray(256 * 1024)
    var filled = 0
    var pos = 0

    while (true) {
        if (filled - pos < minSync) {
            val remaining = filled - pos
            if (remaining > 0 && pos > 0) {
                System.arraycopy(buf, pos, buf, 0, remaining)
            }
            filled = remaining
            pos = 0
            while (filled < buf.size) {
                val n = input.read(buf, filled, buf.size - filled)
                if (n <= 0) break
                filled += n
            }
        }
        if (filled - pos < minSync) {
            // Flush any trailing complete 188-byte packets aligned to 0x47
            while (pos + pkt <= filled && buf[pos] == sync) {
                output.write(buf, pos, pkt)
                pos += pkt
            }
            break
        }

        if (buf[pos] == sync && buf[pos + pkt] == sync && buf[pos + pkt * 2] == sync) {
            output.write(buf, pos, pkt)
            pos += pkt
        } else {
            // Hit a fake header between segments — scan forward to next valid TS sync triplet
            var found = -1
            val limit = filled - pkt * 2
            for (i in (pos + 1) until limit) {
                if (buf[i] == sync && buf[i + pkt] == sync && buf[i + pkt * 2] == sync) {
                    found = i
                    break
                }
            }
            pos = if (found >= 0) found else (filled - minSync + 1)
        }
    }
}

/** Detects real image/video extension from magic bytes or Content-Type; returns null for HTML/unknown data. */
fun detectMediaExtension(header: ByteArray, contentType: String): String? {
    if (header.size >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
        return "jpg"
    }
    if (header.size >= 4 && header[0] == 0x89.toByte() && header[1] == 0x50.toByte() && header[2] == 0x4E.toByte() && header[3] == 0x47.toByte()) {
        return "png"
    }
    if (header.size >= 12 &&
        header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte() &&
        header[10] == 'B'.code.toByte() && header[11] == 'P'.code.toByte()
    ) {
        return "webp"
    }
    if (header.size >= 8 &&
        header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
        header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
    ) {
        return "mp4"
    }
    return when {
        contentType.contains("video/mp4", ignoreCase = true) -> "mp4"
        contentType.contains("image/jpeg", ignoreCase = true) -> "jpg"
        contentType.contains("image/png", ignoreCase = true) -> "png"
        contentType.contains("image/webp", ignoreCase = true) -> "webp"
        else -> null
    }
}
