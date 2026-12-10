package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * The sandbox's registry of long-running `extractorVerifierJob` coroutines (patterned after [WorkerInterceptors]).
 * Each job is tracked by a handle ID and indexed by plugin path so the host can stop a job explicitly and
 * plugin unloads cancel every verifier belonging to that plugin without holding open an unbounded RPC call.
 */
internal object WorkerVerifiers {
    private const val TAG = "WorkerVerifiers"
    internal const val DEFAULT_MAX_ACTIVE_PER_PLUGIN = 8
    private const val EARLY_STOP_TTL_MS = 60_000L
    private const val MAX_EARLY_STOPS = 256

    private class Entry(val id: String, val path: String, val job: Job)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val active = HashMap<String, Entry>()
    private val byPlugin = HashMap<String, MutableSet<String>>()
    // Handles stop requests that raced ahead of their matching verifierStart request on concurrent RPC threads.
    private val earlyStops = LinkedHashMap<String, Long>()

    @Volatile
    internal var maxActivePerPlugin: Int = DEFAULT_MAX_ACTIVE_PER_PLUGIN

    fun start(path: String, api: MainAPI, extractorData: String?, requestedId: String? = null): JsonNode {
        val id = requestedId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val entry: Entry = synchronized(lock) {
            pruneEarlyStopsLocked(now)
            if (earlyStops.remove(id) != null) {
                return mapper.createObjectNode().put("id", id)
            }
            if (id in active) {
                error("verifier handle $id is already active")
            }
            val pluginHandles = byPlugin[path]
            if ((pluginHandles?.size ?: 0) >= maxActivePerPlugin) {
                throw IllegalStateException("too many active verifier jobs for $path (limit $maxActivePerPlugin)")
            }
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    api.extractorVerifierJob(extractorData)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Log.w(TAG, "verifier $id for ${api.name} failed: $t")
                }
            }
            Entry(id, path, job).also { e ->
                active[id] = e
                byPlugin.getOrPut(path) { HashSet() }.add(id)
            }
        }
        entry.job.invokeOnCompletion {
            synchronized(lock) {
                if (active[id] === entry) {
                    active.remove(id)
                    byPlugin[path]?.let { set ->
                        set.remove(id)
                        if (set.isEmpty()) byPlugin.remove(path)
                    }
                }
            }
        }
        entry.job.start()
        return mapper.createObjectNode().put("id", id)
    }

    fun stop(id: String) {
        if (id.isBlank()) return
        val jobToCancel: Job? = synchronized(lock) {
            val existing = active.remove(id)
            if (existing != null) {
                byPlugin[existing.path]?.let { set ->
                    set.remove(id)
                    if (set.isEmpty()) byPlugin.remove(existing.path)
                }
                existing.job
            } else {
                val now = System.currentTimeMillis()
                pruneEarlyStopsLocked(now)
                earlyStops[id] = now
                while (earlyStops.size > MAX_EARLY_STOPS) {
                    val oldest = earlyStops.entries.firstOrNull()?.key ?: break
                    earlyStops.remove(oldest)
                }
                null
            }
        }
        jobToCancel?.cancel()
    }

    fun stopForPlugin(path: String) {
        val jobs: List<Job> = synchronized(lock) {
            val ids = byPlugin.remove(path) ?: return
            ids.mapNotNull { active.remove(it)?.job }
        }
        jobs.forEach { it.cancel() }
    }

    fun stopAll() {
        val jobs: List<Job> = synchronized(lock) {
            val all = active.values.map { it.job }
            active.clear()
            byPlugin.clear()
            earlyStops.clear()
            all
        }
        jobs.forEach { it.cancel() }
    }

    internal fun activeCount(path: String? = null): Int = synchronized(lock) {
        if (path == null) active.size else byPlugin[path]?.size ?: 0
    }

    private fun pruneEarlyStopsLocked(now: Long) {
        val it = earlyStops.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value > EARLY_STOP_TTL_MS) it.remove() else break
        }
    }
}
