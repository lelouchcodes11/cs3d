package com.lagradost.desktop.net

import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.desktop.core.writeTextAtomic
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Lightweight persisted metadata for a provider so Home and the top selector know installed sources before they finish loading. */
data class CachedProvider(
    val name: String,
    val pluginPath: String,
    val lang: String = "",
    val types: List<String> = emptyList(),
    val hasMainPage: Boolean = true,
)

/** Live snapshot of startup / background extension loading observed by the top bar and extension dropdown. */
data class PluginLoadSnapshot(
    val isLoading: Boolean = false,
    val loadedCount: Int = 0,
    val totalCount: Int = 0,
    val loadingPaths: Set<String> = emptySet(),
    val revision: Int = 0,
    val cachedProviders: List<CachedProvider> = emptyList(),
)

/**
 * Tracks startup extension loading progress and persists a tiny `provider_catalog.json` mapping
 * installed `.cs3` plugin paths to their registered provider names/metadata.
 *
 * This lets:
 * 1. Startup immediately identify and load the previously selected Home extension first.
 * 2. The top-bar extension selector display installed extensions right away with a loading indicator
 *    beside extensions that are still loading, updating live as each finishes.
 */
object PluginLoadState {
    private const val TAG = "PluginLoadState"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheLoaded = AtomicBoolean(false)
    private val persistMutex = Mutex()
    private val persistPending = AtomicBoolean(false)
    private val persistGeneration = AtomicLong(0L)
    private val _state = MutableStateFlow(PluginLoadSnapshot())
    val state: StateFlow<PluginLoadSnapshot> = _state.asStateFlow()

    private fun catalogFile(): File? = runCatching {
        if (!AndroidRuntime.isInitialized) return null
        File(AndroidRuntime.dataDir, "provider_catalog.json")
    }.getOrNull()

    /** Loads the persisted catalog on IO once; safe to call from Compose or background threads. */
    fun initCacheAsync() {
        if (cacheLoaded.get()) return
        scope.launch { loadCacheSync() }
    }

