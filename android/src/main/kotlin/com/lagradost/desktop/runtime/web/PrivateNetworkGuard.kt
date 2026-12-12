package com.lagradost.desktop.runtime.web

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * What a page that an extension in the sandbox asks the app to open may reach. The sandbox itself cannot touch this PC's own services or the home network (Windows keeps
 * it out), so a page the app opens for it must not be a way in: an address that is this PC (the app's own local servers, anything listening on localhost), the home or
 * company network, a link-local or carrier-grade address (cloud metadata, a router) is refused, for the page and for everything it loads or is redirected to. A name is
 * looked up and refused when any of its addresses is such an address.
 */
object PrivateNetworkGuard {
    private val localSuffixes = listOf(".localhost", ".local", ".internal", ".lan", ".home", ".corp", ".intranet", ".home.arpa", ".localdomain")

    /** Whether [url] may be loaded: a public web address, or a page without a network (about:blank, data:, blob:) */
    @JvmStatic
    fun isAllowed(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.ROOT)
        if (lower == "about:blank" || lower.startsWith("data:") || lower.startsWith("blob:")) return true
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https", "ws", "wss")) return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']', '.')?.takeIf { it.isNotEmpty() } ?: return false
        return hostAllowed(host)
    }

    /**
     * Fast synchronous HTTP/HTTPS URL pre-check that validates scheme, rejects local/single-label names and literal private IPs
     * without invoking OS DNS (avoiding EDT stalls and preserving OkHttp DoH). Callers MUST still enforce resolved IPs at connect time.
     */
    @JvmStatic
    fun isAllowedHttpUrlSyntax(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trim('[', ']', '.')?.takeIf { it.isNotEmpty() } ?: return false
        return isAllowedHostSyntax(host)
    }

    @JvmStatic
    fun isAllowedHostSyntax(host: String): Boolean {
        val normalized = host.trim().lowercase(Locale.ROOT).trim('[', ']', '.')
        if (normalized.isEmpty()) return false
        if (normalized in testAllowedHosts) return true
        if (isLocalName(normalized)) return false
        if (isNumericIpLiteral(normalized)) {
            val addr = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return false
            return !isPrivate(addr)
        }
        if ('.' !in normalized) return false
        return true
    }

    private fun isNumericIpLiteral(host: String): Boolean {
        if (':' in host) return true
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4) return false
        return parts.all { p ->
            p.isNotEmpty() && (
                p.all { it in '0'..'9' } ||
                    (p.startsWith("0x") && p.length > 2 && p.substring(2).all { it in '0'..'9' || it in 'a'..'f' })
                )
        }
    }

    /** Hosts that a test of this app lets through (a page on this PC's loopback address that the test itself serves); nothing sets it in a normal run */
    @Volatile
    var testAllowedHosts: Set<String> = emptySet()

    /** Optional DNS resolver override for unit tests; null in normal runs (uses [InetAddress.getAllByName]) */
    @Volatile
    var testResolver: ((String) -> Array<InetAddress>)? = null

    /** Whether [host] is localhost or uses a local-only suffix */
    @JvmStatic
    fun isLocalName(host: String): Boolean {
        val normalized = host.trim().lowercase(Locale.ROOT).trim('[', ']', '.')
        return normalized.isEmpty() || normalized == "localhost" || localSuffixes.any { normalized.endsWith(it) }
    }

    /**
     * Resolves [host] and returns its addresses only when every resolved address is public (not this PC, local network, link-local, or unrouted).
     * Returns an empty list on local names, DNS failures, empty DNS responses, or when any resolved address is private.
     */
    @JvmStatic
    fun resolvePublic(host: String): List<InetAddress> {
        val normalized = host.trim().lowercase(Locale.ROOT).trim('[', ']', '.')
        if (isLocalName(normalized)) return emptyList()
        val addresses = try {
            testResolver?.invoke(normalized) ?: InetAddress.getAllByName(normalized)
        } catch (_: Exception) {
            return emptyList()
        }
        if (addresses.isEmpty() || addresses.any { isPrivate(it) }) return emptyList()
        return addresses.toList()
    }

    fun hostAllowed(host: String): Boolean {
        val normalized = host.trim().lowercase(Locale.ROOT).trim('[', ']', '.')
        if (normalized.isEmpty()) return false
        if (normalized in testAllowedHosts) return true
        // The look-up of a name can take seconds when the DNS is slow or failing. Asked on the UI thread (a page load, and every request a page
        // makes goes through the browser's network guard on that thread), it must not freeze the app: wait at most UI_WAIT_MS and fail closed on timeout.
        if (javax.swing.SwingUtilities.isEventDispatchThread()) {
            val fresh = java.util.concurrent.CompletableFuture<Boolean>()
            val existing = pending.putIfAbsent(normalized, fresh)
            val job = if (existing == null) {
                lookups.execute(LookupTask(normalized, fresh))
                fresh
            } else {
                existing
            }
            return try {
                job.get(UI_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                false
            }
        }
        return compute(normalized)
    }

    private const val UI_WAIT_MS = 800L
    private val pending = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Boolean>>()

    private class LookupTask(
        val host: String,
        val future: java.util.concurrent.CompletableFuture<Boolean>,
    ) : Runnable {
        override fun run() {
            try {
                future.complete(compute(host))
            } catch (_: Throwable) {
                future.complete(false)
            } finally {
                pending.remove(host, future)
            }
        }
    }

    private val failClosedRejectionHandler = java.util.concurrent.RejectedExecutionHandler { runnable, _ ->
        if (runnable is LookupTask) {
            pending.remove(runnable.host, runnable.future)
            runnable.future.complete(false)
        }
    }

    internal fun newLookupPool(
        maxThreads: Int = 8,
        queueCapacity: Int = 64,
    ): java.util.concurrent.ThreadPoolExecutor = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
        maxThreads = maxThreads,
        name = "network-guard-lookup",
        queueCapacity = queueCapacity,
        rejectionHandler = failClosedRejectionHandler,
    )

    @Volatile
    internal var lookups: java.util.concurrent.ThreadPoolExecutor = newLookupPool()

    private fun compute(host: String): Boolean = resolvePublic(host).isNotEmpty()

    /** An address that is this PC, the local network or not routed on the internet */
    @JvmStatic
    fun isPrivate(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return true
        val b = a.address
        return when (a) {
            is Inet4Address -> {
                val x = b[0].toInt() and 0xFF
                val y = b[1].toInt() and 0xFF
                x == 0 || (x == 100 && y in 64..127) || (x == 192 && y == 0 && (b[2].toInt() and 0xFF) == 0) || (x == 198 && y in 18..19) || x >= 240
            }
            is Inet6Address -> (b[0].toInt() and 0xFE) == 0xFC // unique local addresses (fc00::/7)
            else -> true
        }
    }
}
