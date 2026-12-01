package com.lagradost.desktop.player

import java.net.URI
import java.net.URLDecoder

/**
 * One file, one entry in the subtitle list. Extractors hand out the same subtitle file under addresses that differ only in what signs them
 * (a token, an expiry time) or wrapped in a proxy address (…/proxy?url=<the file>), so the list showed it two or three times.
 * [canonical] is the address with the wrapping taken off and the signing left out; it is only used to compare, never to fetch.
 */
object SubtitleAddress {
    /** Query names that only sign or time-limit an address */
    private val signing = setOf(
        "token", "sig", "signature", "expires", "expiry", "exp", "hash", "auth", "key-pair-id", "policy", "verify", "hmac", "md5",
    )

    /** Short names that mean signing only on an address of a subtitle file (elsewhere "e" or "h" may choose the file) */
    private val shortSigning = setOf("e", "h", "st", "ts")

    /** Query names that wrap another address */
    private val wrapping = listOf("url", "src", "target", "u", "file")

    private val subtitleFile = Regex("""\.(vtt|srt|ass|ssa|sub|ttml|dfxp)$""", RegexOption.IGNORE_CASE)

    fun canonical(address: String): String {
        var url = address.trim()
        // a proxy around the file: the address inside (at most twice: a proxy of a proxy)
        repeat(2) { unwrap(url)?.let { url = it } }
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host?.lowercase() ?: return url
        val path = uri.rawPath.orEmpty()
        val isSubtitleFile = subtitleFile.containsMatchIn(path)
        val kept = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.filterNot { part ->
            val name = part.substringBefore('=').lowercase()
            name in signing || name.startsWith("x-amz-") || name.startsWith("x-goog-") || (isSubtitleFile && name in shortSigning)
        }.sorted()
        return host + (if (uri.port > 0) ":" + uri.port else "") + path + if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
    }

    private fun unwrap(url: String): String? {
        val query = url.substringAfter('?', "").ifEmpty { return null }
        for (part in query.split('&')) {
            val name = part.substringBefore('=').lowercase()
            if (name !in wrapping) continue
            val value = runCatching { URLDecoder.decode(part.substringAfter('=', ""), Charsets.UTF_8) }.getOrNull() ?: continue
            if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) return value
        }
        return null
    }
}
