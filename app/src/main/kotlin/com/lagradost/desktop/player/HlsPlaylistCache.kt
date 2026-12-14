package com.lagradost.desktop.player

import com.lagradost.desktop.player.HlsProxy.Fetched
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Share pending reads across prefetch and playback. Only completed playlists count towards eviction. */
internal class HlsPlaylistCache(
    private val maxBytes: () -> Int = { PlaybackResourceBudget.current(includeGovernorPressure = true).hls.maxIncomingBytes },
    private val maxEntries: Int = 300,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Request(val started: Long, var consumed: Boolean) {
        val future = CompletableFuture<Fetched>()
    }

    private class Saved(val started: Long, val value: Fetched)
    private val pending = mutableMapOf<String, Request>()
    private val ready = LinkedHashMap<String, Saved>(16, 0.75f, true)
    private var bytes = 0L

    fun fetch(key: String, forPlayer: Boolean, runner: Executor, load: () -> Fetched): CompletableFuture<Fetched> {
        val request = synchronized(this) {
            pending[key]?.let {
                if (!it.future.isDone) {
                    if (forPlayer) it.consumed = true
                    return it.future
                }
            }
            val at = now()
            ready[key]?.let {
                // A live playlist can be used once by the player, and only while fresh.
                val fresh = it.value.final || at - it.started < 20_000
                if (!it.value.final && (forPlayer || !fresh)) {
                    ready.remove(key)
                    bytes -= it.value.body.size
                }
                if (fresh) return CompletableFuture.completedFuture(it.value)
            }
            Request(at, forPlayer).also { pending[key] = it }
        }
        // Executor submission, I/O and completion callbacks must all run outside the cache lock.
        fun fail(error: Throwable) {
            synchronized(this) { pending.remove(key, request) }
            request.future.completeExceptionally(error)
        }
        try {
            runner.execute {
                try {
                    val result = if (request.future.isCancelled) null else load()
                    synchronized(this) {
                        if (pending.remove(key, request) && result != null && !request.future.isCancelled &&
                            result.status in 200..299 && (result.final || !request.consumed)
                        ) save(key, request.started, result)
                    }
                    if (result != null) request.future.complete(result)
                } catch (error: Throwable) {
                    fail(error)
                }
            }
        } catch (error: Throwable) {
            fail(error)
        }
        return request.future
    }

    @Synchronized
    fun seed(key: String, value: Fetched) {
        if (key !in pending && key !in ready) save(key, now(), value)
    }

    private fun save(key: String, started: Long, value: Fetched) {
        val limit = maxBytes()
        if (value.body.size > limit) return
        ready[key] = Saved(started, value)
        bytes += value.body.size
        val oldest = ready.values.iterator()
        while (ready.size > maxEntries || bytes > limit) {
            bytes -= oldest.next().value.body.size
            oldest.remove()
        }
    }

    fun cancel(prefix: String? = null) {
        val cancelled = mutableListOf<Request>()
        synchronized(this) {
            ready.entries.removeIf { (key, saved) ->
                if (prefix != null && !key.startsWith(prefix)) return@removeIf false
                bytes -= saved.value.body.size
                true
            }
            pending.entries.removeIf { (key, request) ->
                if (prefix != null && !key.startsWith(prefix)) return@removeIf false
                cancelled.add(request)
                true
            }
        }
        cancelled.forEach { it.future.cancel(true) }
    }
}
