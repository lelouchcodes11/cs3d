package com.lagradost.desktop.net

import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.runtime.AndroidRuntime
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks sources whose server does not support HTTP byte-range seeking (e.g. HubCloud "10Gbps" links, which answer every
 * request with the whole file from byte 0).
 *
 * Lookup priority:
 * 1. Exact URL observed in this session (always authoritative, for any link type).
 * 2. Persisted mirror-kind observation for direct [ExtractorLinkType.VIDEO] links (self-healing: a later seekable observation
 *    overrides an earlier non-seekable observation or built-in prior).
 * 3. Built-in prior for direct [ExtractorLinkType.VIDEO] mirrors known to ignore byte ranges.
 */
object SourceSeekability {
    const val LABEL = "Not seekable"
    const val TOOLTIP = "This source can't skip: its server only sends the video from the start"

    private const val PREF = "desktop_source_seekable_v1"
    private const val MEMORY_MS = 14L * 24 * 3_600_000L
    private const val MAX_URL_ENTRIES = 512

    private val bracketLabel = Regex("""\[([^\]]+)\]""")
    private val priorNonSeekable = Regex("""(?<![A-Za-z0-9])10\s*gbps(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)

    private class Entry(val seekable: Boolean, val at: Long)

    private val observedUrls = ConcurrentHashMap<String, Boolean>()
    private val kindMemory = ConcurrentHashMap<String, Entry>()

    @Volatile
    private var loaded = false

    internal var clock: () -> Long = System::currentTimeMillis
    internal var persistOverride: ((String?) -> String?)? = null

    private fun prefs() = runCatching {
        PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
    }.getOrNull()

    private fun readPersisted(): String? = persistOverride?.invoke(null) ?: runCatching {
        prefs()?.getString(PREF, null)
    }.getOrNull()

    private fun writePersisted(raw: String) {
        val override = persistOverride
        if (override != null) {
            override(raw)
            return
        }
        runCatching {
            prefs()?.edit()?.putString(PREF, raw)?.apply()
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val raw = readPersisted()
            if (!raw.isNullOrBlank()) {
                runCatching {
                    val json = JSONObject(raw)
                    val now = clock()
                    for (key in json.keys()) {
                        val o = json.optJSONObject(key) ?: continue
                        val at = o.optLong("t", 0L)
                        if (now - at < MEMORY_MS) {
                            kindMemory[key] = Entry(o.optBoolean("s", false), at)
                        }
                    }
                }
            }
            loaded = true
        }
    }

    private fun save() {
        val now = clock()
        val json = JSONObject()
        for ((k, e) in kindMemory) {
            if (now - e.at < MEMORY_MS) {
                json.put(k, JSONObject().put("s", e.seekable).put("t", e.at))
            }
        }
        writePersisted(json.toString())
    }

    internal fun kindKey(link: ExtractorLink): String? {
        if (link.type != ExtractorLinkType.VIDEO) return null
        val source = link.source.trim().lowercase()
        val label = bracketLabel.find(link.name)?.groupValues?.get(1)?.trim()?.lowercase().orEmpty()
        if (label.isNotEmpty()) {
            return if (source.isNotEmpty()) "$source [$label]" else "[$label]"
        }
        val text = "${link.source} ${link.name}"
        if (priorNonSeekable.containsMatchIn(text)) {
            return if (source.isNotEmpty()) "$source 10gbps" else "10gbps"
        }
        return null
    }

    internal fun isKnownNonSeekablePrior(link: ExtractorLink): Boolean {
        if (link.type != ExtractorLinkType.VIDEO) return false
        return priorNonSeekable.containsMatchIn("${link.source} ${link.name}")
    }

    fun isNonSeekable(link: ExtractorLink?): Boolean {
        link ?: return false
        val url = link.url.trim()
        if (url.isNotEmpty()) {
            observedUrls[url]?.let { return !it }
        }
        if (link.type != ExtractorLinkType.VIDEO) return false
        ensureLoaded()
        val kind = kindKey(link)
        if (kind != null) {
            val remembered = kindMemory[kind]?.takeIf { clock() - it.at < MEMORY_MS }
            if (remembered != null) return !remembered.seekable
        }
        return isKnownNonSeekablePrior(link)
    }

    fun record(link: ExtractorLink?, seekable: Boolean) {
        link ?: return
        val url = link.url.trim()
        if (url.isNotEmpty()) {
            if (observedUrls.size >= MAX_URL_ENTRIES && !observedUrls.containsKey(url)) {
                observedUrls.clear()
            }
            observedUrls[url] = seekable
        }
        val kind = kindKey(link) ?: return
        ensureLoaded()
        val now = clock()
        val prev = kindMemory[kind]
        if (prev != null && prev.seekable == seekable && now - prev.at < 3_600_000L) return
        kindMemory[kind] = Entry(seekable, now)
        save()
    }

    internal fun resetForTest(
        now: () -> Long = System::currentTimeMillis,
        store: ((String?) -> String?)? = null,
    ) {
        synchronized(this) {
            observedUrls.clear()
            kindMemory.clear()
            loaded = false
            clock = now
            persistOverride = store
        }
    }
}
