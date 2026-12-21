package com.tunadownloader.app

import java.math.BigInteger
import java.net.URI

private val URL_REGEX = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""")
private val OG_VIDEO_REGEX = Regex("""<meta[^>]+property=["']og:video(?::url|:secure_url)?["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val OG_IMAGE_REGEX = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val DISPLAY_URL_REGEX = Regex(""""display_url"\s*:\s*"([^"]+)"""")
private val EMBED_IMAGE_REGEX = Regex("""class=["']EmbeddedMediaImage["'][^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val JSON_LD_SCRIPT_REGEX = Regex("""<script[^>]+type=["']application/ld\+json["'][^>]*>(.*?)</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val CONTENT_URL_REGEX = Regex(""""contentUrl"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
private val IG_SHORTCODE_REGEX = Regex("""instagram\.com/(?:p|reel|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
private const val IG_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

data class MediaCandidate(
    val url: String,
    val contentType: String = "",
    val source: String = "",
    val score: Int = scoreMediaCandidate(url, contentType)
)

/** Extracts the first http/https URL from shared text, trimming trailing punctuation. */
fun extractUrl(text: String): String? {
    val match = URL_REGEX.find(text) ?: return null
    return match.value.trimEnd('.', ',', ';', ')', ']', '!')
}

/** Unescapes HTML/JSON encoded URLs and validates http(s) scheme; returns null for blob/data/invalid URLs. */
fun normalizeMediaUrl(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val cleaned = raw.trim()
        .trimEnd('\\', '"', '\'', ')', ';', ',')
        .replace("&amp;", "&")
        .replace("&#38;", "&")
        .replace("&#x26;", "&")
        .replace("\\/", "/")
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("\\u003d", "=", ignoreCase = true)
        .replace("\\u002f", "/", ignoreCase = true)
        .trim()
    val lower = cleaned.lowercase()
    return cleaned.takeIf { lower.startsWith("http://") || lower.startsWith("https://") }
}

/** Returns scheme://host[:port] for Origin header forwarding, or null if URL cannot be parsed. */
fun originFromUrl(url: String): String? {
    return runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host ?: return null
        val port = uri.port
        if (port > 0 && !((scheme == "https" && port == 443) || (scheme == "http" && port == 80))) {
            "$scheme://$host:$port"
        } else {
            "$scheme://$host"
        }
    }.getOrNull()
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

/** Extracts contentUrl entries from JSON-LD VideoObject script blocks. */
fun extractJsonLdMediaUrls(html: String): List<String> {
    val urls = linkedSetOf<String>()
    JSON_LD_SCRIPT_REGEX.findAll(html).forEach { scriptMatch ->
        val body = scriptMatch.groupValues[1]
        if (body.contains("VideoObject", ignoreCase = true) || body.contains("contentUrl", ignoreCase = true)) {
            CONTENT_URL_REGEX.findAll(body).forEach { m ->
                normalizeMediaUrl(m.groupValues.getOrNull(1))?.let { urls.add(it) }
            }
        }
    }
    return urls.toList()
}

/** Extracts a video or image URL from HTML metadata or Instagram embed markup. */
fun extractMediaUrlFromHtml(html: String): String? =
    extractAllMediaUrlsFromHtml(html).firstOrNull()

/** Extracts all video or image URLs from HTML metadata, JSON-LD VideoObject, or Instagram embed markup. */
fun extractAllMediaUrlsFromHtml(html: String): List<String> {
    val videoUrls = linkedSetOf<String>()
    OG_VIDEO_REGEX.findAll(html).forEach { m ->
        normalizeMediaUrl(m.groupValues.getOrNull(1))?.let { videoUrls.add(it) }
    }
    extractJsonLdMediaUrls(html).forEach { videoUrls.add(it) }
    if (videoUrls.isNotEmpty()) {
        return rankMediaCandidates(videoUrls.map { MediaCandidate(it) }).map { it.url }
    }

    val urls = linkedSetOf<String>()
    EMBED_IMAGE_REGEX.findAll(html).forEach { m ->
        normalizeMediaUrl(m.groupValues.getOrNull(1))?.let { urls.add(it) }
    }
    OG_IMAGE_REGEX.findAll(html).forEach { m ->
        normalizeMediaUrl(m.groupValues.getOrNull(1))?.let { urls.add(it) }
    }
    if (urls.isEmpty()) {
        DISPLAY_URL_REGEX.findAll(html).forEach { m ->
            normalizeMediaUrl(m.groupValues.getOrNull(1))?.let { urls.add(it) }
        }
    }
    return urls.toList()
}

private val AD_OR_PREVIEW_KEYWORDS = listOf(
    "doubleclick", "googlesyndication", "/ads/", "/ad/", "adserver", "adnxs",
    "exoclick", "trafficjunky", "juicyads", "tsyndicate", "realsrv", "popads",
    "banner", "preroll", "pre-roll", "midroll", "mid-roll", "postroll",
    "vast", "vpaid", "ima3", "promo", "preview", "teaser", "thumb", "poster",
    "pixel", "tracker", "analytics", "telemetry", "beacon", "sprite", "storyboard"
)

private val VIDEO_EXTENSIONS = listOf(".m3u8", ".mpd", ".mp4", ".webm", ".mov", ".mkv", ".m4s", ".ts")
private val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp")
private val VIDEO_MIME_KEYWORDS = listOf(
    "application/vnd.apple.mpegurl",
    "application/x-mpegurl",
    "application/dash+xml",
    "video/mp4",
    "video/webm",
    "video/quicktime",
    "video/x-matroska",
    "video/mp2t",
    "video/iso.segment"
)

/** Returns true if a URL appears to be an ad, tracker, thumbnail, or preview clip. */
fun isAdOrTrackerUrl(url: String): Boolean {
    val lower = url.lowercase()
    return AD_OR_PREVIEW_KEYWORDS.any { lower.contains(it) }
}

private fun hasExtension(url: String, exts: List<String>): Boolean {
    val lower = url.lowercase()
    val path = lower.substringBefore('?').substringBefore('#')
    return exts.any { ext -> path.endsWith(ext) || lower.contains("$ext?") }
}

/** Returns true if a network request URL/MIME looks like a video stream or manifest (ignoring ads/previews). */
fun isVideoStreamUrl(url: String, contentType: String = ""): Boolean {
    val normalized = normalizeMediaUrl(url) ?: return false
    if (isAdOrTrackerUrl(normalized)) return false
    val lowerMime = contentType.lowercase()
    return hasExtension(normalized, VIDEO_EXTENSIONS) || VIDEO_MIME_KEYWORDS.any { lowerMime.contains(it) }
}

/** Scores a media candidate: master .m3u8 > .mpd > variant .m3u8 > .mp4 > .webm/.mov/.mkv > .m4s/.ts > image. */
fun scoreMediaCandidate(url: String, contentType: String = ""): Int {
    val normalized = normalizeMediaUrl(url) ?: return -100
    if (isAdOrTrackerUrl(normalized)) return -100

    val lower = normalized.lowercase()
    val path = lower.substringBefore('?').substringBefore('#')
    val mime = contentType.lowercase()

    val isHls = path.endsWith(".m3u8") || lower.contains(".m3u8?") ||
        mime.contains("mpegurl")
    val isDash = path.endsWith(".mpd") || lower.contains(".mpd?") ||
        mime.contains("dash+xml")
    val isMp4 = path.endsWith(".mp4") || lower.contains(".mp4?") || mime.contains("video/mp4")
    val isOtherVideo = path.endsWith(".webm") || lower.contains(".webm?") ||
        path.endsWith(".mov") || lower.contains(".mov?") ||
        path.endsWith(".mkv") || lower.contains(".mkv?") ||
        mime.contains("video/webm") || mime.contains("video/quicktime") || mime.contains("video/x-matroska")
    val isSegment = path.endsWith(".m4s") || lower.contains(".m4s?") ||
        path.endsWith(".ts") || lower.contains(".ts?") ||
        mime.contains("video/mp2t") || mime.contains("video/iso.segment")
    val isImage = hasExtension(normalized, IMAGE_EXTENSIONS) || mime.startsWith("image/")

    val qualityBonus = when {
        lower.contains("2160") || lower.contains("4k") -> 8
        lower.contains("1080") -> 6
        lower.contains("720") -> 4
        lower.contains("360") || lower.contains("240") || lower.contains("144") -> -6
        else -> 0
    }

    return when {
        isHls -> {
            val isMaster = lower.contains("master") || lower.contains("index.m3u8") ||
                lower.contains("playlist.m3u8") || lower.contains("manifest")
            (if (isMaster) 100 else 80) + qualityBonus
        }
        isDash -> 90 + qualityBonus
        isMp4 -> 65 + qualityBonus
        isOtherVideo -> 60 + qualityBonus
        isSegment -> 25
        isImage -> 15
        else -> 0
    }
}

/** Normalizes, filters ads, deduplicates, and ranks media candidates highest score first. */
fun rankMediaCandidates(candidates: List<MediaCandidate>): List<MediaCandidate> {
    val bestByUrl = LinkedHashMap<String, MediaCandidate>()
    for (candidate in candidates) {
        val norm = normalizeMediaUrl(candidate.url) ?: continue
        val score = scoreMediaCandidate(norm, candidate.contentType)
        if (score <= 0) continue
        val scored = candidate.copy(url = norm, score = score)
        val existing = bestByUrl[norm]
        if (existing == null || scored.score >= existing.score) {
            bestByUrl[norm] = scored
        }
    }
    return bestByUrl.values.sortedWith(compareByDescending<MediaCandidate> { it.score })
}

/** Picks the highest-ranked video stream from intercepted URLs (master .m3u8 > .mpd > variant .m3u8 > .mp4 > ...). */
fun selectBestVideoStreamUrl(urls: List<String>): String? {
    return rankMediaCandidates(urls.map { MediaCandidate(it) })
        .firstOrNull { it.score >= 25 }
        ?.url
}

/** Detects DRM signals in URLs, manifests, or yt-dlp logs and returns a concise user hint, or null. */
fun detectDrmHint(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val lower = text.lowercase()
    return when {
        lower.contains("widevine") || lower.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed") ->
            "Phát hiện bảo vệ DRM (Widevine) — nội dung bị khóa bản quyền, không thể tải."
        lower.contains("playready") || lower.contains("9a04f079-9840-4286-ab92-e65be0885f95") ->
            "Phát hiện bảo vệ DRM (PlayReady) — nội dung bị khóa bản quyền, không thể tải."
        lower.contains("fairplay") || lower.contains("com.apple.fps") || lower.contains("skd://") ->
            "Phát hiện bảo vệ DRM (FairPlay) — nội dung bị khóa bản quyền, không thể tải."
        lower.contains("clearkey") || lower.contains("drm protected") ||
            lower.contains("contentprotection") || lower.contains("sample-aes") ||
            (lower.contains("drm") && (lower.contains("protect") || lower.contains("encrypt"))) ->
            "Phát hiện luồng mã hóa DRM — không thể giải mã bằng trình tải này."
        else -> null
    }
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
    var aligned = false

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
            if (aligned) {
                while (pos + pkt <= filled && buf[pos] == sync) {
                    output.write(buf, pos, pkt)
                    pos += pkt
                }
            }
            break
        }

        if (aligned) {
            if (buf[pos] == sync) {
                output.write(buf, pos, pkt)
                pos += pkt
                continue
            }
            aligned = false
        }

        var found = -1
        val limit = filled - pkt * 2
        for (i in pos until limit) {
            if (buf[i] == sync && buf[i + pkt] == sync && buf[i + pkt * 2] == sync) {
                found = i
                break
            }
        }
        if (found >= 0) {
            pos = found
            aligned = true
        } else {
            pos = filled - minSync + 1
        }
    }
}

private fun looksLikeErrorBody(header: ByteArray, contentType: String): Boolean {
    val mime = contentType.lowercase()
    if (mime.contains("text/html") || mime.contains("application/json") || mime.contains("text/xml") || mime.contains("application/xml")) {
        return true
    }
    if (header.isEmpty()) return true
    val prefix = String(header, 0, minOf(header.size, 32), Charsets.ISO_8859_1).trimStart().lowercase()
    return prefix.startsWith("<!doctype") ||
        prefix.startsWith("<html") ||
        prefix.startsWith("<?xml") ||
        prefix.startsWith("<error") ||
        prefix.startsWith("{\"") ||
        prefix.startsWith("[{")
}

/** Detects real image/video extension from magic bytes or Content-Type; returns null for HTML/JSON/unknown data. */
fun detectMediaExtension(header: ByteArray, contentType: String): String? {
    if (looksLikeErrorBody(header, contentType)) return null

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
        ((header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()) ||
            (header[4] == 's'.code.toByte() && header[5] == 't'.code.toByte() &&
                header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()))
    ) {
        return "mp4"
    }
    if (header.size >= 4 &&
        header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() &&
        header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte()
    ) {
        val text = String(header, 0, minOf(header.size, 40), Charsets.ISO_8859_1).lowercase()
        return if (text.contains("matroska")) "mkv" else "webm"
    }
    if (header.isNotEmpty() && header[0] == 0x47.toByte()) {
        val hasSecondSync = header.size >= 189 && header[188] == 0x47.toByte()
        if (hasSecondSync || contentType.contains("mp2t", ignoreCase = true)) {
            return "ts"
        }
    }
    return when {
        contentType.contains("video/mp4", ignoreCase = true) -> "mp4"
        contentType.contains("video/webm", ignoreCase = true) -> "webm"
        contentType.contains("video/quicktime", ignoreCase = true) -> "mov"
        contentType.contains("video/x-matroska", ignoreCase = true) -> "mkv"
        contentType.contains("video/mp2t", ignoreCase = true) -> "ts"
        contentType.contains("image/jpeg", ignoreCase = true) -> "jpg"
        contentType.contains("image/png", ignoreCase = true) -> "png"
        contentType.contains("image/webp", ignoreCase = true) -> "webp"
        else -> null
    }
}
