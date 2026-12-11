package com.lagradost.desktop.player

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Response

/**
 * Shared RFC 6265 session cookie store for loopback media proxies ([HlsProxy], [DashProxy],
 * [RangeProxy], and [OnDemandDash]).
 *
 * Uses [Cookie.parse] and [Cookie.matches] to enforce domain, path, expiry, and `Secure`
 * matching, and deduplicates cookie names so rotated or deleted `Set-Cookie` values replace
 * stale entries from the link's initial `Cookie` header.
 */
class ProxyCookieStore(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Key(val name: String, val domain: String, val path: String)

    private val cookies = LinkedHashMap<Key, Cookie>()
    private val deleted = LinkedHashMap<Key, Cookie>()

    @Synchronized
    fun isNotEmpty(): Boolean {
        val now = nowMs()
        return cookies.values.any { it.expiresAt > now }
    }

    @Synchronized
    fun remember(url: HttpUrl, setCookie: String) {
        val cookie = Cookie.parse(url, setCookie) ?: return
        val key = Key(cookie.name, cookie.domain, cookie.path)
        cookies.remove(key)
        deleted.remove(key)
        if (cookie.expiresAt <= nowMs()) {
            deleted[key] = cookie
            if (deleted.size > MAX_COOKIES) deleted.remove(deleted.keys.first())
            return
        }
        cookies[key] = cookie
        if (cookies.size > MAX_COOKIES) cookies.remove(cookies.keys.first())
    }

    @Synchronized
    fun rememberFromResponse(response: Response) {
        val chain = ArrayList<Response>()
        var cur: Response? = response
        while (cur != null) {
            chain.add(cur)
            cur = cur.priorResponse
        }
        for (i in chain.lastIndex downTo 0) {
            val r = chain[i]
            val reqUrl = r.request.url
            for (header in r.headers("Set-Cookie")) {
                remember(reqUrl, header)
            }
        }
    }

    @Synchronized
    fun copy(): ProxyCookieStore {
        val clone = ProxyCookieStore(nowMs)
        clone.cookies.putAll(cookies)
        clone.deleted.putAll(deleted)
        return clone
    }

    /**
     * Builds the outbound `Cookie` header for [url] by merging any matching session cookies over
     * the link's initial [own] `Cookie` header. Any cookie name rotated or deleted by a matching
     * `Set-Cookie` for [url] is omitted from [own].
     */
    @Synchronized
    fun cookieFor(url: HttpUrl, own: String?): String? {
        val now = nowMs()
        val active = cookies.values
            .filter { it.expiresAt > now && it.matches(url) }
            .sortedByDescending { it.path.length }
        val overriddenNames = HashSet<String>(active.size + deleted.size)
        for (c in active) overriddenNames.add(c.name)
        for (c in deleted.values) {
            if (c.matches(url)) overriddenNames.add(c.name)
        }

        val parts = ArrayList<String>()
        if (!own.isNullOrBlank()) {
            for (raw in own.split(';')) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val name = trimmed.substring(0, eq).trim()
                    if (name in overriddenNames) continue
                }
                parts.add(trimmed)
            }
        }
        for (c in active) {
            parts.add("${c.name}=${c.value}")
        }
        return parts.joinToString("; ").takeIf { it.isNotEmpty() }
    }

    companion object {
        private const val MAX_COOKIES = 128
    }
}
