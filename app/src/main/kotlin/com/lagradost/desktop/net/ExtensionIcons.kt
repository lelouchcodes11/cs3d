package com.lagradost.desktop.net

import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.desktop.core.writeTextAtomic
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.awt.EventQueue
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The icon of an extension, for the list of extensions at the top of Home. A provider (an API name) knows its plugin file; the repositories
 * know the icon of every plugin by its download address. The icons are kept in a small file, so the list has them at once at the next start
 * and no repository has to be asked for them again.
 */
object ExtensionIcons {
    private const val TAG = "ExtensionIcons"
    // written from the start-up fetch, the after-load fetch and the window thread at once: plain maps lost entries (icons missing until the next start)
    private val byUrl = ConcurrentHashMap<String, String>()
    private val fileToUrl = ConcurrentHashMap<String, String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val refreshing = AtomicBoolean(false)
    private val fetching = AtomicBoolean(false)
    private val lastRepoFetch = AtomicLong(0L)
    private val lastRefresh = AtomicLong(0L)
    private val versionCounter = AtomicInteger(0)
    private val file: File get() = File(AndroidRuntime.dataDir, "extension_icons.json")

    internal var pluginsOnlineProvider: () -> Array<PluginData> = { PluginManager.getPluginsOnline() }

    /** Changes when more icons are known: the composables that read it draw again */
    val version = mutableIntStateOf(0)

    private fun bumpVersion() {
        val next = versionCounter.incrementAndGet()
        if (EventQueue.isDispatchThread()) {
            version.intValue = next
        } else {
            EventQueue.invokeLater { version.intValue = versionCounter.get() }
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        // the first look is often made before the extensions are loaded (the Home bar's extension button showed a letter instead of the icon until
        // the list was opened): when they are, the installed plugins are read again and whatever shows an icon draws again
        com.lagradost.cloudstream3.MainActivity.afterPluginsLoadedEvent += { _: Boolean ->
            scope.launch {
                refreshInstalled()
                bumpVersion()
                fetchMissing()
            }
        }
        scope.launch {
            runCatching {
                if (file.isFile) JSONObject(file.readText()).let { j -> j.keys().forEach { k -> j.optString(k).takeIf { it.isNotBlank() }?.let { byUrl[k] = it } } }
            }
            refreshInstalled()
            bumpVersion()
            // then the repositories (a request each), only when an installed plugin has no icon yet
            fetchMissing(force = true)
        }
    }

    /**
     * Asks the repositories for the icons of the installed plugins that have none yet. At the start, and again when a plugin is installed during the run (it
     * had no icon in the list of extensions until the next start): at most every 20 s, and only when a plugin lacks its icon.
     */
    private fun fetchMissing(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastRepoFetch.get() < 20_000L) return
        if (fileToUrl.values.none { byUrl[it] == null }) return
        if (!fetching.compareAndSet(false, true)) return
        lastRepoFetch.set(now)
        scope.launch {
            try {
                var changed = false
                for (repo in RepositoryManager.getRepositories()) {
                    ensureActive()
                    RepositoryManager.getRepoPlugins(repo)?.forEach { w ->
                        val icon = w.plugin.iconUrl?.takeIf { it.isNotBlank() } ?: return@forEach
                        if (byUrl.put(w.plugin.url, icon) != icon) changed = true
                    }
                }
                ensureActive()
                if (changed) {
                    val snapshot = LinkedHashMap<String, String>(byUrl)
                    runCatching { file.writeTextAtomic(JSONObject(snapshot as Map<*, *>).toString()) }
                    bumpVersion()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "repositories: $t")
            } finally {
                fetching.set(false)
            }
        }
    }

    /** Refreshes `filePath -> downloadUrl` from installed online plugins (must run off Main). Returns true if the mapping changed. */
    internal fun refreshInstalled(): Boolean {
        lastRefresh.set(System.currentTimeMillis())
        return runCatching {
            val current = LinkedHashMap<String, String>()
            for (p in pluginsOnlineProvider()) {
                val url = p.url?.takeIf { it.isNotBlank() } ?: continue
                current[PluginLoadState.normalizePath(p.filePath)] = url
            }
            var changed = false
            for (existing in fileToUrl.keys.toList()) {
                if (existing !in current) {
                    if (fileToUrl.remove(existing) != null) changed = true
                }
            }
            for ((path, url) in current) {
                if (fileToUrl.put(path, url) != url) changed = true
            }
            changed
        }.getOrDefault(false)
    }

    private fun scheduleRefreshInstalled() {
        val now = System.currentTimeMillis()
        if (now - lastRefresh.get() <= 3_000L) return
        if (!refreshing.compareAndSet(false, true)) return
        lastRefresh.set(now)
        scope.launch {
            try {
                if (refreshInstalled()) {
                    bumpVersion()
                    fetchMissing()
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                refreshing.set(false)
            }
        }
    }

    /** The icon url of the provider [apiName] (null when it has none known) */
    fun iconFor(apiName: String): String? {
        version.intValue // read: redraws when icons arrive
        val api = APIHolder.getApiFromNameNull(apiName) ?: return null
        val plugin = api.sourcePlugin ?: return null
        return iconForFile(plugin)
    }

    /**
     * The icon url of the installed plugin file [filePath]. The Installed page of the extensions lists the plugins from what is on the disk,
     * which has no icon; the repositories know it by the address the plugin was downloaded from.
     */
    fun iconForFile(filePath: String): String? {
        version.intValue // read: redraws when icons arrive
        val norm = PluginLoadState.normalizePath(filePath)
        // a plugin that is not from a repository (a local file) stays unknown: refresh off Main at most every 3 s, never blocking composition
        val url = fileToUrl[norm] ?: fileToUrl[filePath] ?: run {
            scheduleRefreshInstalled()
            return null
        }
        // a plugin installed during this run is not in the icon list yet: the repositories are asked again (not at every draw)
        if (byUrl[url] == null) fetchMissing()
        return byUrl[url]?.let { sharper(it) }
    }

    internal fun putIconForTest(downloadUrl: String, iconUrl: String) {
        byUrl[downloadUrl] = iconUrl
    }

    internal fun resetForTest() {
        byUrl.clear()
        fileToUrl.clear()
        lastRepoFetch.set(0L)
        lastRefresh.set(0L)
        refreshing.set(false)
        fetching.set(false)
        pluginsOnlineProvider = { PluginManager.getPluginsOnline() }
    }

    // https://www.google.com/s2/favicons?domain=example.com&sz=%size%: that service stretches the site's 16 px icon to the size asked for
    // (a blur). The one behind the browser's own tab icons gives the largest real icon of the site, up to 256 px, and a small one only when
    // the site has no more.
    private val s2Favicon = Regex("""^https?://(?:www\.)?google\.com/s2/favicons\?(.*)$""", RegexOption.IGNORE_CASE)

    internal fun sharper(raw: String): String {
        val plain = raw.replace("%size%", "128").replace("%exact_size%", "128")
        val query = s2Favicon.find(plain)?.groupValues?.get(1) ?: return plain
        val param = query.split('&').mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
            .firstOrNull { it.first == "domain" || it.first == "domain_url" } ?: return plain
        val site = runCatching { java.net.URLDecoder.decode(param.second, "UTF-8") }.getOrDefault(param.second)
        val host = site.removePrefix("https://").removePrefix("http://").substringBefore('/').trim()
        if (host.isEmpty() || !host.contains('.')) return plain
        return "https://t3.gstatic.com/faviconV2?client=SOCIAL&type=FAVICON&fallback_opts=TYPE,SIZE,URL&url=https://$host&size=256"
    }
}
