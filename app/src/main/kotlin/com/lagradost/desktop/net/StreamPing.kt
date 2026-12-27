package com.lagradost.desktop.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight, host-level TCP latency probe for stream servers.
 *
 * Intentionally measures only TCP connect latency to `host:port` (never sends HTTP GET/HEAD
 * requests to signed stream paths), so single-use or rate-limited stream tokens are never
 * consumed before playback begins. Unique hosts are deduplicated and cached briefly.
 */
object StreamPing {
    private const val CACHE_TTL_MS = 60_000L
    private const val DEFAULT_TIMEOUT_MS = 2_000
    private const val MAX_CONCURRENT = 8
    private const val UPDATE_THROTTLE_MS = 120L

    data class Endpoint(val host: String, val port: Int) {
        val key: String get() = "$host:$port"
    }

    sealed interface Result {
        data class Ok(val ms: Int) : Result
        data object Unreachable : Result
    }

    enum class SpeedTier { Good, Fair, Slow, Unreachable }

    private data class Cached(val result: Result, val atMs: Long)

    private val cache = ConcurrentHashMap<String, Cached>()

    private val probeSlots = Semaphore(MAX_CONCURRENT)
    private val guardedDns = PrivateNetworkHttp.GuardedDns(okhttp3.Dns.SYSTEM)
    private val authorityEnd = charArrayOf('/', '?', '#')

    fun endpointOf(url: String?): Endpoint? {
        val raw = url?.trim() ?: return null
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd !in 4..5) return null
        // Only parse the authority. Signed stream URLs may have long, unescaped paths or queries.
        val end = raw.indexOfAny(authorityEnd, schemeEnd + 3)
        val parsed = (if (end < 0) raw else raw.substring(0, end)).toHttpUrlOrNull() ?: return null
        val host = if (':' in parsed.host) "[${parsed.host}]" else parsed.host
        return Endpoint(host, parsed.port)
    }

    fun hostKey(url: String?): String? = endpointOf(url)?.key

    fun cached(url: String?, nowMs: Long = System.currentTimeMillis()): Result? {
        val key = hostKey(url) ?: return null
        return cachedByKey(key, nowMs)
    }

    fun cachedByKey(key: String, nowMs: Long = System.currentTimeMillis()): Result? {
        val entry = cache[key] ?: return null
        if (nowMs - entry.atMs > CACHE_TTL_MS) {
            cache.remove(key, entry)
            return null
        }
        return entry.result
    }

    fun snapshot(urls: Collection<String>, nowMs: Long = System.currentTimeMillis()): Map<String, Result> {
        val out = LinkedHashMap<String, Result>()
        for (url in urls) {
            val key = hostKey(url) ?: continue
            if (key !in out) {
                cachedByKey(key, nowMs)?.let { out[key] = it }
            }
        }
        return out
    }

    fun clearCache() {
        cache.clear()
    }

    fun tierOf(result: Result): SpeedTier = when (result) {
        is Result.Ok -> when {
            result.ms <= 150 -> SpeedTier.Good
            result.ms <= 400 -> SpeedTier.Fair
            else -> SpeedTier.Slow
        }
        Result.Unreachable -> SpeedTier.Unreachable
    }

    fun format(result: Result): String = when (result) {
        is Result.Ok -> "${result.ms} ms"
        Result.Unreachable -> "Timeout"
    }

    suspend fun probeEndpoint(
        endpoint: Endpoint,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        forceRefresh: Boolean = false,
    ): Result = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            cachedByKey(endpoint.key)?.let { return@withContext it }
        }
        currentCoroutineContext().ensureActive()
        val effectiveTimeout = timeoutMs.coerceAtLeast(1)
        val measured = try {
            val startNs = System.nanoTime()
            // Use the validated address directly, and let cancellation interrupt an in-progress connect.
            val address = guardedDns.lookup(endpoint.host.trim('[', ']')).first()
            currentCoroutineContext().ensureActive()
            runInterruptible {
                SocketChannel.open().use { channel ->
                    channel.socket().connect(InetSocketAddress(address, endpoint.port), effectiveTimeout)
                }
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).toInt().coerceAtLeast(1)
            Result.Ok(elapsedMs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            Result.Unreachable
        }
        currentCoroutineContext().ensureActive()
        val now = System.currentTimeMillis()
        if (cache.size >= 512) {
            cache.entries.removeIf { now - it.value.atMs >= CACHE_TTL_MS }
            if (cache.size >= 512) cache.entries.sortedBy { it.value.atMs }.dropLast(384).forEach { cache.remove(it.key, it.value) }
        }
        cache[endpoint.key] = Cached(measured, now)
        measured
    }

    /**
     * Probes all unique HTTP(S) hosts from [urls] concurrently and invokes [onUpdate]
     * with an immutable snapshot as results arrive.
     */
    suspend fun probeAll(
        urls: Collection<String>,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        forceRefresh: Boolean = false,
        onUpdate: (Map<String, Result>) -> Unit = {},
    ): Map<String, Result> = withContext(Dispatchers.IO) {
        val endpoints = LinkedHashMap<String, Endpoint>()
        for (url in urls) {
            val ep = endpointOf(url) ?: continue
            endpoints.putIfAbsent(ep.key, ep)
        }
        val results = ConcurrentHashMap<String, Result>()
        val pending = ArrayList<Endpoint>()
        val now = System.currentTimeMillis()
        for (ep in endpoints.values) {
            val hit = if (forceRefresh) null else cachedByKey(ep.key, now)
            if (hit != null) results[ep.key] = hit else pending.add(ep)
        }
        if (results.isNotEmpty()) {
            onUpdate(HashMap(results))
        }
        if (pending.isNotEmpty()) {
            val updates = Channel<Unit>(Channel.CONFLATED)
            val version = AtomicLong(0L)
            val lastEmittedVersion = AtomicLong(0L)
            coroutineScope {
                val emitter = launch {
                    for (ignored in updates) {
                        delay(UPDATE_THROTTLE_MS)
                        val v = version.get()
                        if (v != lastEmittedVersion.get()) {
                            lastEmittedVersion.set(v)
                            onUpdate(HashMap(results))
                        }
                    }
                }
                try {
                    val workers = pending.map { ep ->
                        launch {
                            probeSlots.withPermit {
                                val res = probeEndpoint(ep, timeoutMs = timeoutMs, forceRefresh = forceRefresh)
                                results[ep.key] = res
                                version.incrementAndGet()
                                updates.trySend(Unit)
                            }
                        }
                    }
                    for (w in workers) w.join()
                } finally {
                    updates.close()
                    emitter.cancel()
                }
            }
            currentCoroutineContext().ensureActive()
            if (version.get() != lastEmittedVersion.get()) {
                onUpdate(HashMap(results))
            }
        }
        HashMap(results)
    }
}