    /** Synchronously reads `provider_catalog.json` if not yet loaded (must be called off Main). */
    fun loadCacheSync() {
        val file = catalogFile() ?: return
        if (!cacheLoaded.compareAndSet(false, true)) return
        val parsed = runCatching {
            if (!file.isFile) return@runCatching emptyList()
            parseCatalog(file.readText())
        }.onFailure {
            Log.w(TAG, "Could not read provider catalog: ${it.message}")
        }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) {
            _state.update { cur ->
                // Merge persisted entries for paths not yet updated by live onPluginFinished() calls so fast startup plugins do not drop the rest of the catalog.
                val existingPaths = cur.cachedProviders.mapTo(HashSet()) { normalizePath(it.pluginPath) }
                val missing = parsed.filter { normalizePath(it.pluginPath) !in existingPaths }
                if (missing.isEmpty()) cur
                else cur.copy(
                    cachedProviders = (cur.cachedProviders + missing).distinctBy { it.name to normalizePath(it.pluginPath) },
                    revision = cur.revision + 1,
                )
            }
        }
    }

    /** Returns persisted `apiName -> pluginPath` hints for prioritizing the previously selected extension on launch. */
    fun cachedHints(): Map<String, String> =
        _state.value.cachedProviders.associate { it.name to it.pluginPath }

    /** Marks the start of startup plugin loading with the set of installed online plugin file paths. */
    fun beginStartupLoad(onlinePaths: Set<String>) {
        val normalized = onlinePaths.mapTo(LinkedHashSet(onlinePaths.size)) { normalizePath(it) }
        _state.update { cur ->
            cur.copy(
                isLoading = normalized.isNotEmpty(),
                loadedCount = 0,
                totalCount = normalized.size,
                loadingPaths = normalized,
                revision = cur.revision + 1,
            )
        }
    }

    /** Called as each individual plugin finishes loading (successfully or not) so the UI updates live. */
    fun onPluginFinished(filePath: String) {
        val norm = normalizePath(filePath)
        val liveForPlugin = snapshotLiveProvidersFor(norm)
        _state.update { cur ->
            val wasPending = norm in cur.loadingPaths
            val remaining = if (wasPending) cur.loadingPaths - norm else cur.loadingPaths
            val nextLoaded = if (wasPending) (cur.loadedCount + 1).coerceAtMost(cur.totalCount) else cur.loadedCount
            val mergedCache = if (liveForPlugin.isNotEmpty()) {
                cur.cachedProviders.filterNot { normalizePath(it.pluginPath) == norm } + liveForPlugin
            } else {
                cur.cachedProviders
            }
            cur.copy(
                isLoading = remaining.isNotEmpty(),
                loadedCount = nextLoaded,
                loadingPaths = remaining,
                revision = cur.revision + 1,
                cachedProviders = mergedCache,
            )
        }
    }

    /** Marks startup online plugin loading complete and persists the reconciled provider catalog off Main. */
    fun finishOnlineLoad() {
        _state.update { cur ->
            cur.copy(
                isLoading = false,
                loadedCount = cur.totalCount,
                loadingPaths = emptySet(),
                revision = cur.revision + 1,
            )
        }
        persistCatalogAsync()
    }

    /** Signals that providers or plugins changed (install, uninstall, Stremio/IPTV sync, clone) so selector recomposes. */
    fun onPluginsChanged() {
        _state.update { cur -> cur.copy(revision = cur.revision + 1) }
        if (PluginManager.loadedOnlinePlugins) {
            persistCatalogAsync()
        }
    }

    private fun snapshotLiveProvidersFor(normalizedPath: String): List<CachedProvider> = runCatching {
        APIHolder.allProviders.toList()
            .filter { api -> api.sourcePlugin?.let { normalizePath(it) == normalizedPath } == true }
            .map { it.toCachedProvider() }
    }.getOrDefault(emptyList())

    private fun persistCatalogAsync() {
        val gen = persistGeneration.get()
        persistPending.set(true)
        scope.launch {
            persistMutex.withLock {
                while (persistPending.getAndSet(false)) {
                    if (persistGeneration.get() != gen) return@withLock
                    try {
                        persistCatalogOnce(gen)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w(TAG, "Could not persist provider catalog: ${t.message}")
                    }
                }
            }
        }
    }

    private fun persistCatalogOnce(gen: Long) {
        val installedPaths = buildSet {
            PluginManager.getPluginsOnline().forEach { add(normalizePath(it.filePath)) }
            PluginManager.getPluginsLocal().forEach { add(normalizePath(it.filePath)) }
        }
        val live = APIHolder.allProviders.toList()
            .filter { !it.sourcePlugin.isNullOrBlank() }
            .map { it.toCachedProvider() }
        val livePaths = live.mapTo(HashSet()) { normalizePath(it.pluginPath) }
        // Keep cached entries for still-installed plugins that haven't registered yet, prune uninstalled ones.
        val retained = _state.value.cachedProviders.filter { entry ->
            val p = normalizePath(entry.pluginPath)
            p in installedPaths && p !in livePaths
        }
        val combined = (live + retained).distinctBy { it.name to normalizePath(it.pluginPath) }
        if (persistGeneration.get() != gen) return
        _state.update { cur ->
            if (cur.cachedProviders == combined) cur
            else cur.copy(cachedProviders = combined, revision = cur.revision + 1)
        }
        if (persistGeneration.get() != gen) return
        catalogFile()?.writeTextAtomic(serializeCatalog(combined))
    }

    private fun MainAPI.toCachedProvider(): CachedProvider = CachedProvider(
        name = name,
        pluginPath = normalizePath(sourcePlugin.orEmpty()),
        lang = lang,
        types = supportedTypes.map { it.name },
        hasMainPage = hasMainPage,
    )

    internal fun normalizePath(path: String): String =
        runCatching { File(path).absolutePath }.getOrDefault(path)

    internal fun serializeCatalog(entries: List<CachedProvider>): String {
        val arr = JSONArray()
        for (e in entries) {
            val obj = JSONObject()
            obj.put("name", e.name)
            obj.put("pluginPath", e.pluginPath)
            obj.put("lang", e.lang)
            obj.put("hasMainPage", e.hasMainPage)
            val typesArr = JSONArray()
            e.types.forEach { typesArr.put(it) }
            obj.put("types", typesArr)
            arr.put(obj)
        }
        return arr.toString()
    }

    internal fun parseCatalog(raw: String): List<CachedProvider> {
        if (raw.isBlank()) return emptyList()
        val arr = JSONArray(raw)
        val out = ArrayList<CachedProvider>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
            val path = obj.optString("pluginPath").takeIf { it.isNotBlank() } ?: continue
            val lang = obj.optString("lang", "")
            val hasMainPage = obj.optBoolean("hasMainPage", true)
            val typesArr = obj.optJSONArray("types")
            val types = buildList {
                if (typesArr != null) {
                    for (j in 0 until typesArr.length()) {
                        typesArr.optString(j).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
            }
            out += CachedProvider(name, normalizePath(path), lang, types, hasMainPage)
        }
        return out
    }

    internal fun resetForTest(snapshot: PluginLoadSnapshot = PluginLoadSnapshot()) {
        persistGeneration.incrementAndGet()
        persistPending.set(false)
        cacheLoaded.set(false)
        _state.value = snapshot
    }
}
