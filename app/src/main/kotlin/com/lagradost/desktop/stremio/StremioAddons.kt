package com.lagradost.desktop.stremio

import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** One add-on the user has: its address, whether it is on, and the manifest last read from it ([manifest] null until it could be read) */
class StremioAddon(
    val manifestUrl: String,
    val manifest: StremioManifest?,
    val enabled: Boolean,
    val error: String? = null,
) {
    val name: String get() = manifest?.name ?: manifestUrl.substringAfter("://").substringBefore('/')

    fun copy(manifest: StremioManifest? = this.manifest, enabled: Boolean = this.enabled, error: String? = this.error) = StremioAddon(manifestUrl, manifest, enabled, error)
}

/**
 * The user's Stremio add-ons (Settings > Stremio & torrents). Add-ons with catalogs or meta become providers of their own (their catalogs
 * are rows on Home, their search is a search, their items open the title page); add-ons with streams or subtitles add sources and
 * subtitles to what the player finds (see [StremioStreams]). The list is kept in the app preferences, the first start has Cinemeta (switched off).
 */
object StremioAddons {
    private const val TAG = "Stremio"
    private const val PREF = "desktop_stremio_addons_v1"
    const val CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    /** Add-ons people commonly use: offered in the add dialog ([needsP2p]: its streams are torrents) */
    class Suggestion(val name: String, val about: String, val url: String, val needsP2p: Boolean = false)

    val suggestions = listOf(
        Suggestion("Cinemeta", "Movie and series catalogs and details (the official one)", CINEMETA),
        Suggestion("Torrentio", "Torrent streams for movies, series and anime. Needs the torrent engine, or a debrid service in its settings.", "https://torrentio.strem.fun/manifest.json", needsP2p = true),
        Suggestion("OpenSubtitles v3", "Subtitles in many languages for movies and series", "https://opensubtitles-v3.strem.io/manifest.json"),
        Suggestion("Anime Kitsu", "Anime catalogs and episodes from Kitsu", "https://anime-kitsu.strem.fun/manifest.json"),
    )

    /** The add-ons in the user's order; replaced as a whole item when one changes, so lists in the UI redraw */
    val addons = mutableStateListOf<StremioAddon>()

    @Volatile private var loaded = false
    private val lock = Mutex()
    private val listLock = Any()
    private var editSeq = 0L
    private val refreshStamp = HashMap<String, Long>()

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    fun enabled(): List<StremioAddon> {
        load()
        return synchronized(listLock) { addons.filter { it.enabled && it.manifest != null } }
    }
    fun streamAddons(): List<StremioAddon> = enabled().filter { it.manifest!!.providesStreams }
    fun subtitleAddons(): List<StremioAddon> = enabled().filter { it.manifest!!.providesSubtitles }
    fun metaAddons(): List<StremioAddon> = enabled().filter { it.manifest!!.providesMeta }
    fun find(manifestUrl: String): StremioAddon? = synchronized(listLock) { addons.firstOrNull { it.manifestUrl == manifestUrl } }

    // ------------------------------------------------------------------ storage

    fun load() {
        if (loaded) return
        synchronized(listLock) {
            if (loaded) return
            runCatching {
                val p = prefs()
                val text = p.getString(PREF, null)
                // Stremio is off until the viewer turns it on: the first start lists Cinemeta, switched off
                val array = if (text == null) JSONArray().put(JSONObject().put("url", CINEMETA).put("enabled", false)) else JSONArray(text)
                // read into a list of its own and put in at once: this runs in the background at start (the saved manifests are large: reading them
                // on the window's thread froze the start for a second), while pages may already look at the list
                val read = ArrayList<StremioAddon>()
                for (i in 0 until array.length()) {
                    val o = array.getJSONObject(i)
                    val url = o.optString("url").takeIf { it.isNotBlank() } ?: continue
                    val manifest = o.optString("manifest").takeIf { it.isNotBlank() }?.let { runCatching { StremioManifest.parse(it) }.getOrNull() }
                    read.add(StremioAddon(url, manifest, o.optBoolean("enabled", true)))
                }
                addons.addAll(read)
            }.onFailure { Log.w(TAG, "add-ons not read: ${it.message}") }
            // only now: a caller on another thread waits on the lock above instead of seeing an empty list
            loaded = true
        }
    }

    private fun save() {
        runCatching {
            val array = JSONArray()
            for (a in addons) array.put(JSONObject().put("url", a.manifestUrl).put("enabled", a.enabled).also { o -> a.manifest?.let { o.put("manifest", it.raw) } })
            prefs().edit().putString(PREF, array.toString()).remove(PREF + "_enrich").apply()
        }
    }

    // ------------------------------------------------------------------ changes

    /** Reads the manifest at [input] (a "stremio://" link, a page address or the manifest itself) and adds the add-on. */
    suspend fun add(input: String): Result<StremioAddon> {
        load()
        val url = StremioClient.normalizeManifestUrl(input)
        synchronized(listLock) {
            addons.firstOrNull { it.manifestUrl == url }?.let { return Result.failure(IllegalStateException("${it.name} is already added")) }
        }
        val manifest = StremioClient.manifest(url) ?: return Result.failure(IllegalStateException("That address did not answer with an add-on manifest"))
        val addon = StremioAddon(url, manifest, true)
        synchronized(listLock) {
            // Check again after the fetch so a double click or concurrent add cannot append the same add-on twice
            addons.firstOrNull { it.manifestUrl == url }?.let { return Result.failure(IllegalStateException("${it.name} is already added")) }
            addons.add(addon)
            refreshStamp[url] = ++editSeq
            save()
        }
        syncProviders()
        return Result.success(addon)
    }

