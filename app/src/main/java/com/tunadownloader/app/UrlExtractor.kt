package com.tunadownloader.app

private val URL_REGEX = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""")

/** Extracts the first http/https URL from shared text, trimming trailing punctuation. */
fun extractUrl(text: String): String? {
    val match = URL_REGEX.find(text) ?: return null
    return match.value.trimEnd('.', ',', ';', ')', ']', '!')
}
