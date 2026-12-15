package com.tunadownloader.app

private val URL_REGEX = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""")
private val OG_IMAGE_REGEX = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val DISPLAY_URL_REGEX = Regex(""""display_url"\s*:\s*"([^"]+)"""")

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

/** Extracts an image URL from HTML metadata (og:image or Instagram display_url). */
fun extractImageUrlFromHtml(html: String): String? {
    val raw = OG_IMAGE_REGEX.find(html)?.groupValues?.getOrNull(1)
        ?: DISPLAY_URL_REGEX.find(html)?.groupValues?.getOrNull(1)
        ?: return null
    return raw.replace("&amp;", "&").replace("\\u0026", "&")
}
