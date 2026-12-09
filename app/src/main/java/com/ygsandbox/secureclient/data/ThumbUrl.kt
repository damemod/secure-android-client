package com.ygsandbox.secureclient.data

import java.net.URI

/** Resolve image references against the fetched document, never a page's <base> tag.
 * The native image loader separately enforces the confirmed-host allowlist. */
internal fun resolveThumbUrl(raw: String, documentUrl: String): String {
    val value = raw.trim()
    if (value.isEmpty()) return ""
    return runCatching {
        val base = URI(documentUrl)
        // java.net.URI.resolve drops the final path segment for query-only
        // references. They replace the query of the current document instead.
        val url = if (value.startsWith("?")) {
            URI(base.toASCIIString().substringBefore('#').substringBefore('?') + value)
        } else {
            base.resolve(value)
        }
        if (url.host.isNullOrEmpty() || url.rawUserInfo != null) return ""
        val ascii = url.toASCIIString().substringBefore('#')
        when {
            url.scheme.equals("https", ignoreCase = true) -> ascii
            // Some sources publish old HTTP cover URLs for HTTPS-capable CDNs.
            // Try HTTPS only and never send the original cleartext request.
            url.scheme.equals("http", ignoreCase = true) && url.port == -1 ->
                "https:" + ascii.substringAfter(':')
            else -> ""
        }
    }.getOrDefault("")
}