    fun remove(manifestUrl: String) {
        load()
        val changed = synchronized(listLock) {
            addons.removeAll { it.manifestUrl == manifestUrl }.also {
                if (it) {
                    refreshStamp[manifestUrl] = ++editSeq
                    save()
                }
            }
        }
        if (changed) ioSafe { syncProviders() }
    }

    fun setEnabled(manifestUrl: String, enabled: Boolean) {
        load()
        val changed = synchronized(listLock) {
            val i = addons.indexOfFirst { it.manifestUrl == manifestUrl }
            if (i < 0) return@synchronized false
            addons[i] = addons[i].copy(enabled = enabled)
            save()
            true
        }
        if (changed) ioSafe { syncProviders() }
    }

    fun move(manifestUrl: String, delta: Int) {
        load()
        synchronized(listLock) {
            val i = addons.indexOfFirst { it.manifestUrl == manifestUrl }
            val j = i + delta
            if (i < 0 || j !in addons.indices) return
            val a = addons.removeAt(i)
            addons.add(j, a)
            save()
        }
    }

    private fun applyRefreshLocked(url: String, manifest: StremioManifest?, startSeq: Long): Boolean {
        // Apply to the current entry at its current index unless a newer refresh or add already landed
        if ((refreshStamp[url] ?: 0L) > startSeq) return false
        val i = addons.indexOfFirst { it.manifestUrl == url }
        if (i < 0) return false
        val current = addons[i]
        addons[i] = if (manifest != null) current.copy(manifest = manifest, error = null) else current.copy(error = "Did not answer")
        refreshStamp[url] = startSeq
        return true
    }

    /** Reads the manifest again (an add-on changes its catalogs and its version) */
    /** Reads the add-on's manifest again; false when it did not answer (the card says so, see [StremioAddon.error]) */
    suspend fun refresh(manifestUrl: String): Boolean {
        load()
        val startSeq = synchronized(listLock) {
            if (addons.none { it.manifestUrl == manifestUrl }) return false
            ++editSeq
        }
        val manifest = StremioClient.manifest(manifestUrl)
        val updated = synchronized(listLock) {
            if (addons.none { it.manifestUrl == manifestUrl }) return false
            applyRefreshLocked(manifestUrl, manifest, startSeq).also { if (it) save() }
        }
        if (updated) syncProviders()
        return manifest != null
    }

    suspend fun refreshAll(onlyEnabled: Boolean = false) {
        load()
        val (targets, startSeq) = synchronized(listLock) {
            addons.filter { !onlyEnabled || it.enabled || it.manifest == null } to ++editSeq
        }
        if (targets.isEmpty()) return
        val results = coroutineScope {
            targets.map { a -> async { a.manifestUrl to StremioClient.manifest(a.manifestUrl) } }.awaitAll()
        }
        val changed = synchronized(listLock) {
            var any = false
            for ((url, manifest) in results) {
                if (applyRefreshLocked(url, manifest, startSeq)) any = true
            }
            if (any) save()
            any
        }
        if (changed) syncProviders()
    }

    // ------------------------------------------------------------------ providers

    /** The add-ons with catalogs or meta that are on, as providers in the engine (made again after every change and every load of the extensions) */
    suspend fun syncProviders() {
        load()
        lock.withLock {
            val snapshot = synchronized(listLock) { addons.toList() }
            allProviders.withLock {
                try {
                    val wanted = snapshot.filter { it.enabled && it.manifest != null && (it.manifest.providesCatalogs || it.manifest.providesMeta) }
                    val names = HashSet<String>()
                    val keep = HashSet<String>()
                    for (a in wanted) {
                        var name = a.manifest!!.name
                        var n = 2
                        while (!names.add(name)) name = "${a.manifest.name} ($n)".also { n++ }
                        keep += a.manifestUrl
                        val existing = allProviders.firstOrNull { it is StremioApi && it.addonUrl == a.manifestUrl } as StremioApi?
                        if (existing != null && existing.name == name) continue
                        if (existing != null) allProviders.remove(existing)
                        allProviders.add(StremioApi(a.manifestUrl, name))
                        Log.i(TAG, "provider ${name} (${a.manifest.catalogs.size} catalogs)")
                    }
                    allProviders.filter { it is StremioApi && it.addonUrl !in keep }.forEach { allProviders.remove(it) }
                    apis = allProviders.distinctBy { it.lang + it.name + it.mainUrl + it::class.qualifiedName }
                    APIHolder.apiMap = null
                } catch (t: Throwable) {
                    Log.w(TAG, "providers not updated: ${t.message}")
                }
            }
        }
    }

    /** Start-up: after the first frame, load the saved list, register providers, then refresh manifests in the background (once a day) */
    fun start() {
        ioSafe {
            com.lagradost.cloudstream3.plugins.PluginLoadGate.awaitFirstFrame()
            load()
            syncProviders()
            val last = prefs().getLong(PREF + "_checked", 0L)
            val missingManifest = synchronized(listLock) { addons.any { it.enabled && it.manifest == null } }
            if (System.currentTimeMillis() - last > 24 * 3_600_000L || missingManifest) {
                prefs().edit().putLong(PREF + "_checked", System.currentTimeMillis()).apply()
                refreshAll(onlyEnabled = true)
            }
        }
    }
}
