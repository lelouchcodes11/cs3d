package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Loopback server that repairs HLS playlists some sources hand out, used when playing the plain URL failed.
 *
 *  - Playlists are fetched with the source's headers (referer, user agent) and every relative address is made
 *    absolute, because mpv reads them from this server and could not resolve them any more.
 *  - Some sources serve playlists through a wrapper service (`.../parse?url=<real playlist>`) while the AES key
 *    named in the playlist (`URI="key.bin"`) lives next to the real playlist; a relative key address is tried
 *    against the playlist address first and then against that embedded address, and the first one that answers
 *    is written into the playlist. Without it the segments cannot be decrypted and look like pictures.
 *
 * Media segments are not touched: mpv fetches them directly.
 */
object HlsProxy {
    private const val TAG = "HlsProxy"

    private val headersById = ConcurrentHashMap<String, Map<String, String>>()
    // the extension's video interceptor of a wrapped stream (getVideoInterceptor): applied to its playlists, keys and segments, which then all come through here
    private val interceptorsById = ConcurrentHashMap<String, okhttp3.Interceptor>()
    // wrapped streams that must route segments, init segments, and keys through /seg so session headers are sent upstream
    private val proxyMediaIds = ConcurrentHashMap.newKeySet<String>()
    // cookies handed out by the CDN per session, shared via ProxyCookieStore
    private val cookiesById = ConcurrentHashMap<String, ProxyCookieStore>()
    // URLs authorized for /pl and /seg per active session (root playlist + rewritten playlist entries only)
    private val allowedPlaylistsById = ConcurrentHashMap<String, MutableSet<String>>()
    private val allowedSegmentsById = ConcurrentHashMap<String, MutableSet<String>>()

    private fun rememberCookies(id: String?, response: okhttp3.Response) {
        if (id == null) return
        val hasSetCookie = generateSequence(response) { it.priorResponse }.any { it.headers("Set-Cookie").isNotEmpty() }
        if (!hasSetCookie) return
        cookiesById.computeIfAbsent(id) { ProxyCookieStore() }.rememberFromResponse(response)
    }

    private fun allowPlaylist(id: String, url: String) {
        allowedPlaylistsById.computeIfAbsent(id) { ConcurrentHashMap.newKeySet() }.add(url)
    }

    private fun allowSegment(id: String, url: String) {
        allowedSegmentsById.computeIfAbsent(id) { ConcurrentHashMap.newKeySet() }.add(url)
    }

    private fun isAllowedUrl(url: String): Boolean =
        runCatching { PrivateNetworkHttp.isAllowedHttpUrl(toUri(url).toString()) }.getOrDefault(false)

    internal fun requireAllowedUrl(url: String): String {
        val normalized = runCatching { toUri(url).toString() }
            .getOrElse { throw PrivateNetworkBlockedException("Blocked malformed URL") }
        PrivateNetworkHttp.requireAllowedHttpUrl(normalized)
        return normalized
    }

    /** A subtitle rendition of a master playlist that is one whole file (WebVTT/SRT), handed to the player as a subtitle file instead */
    data class StreamSubtitle(val url: String, val name: String, val language: String?)
    private val streamSubtitlesById = ConcurrentHashMap<String, List<StreamSubtitle>>()

    /** The whole-file subtitles taken out of the master playlist that [address] (a [wrap] or [serve] address) serves */
    fun streamSubtitles(address: String): List<StreamSubtitle> =
        idOf(address)?.let { streamSubtitlesById[it] } ?: emptyList()

    /** A variant (quality) of a master playlist, in the order of the master: mpv's HLS "editions" have the same order */
    data class Variant(val width: Int?, val height: Int?, val bandwidth: Long)
    private val variantsById = ConcurrentHashMap<String, List<Variant>>()

    /** The variants of the master playlist that [address] (a [wrap] address) serves */
    fun variants(address: String): List<Variant> =
        address.substringAfter("h=", "").substringBefore("&").takeIf { it.isNotEmpty() }?.let { variantsById[it] } ?: emptyList()

    /**
     * A LIVE master is given to the player with one quality only. ffmpeg opens every quality of a master and reads a segment of each before it plays
     * (a 5-quality channel: ~6-8 s to the picture; Android's player opens one and starts in ~2 s). The chosen one is the best for the screen (as
     * [MpvPlayer] picks among editions), or the one picked in the quality menu, which opens the channel again ([chooseLiveVariant]).
     * The full list stays in [variants] for the menu. -Dcloudstream.livetrim=off gives the player every quality as before.
     */
    private val trimmedById = ConcurrentHashMap<String, Int>()
    private val masterById = ConcurrentHashMap<String, String>()
    private val chosenByMaster = ConcurrentHashMap<String, Int>()

    /** The quality the player was given of this live master (index into [variants]), or null when it was given all of them */
    fun liveVariant(address: String): Int? = idOf(address)?.let { trimmedById[it] }

    /** The quality picked in the menu for this live master: the next open of the channel gets that one */
    fun chooseLiveVariant(address: String, index: Int) {
        val master = idOf(address)?.let { masterById[it] } ?: return
        chosenByMaster[master] = index
    }

    /** An audio language of a master (one #EXT-X-MEDIA TYPE=AUDIO rendition) */
    class Rendition(val name: String?, val language: String?)
    private val audioById = ConcurrentHashMap<String, List<Rendition>>()
    private val audioPickById = ConcurrentHashMap<String, Int>()
    private val audioWantedById = ConcurrentHashMap<String, String>()
    private val audioMasterById = ConcurrentHashMap<String, String>()
    private val chosenAudioByMaster = ConcurrentHashMap<String, Int>()

    /** Every audio language of this stream and the one the player was given, when it was given one of several (see [oneAudio]) */
    fun audioRenditions(address: String): Pair<List<Rendition>, Int>? {
        val id = idOf(address) ?: return null
        val list = audioById[id] ?: return null
        val pick = audioPickById[id] ?: return null
        return list to pick
    }

    /** The audio language picked in the menu: the next open of the same master gets that one */
    fun chooseAudio(address: String, index: Int) {
        val id = idOf(address) ?: return
        chosenAudioByMaster[audioMasterById[id] ?: return] = index
    }

    /** A language as the app compares them ("en-US", "eng" and "en" are the same) */
    internal fun langKey(code: String?): String? {
        val c = code?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return com.lagradost.cloudstream3.utils.SubtitleHelper.fromCodeToLangTagIETF(c)?.substringBefore('-')?.lowercase() ?: c.substringBefore('-').lowercase()
    }

