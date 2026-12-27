package com.lagradost.desktop.net

import com.lagradost.cloudstream3.utils.ExtractorLink
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Which kinds of source failed lately. Among sources of the same quality, the kinds that did not play recently go last, so a video does
 * not start with the link that is known not to work. A "kind" is the extractor plus the label in brackets ("HubCloud [Instant Download]"):
 * the Cloudflare workers behind HubCloud's "Instant Download" links refuse (HTTP 403) or take 10-25 s to start more often than not, and each
 * link has a worker (a host) of its own, so the host cannot be what is remembered. Failures are kept for six hours (also across runs).
 *
 * [PRIOR]: kinds that were measured to be slow or flaky start with a small penalty (4KHDHub on 2026-10-08: "10Gbps [Download]" and
 * "[Pixeldrain]" started in 4-6 s every time, "[Instant Download]" in 10-25 s or not at all).
 */
object HostHealth {
    private const val MEMORY_MS = 6 * 3_600_000L
    private const val PREF = "desktop_source_health_v1"
    private val PRIOR = mapOf("instant download" to 1)
    private val BRACKET_LABEL = Regex("\\[([^\\]]+)\\]")

    private data class Entry(val count: Int, val at: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    /** How long each kind took to its first picture lately (a running average), kept for two weeks: see [started] */
    private data class Start(val avgMs: Double, val at: Long)
    private val starts = ConcurrentHashMap<String, Start>()
    private const val START_PREF = "desktop_source_start_v1"
    private const val START_MEMORY_MS = 14 * 24 * 3_600_000L
    @Volatile private var loaded = false

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)

    private fun kind(link: ExtractorLink): String {
        val label = labelOf(link)
        return (link.source.trim().lowercase() + " " + label).trim()
    }

    private fun labelOf(link: ExtractorLink): String = BRACKET_LABEL.find(link.name)?.groupValues?.get(1)?.trim()?.lowercase().orEmpty()

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching {
                val json = JSONObject(prefs().getString(PREF, "{}") ?: "{}")
                for (key in json.keys()) {
                    val o = json.getJSONObject(key)
                    entries[key] = Entry(o.getInt("c"), o.getLong("t"))
                }
            }
            runCatching {
                val json = JSONObject(prefs().getString(START_PREF, "{}") ?: "{}")
                for (key in json.keys()) {
                    val o = json.getJSONObject(key)
                    starts[key] = Start(o.getDouble("ms"), o.getLong("t"))
                }
            }
            loaded = true
        }
    }

    private fun save() {
        runCatching {
            val json = JSONObject()
            val now = System.currentTimeMillis()
            entries.entries.removeIf { (_, e) -> e.count <= 0 || now - e.at >= MEMORY_MS }
            for ((k, e) in entries) if (e.count > 0 && now - e.at < MEMORY_MS) json.put(k, JSONObject().put("c", e.count).put("t", e.at))
            prefs().edit().putString(PREF, json.toString()).apply()
        }
    }

    fun failed(link: ExtractorLink?) {
        link ?: return
        ensureLoaded()
        val now = System.currentTimeMillis()
        entries.compute(kind(link)) { _, prev ->
            val base = prev?.takeIf { now - it.at < MEMORY_MS }?.count ?: 0
            Entry(minOf(base + 1, 5), now)
        }
        save()
    }

    fun worked(link: ExtractorLink?) {
        link ?: return
        ensureLoaded()
        var changed = false
        val now = System.currentTimeMillis()
        entries.computeIfPresent(kind(link)) { _, prev ->
            changed = true
            if (now - prev.at >= MEMORY_MS || prev.count <= 1) null
            else Entry(prev.count - 1, prev.at)
        }
        if (changed) save()
    }


    /**
     * A kind of source showed its first picture [ms] after it was asked for. Kinds that usually take long go after the quicker ones of the same
     * quality (see [penalty]): on CineStream the same film started in 1.6 s from one kind and 5-8 s from another, and the slow one was often first.
     */
    fun started(link: ExtractorLink?, ms: Long) {
        link ?: return
        if (ms <= 0 || ms > 120_000) return
        ensureLoaded()
        val now = System.currentTimeMillis()
        starts.compute(kind(link)) { _, prev ->
            val valid = prev?.takeIf { now - it.at < START_MEMORY_MS }
            if (valid == null) Start(ms.toDouble(), now) else Start(valid.avgMs * 0.7 + ms * 0.3, now)
        }
        starts.entries.removeIf { (_, v) -> now - v.at >= START_MEMORY_MS }
        runCatching {
            val json = JSONObject()
            for ((k, v) in starts) if (now - v.at < START_MEMORY_MS) json.put(k, JSONObject().put("ms", v.avgMs).put("t", v.at))
            prefs().edit().putString(START_PREF, json.toString()).apply()
        }
    }

    /** 0 for a kind that starts in under 8 s (or is not known yet), 1 under 15 s, 2 for slower */
    internal fun slowness(avgMs: Double?): Int = when {
        avgMs == null -> 0
        avgMs >= 15_000 -> 2
        avgMs >= 8_000 -> 1
        else -> 0
    }
    /** Added to a link's place among sources of the same quality: 0 is first */
    fun penalty(link: ExtractorLink?): Int {
        link ?: return 0
        ensureLoaded()
        val learned = entries[kind(link)]?.takeIf { System.currentTimeMillis() - it.at < MEMORY_MS }?.count ?: 0
        val slow = starts[kind(link)]?.takeIf { System.currentTimeMillis() - it.at < START_MEMORY_MS }?.avgMs
        return learned + (PRIOR[labelOf(link)] ?: 0) + slowness(slow)
    }
}
