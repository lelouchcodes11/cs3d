package com.lagradost.desktop.platform

import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.base64Encode
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.APP_STRING_SHARE
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * CloudStream share links (`csshare:<base64(apiName)>?<base64(url)>`) and their web redirect wrapper
 * (`https://recloudstream.github.io/csredirect?redirectto=...`).
 */
object ShareLinks {
    private const val REDIRECT_PREFIX_HTTPS = "https://recloudstream.github.io/csredirect"
    private const val REDIRECT_PREFIX_HTTP = "http://recloudstream.github.io/csredirect"

    data class Target(val apiName: String, val url: String)

    fun isRedirectUrl(link: String): Boolean {
        val s = link.trim()
        return s.startsWith(REDIRECT_PREFIX_HTTPS, ignoreCase = true) ||
            s.startsWith(REDIRECT_PREFIX_HTTP, ignoreCase = true)
    }

    fun isShareUri(link: String): Boolean =
        link.trim().startsWith("$APP_STRING_SHARE:", ignoreCase = true)

    fun isShareOrRedirect(link: String): Boolean = isShareUri(link) || isRedirectUrl(link)

    /** Unwraps `https://recloudstream.github.io/csredirect?redirectto=<encoded>` to the decoded target URI, or null. */
    fun unwrapRedirect(link: String): String? {
        val trimmed = link.trim()
        if (!isRedirectUrl(trimmed)) return null
        val query = runCatching { URI(trimmed).rawQuery }.getOrNull()
            ?: trimmed.substringAfter('?', "").takeIf { it.isNotEmpty() }
            ?: return null
        val raw = query.split('&').firstNotNullOfOrNull { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq).equals("redirectto", ignoreCase = true)) pair.substring(eq + 1) else null
        } ?: return null
        return runCatching { URLDecoder.decode(raw, "UTF-8").trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Parses a `csshare:` URI or a `csredirect` wrapper into (apiName, url), handling browser/Windows encoding quirks. */
    fun parse(link: String): Target? {
        val candidate = unwrapRedirect(link) ?: link.trim()
        if (!isShareUri(candidate)) return null
        var body = candidate.substring("$APP_STRING_SHARE:".length).trim()
        // Some browsers/shells normalize custom schemes to `csshare://...`
        if (body.startsWith("//")) body = body.substring(2)
        // If a browser percent-encoded `?` into `%3F`, decode once while preserving literal `+` characters in base64
        if (!body.contains('?') && body.contains('%')) {
            body = runCatching { URLDecoder.decode(body.replace("+", "%2B"), "UTF-8") }.getOrDefault(body)
        }
        val parts = body.split("?", limit = 2)
        if (parts.size != 2) return null
        val apiName = decodeBase64Utf8(parts[0])?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val url = decodeBase64Utf8(parts[1])?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Target(apiName = apiName, url = url)
    }

    /** Formats a share redirect link matching CloudStream Android (`ResultFragmentPhone`). */
    fun buildRedirectUrl(apiName: String, url: String): String {
        val nameBase64 = base64Encode(apiName.toByteArray(Charsets.UTF_8))
        val urlBase64 = base64Encode(url.toByteArray(Charsets.UTF_8))
        val encodedUri = URLEncoder.encode("$APP_STRING_SHARE:$nameBase64?$urlBase64", "UTF-8")
        return "$REDIRECT_PREFIX_HTTPS?redirectto=$encodedUri"
    }

    private fun decodeBase64Utf8(raw: String): String? {
        var s = raw.trim()
        if (s.contains('%')) {
            // Preserve literal '+' characters in Base64 when decoding percent-escapes like %3D or %2F
            s = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8").trim() }.getOrDefault(s)
        }
        val attempts = buildList {
            add(s)
            // Chromium/Edge may append a trailing '/' to custom protocol URIs
            if (s.endsWith("/")) add(s.trimEnd('/'))
        }
        for (attempt in attempts) {
            val cleaned = attempt.replace("\r", "").replace("\n", "").replace('-', '+').replace('_', '/')
            if (cleaned.isEmpty() || cleaned.length % 4 == 1) continue
            val padded = when (cleaned.length % 4) {
                2 -> "$cleaned=="
                3 -> "$cleaned="
                else -> cleaned
            }
            val decoded = runCatching { String(base64DecodeArray(padded), Charsets.UTF_8) }.getOrNull()
            if (decoded != null) return decoded
        }
        return null
    }
}
