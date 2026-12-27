package com.lagradost.desktop.net

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * A small local HTTP proxy for the video player (mpv). Its only job is the network settings the app already has:
 * names are resolved with the app's DNS (Settings -> DNS over HTTPS), exactly like the extensions' requests and, on Android,
 * ExoPlayer do. Without it mpv uses the system resolver, so a streaming host that a filtering DNS (1.1.1.2, ISP, school) blocks
 * plays on Android and not here.
 *
 * `CONNECT host:port` (https) becomes a plain byte tunnel, so TLS stays between mpv and the server; plain http requests are
 * forwarded with `Connection: close`.
 */
object NetProxy {
    private const val TAG = "NetProxy"
    private const val AUTH_USER = "cs"
    private const val CONNECT_TIMEOUT_MS = 9_000
    /** Bidirectional tunnel idle limit: only closes when NEITHER side sends a byte for this long (15 min covers long pauses) */
    internal var idleTimeoutMs = 15 * 60_000
    private const val HANDSHAKE_TIMEOUT_MS = 30_000
    private const val DNS_TTL_MS = 60_000L
    private const val FIRST_FLIGHT_WAIT_MS = 1_500
    private const val FIRST_BYTE_TIMEOUT_MS = 8_000
    private const val MAX_TUNNEL_ATTEMPTS = 5
    private val ALLOWED_CONNECT_PORTS = setOf(443, 8443, 2053, 2083, 2087, 2096)
    private val HOP_BY_HOP_HEADERS = setOf(
        "proxy-authorization",
        "proxy-authenticate",
        "proxy-connection",
        "connection",
        "keep-alive",
        "upgrade",
        "te",
    )

