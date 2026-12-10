package com.lagradost.desktop.net

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpExchange
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.security.SecureRandom

/** Raised when an upstream URL, resolved IP address, or HTTP redirect targets a blocked private/loopback network. */
class PrivateNetworkBlockedException(message: String) : IOException(message)

/**
 * Shared SSRF and loopback-request guard for host-side media proxies (`HlsProxy`, `DashProxy`, `RangeProxy`).
 *
 * Enforces [PrivateNetworkGuard] across three layers:
 * 1. URL validation at proxy entry (`wrap`), manifest rewrite/normalization, and before issuing upstream requests.
 * 2. OkHttp [Dns] validation of every resolved [InetAddress] against [PrivateNetworkGuard.isPrivate] (preventing DNS rebinding).
 * 3. OkHttp application & network interceptors validating request URLs, connected socket IPs, and 3xx redirect `Location` targets.
 */
object PrivateNetworkHttp {
    private val rng = SecureRandom()
    private val localSuffixes = listOf(
        ".localhost", ".local", ".internal", ".lan", ".home", ".corp", ".intranet", ".home.arpa", ".localdomain",
    )
    private val validLoopbackHosts = setOf("localhost", "127.0.0.1", "[::1]", "::1")

    /** Generates an unpredictable 128-bit hex session ID. */
    fun newSessionId(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) sb.append("%02x".format(b))
        return sb.toString()
    }

    /** Whether [url] is an HTTP/HTTPS URL permitted by [PrivateNetworkGuard]. */
    fun isAllowedHttpUrl(url: String): Boolean {
        val httpUrl = url.trim().toHttpUrlOrNull() ?: return false
        return isAllowedHttpUrl(httpUrl)
    }

    /** Whether [url] is an HTTP/HTTPS URL permitted by [PrivateNetworkGuard] syntax rules (resolved IPs are enforced by [GuardedDns] and [GuardNetworkInterceptor]). */
    fun isAllowedHttpUrl(url: HttpUrl): Boolean {
        if (url.scheme != "http" && url.scheme != "https") return false
        return PrivateNetworkGuard.isAllowedHostSyntax(url.host)
    }

    /**
     * Shared playback/recording/external-player URL validator.
     * Permits [url] only when it has no NUL/CR/LF characters, does not start with `-`, uses an explicit `http://` or `https://` scheme
     * with a non-empty authority, and satisfies either [isAllowedHttpUrl] or (when [allowOwnTorrent] is true) [com.lagradost.desktop.torrent.TorrentEngine.isOwnAddress].
     */
    fun isAllowedPlaybackUrl(url: String, allowOwnTorrent: Boolean = true): Boolean {
        if (url.isBlank() || url.startsWith("-")) return false
        if (url.any { it == '\u0000' || it == '\r' || it == '\n' }) return false
        val lower = url.lowercase(java.util.Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val schemeEnd = url.indexOf("://")
        val afterScheme = url.substring(schemeEnd + 3)
        if (afterScheme.isBlank() || afterScheme.startsWith("/")) return false
        val encoded = UrlFix.encode(url)
        if (allowOwnTorrent && com.lagradost.desktop.torrent.TorrentEngine.isOwnAddress(encoded)) return true
        return isAllowedHttpUrl(encoded)
    }

    /** Throws [PrivateNetworkBlockedException] if [url] is not an allowed HTTP/HTTPS URL. */
    fun requireAllowedHttpUrl(url: String): HttpUrl {
        val httpUrl = url.trim().toHttpUrlOrNull()
            ?: throw PrivateNetworkBlockedException("Blocked invalid or non-HTTP URL")
        if (!isAllowedHttpUrl(httpUrl)) {
            throw PrivateNetworkBlockedException("Blocked private-network URL: ${httpUrl.host}")
        }
        return httpUrl
    }

    /** Throws [PrivateNetworkBlockedException] if [url] is not an allowed HTTP/HTTPS URL. */
    fun requireAllowedHttpUrl(url: HttpUrl): HttpUrl {
        if (!isAllowedHttpUrl(url)) {
            throw PrivateNetworkBlockedException("Blocked private-network URL: ${url.host}")
        }
        return url
    }

    private fun normalizeHost(host: String): String = host.trim().lowercase().trim('[', ']', '.')

    private fun isTestAllowedHost(host: String): Boolean = normalizeHost(host) in PrivateNetworkGuard.testAllowedHosts

    /** OkHttp [Dns] wrapper that rejects any hostname resolving to a private, loopback, or link-local IP address. */
    class GuardedDns(private val delegate: Dns) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val host = normalizeHost(hostname)
            if (host.isEmpty()) throw PrivateNetworkBlockedException("Blocked empty host")
            if (isTestAllowedHost(host)) return delegate.lookup(hostname)
            if (host == "localhost" || localSuffixes.any { host.endsWith(it) }) {
                throw PrivateNetworkBlockedException("Blocked private-network host: $hostname")
            }
            val addresses = delegate.lookup(hostname)
            if (addresses.isEmpty() || addresses.any { PrivateNetworkGuard.isPrivate(it) }) {
                throw PrivateNetworkBlockedException("Blocked private-network address for $hostname")
            }
            return addresses
        }
    }

    private object GuardAppInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            requireAllowedHttpUrl(chain.request().url)
            return chain.proceed(chain.request())
        }
    }

    private object GuardNetworkInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            requireAllowedHttpUrl(req.url)
            val route = chain.connection()?.route()
            if (route != null && route.proxy.type() == Proxy.Type.DIRECT && !isTestAllowedHost(req.url.host)) {
                val addr = route.socketAddress.address
                if (addr != null && PrivateNetworkGuard.isPrivate(addr)) {
                    throw PrivateNetworkBlockedException("Blocked private-network connection to ${req.url.host}")
                }
            }
            val resp = chain.proceed(req)
            if (resp.isRedirect) {
                val location = resp.header("Location")
                if (!location.isNullOrBlank()) {
                    val target = req.url.resolve(location)
                    if (target == null || !isAllowedHttpUrl(target)) {
                        resp.close()
                        throw PrivateNetworkBlockedException("Blocked redirect to private-network target")
                    }
                }
            }
            return resp
        }
    }

    /** Applies [GuardedDns] and request/redirect interceptors to [builder], keeping the app guard after any extension interceptors. */
    fun guard(builder: OkHttpClient.Builder, baseDns: Dns): OkHttpClient.Builder {
        val guardedDns = if (baseDns is GuardedDns) baseDns else GuardedDns(baseDns)
        builder.dns(guardedDns)
        builder.interceptors().removeAll { it is GuardAppInterceptor }
        builder.addInterceptor(GuardAppInterceptor)
        if (builder.networkInterceptors().none { it is GuardNetworkInterceptor }) {
            builder.addNetworkInterceptor(GuardNetworkInterceptor)
        }
        return builder
    }

    /** Returns a guarded copy of [client]. */
    fun guard(client: OkHttpClient): OkHttpClient = guard(client.newBuilder(), client.dns).build()

    /** Checks whether a raw `Host` header names a loopback host (`localhost`, `127.0.0.1`, `[::1]`, `::1`, with optional `:port`). */
    fun isAllowedLoopbackHostHeader(hostHeader: String?): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        val clean = hostHeader.trim()
        if (clean.contains("://") || clean.contains('/') || clean.contains('@') || clean.any { it.isWhitespace() }) return false
        val hostPart = if (clean.startsWith("[")) {
            val end = clean.indexOf(']')
            if (end <= 0) return false
            val after = clean.substring(end + 1)
            if (after.isNotEmpty() && (!after.startsWith(":") || after.substring(1).toIntOrNull() == null)) return false
            clean.substring(0, end + 1)
        } else {
            val colon = clean.indexOf(':')
            if (colon >= 0) {
                val port = clean.substring(colon + 1)
                if (port.toIntOrNull() == null) return false
                clean.substring(0, colon)
            } else clean
        }
        return hostPart.lowercase() in validLoopbackHosts
    }

    /** Checks whether an `Origin` header (when present) is an `http`/`https` loopback origin. */
    fun isAllowedLoopbackOrigin(originHeader: String?): Boolean {
        if (originHeader == null) return true
        val trimmed = originHeader.trim()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase()?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return false
        return host in validLoopbackHosts
    }

    /** Extracts the registered `Origin` header value from a proxy session's header map, if any. */
    fun sessionOrigin(headers: Map<String, String>?): String? =
        headers?.entries?.firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value?.trim()?.takeIf { it.isNotEmpty() }

    /** True when the active proxy session explicitly registered `Sec-Fetch-Site: cross-site` (which mpv/ffmpeg forwards to loopback proxies). */
    fun sessionAllowsCrossSiteSecFetch(headers: Map<String, String>?): Boolean =
        headers?.entries?.any { it.key.equals("Sec-Fetch-Site", ignoreCase = true) && it.value.trim().equals("cross-site", ignoreCase = true) } == true

    /**
     * Validates `Host` (HTTP 421 on non-loopback) and `Origin` (HTTP 403 on foreign origin) on incoming loopback proxy requests.
     * Allows a non-loopback `Origin` only when it matches the active session's registered [expectedOrigin] (as forwarded by mpv/ffmpeg).
     * Rejects `Sec-Fetch-Site: cross-site` unless [allowCrossSiteSecFetch] is true for an active session whose registered headers include it
     * and whose `Origin` matches [expectedOrigin] (or is absent/loopback).
     * Returns `true` when the request may proceed; sends the rejection status and returns `false` otherwise.
     */
    fun validateLoopbackRequest(
        ex: HttpExchange,
        expectedOrigin: String? = null,
        allowCrossSiteSecFetch: Boolean = false,
    ): Boolean {
        val hosts = ex.requestHeaders["Host"]
        if (hosts == null || hosts.size != 1 || !isAllowedLoopbackHostHeader(hosts[0])) {
            runCatching { ex.sendResponseHeaders(421, -1) }
            runCatching { ex.close() }
            return false
        }
        val origins = ex.requestHeaders["Origin"]
        if (origins != null && origins.size > 1) {
            runCatching { ex.sendResponseHeaders(403, -1) }
            runCatching { ex.close() }
            return false
        }
        val origin = origins?.firstOrNull()
        val matchesSession = origin != null &&
            expectedOrigin != null &&
            origin.trim().equals(expectedOrigin.trim(), ignoreCase = true)
        if (!matchesSession && !isAllowedLoopbackOrigin(origin)) {
            runCatching { ex.sendResponseHeaders(403, -1) }
            runCatching { ex.close() }
            return false
        }
        val secFetchSites = ex.requestHeaders["Sec-Fetch-Site"]
        val hasCrossSite = secFetchSites != null && secFetchSites.any { it.trim().equals("cross-site", ignoreCase = true) }
        if (hasCrossSite && !allowCrossSiteSecFetch) {
            runCatching { ex.sendResponseHeaders(403, -1) }
            runCatching { ex.close() }
            return false
        }
        return true
    }
}
