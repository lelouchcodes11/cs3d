package com.lagradost.desktop.isolate

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The sandbox's side of a remote video interceptor (see [RemoteInterceptor]): runs the extension's `getVideoInterceptor` around a request that this process
 * makes, keeps the answer open, and hands its body to the app piece by piece.
 */
internal object WorkerInterceptors {
    internal const val DEFAULT_MAX_CACHE_ENTRIES = 256
    internal const val MAX_PRIOR_RESPONSES = 20

    @Volatile
    internal var maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES

    private class Open(
        val plugin: String?,
        val response: Response,
        val source: BufferedSource,
        val contentLength: Long,
        @Volatile var used: Long,
        var readBuf: ByteArray? = null,
    )

    private data class CacheKey(
        val plugin: String?,
        val apiName: String,
        val url: String,
        val referer: String,
        val extractorData: String?,
        val type: ExtractorLinkType,
        val headers: List<Pair<String, String>>,
    )

    private val open = ConcurrentHashMap<Long, Open>()
    private val ids = AtomicLong()
    private class Cached(val interceptor: Interceptor?)

    private val cache = object : LinkedHashMap<CacheKey, Cached>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, Cached>?): Boolean = size > maxCacheEntries
    }

    /** The extension's interceptor for this link (asked once per link, like the player does) */
    fun interceptorOf(api: MainAPI, link: ExtractorLink): Interceptor? = synchronized(cache) {
        val canonicalHeaders = link.headers.entries
            .map { (k, v) -> k to v }
            .sortedWith(compareBy<Pair<String, String>>({ it.first }, { it.second }))
        val key = CacheKey(
            plugin = api.sourcePlugin,
            apiName = api.name,
            url = link.url,
            referer = link.referer,
            extractorData = link.extractorData,
            type = link.type,
            headers = canonicalHeaders,
        )
        cache.getOrPut(key) { Cached(runCatching { api.getVideoInterceptor(link) }.getOrNull()) }.interceptor
    }

    /** Evicts cached interceptors and closes any open responses belonging to [path]. */
    fun clearForPlugin(path: String) {
        synchronized(cache) {
            cache.keys.removeIf { it.plugin == path }
        }
        val toClose = ArrayList<Long>()
        open.forEach { (id, o) -> if (o.plugin == path) toClose.add(id) }
        for (id in toClose) close(id)
    }

    internal fun clearAll() {
        synchronized(cache) { cache.clear() }
        val toClose = ArrayList<Long>()
        open.forEachKey(Long.MAX_VALUE) { id -> toClose.add(id) }
        for (id in toClose) close(id)
    }

    internal fun cacheSize(): Int = synchronized(cache) { cache.size }
    internal fun openCount(): Int = open.size

    internal fun buildRequest(r: JsonNode): Request {
        val method = r.get("method")?.asText() ?: "GET"
        val builder = Request.Builder().url(r.get("url").asText())
        val headersNode = r.get("headers")
        when {
            headersNode != null && headersNode.isArray -> {
                headersNode.forEach { pair ->
                    if (pair.isArray && pair.size() >= 2) {
                        builder.addHeader(pair.get(0).asText(), pair.get(1).asText())
                    }
                }
            }
            headersNode != null && headersNode.isObject -> {
                headersNode.fields().forEach { (k, v) -> builder.addHeader(k, v.asText()) }
            }
        }
        val contentType = r.get("contentType")?.takeIf { !it.isNull }?.asText()?.toMediaTypeOrNull()
        val body = r.get("body")?.takeIf { !it.isNull }?.asText()?.let { Base64.getDecoder().decode(it).toRequestBody(contentType) }
        builder.method(
            method,
            body ?: if (method == "POST" || method == "PUT" || method == "PATCH") {
                ByteArray(0).toRequestBody(contentType ?: "application/octet-stream".toMediaTypeOrNull())
            } else {
                null
            },
        )
        return builder.build()
    }

    internal fun registerOpenForTest(plugin: String?, response: Response): Long {
        val id = ids.incrementAndGet()
        open[id] = Open(plugin, response, response.body.source(), response.body.contentLength(), System.currentTimeMillis())
        return id
    }

    fun open(api: MainAPI, b: JsonNode): JsonNode {
        reap()
        val link = IsolationSerde.read(b.get("link"), ExtractorLink::class.java) ?: error("not a link")
        val interceptor = interceptorOf(api, link)
        val request = buildRequest(b.get("request"))
        val client = app.baseClient.newBuilder().callTimeout(0, TimeUnit.SECONDS).apply { interceptor?.let { addInterceptor(it) } }.build()
        val response = client.newCall(request).execute()
        val id = ids.incrementAndGet()
        val contentLength = response.body.contentLength()
        open[id] = Open(api.sourcePlugin, response, response.body.source(), contentLength, System.currentTimeMillis())
        val priorChain = ArrayList<Response>()
        var prior = response.priorResponse
        while (prior != null && priorChain.size < MAX_PRIOR_RESPONSES) {
            priorChain.add(prior)
            prior = prior.priorResponse
        }
        priorChain.reverse()
        val priorArray = mapper.createArrayNode().also { arr ->
            for (hop in priorChain) {
                arr.add(
                    mapper.createObjectNode()
                        .put("url", hop.request.url.toString())
                        .put("code", hop.code)
                        .put("message", hop.message)
                        .also { hopNode ->
                            hopNode.set<JsonNode>(
                                "setCookies",
                                mapper.createArrayNode().also { cookiesArr ->
                                    for (cookie in hop.headers("Set-Cookie")) {
                                        cookiesArr.add(cookie)
                                    }
                                },
                            )
                        },
                )
            }
        }
        return mapper.createObjectNode()
            .put("id", id)
            .put("code", response.code)
            .put("message", response.message)
            .put("contentLength", contentLength)
            .put("finalUrl", response.request.url.toString())
            .also { n ->
                n.set<JsonNode>("headers", mapper.createArrayNode().also { a -> response.headers.forEach { (k, v) -> a.add(mapper.createArrayNode().add(k).add(v)) } })
                n.set<JsonNode>("priorResponses", priorArray)
            }
    }

    fun read(b: JsonNode): JsonNode {
        val o = open[b.get("id").asLong()] ?: error("this answer is closed")
        o.used = System.currentTimeMillis()
        val max = b.get("max").asInt(1_048_576).coerceIn(1, 4_194_304)
        val buffer = o.readBuf?.takeIf { it.size == max } ?: ByteArray(max).also { o.readBuf = it }
        var n = 0
        var ended = false
        if (o.contentLength >= 0L) {
            // Fixed-length response (VOD): coalesce reads up to buffer.size to minimize IPC round trips.
            while (n < buffer.size) {
                val got = o.source.read(buffer, n, buffer.size - n)
                if (got < 0) { ended = true; break }
                n += got
            }
        } else {
            // Unknown-length response (chunked/live stream): return after the first read plus any already-buffered bytes so live streams never stall.
            val first = o.source.read(buffer, 0, buffer.size)
            if (first < 0) {
                ended = true
            } else {
                n = first
                while (n < buffer.size && o.source.buffer.size > 0L) {
                    val toRead = minOf((buffer.size - n).toLong(), o.source.buffer.size).toInt()
                    val got = o.source.read(buffer, n, toRead)
                    if (got <= 0) break
                    n += got
                }
            }
        }
        if (n == 0) return mapper.createObjectNode().put("eof", true)
        // BinaryNode lets Jackson stream Base64 directly into the RPC frame without allocating a 1.33 MB String.
        val slice = if (n == buffer.size) buffer else buffer.copyOf(n)
        return mapper.createObjectNode().put("data", slice).put("last", ended)
    }

    fun close(id: Long) {
        open.remove(id)?.let {
            it.readBuf = null
            it.response.close()
        }
    }

    /** An answer that the app stopped reading (the player moved on) is closed after a few minutes */
    private fun reap() {
        val limit = System.currentTimeMillis() - 3 * 60_000
        for ((id, o) in open.entries.toList()) if (o.used < limit) close(id)
    }
}