    /**
     * A master with several audio languages: the player is given one, the language chosen before (or the stream's default). ffmpeg opens every
     * language's playlist and first segments before it plays, one after the other (four languages: about 1.1 s of a 2 s start on a test server with
     * 0.2 s per request; the Netflix mirror lists five). The menu still lists them all; picking another opens the stream again at the same moment.
     * Returns the rendition lines to change: null = left out, else the line as given. Only a single audio group whose renditions all have their own
     * playlist (`-Dcloudstream.audiotrim=off`: all of them).
     */
    private fun oneAudio(text: String, playlistUrl: String, id: String): Map<String, String?> {
        if (System.getProperty("cloudstream.audiotrim") == "off") return emptyMap()
        val lines = text.lineSequence().map { it.trim() }.filter { it.startsWith("#EXT-X-MEDIA") && it.contains("TYPE=AUDIO") }.toList()
        if (lines.size < 2) return emptyMap()
        fun attr(line: String, name: String) = Regex("""[:,]$name="([^"]*)"""").find(line)?.groupValues?.get(1)
        if (lines.map { attr(it, "GROUP-ID") }.distinct().size != 1 || lines.any { attr(it, "URI") == null }) return emptyMap()
        val list = lines.map { Rendition(attr(it, "NAME"), attr(it, "LANGUAGE")) }
        val key = playlistUrl.substringBefore('?')
        val wanted = langKey(audioWantedById[id])
        // a pick in the menu is for the open it starts (the language it saved as the choice applies after that)
        val pick = chosenAudioByMaster.remove(key)?.takeIf { it in lines.indices }
            ?: wanted?.let { w -> list.indexOfFirst { langKey(it.language) == w }.takeIf { it >= 0 } }
            ?: lines.indexOfFirst { Regex("""[:,]DEFAULT=YES""").containsMatchIn(it) }.takeIf { it >= 0 }
            ?: 0
        audioById[id] = list
        audioPickById[id] = pick
        audioMasterById[id] = key
        Log.i(TAG, "the player gets one audio language of ${lines.size}: ${list[pick].name ?: list[pick].language}")
        return lines.withIndex().associate { (i, l) ->
            l to (if (i == pick) l.replace("DEFAULT=NO", "DEFAULT=YES").replace("AUTOSELECT=NO", "AUTOSELECT=YES") else null)
        }
    }

    // Guarded OkHttpClient cache keyed by (baseClient identity, interceptor identity, callTimeoutSec, readTimeoutSec)
    // so HLS segment & playlist fetches never rebuild OkHttpClient + PrivateNetworkHttp wrappers per request.
    private data class ClientKey(
        val baseHash: Int,
        val interceptorHash: Int,
        val callTimeoutSec: Long,
        val readTimeoutSec: Long,
    )
    private class CachedClient(
        val base: okhttp3.OkHttpClient,
        val interceptor: okhttp3.Interceptor?,
        val client: okhttp3.OkHttpClient,
    )
    private val clientCache = java.util.concurrent.ConcurrentHashMap<ClientKey, CachedClient>()

    private fun guardedClient(
        base: okhttp3.OkHttpClient,
        interceptor: okhttp3.Interceptor?,
        callTimeoutSec: Long,
        readTimeoutSec: Long = -1L,
    ): okhttp3.OkHttpClient {
        val key = ClientKey(System.identityHashCode(base), System.identityHashCode(interceptor), callTimeoutSec, readTimeoutSec)
        clientCache[key]?.let { hit ->
            if (hit.base === base && hit.interceptor === interceptor) return hit.client
        }
        val builder = base.newBuilder()
            .callTimeout(callTimeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            .apply {
                if (readTimeoutSec >= 0L) readTimeout(readTimeoutSec, java.util.concurrent.TimeUnit.SECONDS)
                interceptor?.let { addInterceptor(it) }
            }
        val built = PrivateNetworkHttp.guard(builder, base.dns).build()
        if (clientCache.size > 32) clientCache.clear()
        clientCache[key] = CachedClient(base, interceptor, built)
        return built
    }

    /** The session ID of a [wrap] or [serve] address, or null if not recognized. */
    fun sessionId(address: String): String? = idOf(address)

    /**
     * Fetches an authorized session resource (such as a whole-file subtitle discovered by [singleSubtitleFile])
     * using the session's registered headers, CDN cookies, and extension [VideoInterceptor], guarded by [PrivateNetworkHttp].
     */
    fun fetchSessionResource(address: String, url: String, maxBytes: Int): ByteArray? {
        val id = idOf(address) ?: return null
        val headers = headersById[id] ?: return null
        if (allowedSegmentsById[id]?.contains(url) != true || !isAllowedUrl(url)) return null
        requireAllowedUrl(url)
        val interceptor = interceptorsById[id]
        val base = com.lagradost.cloudstream3.app.baseClient
        val client = guardedClient(base, interceptor, callTimeoutSec = if (interceptor != null) 60L else 15L)
        val call = client.newCall(requestFor(url, headers, id))
        activeCalls.computeIfAbsent(id) { java.util.concurrent.CopyOnWriteArrayList() }.add(call)
        return try {
            call.execute().use { r ->
                rememberCookies(id, r)
                if (!r.isSuccessful) return null
                val bytes = r.body.byteStream().use { it.readNBytes(maxBytes + 1) }
                if (bytes.isEmpty() || bytes.size > maxBytes) null else bytes
            }
        } finally {
            activeCalls[id]?.remove(call)
        }
    }

    private fun idOf(address: String): String? {
        address.substringAfter("h=", "").substringBefore("&").takeIf { it.isNotEmpty() }?.let { return it }
        if (address.contains("/gen/")) {
            return address.substringAfter("/gen/").substringBefore(".m3u8").substringBefore('?').takeIf { it.isNotEmpty() }
        }
        return null
    }

    /** The quality a player plays best on this PC: the highest up to the policy cap, else unknown-height richest or lowest above cap */
    internal fun bestFor(list: List<Variant>, cap: Int = SoftwarePlaybackPolicy.autoHeightCap()): Int? {
        return (list.withIndex().filter { (it.value.height ?: 0) in 1..cap }.maxWithOrNull(compareBy({ it.value.height ?: 0 }, { it.value.bandwidth }))
            ?: list.withIndex().filter { it.value.height == null }.maxByOrNull { it.value.bandwidth }
            ?: list.withIndex().minWithOrNull(compareBy({ it.value.height ?: Int.MAX_VALUE }, { it.value.bandwidth })))?.index
    }

    internal const val MAX_INCOMING_BYTES = 16 * 1024 * 1024
    internal const val MAX_FIRST_SEGMENTS = 16
    internal const val MAX_FIRST_SEGMENTS_TOTAL_BYTES = 64L * 1024 * 1024
    internal const val INCOMING_CHUNK_SIZE = 64 * 1024

    @Volatile
    private var maxIncomingBytesOverride: Int? = null
    @Volatile
    private var maxFirstSegmentsOverride: Int? = null
    @Volatile
    private var maxFirstSegmentsTotalBytesOverride: Long? = null

    internal var maxIncomingBytes: Int
        get() = maxIncomingBytesOverride ?: PlaybackResourceBudget.current().hls.maxIncomingBytes
        set(value) {
            maxIncomingBytesOverride = if (value == PlaybackResourceBudget.current().hls.maxIncomingBytes) null else value
        }

    internal var maxFirstSegments: Int
        get() = maxFirstSegmentsOverride ?: PlaybackResourceBudget.current().hls.maxFirstSegments
        set(value) {
            maxFirstSegmentsOverride = if (value == PlaybackResourceBudget.current().hls.maxFirstSegments) null else value
        }

    internal var maxFirstSegmentsTotalBytes: Long
        get() = maxFirstSegmentsTotalBytesOverride ?: PlaybackResourceBudget.current().hls.maxFirstSegmentsTotalBytes
        set(value) {
            maxFirstSegmentsTotalBytesOverride = if (value == PlaybackResourceBudget.current().hls.maxFirstSegmentsTotalBytes) null else value
        }

    /**
     * A segment on its way from its server: the bytes so far, which the player is given while the rest still comes. The player used to get a
     * segment only once all of it was here, so a slow server held the start: a 4.4 MB first segment at ~0.7 MB/s was 6 s before the first picture.
     *
     * Stores incoming bytes in fixed [INCOMING_CHUNK_SIZE] (64 KiB) chunks so [append] never copies prior bytes.
     */
    internal class Incoming(val at: Long, val maxBytes: Int = maxIncomingBytes) {
        class Snap(val chunks: Array<ByteArray>, val size: Int, val done: Boolean, val overflowed: Boolean = false) {
            fun byteAt(index: Int): Byte = chunks[index / INCOMING_CHUNK_SIZE][index % INCOMING_CHUNK_SIZE]

            fun writeTo(out: java.io.OutputStream, from: Int, to: Int) {
                var pos = from
                while (pos < to) {
                    val chunkIdx = pos / INCOMING_CHUNK_SIZE
                    val chunkOff = pos % INCOMING_CHUNK_SIZE
                    val chunk = chunks[chunkIdx]
                    val len = minOf(to - pos, chunk.size - chunkOff)
                    out.write(chunk, chunkOff, len)
                    pos += len
                }
            }
        }

        private val lock = Object()
        private val chunks = ArrayList<ByteArray>()
        private var chunkSnapshot: Array<ByteArray> = emptyArray()
        private var size = 0
        @Volatile var code = 0; private set
        @Volatile var length = -1L; private set
        @Volatile var done = false; private set
        /** ended before all of it came (connection lost, cancelled) */
        @Volatile var failed = false
        /** exceeded [maxBytes]; caller must fall back to direct pass-through streaming */
        @Volatile var overflowed = false; private set
        @Volatile var call: okhttp3.Call? = null
        @Volatile var cancelled = false

        fun currentSize(): Int = synchronized(lock) { size }

        internal fun chunkCount(): Int = synchronized(lock) { chunks.size }

        internal fun chunkReference(index: Int): ByteArray = synchronized(lock) { chunks[index] }

        fun answered(status: Int, contentLength: Long) = synchronized(lock) {
            code = status; length = contentLength
            if (status in 200..299 && contentLength > maxBytes.toLong()) {
                overflowed = true
            }
            lock.notifyAll()
        }

        fun append(chunk: ByteArray, n: Int): Boolean = synchronized(lock) {
            if (n <= 0) return true
            if (size.toLong() + n.toLong() > maxBytes.toLong()) {
                overflowed = true
                lock.notifyAll()
                return false
            }
            var srcOff = 0
            var rem = n
            while (rem > 0) {
                val chunkIdx = size / INCOMING_CHUNK_SIZE
                val chunkOff = size % INCOMING_CHUNK_SIZE
                val dst = if (chunkIdx < chunks.size) {
                    chunks[chunkIdx]
                } else {
                    val cap = minOf(INCOMING_CHUNK_SIZE, (maxBytes - chunkIdx * INCOMING_CHUNK_SIZE).coerceAtLeast(1))
                    ByteArray(cap).also {
                        chunks.add(it)
                        chunkSnapshot = chunks.toTypedArray()
                    }
                }
                val take = minOf(rem, dst.size - chunkOff)
                System.arraycopy(chunk, srcOff, dst, chunkOff, take)
                srcOff += take
                size += take
                rem -= take
            }
            lock.notifyAll()
            true
        }

        fun finish() = synchronized(lock) { done = true; lock.notifyAll() }

        fun cancel() {
            cancelled = true
            runCatching { call?.cancel() }
        }

        /** Waits up to [timeoutMs] until the server answered or the download ended; the status (0 = no answer) */
        fun awaitAnswer(timeoutMs: Long): Int = synchronized(lock) {
            val end = System.currentTimeMillis() + timeoutMs
            while (code == 0 && !done) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            code
        }

        /** Waits up to [timeoutMs] until there are more than [have] bytes or the download ended. Bytes below the size never change. */
        fun await(have: Int, timeoutMs: Long): Snap = synchronized(lock) {
            val end = System.currentTimeMillis() + timeoutMs
            while (size <= have && !done && !overflowed) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            Snap(chunkSnapshot, size, done, overflowed)
        }
    }
    private val firstSegmentsLock = Any()
    private val firstSegments = ConcurrentHashMap<String, Incoming>()

    internal fun firstSegmentCount(): Int = firstSegments.size

    internal fun firstSegmentTotalBytes(): Long = firstSegments.values.sumOf { it.currentSize().toLong() }

    private fun evictFirstSegments(keepKey: String? = null, reserveSlot: Boolean = false) = synchronized(firstSegmentsLock) {
        val now = System.currentTimeMillis()
        val it = firstSegments.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.at > 120_000) {
                e.value.cancel()
                it.remove()
            }
        }
        val maxEntries = maxFirstSegments.coerceAtLeast(1)
        val entryTarget = if (reserveSlot) (maxEntries - 1).coerceAtLeast(0) else maxEntries
        while (firstSegments.size > entryTarget) {
            val oldest = firstSegments.entries
                .filter { it.key != keepKey }
                .minByOrNull { it.value.at } ?: break
            if (firstSegments.remove(oldest.key, oldest.value)) {
                oldest.value.cancel()
            }
        }
        val maxTotal = maxFirstSegmentsTotalBytes.coerceAtLeast(0L)
        while (firstSegments.values.sumOf { it.currentSize().toLong() } > maxTotal) {
            val oldest = firstSegments.entries
                .filter { it.key != keepKey }
                .minByOrNull { it.value.at } ?: break
            if (firstSegments.remove(oldest.key, oldest.value)) {
                oldest.value.cancel()
            }
        }
    }

    internal class Fetched(val status: Int, val body: ByteArray, val final: Boolean)
    private class CacheEntry(val result: java.util.concurrent.CompletableFuture<Fetched>, val at: Long) {
        /** The player has asked for it already: a playlist that can still change (live) is fetched again next time */
        @Volatile
        var consumed = false
    }
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val activeCalls = ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<okhttp3.Call>>()

