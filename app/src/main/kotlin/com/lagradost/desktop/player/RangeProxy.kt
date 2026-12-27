package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Loopback server for plain video files (mkv/mp4 ...) that the player's own HTTP stack cannot open. It is the fallback used after
 * a "client error" (400, 403, 405, 406, 416) when opening such a link, see MpvPlayer.
 *
 * Why it helps: file hosts behind Cloudflare workers (the "Instant Download" links of HubCloud / 4KHDHub, ...) answer 403 to a plain
 * GET, to `Range: bytes=0-` and to HEAD, and serve only bounded ranges (`bytes=0-1023`); mpv asks for the file as a whole. Here the
 * player gets the file from this server, which fetches it from the host in bounded ranges with the app's own HTTP client (DNS setting,
 * TLS, headers of the link, quarantine of bad addresses), so
 *  - hosts that only talk in bounded ranges work, and the file's size is learned from the first answer (`Content-Range`);
 *  - a connection that dies in the middle of a long file is continued where it stopped, the player never sees it;
 *  - seeking is answered with ranges like any server would.
 */
object RangeProxy {
    private const val TAG = "RangeProxy"
    private const val CHUNK = 4L * 1024 * 1024
    private const val RETRIES = 6

    private class Entry(
        val url: String,
        val headers: Map<String, String>,
        val name: String,
        val interceptor: okhttp3.Interceptor? = null,
        val cookies: ProxyCookieStore = ProxyCookieStore(),
        val allowedResources: Set<String> = emptySet(),
    ) {
        @Volatile
        var total = -1L

        @Volatile
        var contentType: String? = null

        @Volatile
        var finalUrl: HttpUrl? = null

        @Volatile
        var detectedType: ExtractorLinkType? = null

        @Volatile
        var ranges = true

        /** The host refused the file after every retry: until then the player is told so at once (see handle) */
        @Volatile
        var refusedUntil = 0L

        @Volatile
        var refusedCode = 502

        @Volatile
        var cancelled = false
        val activeCalls = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Call>()

        val guardedSharedClient: okhttp3.OkHttpClient by lazy {
            interceptor?.let {
                PrivateNetworkHttp.guard(sharedClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).addInterceptor(it), sharedClient.dns).build()
            } ?: sharedClient
        }
        val guardedFreshClient: okhttp3.OkHttpClient by lazy {
            interceptor?.let {
                PrivateNetworkHttp.guard(freshClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).addInterceptor(it), freshClient.dns).build()
            } ?: freshClient
        }

        fun cancel() {
            cancelled = true
            for (call in activeCalls) {
                runCatching { call.cancel() }
            }
            activeCalls.clear()
        }
    }

    private val RANGE_HEADER_REGEX = Regex("bytes=(\\d*)-(\\d*)")
    private val CONTENT_RANGE_SERVED_REGEX = Regex("""bytes (\d+)-(\d+)/""")

    private val entries = ConcurrentHashMap<String, Entry>()

    private val sharedClient by lazy {
        val base = com.lagradost.cloudstream3.app.baseClient
        PrivateNetworkHttp.guard(
            base.newBuilder().callTimeout(0, TimeUnit.SECONDS).connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS),
            base.dns,
        ).build()
    }
    private val freshClient by lazy {
        sharedClient.newBuilder().connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS)).protocols(listOf(okhttp3.Protocol.HTTP_1_1)).build()
    }

    /** Starts the local server ahead of the first video (the warm-up after the start): the first video started it on the UI thread */
    fun warmUp() { server }

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32).apply {
            executor = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
                maxThreads = 12,
                name = "RangeProxy",
                queueCapacity = 128,
            )
            createContext("/m") { ex -> runCatching { handle(ex) }.onFailure { Log.w(TAG, "request failed: ${it.message}") }; ex.close() }
            start()
            com.lagradost.desktop.net.NetProxy.allowLocalPort(address.port)
        }
    }

    /** Cancels any in-flight requests and chunk download loops for [address] */
    fun cancel(address: String?) {
        if (address == null) return
        val id = address.substringAfter("/m/", "").substringBefore("/")
        entries.remove(id)?.cancel()
    }

    /** Cancels all active proxy entries */
    fun cancelAll() {
        for ((_, entry) in entries) {
            entry.cancel()
        }
        entries.clear()
    }

    /** Returns the sniffed manifest type ([ExtractorLinkType.M3U8] or [ExtractorLinkType.DASH]) for a [wrap] address, if detected. */
    fun detectedType(address: String?): ExtractorLinkType? =
        address?.substringAfter("/m/", "")?.substringBefore("/")?.let { entries[it]?.detectedType }

    private val SAFE_NAME_CHARS = Regex("[^A-Za-z0-9._-]")

    /** Address to give the player instead of [url]; the file name (and with it the extension) is kept, players guess the format from it */
    fun wrap(
        url: String,
        headers: Map<String, String>,
        interceptor: okhttp3.Interceptor? = null,
        cookies: ProxyCookieStore? = null,
        allowedResources: Set<String> = emptySet(),
    ): String {
        require(PrivateNetworkHttp.isAllowedHttpUrl(url)) { "Blocked private-network URL" }
        if (entries.size > 50) entries.clear()
        val id = PrivateNetworkHttp.newSessionId()
        val name = url.substringBefore('?').substringAfterLast('/').replace(SAFE_NAME_CHARS, "_").takeLast(80).ifEmpty { "video" }
        val validatedResources = allowedResources.mapNotNull { res ->
            runCatching { PrivateNetworkHttp.requireAllowedHttpUrl(res).toString() }.getOrNull()
        }.toSet()
        entries[id] = Entry(
            url = url,
            headers = headers,
            name = name,
            interceptor = interceptor,
            cookies = cookies?.copy() ?: ProxyCookieStore(),
            allowedResources = validatedResources,
        )
        return "http://127.0.0.1:${server.address.port}/m/$id/$name"
    }

    /** The session ID of a [wrap] address, or null if not recognized. */
    fun sessionId(address: String): String? =
        address.substringAfter("/m/", "").substringBefore("/").takeIf { it.isNotEmpty() }

    /**
     * Fetches an authorized session resource (such as an OnDemandDash subtitle) using the session's
     * registered headers, cookies, and extension [okhttp3.Interceptor], guarded by [PrivateNetworkHttp].
     */
    fun fetchSessionResource(address: String, url: String, maxBytes: Int): ByteArray? {
        val id = sessionId(address) ?: return null
        val entry = entries[id] ?: return null
        val normalized = runCatching { PrivateNetworkHttp.requireAllowedHttpUrl(url).toString() }.getOrNull() ?: return null
        if (normalized !in entry.allowedResources) return null
        return runCatching {
            upstream(entry, range = null, fresh = false, target = normalized).use { res ->
                val r = res.response
                if (!r.isSuccessful) return null
                val bytes = r.body.byteStream().use { it.readNBytes(maxBytes + 1) }
                if (bytes.isEmpty() || bytes.size > maxBytes) null else bytes
            }
        }.getOrNull()
    }

    private class UpstreamResult(val entry: Entry, val call: okhttp3.Call, val response: okhttp3.Response) : java.io.Closeable {
        override fun close() {
            try {
                response.close()
            } finally {
                entry.activeCalls.remove(call)
            }
        }
    }

    /** [fresh]: on a new connection; some hosts decide per connection (edge server) whether they serve a request, a retry on the same one fails again */
    private fun upstream(
        entry: Entry,
        range: String?,
        fresh: Boolean = false,
        target: String = entry.url,
        head: Boolean = false,
    ): UpstreamResult {
        if (entry.cancelled) throw IOException("cancelled")
        val targetUrl = PrivateNetworkHttp.requireAllowedHttpUrl(target)
        val builder = Request.Builder().url(targetUrl)
        var userAgent = false
        var ownCookie: String? = null
        for ((k, v) in entry.headers) {
            if (k.equals("Host", true) || k.equals("Content-Length", true) || k.equals("Connection", true) || k.equals("Accept-Encoding", true) || k.equals("Range", true)) continue
            if (k.equals("Cookie", true)) {
                ownCookie = v
                continue
            }
            if (k.equals("User-Agent", true)) userAgent = true
            com.lagradost.desktop.net.RawHeaders.set(builder, k, v)
        }
        entry.cookies.cookieFor(targetUrl, ownCookie)?.let { com.lagradost.desktop.net.RawHeaders.set(builder, "Cookie", it) }
        if (!userAgent) builder.header("User-Agent", com.lagradost.cloudstream3.USER_AGENT)
        if (range != null) builder.header("Range", range)
        if (fresh) builder.header("Connection", "close")
        if (head) builder.head()
        // the extension's video interceptor (getVideoInterceptor) sees every request, as with ExoPlayer on Android
        val client = if (fresh) entry.guardedFreshClient else entry.guardedSharedClient
        val call = client.newCall(builder.build())
        entry.activeCalls.add(call)
        val started = System.nanoTime()
        try {
            if (entry.cancelled) {
                call.cancel()
                throw IOException("cancelled")
            }
            val response = call.execute()
            entry.cookies.rememberFromResponse(response)
            Log.i(TAG, "upstream ${range ?: "whole file"}${if (fresh) " (new connection)" else ""}: HTTP ${response.code} after ${(System.nanoTime() - started) / 1_000_000} ms")
            return UpstreamResult(entry, call, response)
        } catch (t: Throwable) {
            entry.activeCalls.remove(call)
            throw t
        }
    }

    /** Learns the size (and type) of the file with a 512-byte range probe so manifests can be sniffed even on HTTP 206; returns status code */
    private fun probe(entry: Entry): Int {
        if (entry.total >= 0) return 200
        var refused = 0
        for (attempt in 1..RETRIES) {
            if (entry.cancelled) return 502
            try {
                upstream(entry, "bytes=0-511", fresh = attempt > 1).use { res ->
                    val r = res.response
                    if (r.code == 206) {
                        entry.finalUrl = PrivateNetworkHttp.requireAllowedHttpUrl(r.request.url)
                        entry.total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
                        entry.contentType = r.header("Content-Type")
                        val head = runCatching { r.body.byteStream().readNBytes(512) }.getOrNull()
                        entry.detectedType = VideoProxyRouter.sniffManifestType(entry.contentType, head)
                        return if (entry.total >= 0) 206 else 502
                    }
                    if (r.code == 200) {
                        // no range support: the whole file comes on one connection
                        entry.finalUrl = PrivateNetworkHttp.requireAllowedHttpUrl(r.request.url)
                        entry.ranges = false
                        entry.total = r.header("Content-Length")?.toLongOrNull() ?: -1L
                        entry.contentType = r.header("Content-Type")
                        val head = runCatching { r.body.byteStream().readNBytes(512) }.getOrNull()
                        entry.detectedType = VideoProxyRouter.sniffManifestType(entry.contentType, head)
                        return 200
                    }
                    if (r.code == 404 || r.code == 410) return r.code
                    if (r.code in 400..499) refused = r.code // may be this connection only: try again on a new one
                }
            } catch (e: PrivateNetworkBlockedException) {
                Log.w(TAG, "probe blocked: ${e.message}")
                return 403
            } catch (e: IOException) {
                if (entry.cancelled) return 502
                Log.w(TAG, "probe attempt $attempt: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        return if (refused != 0) refused else 502
    }

    private fun effectiveContentType(entry: Entry): String {
        val raw = entry.contentType
        val isGeneric = raw.isNullOrBlank() ||
            raw.startsWith("application/octet-stream", ignoreCase = true) ||
            raw.startsWith("text/plain", ignoreCase = true)
        return when {
            isGeneric && entry.detectedType == ExtractorLinkType.M3U8 -> "application/vnd.apple.mpegurl"
            isGeneric && entry.detectedType == ExtractorLinkType.DASH -> "application/dash+xml"
            else -> raw ?: "application/octet-stream"
        }
    }

    /** Resolves and serves a relative path/query (e.g. HLS/DASH segment or sub-playlist) against the entry's final redirected upstream URL. */
    private fun handleRelative(ex: HttpExchange, entry: Entry, suffix: String, rawQuery: String?) {
        val base = entry.finalUrl ?: entry.url.toHttpUrlOrNull()
        val relativeRef = if (rawQuery != null) "$suffix?$rawQuery" else suffix
        val resolved = base?.resolve(relativeRef)
        if (resolved == null || !PrivateNetworkHttp.isAllowedHttpUrl(resolved)) {
            ex.sendResponseHeaders(403, -1)
            return
        }
        val reqRange = ex.requestHeaders.getFirst("Range")
        val isHead = ex.requestMethod.equals("HEAD", true)
        var started = false
        for (attempt in 1..RETRIES) {
            if (entry.cancelled) return
            try {
                upstream(entry, range = reqRange, fresh = attempt > 1, target = resolved.toString(), head = isHead).use { res ->
                    val r = res.response
                    if (r.code !in 200..299) {
                        ex.sendResponseHeaders(r.code, -1)
                        return
                    }
                    r.header("Content-Type")?.let { ex.responseHeaders.add("Content-Type", it) }
                    r.header("Content-Range")?.let { ex.responseHeaders.add("Content-Range", it) }
                    r.header("Accept-Ranges")?.let { ex.responseHeaders.add("Accept-Ranges", it) }
                    val length = r.body.contentLength()
                    if (isHead) {
                        if (length >= 0) ex.responseHeaders.add("Content-Length", length.toString())
                        ex.sendResponseHeaders(r.code, -1)
                        return
                    }
                    started = true
                    ex.sendResponseHeaders(r.code, if (length >= 0) length else 0)
                    val input = r.body.byteStream()
                    val out = ex.responseBody
                    val buffer = ByteArray(64 * 1024)
                    while (!entry.cancelled) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        try { out.write(buffer, 0, n) } catch (_: IOException) { return }
                    }
                    return
                }
            } catch (e: PrivateNetworkBlockedException) {
                Log.w(TAG, "relative request blocked: ${e.message}")
                if (!started) runCatching { ex.sendResponseHeaders(403, -1) }
                return
            } catch (e: IOException) {
                if (entry.cancelled || started) return
                Log.w(TAG, "relative request attempt $attempt failed: ${e.message}")
            }
        }
        if (!started && !entry.cancelled) runCatching { ex.sendResponseHeaders(502, -1) }
    }

    private fun handle(ex: HttpExchange) {
        val rawPath = ex.requestURI.rawPath.removePrefix("/m/")
        val id = rawPath.substringBefore('/')
        val entry = entries[id]
        if (!PrivateNetworkHttp.validateLoopbackRequest(ex, PrivateNetworkHttp.sessionOrigin(entry?.headers), PrivateNetworkHttp.sessionAllowsCrossSiteSecFetch(entry?.headers))) return
        if (entry == null) { ex.sendResponseHeaders(404, -1); return }
        val suffix = rawPath.substringAfter('/', "")
        val rawQuery = ex.requestURI.rawQuery
        val isRoot = (suffix.isEmpty() || suffix == entry.name) && rawQuery.isNullOrEmpty()
        if (!isRoot) {
            handleRelative(ex, entry, suffix, rawQuery)
            return
        }
        // the host refused this file a moment ago: say so again at once, mpv would only start another round of retries
        if (System.currentTimeMillis() < entry.refusedUntil) {
            ex.sendResponseHeaders(entry.refusedCode, -1)
            return
        }
        val status = probe(entry)
        if (status !in 200..299) {
            ex.sendResponseHeaders(if (status in 400..499) status else 502, -1)
            return
        }
        val total = entry.total
        ex.responseHeaders.add("Accept-Ranges", if (entry.ranges) "bytes" else "none")
        if (ex.requestMethod.equals("HEAD", true)) {
            ex.responseHeaders.add("Content-Type", effectiveContentType(entry))
            if (total >= 0) ex.responseHeaders.add("Content-Length", total.toString())
            ex.sendResponseHeaders(200, -1)
            return
        }
        // the range the player wants
        var start = 0L
        var end = if (total >= 0) total - 1 else -1L
        var partial = false
        ex.requestHeaders.getFirst("Range")?.let { header ->
            val m = RANGE_HEADER_REGEX.find(header)
            if (m != null && entry.ranges) {
                val a = m.groupValues[1].toLongOrNull()
                val b = m.groupValues[2].toLongOrNull()
                when {
                    a != null -> { start = a; if (b != null) end = minOf(end, b); partial = true }
                    b != null && total >= 0 -> { start = maxOf(0, total - b); partial = true } // the last n bytes
                }
            }
        }
        if (total >= 0 && (start >= total || end < start)) {
            ex.responseHeaders.add("Content-Range", "bytes */${if (total >= 0) total else "*"}")
            ex.sendResponseHeaders(416, -1)
            return
        }
        // The first piece is fetched before the player is answered. A host that keeps refusing it (the "Instant Download" workers of HubCloud /
        // 4KHDHub answer HTTP 403 for as long as they like) gives the player a real error, which makes the app go to the next source; an
        // answer of "200 OK" followed by nothing made mpv retry the "partial file" for ever (the picture never started, or after choosing a
        // subtitle, which makes mpv re-read from the playback position, never came back).
        var firstFailures = 0
        var firstCode = 0
        var first: UpstreamResult? = null
        var firstLast = 0L
        while (first == null && !entry.cancelled) {
            val last = if (entry.ranges) minOf(end, start + CHUNK - 1) else end
            try {
                val res = upstream(entry, if (entry.ranges) "bytes=$start-$last" else null, fresh = firstFailures > 0)
                val r = res.response
                if (r.code == 206 || r.code == 200) { first = res; firstLast = last } else { firstCode = r.code; res.close(); throw IOException("HTTP ${r.code}") }
            } catch (e: PrivateNetworkBlockedException) {
                Log.w(TAG, "first piece blocked: ${e.message}")
                ex.sendResponseHeaders(403, -1)
                return
            } catch (e: IOException) {
                if (entry.cancelled) return
                firstFailures++
                Log.w(TAG, "first piece at $start: ${e.message} (attempt $firstFailures)")
                if (firstFailures >= RETRIES) {
                    entry.refusedCode = if (firstCode in 400..499) firstCode else 502
                    entry.refusedUntil = System.currentTimeMillis() + 20_000
                    Log.w(TAG, "the host keeps refusing (HTTP ${entry.refusedCode}): the player is told")
                    ex.sendResponseHeaders(entry.refusedCode, -1)
                    return
                }
            }
        }
        if (entry.cancelled) {
            first?.close()
            return
        }
        var pending: UpstreamResult? = first
        var sniffBuf: ByteArray? = null
        var sniffLen = 0
        try {
            if (start == 0L && entry.detectedType == null && pending != null) {
                val peek = ByteArray(512)
                val n = runCatching { pending.response.body.byteStream().read(peek) }.getOrDefault(-1)
                if (n > 0) {
                    sniffBuf = peek
                    sniffLen = n
                    entry.detectedType = VideoProxyRouter.sniffManifestType(entry.contentType, peek.copyOf(n))
                }
            }
            ex.responseHeaders.add("Content-Type", effectiveContentType(entry))
            val length = if (total >= 0) end - start + 1 else -1L
            if (partial) {
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${if (total >= 0) total else "*"}")
                ex.sendResponseHeaders(206, if (length >= 0) length else 0)
            } else {
                ex.sendResponseHeaders(200, if (length >= 0) length else 0)
            }
            val out = ex.responseBody
            var position = start
            var failures = 0
            var chunkStart = start
            var done = false
            while (!done && (total < 0 || position <= end) && !entry.cancelled) {
                // after a failure in the middle of a chunk the whole chunk is asked for again, from its own start, and what the player
                // has got already is skipped: some hosts accept only the ranges they saw before, not "bytes=<odd position>-"
                val from = if (failures > 0) chunkStart else position
                if (failures == 0) chunkStart = position
                val last = if (pending != null) firstLast else if (entry.ranges) minOf(end, from + CHUNK - 1) else end
                try {
                    val usingPending = pending != null
                    val opened = pending ?: upstream(entry, if (entry.ranges) "bytes=$from-$last" else null, fresh = failures > 0)
                    pending = null
                    opened.use { res ->
                        val r = res.response
                        if (r.code != 206 && r.code != 200) throw IOException("HTTP ${r.code}")
                        val body = r.body
                        val input = body.byteStream()
                        // a host that ignored the range sends the file from its start
                        if (r.code == 200 && from > 0) input.skipNBytes(from)
                        if (position > from) input.skipNBytes(position - from)
                        val buffer = ByteArray(64 * 1024)
                        if (total < 0) {
                            if (usingPending && sniffBuf != null && sniffLen > 0) {
                                try { out.write(sniffBuf!!, 0, sniffLen) } catch (e: IOException) { return }
                                position += sniffLen
                                sniffBuf = null
                                sniffLen = 0
                            }
                            while (!entry.cancelled) {
                                val n = input.read(buffer)
                                if (n < 0) {
                                    done = true
                                    break
                                }
                                try { out.write(buffer, 0, n) } catch (e: IOException) { return } // the player went away (seek, stop)
                                position += n
                                failures = 0
                            }
                        } else {
                            // a host that sends less than was asked (206 "bytes 0-1048575/..." for 0-4194303) is not a broken chunk: what it sent is used and the
                            // next chunk starts after it (asking the same range again got the same short piece, until the retries ran out and the player lost the link)
                            val served = if (r.code == 206) CONTENT_RANGE_SERVED_REGEX.find(r.header("Content-Range").orEmpty())?.let { m ->
                                if (m.groupValues[1].toLongOrNull() == from) m.groupValues[2].toLongOrNull() else null
                            } else null
                            val upTo = if (served != null && served >= position) minOf(last, served) else last
                            var left = upTo - position + 1
                            if (usingPending && sniffBuf != null && sniffLen > 0) {
                                val toWrite = minOf(sniffLen.toLong(), left).toInt()
                                try { out.write(sniffBuf!!, 0, toWrite) } catch (e: IOException) { return }
                                position += toWrite
                                left -= toWrite
                                sniffBuf = null
                                sniffLen = 0
                            }
                            while (left > 0 && !entry.cancelled) {
                                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                                if (n < 0) break
                                try { out.write(buffer, 0, n) } catch (e: IOException) { return } // the player went away (seek, stop)
                                position += n
                                left -= n
                                failures = 0
                            }
                            if (left > 0 && position <= upTo && !entry.cancelled) throw IOException("chunk ended early")
                        }
                    }
                } catch (e: PrivateNetworkBlockedException) {
                    Log.w(TAG, "chunk blocked at $position: ${e.message}")
                    return
                } catch (e: IOException) {
                    if (entry.cancelled) return
                    failures++
                    Log.w(TAG, "continuing at $position after ${e.javaClass.simpleName} ${e.message} (attempt $failures)")
                    if (failures >= RETRIES) return // closing the connection early tells the player
                }
            }
        } finally {
            // close the first-piece response if sendResponseHeaders fails or the loop stops before consuming it
            pending?.close()
        }
    }
}