    private val authToken: String = PrivateNetworkHttp.newSessionId()
    private val expectedBasicTokenBytes: ByteArray =
        Base64.getEncoder().encodeToString("$AUTH_USER:$authToken".toByteArray(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)

    private val dnsCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private val allowedLocalPorts = ConcurrentHashMap.newKeySet<Int>()

    /** Registers an app-owned loopback HTTP server port (e.g. HlsProxy, DashProxy, RangeProxy, TorrServer) that authenticated proxy clients may reach over plain HTTP. */
    fun allowLocalPort(port: Int) {
        if (port in 1..65535) allowedLocalPorts.add(port)
    }

    /** Unregisters a previously allowed app-owned loopback HTTP server port. */
    fun disallowLocalPort(port: Int) {
        allowedLocalPorts.remove(port)
    }

    private val server: ServerSocket? by lazy {
        runCatching {
            ServerSocket(0, 64, InetAddress.getByName("127.0.0.1")).also { s ->
                Thread({
                    while (!s.isClosed) {
                        val client = try { s.accept() } catch (_: IOException) { break }
                        Thread.ofVirtual().name("net-proxy").start { handle(client) }
                    }
                }, "net-proxy-accept").apply { isDaemon = true }.start()
                Log.i(TAG, "listening on 127.0.0.1:${s.localPort}")
            }
        }.onFailure { Log.w(TAG, "could not start: ${it.message}") }.getOrNull()
    }

    /** `http://cs:<token>@127.0.0.1:<port>`, or null when it could not start (the player then connects directly) */
    val address: String? get() = server?.let { "http://$AUTH_USER:$authToken@127.0.0.1:${it.localPort}" }

    // ---------------------------------------------------------------------------------------------

    private fun normalizeHost(host: String): String = host.trim().lowercase(Locale.ROOT).trim('[', ']', '.')

    private fun isTestAllowedHost(host: String): Boolean = normalizeHost(host) in PrivateNetworkGuard.testAllowedHosts

    private fun isAllowedLocalTarget(host: String, port: Int): Boolean =
        normalizeHost(host) == "127.0.0.1" && port in allowedLocalPorts

    private fun isAuthorized(headerLines: List<String>): Boolean {
        var matchedHeader: String? = null
        for (line in headerLines) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            if (name.equals("Proxy-Authorization", ignoreCase = true)) {
                // Fail closed on duplicate Proxy-Authorization headers
                if (matchedHeader != null) return false
                matchedHeader = line.substring(colon + 1).trim()
            }
        }
        val raw = matchedHeader ?: return false
        if (raw.length <= 6 || !raw.regionMatches(0, "Basic ", 0, 6, ignoreCase = true)) return false
        val provided = raw.substring(6).trim().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expectedBasicTokenBytes, provided)
    }

    private fun sendError(out: OutputStream, code: Int, reason: String, extraHeaders: String = "") {
        val resp = "HTTP/1.1 $code $reason\r\n${extraHeaders}Connection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun parseConnectTarget(target: String): Pair<String, Int>? {
        if (target.isEmpty() || target.any { it.isWhitespace() || it == '/' || it == '@' || it == '?' || it == '#' }) return null
        val host: String
        val portStr: String
        if (target.startsWith("[")) {
            val end = target.indexOf(']')
            if (end <= 1 || end + 2 > target.length || target[end + 1] != ':') return null
            host = target.substring(1, end)
            portStr = target.substring(end + 2)
        } else {
            val colon = target.indexOf(':')
            if (colon <= 0 || colon != target.lastIndexOf(':')) return null
            host = target.substring(0, colon)
            portStr = target.substring(colon + 1)
        }
        if (host.isEmpty() || portStr.isEmpty() || !portStr.all { it in '0'..'9' }) return null
        val port = portStr.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return host to port
    }

    private fun resolve(host: String): List<InetAddress> {
        val normalized = normalizeHost(host)
        val testAllowed = normalized in PrivateNetworkGuard.testAllowedHosts
        if (!testAllowed && !PrivateNetworkGuard.isAllowedHostSyntax(normalized)) {
            throw PrivateNetworkBlockedException("Blocked private-network host: $host")
        }
        PrivateNetworkGuard.testResolver?.let { resolver ->
            val found = resolver.invoke(normalized).toList()
            if (found.isEmpty()) throw java.net.UnknownHostException(host)
            if (!testAllowed && found.any { PrivateNetworkGuard.isPrivate(it) }) {
                throw PrivateNetworkBlockedException("Blocked private-network address for $host")
            }
            return found.sortedBy { if (it is Inet4Address) 0 else 1 }
        }
        val now = System.currentTimeMillis()
        dnsCache[normalized]?.let { (at, list) ->
            if (now - at < DNS_TTL_MS) {
                if (!testAllowed && list.any { PrivateNetworkGuard.isPrivate(it) }) {
                    dnsCache.remove(normalized)
                    throw PrivateNetworkBlockedException("Blocked private-network address for $host")
                }
                return list
            }
        }
        val found = try {
            app.baseClient.dns.lookup(normalized)
        } catch (t: Throwable) {
            if (t is PrivateNetworkBlockedException) throw t
            // the chosen resolver does not know it: the system's may
            runCatching { InetAddress.getAllByName(normalized).toList() }.getOrElse { throw t }
        }
        if (found.isEmpty()) throw java.net.UnknownHostException(host)
        if (!testAllowed && found.any { PrivateNetworkGuard.isPrivate(it) }) {
            throw PrivateNetworkBlockedException("Blocked private-network address for $host")
        }
        // IPv4 first: an IPv6 address on a machine without IPv6 routes costs seconds
        val ordered = found.sortedBy { if (it is Inet4Address) 0 else 1 }
        if (dnsCache.size >= 256) {
            dnsCache.entries.removeIf { now - it.value.first >= DNS_TTL_MS }
            if (dnsCache.size >= 256) {
                dnsCache.entries.sortedBy { it.value.first }.dropLast(192).forEach { dnsCache.remove(it.key, it.value) }
            }
        }
        dnsCache[normalized] = now to ordered
        return ordered
    }

    /** The first address of [host] that accepts a connection, not one of [skip]; addresses that recently failed (Quarantine) come last */
    private fun connect(host: String, port: Int, skip: Set<InetAddress> = emptySet(), allowLocal: Boolean = false): Socket {
        val testAllowed = isTestAllowedHost(host)
        val addresses = if (allowLocal) {
            listOf(InetAddress.getByName("127.0.0.1"))
        } else {
            resolve(host).let { l -> if (l.size > 1) l.sortedBy { if (Quarantine.isBad(host, it)) 1 else 0 } else l }
        }
        var last: Throwable? = null
        for (address in addresses) {
            if (address in skip) continue
            if (!allowLocal && !testAllowed && PrivateNetworkGuard.isPrivate(address)) {
                throw PrivateNetworkBlockedException("Blocked private-network address for $host")
            }
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = idleTimeoutMs
                return socket
            } catch (t: Throwable) {
                last = t
                if (t is IOException && Quarantine.addressProblem(t)) Quarantine.mark(host, address)
                runCatching { socket.close() }
            }
        }
        throw last ?: java.net.UnknownHostException(host)
    }

    /**
     * What the client sends first on a tunnel (the TLS ClientHello); empty when it sends nothing soon (the server speaks first).
     * It is kept so that it can be sent again to another address of the host, see [tunnel].
     */
    private fun readFirstFlight(client: Socket, input: InputStream): ByteArray {
        client.soTimeout = FIRST_FLIGHT_WAIT_MS
        return try {
            val buffer = ByteArray(16_384)
            val n = input.read(buffer)
            if (n > 0) buffer.copyOf(n) else ByteArray(0)
        } catch (_: java.net.SocketTimeoutException) {
            ByteArray(0)
        } finally {
            client.soTimeout = idleTimeoutMs
        }
    }

    /**
     * Sends the client's first flight to [upstream] and waits for the first byte of the answer. Some addresses of a CDN host reset the
     * connection at that point from some networks (and answer for another address of the same host): then the connection is
     * made to the next address and the same bytes are sent again, which the player does not notice. Returns the server's connection and
     * its first byte (-1: nothing to add), or null when no address of the host answered.
     */
    private fun tunnel(host: String, port: Int, first: ByteArray, connected: Socket): Pair<Socket, Int>? {
        if (first.isEmpty()) return connected to -1
        var up = connected
        val tried = HashSet<InetAddress>()
        for (attempt in 1..MAX_TUNNEL_ATTEMPTS) {
            up.inetAddress?.let { tried += it }
            val answer = try {
                up.getOutputStream().write(first)
                up.getOutputStream().flush()
                up.soTimeout = FIRST_BYTE_TIMEOUT_MS
                up.getInputStream().read()
            } catch (_: IOException) {
                -1
            }
            if (answer >= 0) {
                up.soTimeout = idleTimeoutMs
                return up to answer
            }
            up.inetAddress?.let { Quarantine.mark(host, it) }
            Log.w(TAG, "$host:$port: no answer from ${up.inetAddress?.hostAddress} (attempt $attempt)")
            runCatching { up.close() }
            if (attempt == MAX_TUNNEL_ATTEMPTS) break
            up = try { connect(host, port, tried) } catch (_: Throwable) { return null }
        }
        return null
    }

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 32_768) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            val n = sb.length
            if (n >= 4 && sb[n - 4] == '\r' && sb[n - 3] == '\n' && sb[n - 2] == '\r' && sb[n - 1] == '\n') return sb.substring(0, n - 4)
        }
        return null
    }

    private fun handle(client: Socket) {
        // the connection to the site, closed on every way out: an I/O error between opening it and piping (the player gave up while the tunnel
        // was being set up) left it open. Closing it twice (the pipe closes it too) is harmless.
        var opened: Socket? = null
        client.use {
            try {
                client.tcpNoDelay = true
                client.soTimeout = HANDSHAKE_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val out = client.getOutputStream()
                val head = readHead(input) ?: return
                val lines = head.split("\r\n")
                val request = lines[0].split(" ")
                if (request.size != 3 || !request[2].startsWith("HTTP/")) {
                    sendError(out, 400, "Bad Request")
                    return
                }
                val headerLines = lines.drop(1)
                if (!isAuthorized(headerLines)) {
                    sendError(out, 407, "Proxy Authentication Required", "Proxy-Authenticate: Basic realm=\"NetProxy\"\r\n")
                    return
                }
                val method = request[0]
                val target = request[1]
                val version = request[2]
                val upstream: Socket
                if (method.equals("CONNECT", true)) {
                    val (host, port) = parseConnectTarget(target) ?: run {
                        sendError(out, 400, "Bad Request")
                        return
                    }
                    if (!isTestAllowedHost(host)) {
                        if (!PrivateNetworkGuard.isAllowedHostSyntax(host) || port !in ALLOWED_CONNECT_PORTS) {
                            sendError(out, 403, "Forbidden")
                            return
                        }
                    }
                    upstream = try {
                        connect(host, port, allowLocal = false)
                    } catch (_: PrivateNetworkBlockedException) {
                        sendError(out, 403, "Forbidden")
                        return
                    } catch (t: Throwable) {
                        Log.w(TAG, "$host:$port: ${t.javaClass.simpleName} ${t.message}")
                        sendError(out, 502, "Bad Gateway")
                        return
                    }
                    opened = upstream
                    out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    val first = readFirstFlight(client, input)
                    val (up, firstByte) = tunnel(host, port, first, upstream) ?: return
                    opened = up
                    up.use {
                        if (firstByte >= 0) { out.write(firstByte); out.flush() }
                        pipe(client, input, out, it)
                    }
                    return
                } else {
                    val uri = runCatching { URI(target) }.getOrNull()
                    val scheme = uri?.scheme?.lowercase(Locale.ROOT)
                    val rawHost = uri?.host?.takeIf { it.isNotBlank() }
                    if (uri == null || scheme != "http" || rawHost == null) {
                        sendError(out, 400, "Bad Request")
                        return
                    }
                    val port = when {
                        uri.port == -1 -> 80
                        uri.port in 1..65535 -> uri.port
                        else -> {
                            sendError(out, 400, "Bad Request")
                            return
                        }
                    }
                    val host = rawHost.removePrefix("[").removeSuffix("]")
                    val allowLocal = isAllowedLocalTarget(host, port)
                    if (!allowLocal && !isTestAllowedHost(host) && !PrivateNetworkGuard.isAllowedHostSyntax(host)) {
                        sendError(out, 403, "Forbidden")
                        return
                    }
                    upstream = try {
                        connect(host, port, allowLocal = allowLocal)
                    } catch (_: PrivateNetworkBlockedException) {
                        sendError(out, 403, "Forbidden")
                        return
                    } catch (t: Throwable) {
                        Log.w(TAG, "$host:$port: ${t.javaClass.simpleName} ${t.message}")
                        sendError(out, 502, "Bad Gateway")
                        return
                    }
                    opened = upstream
                    val connectionTokens = HashSet<String>()
                    for (line in headerLines) {
                        val colon = line.indexOf(':')
                        if (colon <= 0) continue
                        if (line.substring(0, colon).trim().equals("Connection", ignoreCase = true)) {
                            line.substring(colon + 1).split(',').forEach { token ->
                                val t = token.trim().lowercase(Locale.ROOT)
                                if (t.isNotEmpty()) connectionTokens += t
                            }
                        }
                    }
                    val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
                    val rewritten = StringBuilder("$method $path $version\r\n")
                    for (line in headerLines) {
                        val colon = line.indexOf(':')
                        if (colon <= 0) continue
                        val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        if (name.isEmpty() || name in HOP_BY_HOP_HEADERS || name in connectionTokens) continue
                        rewritten.append(line).append("\r\n")
                    }
                    rewritten.append("Connection: close\r\n\r\n")
                    upstream.getOutputStream().write(rewritten.toString().toByteArray(Charsets.ISO_8859_1))
                    upstream.getOutputStream().flush()
                }
                upstream.use { up -> pipe(client, input, out, up) }
            } catch (_: IOException) {
                // the player closed the connection (seeking, stopping): nothing to report
            } catch (t: Throwable) {
                Log.w(TAG, "request failed: ${t.message}")
            } finally {
                runCatching { opened?.close() }
            }
        }
    }

    private fun pipe(client: Socket, clientIn: InputStream, clientOut: OutputStream, up: Socket) {
        runCatching { client.keepAlive = true }
        runCatching { up.keepAlive = true }
        val idleMs = idleTimeoutMs.coerceAtLeast(100)
        val pollMs = idleMs.coerceAtMost(30_000)
        runCatching { client.soTimeout = pollMs }
        runCatching { up.soTimeout = pollMs }
        val lastActivity = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val idleNs = idleMs * 1_000_000L

        fun copy(src: InputStream, dst: OutputStream) {
            val buf = ByteArray(64 * 1024)
            while (!done.get()) {
                val n = try {
                    src.read(buf)
                } catch (_: java.net.SocketTimeoutException) {
                    // One silent direction (client after GET on a long HTTPS download) must not half-close an active tunnel.
                    if (System.nanoTime() - lastActivity.get() >= idleNs) return
                    continue
                }
                if (n < 0) return
                if (n > 0) {
                    lastActivity.set(System.nanoTime())
                    dst.write(buf, 0, n)
                    dst.flush()
                }
            }
        }

        val toServer = Thread.ofVirtual().start {
            try {
                copy(clientIn, up.getOutputStream())
            } catch (_: IOException) {
            }
            runCatching { up.shutdownOutput() }
        }
        try {
            copy(up.getInputStream(), clientOut)
        } catch (_: IOException) {
        } finally {
            done.set(true)
        }
        runCatching { client.shutdownOutput() }
        // the other direction ends with the connection; do not wait for a client that keeps its side open
        runCatching { toServer.join(1_000) }
    }
}
