package com.lagradost.desktop.net

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Some addresses of a host do not work from a given network although the host does: with DNS over HTTPS the answer can contain CDN
 * edges that reset every connection ("Connection reset" while the TLS handshake starts; on this machine 3.175.86.67 of TMDB resets
 * all of them, .37 three of four) while others answer every time, and ISP DNS filtering can return a blackhole IP that silently drops
 * TCP SYNs until connect timeout. OkHttp then does not move on to another resolver, so requests fail or hang for 20s.
 *
 * - [listenerFactory] remembers addresses whose connection attempt failed (reset, unreachable, or TCP connect timeout) in [Quarantine],
 *   and detects ISP sinkhole IPs that fail TCP connect across 2+ unrelated hostnames;
 * - [UsableAddresses] puts quarantined addresses last and asks [PublicDns] when every system-DNS address is quarantined or a sinkhole;
 * - [RetryQuickFailures] repeats a GET/HEAD that failed quickly (up to 6 attempts) or hit a TCP connect timeout on a newly quarantined address (1 attempt via [PublicDns]).
 */
object Quarantine {
    private const val TTL_MS = 10 * 60 * 1000L
    private const val SINKHOLE_TTL_MS = 30 * 60 * 1000L
    private const val RECENT_CONNECT_FAIL_MS = 15_000L
    private val bad = ConcurrentHashMap<String, Long>()
    private val recentConnectFail = ConcurrentHashMap<String, Long>()
    private val failedHostsByIp = ConcurrentHashMap<String, MutableSet<String>>()
    private val sinkholes = ConcurrentHashMap<String, Long>()

    private fun key(host: String, address: InetAddress) = host.lowercase() + "|" + address.hostAddress

    fun isBad(host: String, address: InetAddress): Boolean {
        val k = key(host, address)
        val until = bad[k] ?: return false
        if (until < System.currentTimeMillis()) {
            bad.remove(k)
            return false
        }
        return true
    }

    /** True when [address] failed TCP connect across 2+ unrelated hostnames (ISP DNS blackhole / sinkhole). */
    fun isSinkhole(address: InetAddress): Boolean {
        val ip = address.hostAddress ?: return false
        val until = sinkholes[ip] ?: return false
        if (until < System.currentTimeMillis()) {
            sinkholes.remove(ip)
            failedHostsByIp.remove(ip)
            return false
        }
        return true
    }

    fun isBadOrSinkhole(host: String, address: InetAddress): Boolean =
        isBad(host, address) || isSinkhole(address)

    fun allBad(host: String, addresses: List<InetAddress>): Boolean =
        addresses.isNotEmpty() && addresses.all { isBadOrSinkhole(host, it) }

    internal fun hasRecentConnectFailure(host: String): Boolean {
        val at = recentConnectFail[host.lowercase()] ?: return false
        return System.currentTimeMillis() - at <= RECENT_CONNECT_FAIL_MS
    }

    fun mark(host: String, address: InetAddress, connectTimeout: Boolean = false) {
        val now = System.currentTimeMillis()
        if (bad.size > 2000) bad.clear()
        val h = host.lowercase()
        bad[key(h, address)] = now + TTL_MS
        if (connectTimeout) {
            if (recentConnectFail.size > 500) recentConnectFail.clear()
            recentConnectFail[h] = now
            val ip = address.hostAddress
            if (ip != null) {
                if (failedHostsByIp.size > 500) failedHostsByIp.clear()
                val hosts = failedHostsByIp.computeIfAbsent(ip) { ConcurrentHashMap.newKeySet() }
                hosts.add(h)
                if (hosts.size >= 2 && sinkholes.put(ip, now + SINKHOLE_TTL_MS) == null) {
                    android.util.Log.w("Quarantine", "$ip timed out connecting across ${hosts.size} hosts (${hosts.take(3).joinToString()}): treating as ISP DNS sinkhole")
                }
            }
        }
    }

    fun clear(host: String, address: InetAddress) {
        val h = host.lowercase()
        bad.remove(key(h, address))
        recentConnectFail.remove(h)
        address.hostAddress?.let { ip ->
            sinkholes.remove(ip)
            failedHostsByIp.remove(ip)
        }
    }

    internal fun clearAllForTest() {
        bad.clear()
        recentConnectFail.clear()
        failedHostsByIp.clear()
        sinkholes.clear()
    }

    /** Failures that say "this address does not work (now)", as opposed to a slow or refusing server */
    fun addressProblem(e: IOException): Boolean {
        if (e is SSLPeerUnverifiedException || (e is SSLHandshakeException && e.cause is CertificateException)) return false
        if (e is UnknownHostException) return false
        if (e is ConnectException || e is NoRouteToHostException) return true
        val m = e.message.orEmpty().lowercase()
        return "reset" in m || "unreachable" in m || "refused" in m || "broken pipe" in m || "unexpected end of stream" in m ||
            "connection closed" in m || "software caused" in m
    }

    private const val STALLED_CONNECT_NS = 2_500_000_000L

    val listenerFactory = EventListener.Factory {
        object : EventListener() {
            private val connectStartedAt = ConcurrentHashMap<InetSocketAddress, Long>()

            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                connectStartedAt[inetSocketAddress] = System.nanoTime()
            }

            override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
                val address = inetSocketAddress.address ?: return
                val started = connectStartedAt.remove(inetSocketAddress)
                val stalledCancel = started != null && (System.nanoTime() - started >= STALLED_CONNECT_NS) &&
                    (ioe is java.io.InterruptedIOException || ioe.message.orEmpty().contains("canceled", ignoreCase = true) || ioe.message.orEmpty().contains("closed", ignoreCase = true))
                val isTimeout = ioe is SocketTimeoutException || stalledCancel
                if (isTimeout || addressProblem(ioe)) mark(call.request().url.host, address, connectTimeout = isTimeout)
            }

            override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
                connectStartedAt.remove(inetSocketAddress)
                val address = inetSocketAddress.address ?: return
                clear(call.request().url.host, address)
            }
        }
    }
}

/** Repeats an idempotent request that failed quickly because the address it used does not work, or once after a TCP connect timeout quarantined a sinkholed IP */
object RetryQuickFailures : Interceptor {
    private const val MAX_ATTEMPTS = 6
    private const val QUICK_NS = 4_000_000_000L

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET" && request.method != "HEAD") return chain.proceed(request)
        var attempt = 0
        var retriedConnectTimeout = false
        while (true) {
            val started = System.nanoTime()
            try {
                return chain.proceed(request)
            } catch (e: IOException) {
                attempt++
                if (chain.call().isCanceled()) throw e
                val elapsed = System.nanoTime() - started
                val quickAddressRetry = attempt < MAX_ATTEMPTS && elapsed <= QUICK_NS && Quarantine.addressProblem(e)
                val sinkholeConnectRetry = !retriedConnectTimeout && e is SocketTimeoutException && PublicDns.enabled && Quarantine.hasRecentConnectFailure(request.url.host)
                if (sinkholeConnectRetry) {
                    retriedConnectTimeout = true
                    continue
                }
                if (!quickAddressRetry) throw e
            }
        }
    }
}