    /** Cancels any in-flight prefetch futures, active network calls and drops registered headers for [address] */
    fun cancel(address: String?) {
        if (address == null) return
        val id = idOf(address) ?: return
        generatedById.remove(id)
        if (id.isNotEmpty()) {
            headersById.remove(id)
            interceptorsById.remove(id)
            proxyMediaIds.remove(id)
            cookiesById.remove(id)
            allowedPlaylistsById.remove(id)
            allowedSegmentsById.remove(id)
            streamSubtitlesById.remove(id)
            variantsById.remove(id)
            trimmedById.remove(id); masterById.remove(id); audioById.remove(id); audioPickById.remove(id); audioWantedById.remove(id); audioMasterById.remove(id)
            chosenByMaster.keys.removeIf { it.startsWith("$id|") || it == id }
            chosenAudioByMaster.keys.removeIf { it.startsWith("$id|") || it == id }
            playerReadAt.keys.removeIf { it.startsWith("$id|") || it == id }
            if (headersById.isEmpty()) keyCache.clear()
            liveIds.remove(id)
            upstreamStatusById.remove(id)
            liveFirstRead.removeIf { it.startsWith("$id|") }
            // what is known of a live stream's window goes with the stream (the playlist reader of [keepFresh] stops when the headers are gone)
            timelines.keys.removeIf { it.startsWith("$id|") }
            liveWindows.remove(id)
            startCuts.remove(id)
            activeCalls.remove(id)?.forEach { runCatching { it.cancel() } }
            val it = firstSegments.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.startsWith("$id|")) {
                    entry.value.cancel()
                    it.remove()
                }
            }
            val cIt = cache.entries.iterator()
            while (cIt.hasNext()) {
                val entry = cIt.next()
                if (entry.key.startsWith("$id|")) {
                    runCatching { entry.value.result.cancel(true) }
                    cIt.remove()
                }
            }
        }
    }

    /** Cancels all active prefetch futures, active network calls and clears proxy tables */
    fun cancelAll() {
        generatedById.clear()
        headersById.clear()
        interceptorsById.clear()
        proxyMediaIds.clear()
        cookiesById.clear()
        allowedPlaylistsById.clear()
        allowedSegmentsById.clear()
        streamSubtitlesById.clear()
        variantsById.clear()
        trimmedById.clear(); masterById.clear(); audioById.clear(); audioPickById.clear(); audioWantedById.clear(); audioMasterById.clear()
        chosenByMaster.clear(); chosenAudioByMaster.clear(); keyCache.clear(); playerReadAt.clear()
        liveIds.clear()
        upstreamStatusById.clear()
        timelines.clear()
        liveWindows.clear()
        startCuts.clear()
        liveFirstRead.clear()
        for ((_, calls) in activeCalls) {
            for (call in calls) {
                runCatching { call.cancel() }
            }
        }
        activeCalls.clear()
        for ((_, p) in firstSegments) p.cancel()
        firstSegments.clear()
        for ((_, c) in cache) {
            runCatching { c.result.cancel(true) }
        }
        cache.clear()
    }

    /**
     * First segments of the variants and renditions of a recorded stream, fetched all at once while the playlists are read: ffmpeg opens
     * the first segment of every one of them one after the other before it plays (a master with 3 qualities and 21 audio languages took
     * ~6 s). Each is handed out once, then dropped.
     */
    private fun prefetchSegment(url: String, id: String, headers: Map<String, String>): String {
        requireAllowedUrl(url)
        allowSegment(id, url)
        val key = "$id|$url"
        synchronized(firstSegmentsLock) {
            if (!firstSegments.containsKey(key)) {
                evictFirstSegments(keepKey = key, reserveSlot = true)
                firstSegments[key] = download(url, headers, interceptorsById[id], id, cacheKey = key)
            }
        }
        return "http://127.0.0.1:${server.address.port}/seg?h=$id&u=${URLEncoder.encode(url, "UTF-8")}"
    }

    private const val SEGMENT_RETRIES = 3
    private val TRANSIENT_SEGMENT_STATUS = setOf(429, 500, 502, 503, 504)

    /** Starts fetching a segment (see [Incoming]): no time limit for all of it (a slow server's big segment is still coming), only for each read */
    private fun download(url: String, headers: Map<String, String>, interceptor: okhttp3.Interceptor?, id: String, cacheKey: String? = null): Incoming {
        val incoming = Incoming(System.currentTimeMillis(), maxIncomingBytes)
        try {
            sidePool.execute {
                var call: okhttp3.Call? = null
                try {
                    requireAllowedUrl(url)
                    for (attempt in 1..SEGMENT_RETRIES) {
                        if (incoming.cancelled) break
                        val base = if (attempt > 1) freshBaseClient() else com.lagradost.cloudstream3.app.baseClient
                        val builder = base.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
                            .readTimeout(if (interceptor != null) 60 else 20, java.util.concurrent.TimeUnit.SECONDS)
                            .apply { interceptor?.let { addInterceptor(it) } }
                        val client = PrivateNetworkHttp.guard(builder, base.dns).build()
                        call = client.newCall(requestFor(url, headers, id))
                        incoming.call = call
                        if (incoming.cancelled) { call.cancel(); break }
                        activeCalls.computeIfAbsent(id) { java.util.concurrent.CopyOnWriteArrayList() }.add(call)
                        try {
                            call.execute().use { r ->
                                rememberCookies(id, r)
                                if (r.code in TRANSIENT_SEGMENT_STATUS && attempt < SEGMENT_RETRIES && !incoming.cancelled) {
                                    Log.w(TAG, "segment HTTP ${r.code} (attempt $attempt/$SEGMENT_RETRIES), retrying: ${url.take(100)}")
                                    Thread.sleep(250L * attempt)
                                    return@use
                                }
                                val ok = r.code in 200..299
                                incoming.answered(r.code, if (ok) r.body.contentLength() else -1L)
                                if (ok && !incoming.overflowed) {
                                    val src = r.body.byteStream()
                                    val chunk = ByteArray(64 * 1024)
                                    while (!incoming.cancelled) {
                                        val n = src.read(chunk)
                                        if (n < 0) break
                                        if (n > 0) {
                                            if (!incoming.append(chunk, n)) {
                                                call?.cancel()
                                                break
                                            }
                                            if (cacheKey != null && firstSegments[cacheKey] === incoming) {
                                                evictFirstSegments(keepKey = cacheKey)
                                            }
                                        }
                                    }
                                } else if (incoming.overflowed) {
                                    call?.cancel()
                                }
                                return@execute
                            }
                        } catch (e: PrivateNetworkBlockedException) {
                            incoming.answered(403, -1L)
                            throw e
                        } catch (t: Throwable) {
                            val stopped = incoming.cancelled || incoming.overflowed || t.message?.contains("cancel", ignoreCase = true) == true
                            if (!stopped && incoming.code == 0 && attempt < SEGMENT_RETRIES) {
                                Log.w(TAG, "segment request failed (attempt $attempt/$SEGMENT_RETRIES), retrying: $t")
                                runCatching { Thread.sleep(250L * attempt) }
                                continue
                            }
                            if (incoming.overflowed) return@execute
                            throw t
                        } finally {
                            activeCalls[id]?.remove(call)
                            call = null
                        }
                    }
                } catch (e: PrivateNetworkBlockedException) {
                    incoming.failed = true
                    if (incoming.code == 0) incoming.answered(403, -1L)
                    Log.w(TAG, "segment download blocked: ${e.message}")
                } catch (t: Throwable) {
                    if (!incoming.overflowed) {
                        incoming.failed = true
                        // cancelled: the player went away or the stream was closed (cancel / cancelAll)
                        val stopped = incoming.cancelled || t.message?.contains("cancel", ignoreCase = true) == true
                        val line = "segment download ended (status ${incoming.code}, ${incoming.await(Int.MAX_VALUE, 0).size} bytes): $t"
                        if (stopped) Log.d(TAG, line) else Log.w(TAG, line)
                    }
                } finally {
                    call?.let { c -> activeCalls[id]?.remove(c) }
                    incoming.finish()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            incoming.failed = true
            incoming.finish()
        }
        return incoming
    }

    private fun firstSegment(ex: HttpExchange) {
        val id = query(ex, "h").orEmpty()
        val headers = if (id.isNotEmpty()) headersById[id] else null
        if (!PrivateNetworkHttp.validateLoopbackRequest(ex, PrivateNetworkHttp.sessionOrigin(headers), PrivateNetworkHttp.sessionAllowsCrossSiteSecFetch(headers))) return
        val url = query(ex, "u")
        if (headers == null || url.isNullOrEmpty() || allowedSegmentsById[id]?.contains(url) != true || !isAllowedUrl(url)) {
            ex.sendResponseHeaders(403, -1)
            ex.close()
            return
        }
        // a part of a file (#EXT-X-BYTERANGE: Kisskh's segments are ranges of one 400 MB file): that range, passed on as it comes. Without the Range
        // header the whole file was read into memory for every segment (a 20 s wait, then the app ran out of memory).
        // mpv asks for every segment with "Range: bytes=0-": that is all of it (answered 200), or the segment fetched ahead was not used and came a second
        // time, both at once on a slow server, and a fake header in front was never cut off
        ex.requestHeaders.getFirst("Range")?.takeUnless { it.replace(" ", "").equals("bytes=0-", true) }?.let { range -> return passRange(ex, url, id, range) }
        val incoming = firstSegments.remove("$id|$url")
        if (incoming == null) {
            passThrough(ex, url, id)
            return
        }
        try {
            val code = incoming.awaitAnswer(30_000)
            if (incoming.overflowed || code !in 200..299) {
                incoming.cancel()
                passThrough(ex, url, id)
                return
            }
            // where the video starts (behind a fake file header): known from its first bytes
            var snap = incoming.await(-1, 0)
            val probe = SegmentProbe()
            var start = probe.scanChunks(snap.chunks, INCOMING_CHUNK_SIZE, snap.size, snap.done)
            while (start == null) {
                if (snap.overflowed || incoming.overflowed) {
                    incoming.cancel()
                    passThrough(ex, url, id)
                    return
                }
                val more = incoming.await(snap.size, 30_000)
                if (more.overflowed || incoming.overflowed) {
                    incoming.cancel()
                    passThrough(ex, url, id)
                    return
                }
                if (more.size == snap.size && !more.done) { ex.sendResponseHeaders(504, -1); ex.close(); return }
                snap = more
                start = probe.scanChunks(snap.chunks, INCOMING_CHUNK_SIZE, snap.size, snap.done)
            }
            if (incoming.overflowed) {
                incoming.cancel()
                passThrough(ex, url, id)
                return
            }
            if (start > 0) Log.i(TAG, "segment behind a fake $start-byte header: cut off")
            if (snap.done && incoming.failed && snap.size == 0) { ex.sendResponseHeaders(502, -1); ex.close(); return }
            val total = incoming.length
            ex.sendResponseHeaders(200, when {
                snap.done && !incoming.failed -> (snap.size - start).toLong()
                total > start -> total - start
                else -> 0L // as it comes (chunked)
            })
            ex.responseBody.use { out ->
                var pos: Int = start
                while (true) {
                    val s = incoming.await(pos, 30_000)
                    if (s.size > pos) {
                        s.writeTo(out, pos, s.size)
                        out.flush()
                        pos = s.size
                    } else if (s.overflowed || incoming.overflowed) {
                        // Unknown-length segment exceeded the Incoming buffer mid-stream: finish via direct pass-through
                        incoming.cancel()
                        resumePassThrough(url, id, pos.toLong(), out)
                        break
                    } else {
                        break // all of it, or nothing new for 30 s
                    }
                }
            }
        } finally {
            // the player went away (a seek, the player closed) before all of it came: the rest is not needed
            if (!incoming.done) incoming.cancel()
        }
    }

    /** Direct pass-through streaming for non-prefetched or >16 MiB segments, stripping any disguised header from the initial probe window without buffering the full segment in memory. */
    private fun passThrough(ex: HttpExchange, url: String, id: String) {
        requireAllowedUrl(url)
        val headers = headersById[id].orEmpty()
        val interceptor = interceptorsById[id]
        for (attempt in 1..SEGMENT_RETRIES) {
            val base = if (attempt > 1) freshBaseClient() else com.lagradost.cloudstream3.app.baseClient
            val clientBuilder = base.newBuilder()
                .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(if (interceptor != null) 60 else 20, java.util.concurrent.TimeUnit.SECONDS)
                .apply { interceptor?.let { addInterceptor(it) } }
            val client = PrivateNetworkHttp.guard(clientBuilder, base.dns).build()
            val call = client.newCall(requestFor(url, headers, id))
            activeCalls.computeIfAbsent(id) { java.util.concurrent.CopyOnWriteArrayList() }.add(call)
            var headersSent = false
            try {
                call.execute().use { r ->
                    rememberCookies(id, r)
                    if (r.code in TRANSIENT_SEGMENT_STATUS && attempt < SEGMENT_RETRIES) {
                        Log.w(TAG, "pass-through segment HTTP ${r.code} (attempt $attempt/$SEGMENT_RETRIES), retrying: ${url.take(100)}")
                        Thread.sleep(250L * attempt)
                        return@use
                    }
                    if (r.code !in 200..299) {
                        ex.sendResponseHeaders(r.code, -1)
                        ex.close()
                        return
                    }
                    val src = r.body.byteStream()
                    val probe = SegmentProbe()
                    val probeCap = 256 * 1024 + 4 * 188 + 16
                    var probeBuf = ByteArray(minOf(64 * 1024, probeCap))
                    var probeSize = 0
                    var eof = false
                    var start: Int? = null
                    while (start == null && !eof && probeSize < probeCap) {
                        if (probeSize == probeBuf.size) {
                            probeBuf = probeBuf.copyOf(minOf(probeBuf.size * 2, probeCap))
                        }
                        val n = src.read(probeBuf, probeSize, probeBuf.size - probeSize)
                        if (n < 0) {
                            eof = true
                        } else if (n > 0) {
                            probeSize += n
                        }
                        start = probe.scan(probeBuf, probeSize, eof)
                    }
                    val offset = start ?: 0
                    if (offset > 0) Log.i(TAG, "segment behind a fake $offset-byte header: cut off (pass-through)")
                    val length = r.body.contentLength()
                    headersSent = true
                    ex.sendResponseHeaders(
                        200,
                        when {
                            eof -> (probeSize - offset).coerceAtLeast(0).toLong()
                            length > offset -> length - offset
                            else -> 0L
                        },
                    )
                    ex.responseBody.use { out ->
                        if (probeSize > offset) {
                            out.write(probeBuf, offset, probeSize - offset)
                            out.flush()
                        }
                        if (!eof) {
                            // The probed bytes have been written. Reuse the buffer for the remaining stream.
                            while (true) {
                                val n = src.read(probeBuf, 0, 64 * 1024)
                                if (n < 0) break
                                if (n > 0) {
                                    out.write(probeBuf, 0, n)
                                }
                            }
                        }
                    }
                    return
                }
            } catch (e: PrivateNetworkBlockedException) {
                if (!headersSent) { ex.sendResponseHeaders(403, -1); ex.close() }
                return
            } catch (t: Throwable) {
                val cancelled = t.message?.contains("cancel", ignoreCase = true) == true
                if (!headersSent && !cancelled && attempt < SEGMENT_RETRIES) {
                    Log.w(TAG, "pass-through segment failed (attempt $attempt/$SEGMENT_RETRIES), retrying: $t")
                    runCatching { Thread.sleep(250L * attempt) }
                    continue
                }
                throw t
            } finally {
                activeCalls[id]?.remove(call)
            }
        }
    }

    /** Continues streaming an unknown-length segment directly from upstream starting at byte offset [skipBytes]. */
    private fun resumePassThrough(url: String, id: String, skipBytes: Long, out: java.io.OutputStream) {
        requireAllowedUrl(url)
        val headers = headersById[id].orEmpty()
        val interceptor = interceptorsById[id]
        val base = com.lagradost.cloudstream3.app.baseClient
        val client = guardedClient(base, interceptor, callTimeoutSec = 0L, readTimeoutSec = if (interceptor != null) 60L else 20L)
        val req = requestFor(url, headers, id).newBuilder().header("Range", "bytes=$skipBytes-").build()
        val call = client.newCall(req)
        activeCalls.computeIfAbsent(id) { java.util.concurrent.CopyOnWriteArrayList() }.add(call)
        try {
            call.execute().use { r ->
                rememberCookies(id, r)
                if (r.code !in 200..299) return
                val src = r.body.byteStream()
                val chunk = ByteArray(64 * 1024)
                var toSkip = if (r.code == 206) 0L else skipBytes
                while (toSkip > 0L) {
                    val n = src.read(chunk, 0, minOf(chunk.size.toLong(), toSkip).toInt())
                    if (n < 0) return
                    toSkip -= n
                }
                while (true) {
                    val n = src.read(chunk)
                    if (n < 0) break
                    if (n > 0) {
                        out.write(chunk, 0, n)
                    }
                }
            }
        } finally {
            activeCalls[id]?.remove(call)
        }
    }

    private fun passRange(ex: HttpExchange, url: String, id: String, range: String) {
        requireAllowedUrl(url)
        val req = requestFor(url, headersById[id].orEmpty(), id).newBuilder().header("Range", range).build()
        val interceptor = interceptorsById[id]
        for (attempt in 1..SEGMENT_RETRIES) {
            val base = if (attempt > 1) freshBaseClient() else com.lagradost.cloudstream3.app.baseClient
            val client = guardedClient(base, interceptor, callTimeoutSec = 0L, readTimeoutSec = if (interceptor != null) 60L else -1L)
            val call = client.newCall(req)
            activeCalls.computeIfAbsent(id) { java.util.concurrent.CopyOnWriteArrayList() }.add(call)
            var headersSent = false
            try {
                call.execute().use { r ->
                    rememberCookies(id, r)
                    if (r.code in TRANSIENT_SEGMENT_STATUS && attempt < SEGMENT_RETRIES) {
                        Log.w(TAG, "range segment HTTP ${r.code} (attempt $attempt/$SEGMENT_RETRIES), retrying: ${url.take(100)}")
                        Thread.sleep(250L * attempt)
                        return@use
                    }
                    if (r.code !in 200..299) { ex.sendResponseHeaders(r.code, -1); ex.close(); return }
                    for (h in listOf("Content-Range", "Content-Type", "Accept-Ranges")) r.header(h)?.let { ex.responseHeaders.set(h, it) }
                    val length = r.body.contentLength()
                    headersSent = true
                    ex.sendResponseHeaders(r.code, if (length >= 0) length else 0)
                    ex.responseBody.use { out -> r.body.byteStream().copyTo(out, 64 * 1024) }
                    return
                }
            } catch (e: PrivateNetworkBlockedException) {
                if (!headersSent) { ex.sendResponseHeaders(403, -1); ex.close() }
                return
            } catch (t: Throwable) {
                val cancelled = t.message?.contains("cancel", ignoreCase = true) == true
                if (!headersSent && !cancelled && attempt < SEGMENT_RETRIES) {
                    Log.w(TAG, "range segment failed (attempt $attempt/$SEGMENT_RETRIES), retrying: $t")
                    runCatching { Thread.sleep(250L * attempt) }
                    continue
                }
                throw t
            } finally {
                activeCalls[id]?.remove(call)
            }
        }
    }

    /** Segment addresses that pretend to be something else (`seg-0.webp`, `chunk-1.js`): the video behind a fake file header */
    private val DISGUISED = Regex("""\.(png|jpe?g|webp|gif|bmp|ico|svg|avif|css|js|html?|txt|json|woff2?|ttf|xml)$""", RegexOption.IGNORE_CASE)

    /**
     * Where the video of a segment starts in its first [n] bytes of [b]. A fake file header in front (an image or a script, so that the CDN serves it as
     * one) is cut off: ExoPlayer finds the sync bytes by itself, ffmpeg reads the header, takes the segment for a picture and fails ("png: chunk too big").
     * The start is five MPEG-TS packets in a row or an MP4 box; 0 = it starts right (or nothing was found in the first 256 KB: passed on as it is);
     * null = [n] bytes are too few to tell and more are coming ([complete] = there are no more). Five packets must be there: a body shorter than that
     * (a 16-byte key of an extension's stream) is never cut, before it lost its first bytes when one of them was 0x47.
     */
    internal fun videoStart(b: ByteArray, n: Int, complete: Boolean): Int? =
        SegmentProbe().scan(b, n, complete)

    /** One per incoming segment. The prefix can grow into a new array between reads.
     * Leave undecidable positions for the next chunk so an earlier TS sync wins over a later MP4 box.
     */
    internal class SegmentProbe {
        private var next = 0

        fun scan(b: ByteArray, n: Int, complete: Boolean): Int? =
            scanIndexed(n, complete) { b[it] }

        fun scanChunks(chunks: Array<ByteArray>, chunkSize: Int, n: Int, complete: Boolean): Int? =
            scanIndexed(n, complete) { chunks[it / chunkSize][it % chunkSize] }

        private inline fun scanIndexed(n: Int, complete: Boolean, byteAt: (Int) -> Byte): Int? {
            if (n >= 3 && byteAt(0) == 'I'.code.toByte() && byteAt(1) == 'D'.code.toByte() && byteAt(2) == '3'.code.toByte()) return 0
            val last = minOf(256 * 1024, n - if (complete) 8 else (4 * 188 + 1))
            while (next <= last) {
                val at = next++
                if (byteAt(at) == 0x47.toByte() && at + 4 * 188 < n &&
                    (1..4).all { byteAt(at + it * 188) == 0x47.toByte() }
                ) return at
                if (isBox(at + 4, byteAt)) return at
            }
            return if (complete || next > 256 * 1024) 0 else null
        }

        private inline fun isBox(i: Int, byteAt: (Int) -> Byte): Boolean = when (byteAt(i).toInt()) {
            'f'.code -> matches(i, "ftyp", byteAt)
            's'.code -> matches(i, "styp", byteAt) || matches(i, "sidx", byteAt)
            'm'.code -> matches(i, "moof", byteAt)
            else -> false
        }

        private inline fun matches(i: Int, box: String, byteAt: (Int) -> Byte): Boolean =
            (1..3).all { byteAt(i + it) == box[it].code.toByte() }
    }

    /** The bytes of a whole segment without a fake header in front (see [videoStart]) */
    internal fun withoutDisguise(body: ByteArray): ByteArray {
        val start = videoStart(body, body.size, true) ?: 0
        return if (start > 0) body.copyOfRange(start, body.size) else body
    }

    /** Live playlists whose start segment was fetched ahead already (id|address) */
    private val liveFirstRead: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val sidePool = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
        maxThreads = PlaybackResourceBudget.current().hls.sideThreads,
        name = "HlsProxy-side",
        queueCapacity = 256,
    )

    private val hedgePool = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
        maxThreads = PlaybackResourceBudget.current().hls.hedgeThreads,
        name = "HlsProxy-hedge",
        queueCapacity = 256,
    )

    internal fun sidePoolActiveCount(): Int = sidePool.activeCount

    /** How long [rewrite] waits for subtitle rendition probes before cancelling unfinished probes */
    internal var subtitleProbeTimeoutMs = 6_000L

    /**
     * The single file of a subtitle playlist that lists exactly one (`#EXTINF:99999` over the whole film), or null. ffmpeg's HLS reader
     * never delivered the cues of such a playlist (CNCVerse's Netflix / Prime Video / Hotstar); as a plain subtitle file it works.
     */
    private fun singleSubtitleFile(
        url: String,
        headers: Map<String, String>,
        id: String,
        onCall: ((okhttp3.Call) -> Unit)? = null,
    ): String? = runCatching {
        if (Thread.currentThread().isInterrupted) return null
        if (!isAllowedUrl(url)) return null
        val (code, bytes, finalUrl) = getFull(url, headers, interceptorsById[id], id, onCall = onCall)
        if (code !in 200..299) return null
        val text = String(bytes, Charsets.UTF_8)
        if (!text.contains("#EXT-X-ENDLIST")) return null
        val segments = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        segments.singleOrNull()?.let {
            val resolved = resolve(finalUrl, it)
            if (!isAllowedUrl(resolved)) return null
            allowSegment(id, resolved)
            return resolved
        }
        // a playlist of several files stays in the master and the player asks for it next: it gets this copy. It was fetched again after this
        // check (one more wait: 0.8 s of a 1.4 s start with ten subtitle languages, 0.2 s per request on a test server)
        cache.putIfAbsent("$id|$url", CacheEntry(java.util.concurrent.CompletableFuture.completedFuture(Fetched(200, rewrite(text, finalUrl, id, headers).toByteArray(Charsets.UTF_8), true)), System.currentTimeMillis()))
        null
    }.getOrNull()
    private val keyCache = ConcurrentHashMap<String, String>()

    // wrapped streams (by id) with a media playlist that has no end: live
    private val liveIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    // non-2xx HTTP status actually answered by the remote server for a playlist of this stream (null when the proxy failed locally before a reply)
    private val upstreamStatusById = ConcurrentHashMap<String, Int>()

    /** Whether a [wrap] address plays a live playlist (known once a media playlist was read) */
    fun isLive(address: String): Boolean = address.substringAfter("h=", "").substringBefore("&").let { it.isNotEmpty() && it in liveIds }

    /** The HTTP status code the remote server itself answered for a failed playlist of [address], or null when no upstream HTTP error was received */
    fun upstreamStatus(address: String): Int? = idOf(address)?.let { upstreamStatusById[it] }

    // the length (s) of the newest live media playlist of a stream (by id): how far back a viewer can go. Only read, nothing served is changed.
    private val liveWindows = ConcurrentHashMap<String, Double>()
    private val uriAttribute = Regex("""URI="([^"]*)"""")
    private val extInf = Regex("""#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""")

    /**
     * Where a live playlist's newest picture is on the player's clock. ffmpeg's HLS reader counts from the first segment of the first playlist it read (0), so the
     * end of the stream is the length of everything listed since, added to as the playlist slides on; this is read from the playlists only. It is needed because
     * the player's own idea of the end (its duration) is only as far as it has read: a channel that was opened far behind its live edge (a source switch that
     * carried a position over did that) said the end was a minute away, and the window with it.
     */
    private class Timeline(val url: String, val createdAt: Long, var lastSeq: Long, var endSeconds: Double, var readAt: Long, var targetSeconds: Double) {
        /** (the end listed at a read) minus (the time of that read), s, of the last reads: see [liveEndSeconds] */
        val offsets = java.util.ArrayDeque<Double>()

        @Synchronized
        fun note(now: Long) {
            offsets.addLast(endSeconds - now / 1e9)
            while (offsets.size > 12) offsets.removeFirst()
        }

        @Synchronized
        fun bestOffset(): Double = offsets.maxOrNull() ?: (endSeconds - readAt / 1e9)
    }
    private val timelines = ConcurrentHashMap<String, Timeline>()
    private val mediaSequence = Regex("""#EXT-X-MEDIA-SEQUENCE:\s*(\d+)""")
    private val targetDuration = Regex("""#EXT-X-TARGETDURATION:\s*(\d+(?:\.\d+)?)""")

    private fun track(id: String, playlistUrl: String, text: String) {
        runCatching {
            val seq = mediaSequence.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val durations = extInf.findAll(text).map { it.groupValues[1].toDoubleOrNull() ?: 0.0 }.toList()
            if (durations.isEmpty()) return
            val target = targetDuration.find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: durations.max()
            val key = id + "|" + playlistUrl.substringBefore('?')
            val last = seq + durations.size - 1
            val now = System.nanoTime()
            val t = timelines[key]
            if (t == null) { timelines[key] = Timeline(playlistUrl, now, last, durations.sum(), now, target).also { it.note(now) }; keepFresh(id); return }
            t.readAt = now
            keepFresh(id) // it stops when the player stops reading (below); a read after that starts it again
            if (last > t.lastSeq) {
                // the segments that are new since the last read; if the playlist slid past some between two reads they are counted at the average length
                val firstNew = maxOf(t.lastSeq + 1, seq)
                val missed = (firstNew - (t.lastSeq + 1)).coerceAtLeast(0)
                t.endSeconds += missed * durations.average() + durations.drop((firstNew - seq).toInt().coerceAtLeast(0)).sum()
                t.lastSeq = last
            }
            t.note(now)
        }
    }

    /**
     * The timeline that is followed for a stream: of the playlists (the qualities, the audio) that ffmpeg opened one after the other, the last one, whose zero is the
     * latest, so its end is the smallest (a segment or two short at the worst, never long).
     */
    private fun primary(id: String): Timeline? = timelines.entries.filter { it.key.startsWith("$id|") }.maxByOrNull { it.value.createdAt }?.value

    /**
     * The newest picture of the live playlist of a [wrap] address on the player's clock, now (s), null while unknown. The playlist's end moves a segment (2 to 10 s) at a
     * time, the channel runs on all the time: a read shows the end as it was published, up to a segment ago. The channel's clock is taken to keep step with the PC's, and
     * its offset is the best (largest) of the last dozen reads (a read just after a segment came out shows it exactly); the edge is that offset plus the time now, so it
     * moves steadily and does not jump back by a segment at every read.
     */
    fun liveEndSeconds(address: String): Double? {
        val id = address.substringAfter("h=", "").substringBefore("&").takeIf { it.isNotEmpty() } ?: return null
        val t = primary(id) ?: return null
        return t.bestOffset() + System.nanoTime() / 1e9
    }

    /** The target segment length (s) the live playlist of a [wrap] address declares, null while unknown */
    fun targetSeconds(address: String): Double? = address.substringAfter("h=", "").substringBefore("&").takeIf { it.isNotEmpty() }?.let { primary(it)?.targetSeconds }

    // ffmpeg reads a live playlist again only when it has played everything the last copy listed, so a viewer who is behind live (a seek back, a pause) would see
    // the end stand still while the channel goes on: the followed playlist is read from here, once per target duration, whenever ffmpeg has not read it itself
    private val keepers = ConcurrentHashMap<String, Boolean>()

    // when the player last asked for a playlist of a stream ([keepFresh] ends after 3 minutes without)
    private val playerReadAt = ConcurrentHashMap<String, Long>()

    private fun keepFresh(id: String) {
        if (keepers.putIfAbsent(id, true) != null) return
        Thread({
            try {
                // until the player has let go of the stream ([cancel])
                while (headersById.containsKey(id)) {
                    Thread.sleep(1000)
                    // nobody reads the playlist any more (a channel handed to VLC or Energy that was closed: nothing calls [cancel] for those), so stop polling it
                    val seen = playerReadAt[id]
                    if (seen != null && System.currentTimeMillis() - seen > 180_000L) break
                    val t = primary(id) ?: continue
                    val everyMs = (t.targetSeconds.coerceIn(2.0, 10.0) * 1000).toLong()
                    if ((System.nanoTime() - t.readAt) / 1_000_000L < everyMs) continue
                    val (code, bytes) = getFull(t.url, headersById[id] ?: break, interceptorsById[id], id).let { it.first to it.second }
                    if (code !in 200..299) continue
                    val text = String(bytes, Charsets.UTF_8)
                    if (!text.contains("#EXTINF") || text.contains("#EXT-X-ENDLIST")) continue
                    liveWindows[id] = extInf.findAll(text).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                    track(id, t.url, text)
                }
            } catch (_: Throwable) {
            } finally {
                keepers.remove(id)
                playerReadAt.remove(id)
            }
        }, "HlsProxy-live").apply { isDaemon = true }.start()
    }

    /** How many seconds the live playlist of a [wrap] address lists (what the channel keeps: 20 s on some channels, 10 minutes on others), null while unknown */
    fun windowSeconds(address: String): Double? = address.substringAfter("h=", "").substringBefore("&").takeIf { it.isNotEmpty() }?.let { liveWindows[it] }

    @Volatile
    private var serverPool: java.util.concurrent.ThreadPoolExecutor? = null

    /** Applies [policy] thread-pool limits and evicts excess prefetched first segments. */
    internal fun syncResourceBudget(policy: PlaybackResourceBudget.Policy = PlaybackResourceBudget.current()) {
        val hls = policy.hls
        com.lagradost.desktop.runtime.BoundedExecutors.resize(sidePool, hls.sideThreads)
        com.lagradost.desktop.runtime.BoundedExecutors.resize(hedgePool, hls.hedgeThreads)
        com.lagradost.desktop.runtime.BoundedExecutors.resize(pool, hls.fetchThreads)
        serverPool?.let { com.lagradost.desktop.runtime.BoundedExecutors.resize(it, hls.serverThreads) }
        evictFirstSegments()
    }

    internal fun poolMaxSizes(): Map<String, Int> = buildMap {
        serverPool?.let { put("HlsProxy", it.maximumPoolSize) }
        put("HlsProxy-hedge", hedgePool.maximumPoolSize)
        put("HlsProxy-fetch", pool.maximumPoolSize)
        put("HlsProxy-side", sidePool.maximumPoolSize)
    }

    /** Starts the local server ahead of the first video (the warm-up after the start): the first video started it on the UI thread */
    fun warmUp() {
        server
        syncResourceBudget()
    }

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32).apply {
            val exec = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
                maxThreads = PlaybackResourceBudget.current().hls.serverThreads,
                name = "HlsProxy",
                queueCapacity = 128,
            )
            serverPool = exec
            executor = exec
            createContext("/pl") { ex -> runCatching { playlist(ex) }.onFailure { fail(ex, it) } }
            createContext("/gen") { ex -> runCatching { generated(ex) }.onFailure { fail(ex, it) } }
            createContext("/seg") { ex -> runCatching { firstSegment(ex) }.onFailure { fail(ex, it) } }
            start()
            com.lagradost.desktop.net.NetProxy.allowLocalPort(address.port)
        }
    }

    /**
     * Address to give mpv instead of [url]. [startBehindSeconds] > 0 makes a live channel open that far behind its live edge (or at its oldest picture when it keeps
     * less): ffmpeg starts three segments before the end of the first copy of each live playlist it reads, so that copy is given without its last segments, once
     * per playlist; every later copy is the whole playlist and playback goes on from the next segment, no seek and nothing else changed.
     */
    fun wrap(
        url: String,
        headers: Map<String, String>,
        interceptor: okhttp3.Interceptor? = null,
        startBehindSeconds: Double = 0.0,
        audioLanguage: String? = null,
        proxyMedia: Boolean = false,
    ): String {
        require(isAllowedUrl(url)) { "Blocked private-network URL" }
        syncResourceBudget()
        val normalizedUrl = toUri(url).toString()
        val id = PrivateNetworkHttp.newSessionId()
        headersById[id] = headers
        // the audio language chosen before (see oneAudio); none for a live channel, which keeps its own
        if (audioLanguage != null) audioWantedById[id] = audioLanguage
        if (interceptor != null) interceptorsById[id] = interceptor
        if (proxyMedia) proxyMediaIds.add(id)
        if (startBehindSeconds > 0.0) startCuts[id] = StartCut(startBehindSeconds)
        return playlistAddress(normalizedUrl, id)
    }

    private class StartCut(val seconds: Double) {
        @Volatile
        var cutSeq = Long.MIN_VALUE
        val done = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    }
    private val startCuts = ConcurrentHashMap<String, StartCut>()

    /** The first copy of a live playlist of a stream that asked to start behind live, without the segments that are newer than the wanted start (else the playlist as it is) */
    private fun startBehindCut(id: String, url: String, text: String): String {
        val cut = startCuts[id] ?: return text
        // the first copy of each playlist only (the qualities and the audio are opened one after the other: they are cut at the same segment)
        if (!cut.done.add(url.substringBefore('?'))) return text
        return runCatching {
            val seq0 = mediaSequence.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val lines = text.split('\n')
            val extinfLines = lines.indices.filter { lines[it].startsWith("#EXTINF") }
            val n = extinfLines.size
            // a channel that lists three segments or fewer is opened as it is (its player starts at the oldest one)
            if (n < 4) return@runCatching text
            val last = seq0 + n - 1
            if (cut.cutSeq == Long.MIN_VALUE || cut.cutSeq !in seq0..last) {
                val segment = extInf.findAll(text).map { it.groupValues[1].toDoubleOrNull() ?: 0.0 }.average().coerceAtLeast(0.5)
                // ffmpeg starts three segments before the end of what it is given: those are part of the wanted distance; never fewer than three segments are left
                val dropped = ((cut.seconds - 3 * segment) / segment).toInt().coerceIn(0, n - 3)
                cut.cutSeq = last - dropped
            }
            val keep = (cut.cutSeq - seq0 + 1).toInt()
            if (keep >= n) return@runCatching text
            Log.i(TAG, "live start: ${n - keep} newest segments of ${n} left out of the first copy of the playlist (${url.substringBefore('?').takeLast(40)}), playback starts about ${cut.seconds.toInt()} s behind live (or at the oldest picture when the channel keeps less)")
            lines.subList(0, extinfLines[keep]).joinToString("\n") + "\n"
        }.getOrDefault(text)
    }

    // playlists made by the app (OnDemandDash: DASH segment templates as HLS), by id; the newest few are kept
    private val generatedById = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            if (size <= 16) return false
            eldest?.key?.let { key ->
                headersById.remove(key)
                interceptorsById.remove(key)
                cookiesById.remove(key)
                allowedSegmentsById.remove(key)
                streamSubtitlesById.remove(key)
            }
            return true
        }
    })

    /** Serves [playlist] (an HLS playlist with absolute addresses) at a loopback address for mpv */
    fun serve(
        playlist: String,
        headers: Map<String, String> = emptyMap(),
        interceptor: okhttp3.Interceptor? = null,
        cookies: ProxyCookieStore? = null,
        streamSubtitles: List<StreamSubtitle> = emptyList(),
    ): String {
        syncResourceBudget()
        val id = PrivateNetworkHttp.newSessionId()
        val served = try {
            rewriteGenerated(playlist, id)
        } catch (t: Throwable) {
            allowedSegmentsById.remove(id)
            throw t
        }
        val validatedSubs = if (streamSubtitles.isNotEmpty()) {
            streamSubtitles.mapNotNull { sub ->
                if (!isAllowedUrl(sub.url)) return@mapNotNull null
                val validated = runCatching { PrivateNetworkHttp.requireAllowedHttpUrl(sub.url).toString() }.getOrNull() ?: return@mapNotNull null
                allowSegment(id, validated)
                sub.copy(url = validated)
            }
        } else emptyList()
        headersById[id] = headers
        if (interceptor != null) interceptorsById[id] = interceptor
        if (cookies != null && cookies.isNotEmpty()) cookiesById[id] = cookies.copy()
        if (validatedSubs.isNotEmpty()) streamSubtitlesById[id] = validatedSubs
        generatedById[id] = served
        return "http://127.0.0.1:${server.address.port}/gen/$id.m3u8"
    }

    private fun rewriteGenerated(playlist: String, id: String): String {
        val viaProxy = { absolute: String ->
            val validated = PrivateNetworkHttp.requireAllowedHttpUrl(absolute).toString()
            allowSegment(id, validated)
            "http://127.0.0.1:${server.address.port}/seg?h=$id&u=${URLEncoder.encode(validated, "UTF-8")}"
        }
        val out = StringBuilder(playlist.length + 256)
        for (raw in playlist.lineSequence()) {
            val line = raw.trimEnd('\r')
            when {
                line.isBlank() -> out.append(line)
                line.startsWith("#") -> {
                    out.append(
                        if (line.contains("URI=\"")) {
                            uriAttribute.replace(line) { m ->
                                val rawUri = m.groupValues[1]
                                if (rawUri.startsWith("data:", true)) m.value else "URI=\"" + viaProxy(rawUri) + "\""
                            }
                        } else {
                            line
                        },
                    )
                }
                else -> out.append(viaProxy(line.trim()))
            }
            out.append('\n')
        }
        return out.toString()
    }

    private fun generated(ex: HttpExchange) {
        val id = ex.requestURI.path.substringAfterLast('/').removeSuffix(".m3u8")
        if (!PrivateNetworkHttp.validateLoopbackRequest(ex, PrivateNetworkHttp.sessionOrigin(headersById[id]), PrivateNetworkHttp.sessionAllowsCrossSiteSecFetch(headersById[id]))) return
        val body = generatedById[id]?.toByteArray()
        if (body == null) { ex.sendResponseHeaders(404, -1); ex.close(); return }
        ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun playlistAddress(url: String, id: String): String {
        allowPlaylist(id, url)
        return "http://127.0.0.1:${server.address.port}/pl?h=$id&u=${URLEncoder.encode(url, "UTF-8")}"
    }

    private fun fail(ex: HttpExchange, t: Throwable) {
        val what = if (ex.requestURI.path.startsWith("/seg")) "segment" else "playlist"
        val blocked = t is PrivateNetworkBlockedException || t.cause is PrivateNetworkBlockedException
        if (blocked) {
            Log.w(TAG, "$what request blocked: ${t.message ?: t.cause?.message}")
            runCatching { ex.sendResponseHeaders(403, -1) }
            ex.close()
            return
        }
        // the player closed the connection (a seek, a quality switch, the player closed): normal, not a failure (65 of the 72 warnings of a real log)
        val playerLeft = t is java.io.IOException && listOf("aborted by the software", "Socket closed", "insufficient bytes written", "Broken pipe")
            .any { t.message?.contains(it, ignoreCase = true) == true }
        if (playerLeft) Log.d(TAG, "$what request ended by the player: ${t.message}") else Log.w(TAG, "$what request failed: ${t.message ?: t.javaClass.simpleName}")
        runCatching { ex.sendResponseHeaders(502, -1) }
        ex.close()
    }

    private fun query(ex: HttpExchange, name: String): String? =
        ex.requestURI.rawQuery?.split('&')?.firstNotNullOfOrNull {
            val i = it.indexOf('=')
            if (i > 0 && it.substring(0, i) == name) URLDecoder.decode(it.substring(i + 1), "UTF-8") else null
        }

    /**
     * GET with the app's own HTTP client (the one the extensions and, on Android, ExoPlayer use: DNS setting incl. DNS over HTTPS,
     * TLS provider, redirects), the headers of the link and Android's default user agent. Status and body.
     */
    private fun get(url: String, headers: Map<String, String>): Pair<Int, ByteArray> = getFull(url, headers).let { it.first to it.second }

    /** [get] and the address the answer came from after the redirects: relative addresses in a playlist are meant against that one */
    private fun requestFor(url: String, headers: Map<String, String>, id: String? = null): Request {
        val targetUrl = url.toHttpUrlOrNull() ?: toUri(url).toString().toHttpUrl()
        val builder = Request.Builder().url(targetUrl)
        var userAgent = false
        var ownCookie: String? = null
        for ((k, v) in headers) {
            // the client sets these itself
            if (k.equals("Host", true) || k.equals("Content-Length", true) || k.equals("Connection", true) || k.equals("Accept-Encoding", true) || k.equals("Range", true)) continue
            if (k.equals("Cookie", true)) {
                ownCookie = v
                continue
            }
            if (k.equals("User-Agent", true)) userAgent = true
            com.lagradost.desktop.net.RawHeaders.set(builder, k, v)
        }
        val mergedCookie = id?.let { cookiesById[it]?.cookieFor(targetUrl, ownCookie) } ?: ownCookie?.takeIf { it.isNotBlank() }
        if (mergedCookie != null) com.lagradost.desktop.net.RawHeaders.set(builder, "Cookie", mergedCookie)
        if (!userAgent) builder.header("User-Agent", com.lagradost.cloudstream3.USER_AGENT)
        return builder.build()
    }

    /** Its own connections, HTTP/1.1: a second try of a playlist must not wait behind the same stalled HTTP/2 connection as the first one. Rebuilt if [app.baseClient] changes (e.g. a new DNS setting). */
    @Volatile private var freshSource: okhttp3.OkHttpClient? = null
    @Volatile private var freshDerived: okhttp3.OkHttpClient? = null

    private fun freshBaseClient(): okhttp3.OkHttpClient {
        val current = com.lagradost.cloudstream3.app.baseClient
        freshDerived?.takeIf { freshSource === current }?.let { return it }
        return synchronized(this) {
            freshDerived?.takeIf { freshSource === current } ?: current.newBuilder()
                .connectionPool(okhttp3.ConnectionPool())
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .build()
                .also { freshSource = current; freshDerived = it }
        }
    }

    /** How long a playlist may take before it is asked for a second time ([getHedged]) */
    internal var hedgeAfterMs = 2_500L

    /**
     * [getFull], asked a second time on a new connection when the first answer has not come in [hedgeAfterMs]; the first good answer wins. One stalled
     * request held a whole start: the player reads every audio language's playlist before it plays, and of a Netflix mirror's five, two hung until the
     * read timeout ("SocketTimeoutException: timeout", an HTTP/2 stream) while the others came in 15-900 ms from the same server: 14 s of nothing, twice.
     */
    private fun getHedged(url: String, headers: Map<String, String>, interceptor: okhttp3.Interceptor?, id: String): Triple<Int, ByteArray, String> {
        val firstCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>()
        val secondCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>()
        val first = java.util.concurrent.CompletableFuture.supplyAsync({ getFull(url, headers, interceptor, id, onCall = { firstCall.set(it) }) }, hedgePool)
        try {
            return first.get(hedgeAfterMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
        Log.i(TAG, "playlist slow (${hedgeAfterMs} ms): asking again on a new connection: ${url.take(100)}")
        val second = try {
            java.util.concurrent.CompletableFuture.supplyAsync({ getFull(url, headers, interceptor, id, fresh = true, onCall = { secondCall.set(it) }) }, hedgePool)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "hedge pool saturated, continuing to wait on first playlist request: ${url.take(100)}")
            try {
                return first.get(60, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
        }
        val winner = java.util.concurrent.CompletableFuture<Triple<Int, ByteArray, String>>()
        val ended = java.util.concurrent.atomic.AtomicInteger(0)
        fun onDone(r: Triple<Int, ByteArray, String>?, t: Throwable?, otherCall: java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>) {
            if (t == null && r != null && r.first in 200..299) {
                if (winner.complete(r)) runCatching { otherCall.get()?.cancel() }
            } else if (ended.incrementAndGet() == 2) {
                if (r != null) winner.complete(r) else winner.completeExceptionally(t)
            }
        }
        first.whenComplete { r, t -> onDone(r, t, secondCall) }
        second.whenComplete { r, t -> onDone(r, t, firstCall) }
        try {
            return winner.get(60, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun getFull(
        url: String,
        headers: Map<String, String>,
        interceptor: okhttp3.Interceptor? = null,
        id: String? = null,
        fresh: Boolean = false,
        onCall: ((okhttp3.Call) -> Unit)? = null,
    ): Triple<Int, ByteArray, String> {
        requireAllowedUrl(url)
        val base = if (fresh) freshBaseClient() else com.lagradost.cloudstream3.app.baseClient
        val client = guardedClient(base, interceptor, callTimeoutSec = if (interceptor != null) 60L else 20L)
        val call = client.newCall(requestFor(url, headers, id))
        onCall?.invoke(call)
        if (id != null) {
            activeCalls.computeIfAbsent(id) { java.util.concurrent.CopyOnWriteArrayList() }.add(call)
        }
        try {
            call.execute().use { r ->
                rememberCookies(id, r)
                return Triple(r.code, r.body.bytes(), r.request.url.toString())
            }
        } finally {
            if (id != null) {
                activeCalls[id]?.remove(call)
            }
        }
    }

    private val pool = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
        maxThreads = PlaybackResourceBudget.current().hls.fetchThreads,
        name = "HlsProxy-fetch",
        keepAliveSeconds = 30L,
        queueCapacity = 256,
    )

    /** [runner]: where the fetch runs; [pool] unless the caller is itself one of its threads and waits for the result (see the master probe in [rewrite]) */
    internal fun fetch(url: String, id: String, headers: Map<String, String>, forPlayer: Boolean, runner: java.util.concurrent.Executor = pool): java.util.concurrent.CompletableFuture<Fetched> {
        if (cache.size > 300) cache.clear()
        val key = "$id|$url"
        val now = System.currentTimeMillis()
        cache[key]?.let { e ->
            val done = e.result.getNow(null)
            val reusable = when {
                !e.result.isDone -> true // on its way
                done == null || done.status !in 200..299 -> false
                done.final -> true // a finished (VOD) playlist never changes
                else -> !e.consumed && now - e.at < 20_000 // fetched ahead of time and not asked for yet
            }
            if (reusable) {
                if (forPlayer) e.consumed = true
                return e.result
            }
        }
        val future = java.util.concurrent.CompletableFuture<Fetched>()
        val entry = CacheEntry(future, now).also { it.consumed = forPlayer }
        cache[key] = entry
        try {
            runner.execute {
                try {
                    val (code, bytes, finalUrl) = getHedged(url, headers, interceptorsById[id], id)
                    if (code !in 200..299) {
                        upstreamStatusById[id] = code
                        Log.w(TAG, "playlist $code: ${url.take(120)}")
                        cache.remove(key, entry)
                        future.complete(Fetched(code, ByteArray(0), false))
                    } else {
                        upstreamStatusById.remove(id)
                        requireAllowedUrl(finalUrl)
                        val text = String(bytes, Charsets.UTF_8)
                        if (finalUrl.substringBefore('?') != url.substringBefore('?')) Log.i(TAG, "playlist redirected: segments come from ${finalUrl.substringBefore('?').take(100)}")
                        val isLive = text.contains("#EXTINF") && !text.contains("#EXT-X-ENDLIST")
                        // what the player is given may start behind the live edge (see [wrap]); everything known about the window is taken from the whole playlist
                        val served = if (isLive) startBehindCut(id, url, text) else text
                        val body = rewrite(served, finalUrl, id, headers).toByteArray(Charsets.UTF_8)
                        if (isLive) {
                            liveIds.add(id)
                            liveWindows[id] = extInf.findAll(text).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                            track(id, url, text)
                        }
                        future.complete(Fetched(200, body, text.contains("#EXT-X-ENDLIST")))
                    }
                } catch (t: Throwable) {
                    cache.remove(key, entry)
                    future.completeExceptionally(t)
                }
            }
        } catch (t: Throwable) {
            cache.remove(key, entry)
            future.completeExceptionally(t)
        }
        return future
    }

    private fun playlist(ex: HttpExchange) {
        val id = query(ex, "h").orEmpty()
        val headers = if (id.isNotEmpty()) headersById[id] else null
        if (!PrivateNetworkHttp.validateLoopbackRequest(ex, PrivateNetworkHttp.sessionOrigin(headers), PrivateNetworkHttp.sessionAllowsCrossSiteSecFetch(headers))) return
        val url = query(ex, "u")
        if (headers == null || url.isNullOrEmpty() || allowedPlaylistsById[id]?.contains(url) != true || !isAllowedUrl(url)) {
            ex.sendResponseHeaders(403, -1)
            ex.close()
            return
        }
        val started = System.currentTimeMillis()
        playerReadAt[id] = started
        val result = fetch(url, id, headers, forPlayer = true).get(30, java.util.concurrent.TimeUnit.SECONDS)
        if (result.status !in 200..299) {
            ex.sendResponseHeaders(result.status, -1)
            ex.close()
            return
        }
        Log.i(TAG, "playlist ${System.currentTimeMillis() - started} ms: ${url.take(100)}")
        val body = result.body
        ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    /** Escapes any `%` that is not followed by two hexadecimal digits so URI/HttpUrl parsing accepts bare percent signs. */
    private fun escapeBarePercents(url: String): String {
        var i = url.indexOf('%')
        if (i < 0) return url
        val sb = StringBuilder(url.length + 8)
        var last = 0
        while (i >= 0) {
            val validEscape = i + 2 < url.length && isHexDigit(url[i + 1]) && isHexDigit(url[i + 2])
            if (!validEscape) {
                sb.append(url, last, i).append("%25")
                last = i + 1
            }
            i = url.indexOf('%', i + 1)
        }
        if (last == 0) return url
        sb.append(url, last, url.length)
        return sb.toString()
    }

    /** Addresses in playlists may hold characters a URI does not allow (`en-us.[CC].m3u8`, spaces, bare `%`): those are percent-encoded */
    private fun toUri(url: String): URI {
        val percentEscaped = escapeBarePercents(url.trim())
        return runCatching { URI.create(percentEscaped) }.getOrElse {
            val sb = StringBuilder(percentEscaped.length + 16)
            for (ch in percentEscaped) {
                if (ch.code <= 32 || ch.code > 126 || ch in "[]{}|\\^`\"<>") {
                    for (b in ch.toString().toByteArray(Charsets.UTF_8)) sb.append('%').append("%02X".format(b))
                } else sb.append(ch)
            }
            URI.create(sb.toString())
        }
    }

    private fun playlistBase(base: String): HttpUrl? = base.trim().let { raw ->
        raw.toHttpUrlOrNull()
            ?: escapeBarePercents(raw).toHttpUrlOrNull()
            ?: runCatching { toUri(raw).toString().toHttpUrlOrNull() }.getOrNull()
    }

    internal fun resolve(base: String, ref: String): String = resolve(base, ref, playlistBase(base))

    private fun resolve(base: String, ref: String, baseUrl: HttpUrl?): String {
        val cleanRef = escapeBarePercents(ref.trim())
        if (baseUrl != null) {
            baseUrl.resolve(cleanRef)?.toString()?.let { return it }
            runCatching { baseUrl.resolve(toUri(cleanRef).toString())?.toString() }.getOrNull()?.let { return it }
        }
        return runCatching { toUri(base).resolve(toUri(cleanRef)).toString() }.getOrDefault(cleanRef)
    }

    /** `https://wrapper/api/parse?url=<real playlist>&...` -> the real playlist address */
    private fun embeddedAddress(playlistUrl: String): String? =
        runCatching {
            URI.create(playlistUrl).rawQuery?.split('&')?.firstNotNullOfOrNull {
                val i = it.indexOf('=')
                if (i > 0 && it.substring(0, i) == "url") URLDecoder.decode(it.substring(i + 1), "UTF-8").takeIf { v -> v.startsWith("http") } else null
            }
        }.getOrNull()

    private fun rewrite(text: String, playlistUrl: String, id: String, headers: Map<String, String>): String {
        val base = playlistBase(playlistUrl)
        fun checkedAddress(ref: String) = requireAllowedUrl(resolve(playlistUrl, ref, base))
        val master = text.contains("#EXT-X-STREAM-INF")
        // subtitle renditions that are one whole file: left out of the master, the player adds them as subtitle files (streamSubtitles)
        val wholeFile = HashMap<String, StreamSubtitle>()
        if (master) {
            val attr = { line: String, name: String -> Regex("""$name="([^"]*)"""").find(line)?.groupValues?.get(1) }
            val subtitleLines = text.lineSequence().map { it.trim() }.filter { it.startsWith("#EXT-X-MEDIA") && it.contains("TYPE=SUBTITLES") }.toList()
            // (the copies of the playlists that stay in the master are kept for the player, see singleSubtitleFile)
            val checks = subtitleLines
                .mapNotNull { line ->
                    attr(line, "URI")?.let { uri ->
                        val resolved = checkedAddress(uri)
                        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
                        val activeCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
                        val future = try {
                            sidePool.submit(java.util.concurrent.Callable {
                                if (cancelled.get()) return@Callable null
                                singleSubtitleFile(resolved, headers, id) { call ->
                                    activeCall.set(call)
                                    if (cancelled.get()) call.cancel()
                                }
                            })
                        } catch (_: java.util.concurrent.RejectedExecutionException) {
                            Log.w(TAG, "side pool saturated, skipping subtitle probe: ${resolved.take(100)}")
                            return@let null
                        }
                        Triple(line, future, Runnable {
                            cancelled.set(true)
                            activeCall.get()?.cancel()
                            future.cancel(true)
                        })
                    }
                }
            val deadline = System.currentTimeMillis() + subtitleProbeTimeoutMs
            try {
                for ((line, check, cancel) in checks) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L && !check.isDone) {
                        cancel.run()
                        continue
                    }
                    val file = try {
                        check.get(remaining.coerceAtLeast(1L), java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: java.util.concurrent.TimeoutException) {
                        cancel.run()
                        null
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    // the language as a plain code (Prime Video writes "en-us.[CC]"): the automatic choice compares codes
                    val language = attr(line, "LANGUAGE")?.let { Regex("""^[A-Za-z]{2,3}""").find(it.trim())?.value?.lowercase() }
                    wholeFile[line] = StreamSubtitle(file, attr(line, "NAME") ?: attr(line, "LANGUAGE") ?: "Subtitles", language)
                }
            } finally {
                for ((_, check, cancel) in checks) {
                    if (!check.isDone) cancel.run()
                }
            }
            if (wholeFile.isNotEmpty()) {
                streamSubtitlesById[id] = wholeFile.values.toList()
                Log.i(TAG, "${wholeFile.size} subtitle playlist(s) of one whole file: added as subtitle files")
            }
        }
        if (master) {
            variantsById[id] = text.lineSequence().filter { it.startsWith("#EXT-X-STREAM-INF") }.map { line ->
                val res = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line)
                Variant(res?.groupValues?.get(1)?.toIntOrNull(), res?.groupValues?.get(2)?.toIntOrNull(), Regex("""[^-]BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L)
            }.toList()
        }
        // audio languages the player is not given (see oneAudio)
        val audioOut = if (master) oneAudio(text, playlistUrl, id) else emptyMap()
        // the variants name the subtitle group; with all of its renditions left out the reference goes too
        val allSubtitlesOut = wholeFile.isNotEmpty() && text.lineSequence().count { it.startsWith("#EXT-X-MEDIA") && it.contains("TYPE=SUBTITLES") } == wholeFile.size
        val embedded = embeddedAddress(playlistUrl)
        val out = StringBuilder(text.length + 256)
        var nextIsVariant = false
        // a recorded media playlist: its first segment is fetched now (see firstSegments); byte ranges are left alone
        // (not a subtitle playlist: the player reads those only when that language is turned on, and a service with dozens of languages
        // fetched dozens of files next to the first picture)
        val subtitleSegments = text.lineSequence().firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()?.substringBefore('?')
            ?.let { Regex("""\.(vtt|webvtt|srt|ttml|dfxp)$""", RegexOption.IGNORE_CASE).containsMatchIn(it) } == true
        var prefetchFirst = System.getProperty("cloudstream.noprefetch") == null && !master && !subtitleSegments && text.contains("#EXT-X-ENDLIST") && text.contains("#EXTINF") && !text.contains("#EXT-X-BYTERANGE") &&
            // a film listed as one long segment is not held in memory (the prefetched segment is kept whole: 1.5 GB ran out of memory)
            (extInf.find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) <= 60.0
        // a LIVE media playlist, the first time it is read: the segment the player starts on (ffmpeg starts 3 from the end) is fetched now. All the
        // qualities are read at the same moment (see the end of this function), so their first segments come in parallel; the player opened them one
        // after the other, ~4.6 s of a 8.3 s start of a live channel with 5 qualities (Android plays one quality and starts in ~2 s). Once per playlist:
        // later reloads of the playlist are segments the player already has.
        val liveStart = if (System.getProperty("cloudstream.noprefetch") == null && !master && !text.contains("#EXT-X-ENDLIST") && text.contains("#EXTINF") &&
            !text.contains("#EXT-X-BYTERANGE") && liveFirstRead.add("$id|${playlistUrl.substringBefore('?')}")) {
            (text.lineSequence().count { it.isNotBlank() && !it.startsWith("#") } - 3).coerceAtLeast(0)
        } else -1
        var segmentIndex = 0
        // segments dressed up as pictures or scripts: all of them come through here, without the fake header (see withoutDisguise)
        val disguised = !master && !text.contains("#EXT-X-BYTERANGE") && text.lineSequence().firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            ?.let { DISGUISED.containsMatchIn(it.trim().substringBefore('?').substringBefore('#')) } == true
        if (disguised) Log.i(TAG, "segments are disguised as other files: served through the proxy")
        // with the extension's interceptor every address goes through it (it decodes segments, answers key requests)
        val intercepted = interceptorsById.containsKey(id)
        val hasSessionCookies = cookiesById[id]?.isNotEmpty() == true
        val proxyMedia = id in proxyMediaIds
        // Every caller passes the normalized result of checkedAddress.
        val viaProxy = { validated: String ->
            allowSegment(id, validated)
            "http://127.0.0.1:${server.address.port}/seg?h=$id&u=${URLEncoder.encode(validated, "UTF-8")}"
        }
        // what the player will ask for next, in the order it is needed: video variants, audio, subtitles
        val variants = ArrayList<String>()
        val audio = ArrayList<String>()
        val subtitles = ArrayList<String>()
        for (raw in text.lineSequence()) {
            var line = raw.trimEnd('\r')
            if (wholeFile.isNotEmpty() && line in wholeFile) continue
            if (audioOut.isNotEmpty() && audioOut.containsKey(line.trim())) line = audioOut[line.trim()] ?: continue
            when {
                line.isBlank() -> out.append(line)
                line.startsWith("#") -> {
                    if (line.startsWith("#EXT-X-STREAM-INF")) nextIsVariant = true
                    out.append(
                        when {
                            line.startsWith("#EXT-X-STREAM-INF") && allSubtitlesOut -> line.replace(Regex(""",SUBTITLES="[^"]*""""), "")
                            "URI=\"" !in line -> line
                            (line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-SESSION-KEY")) && (intercepted || hasSessionCookies || proxyMedia) ->
                                uriAttribute.replace(line) { m -> if (m.groupValues[1].isBlank() || m.groupValues[1].startsWith("data:", true)) m.value else "URI=\"" + viaProxy(checkedAddress(m.groupValues[1])) + "\"" }
                            line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-SESSION-KEY") ->
                                uriAttribute.replace(line) { m -> "URI=\"" + keyAddress(m.groupValues[1], playlistUrl, embedded, headers) + "\"" }
                            line.startsWith("#EXT-X-MAP") ->
                                uriAttribute.replace(line) { m ->
                                    val rawUri = m.groupValues[1]
                                    if (rawUri.isBlank() || rawUri.startsWith("data:", true)) {
                                        m.value
                                    } else {
                                        val resolved = checkedAddress(rawUri)
                                        val initDisguised = DISGUISED.containsMatchIn(resolved.substringBefore('?').substringBefore('#'))
                                        val target = if (intercepted || hasSessionCookies || proxyMedia || disguised || initDisguised) viaProxy(resolved) else resolved
                                        "URI=\"$target\""
                                    }
                                }
                            // renditions (audio, subtitles) are playlists of their own: through here, keys get repaired there
                            line.startsWith("#EXT-X-MEDIA") && master ->
                                uriAttribute.replace(line) { m ->
                                    val absolute = checkedAddress(m.groupValues[1])
                                    (if (line.contains("TYPE=SUBTITLES") || line.contains("TYPE=CLOSED-CAPTIONS")) subtitles else audio).add(absolute)
                                    "URI=\"" + playlistAddress(absolute, id) + "\""
                                }
                            // every other address in a tag (parts, hints, reports) must not resolve against this server
                            else -> uriAttribute.replace(line) { m ->
                                val rawUri = m.groupValues[1]
                                if (rawUri.isBlank() || rawUri.startsWith("data:", true)) m.value
                                else "URI=\"" + checkedAddress(rawUri) + "\""
                            }
                        },
                    )
                }
                else -> {
                    val absolute = checkedAddress(line.trim())
                    val isLiveStart = !master && segmentIndex++ == liveStart
                    // variants are playlists (through here); media segments stay on their server unless disguised, intercepted, carrying session cookies, or explicitly proxied
                    if (master && nextIsVariant) variants.add(absolute)
                    out.append(
                        when {
                            master && nextIsVariant -> playlistAddress(absolute, id)
                            prefetchFirst -> { prefetchFirst = false; prefetchSegment(absolute, id, headers) }
                            isLiveStart -> prefetchSegment(absolute, id, headers)
                            disguised || intercepted || hasSessionCookies || proxyMedia -> viaProxy(absolute)
                            else -> absolute
                        },
                    )
                    nextIsVariant = false
                }
            }
            out.append('\n')
        }
        // a live master: one quality for the player (see trimmedById). Whether it is live is read from the quality it would play.
        if (master && variants.size > 1 && System.getProperty("cloudstream.livetrim") != "off") {
            val list = variantsById[id].orEmpty()
            // the same channel opened again has a new token (the choice must carry over), but the query also names the video in a wrapper address
            // (…/parse?url=<video>): cut at the "?", every video of such a wrapper got the quality once picked for another for the rest of the session.
            // Only signing and expiry values are left out (the same rule that compares subtitle addresses).
            val key = SubtitleAddress.canonical(playlistUrl)
            val pick = chosenByMaster[key]?.takeIf { it in variants.indices } ?: bestFor(list)?.takeIf { it in variants.indices }
            if (pick != null) {
                // not on [pool]: this rewrite runs on one of its eight threads and waits for the probe; with eight masters opening at once (channels
                // zapped through) every thread waited for a probe queued behind them, and each master lost its 4 s and its trim
                val probing = fetch(variants[pick], id, headers, forPlayer = false, runner = sidePool)
                // the audio and subtitle playlists are needed either way: they load while the quality is looked at (they came after it, the player
                // then waited for the audio playlist: 0.8 s of a 6 s start of RUV)
                for (url in audio + subtitles) fetch(url, id, headers, forPlayer = false)
                val probe = runCatching { probing.get(4, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
                // a recorded film too (-Dcloudstream.vodtrim=off: all qualities): ffmpeg opens the first segments of EVERY quality before it plays (four
                // qualities: 6 s to the first picture) and keeps those connections, so a server that allows few connections at a time held the next segment
                if (probe != null && probe.status in 200..299 && (!probe.final || System.getProperty("cloudstream.vodtrim") != "off")) {
                    masterById[id] = key
                    trimmedById[id] = pick
                    Log.i(TAG, "${if (probe.final) "master" else "live master"}: the player gets one quality, ${list.getOrNull(pick)?.height ?: "?"}p (${pick + 1} of ${variants.size})")
                    return keepOneVariant(out.toString(), pick)
                }
            }
        }
        // The player opens every variant and rendition one after the other (a master of a big service lists dozens of
        // subtitle playlists, which took ~10 s). They all load now, at the same time.
        for (url in variants + audio + subtitles) fetch(url, id, headers, forPlayer = false)
        return out.toString()
    }

    /** [master] with only its [index]-th quality (its #EXT-X-STREAM-INF line and the address after it); renditions stay */
    private fun keepOneVariant(master: String, index: Int): String {
        val out = StringBuilder(master.length)
        var n = -1
        var skipNext = false
        for (line in master.lineSequence()) {
            when {
                line.startsWith("#EXT-X-STREAM-INF") -> { n++; skipNext = n != index; if (!skipNext) out.append(line).append('\n') }
                skipNext && line.isNotBlank() && !line.startsWith("#") -> skipNext = false
                skipNext -> {}
                else -> out.append(line).append('\n')
            }
        }
        return out.toString()
    }

    /** The address of a key: where the playlist says, or next to the real playlist behind a wrapper service */
    private fun keyAddress(ref: String, playlistUrl: String, embedded: String?, headers: Map<String, String>): String {
        if (ref.isBlank() || ref.startsWith("data:", true)) return ref
        val standard = requireAllowedUrl(resolve(playlistUrl, ref))
        if (embedded == null) return standard
        return keyCache.getOrPut(standard + "|" + embedded) {
            val candidates = listOf(standard, resolve(embedded, ref)).distinct().filter { isAllowedUrl(it) }
            candidates.firstOrNull { candidate ->
                runCatching {
                    val (code, bytes) = get(candidate, headers)
                    code == 200 && bytes.size in 16..64
                }.getOrDefault(false)
            } ?: standard
        }
    }
}
