package com.lagradost.cloudstream3.plugins

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Build
import android.os.Environment
import android.util.Log
import android.widget.Toast
import androidx.annotation.WorkerThread
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.fragment.app.FragmentActivity
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.removePluginMapping
import com.lagradost.cloudstream3.AllLanguagesName
import com.lagradost.cloudstream3.AutoDownloadMode
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainAPI.Companion.settingsForProvider
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.MainActivity.Companion.lastError
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.PROVIDER_STATUS_OK
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.mvvm.debugPrint
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.plugins.RepositoryManager.ONLINE_PLUGINS_FOLDER
import com.lagradost.cloudstream3.plugins.RepositoryManager.PREBUILT_REPOSITORIES
import com.lagradost.cloudstream3.plugins.RepositoryManager.downloadPluginToFile
import com.lagradost.cloudstream3.plugins.RepositoryManager.getRepoPlugins
import com.lagradost.cloudstream3.plugins.RepositoryManager.sha256
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiProviderLangSettings
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import com.lagradost.cloudstream3.utils.UiText
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.sanitizeFilename
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.txt
import dalvik.system.PathClassLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.io.InputStreamReader

// Different keys for local and not since local can be removed at any time without app knowing, hence the local are getting rebuilt on every app start
const val PLUGINS_KEY = "PLUGINS_KEY"
const val PLUGINS_KEY_LOCAL = "PLUGINS_KEY_LOCAL"

const val EXTENSIONS_CHANNEL_ID = "cloudstream3.extensions"
const val EXTENSIONS_CHANNEL_NAME = "Extensions"
const val EXTENSIONS_CHANNEL_DESCRIPT = "Extension notification channel"

// Data class for internal storage
@Serializable
data class PluginData(
    @JsonProperty("internalName") @SerialName("internalName") val internalName: String,
    @JsonProperty("url") @SerialName("url") val url: String?,
    @JsonProperty("isOnline") @SerialName("isOnline") val isOnline: Boolean,
    @JsonProperty("filePath") @SerialName("filePath") val filePath: String,
    @JsonProperty("version") @SerialName("version") val version: Int,
) {
    @WorkerThread
    fun toSitePlugin(): SitePlugin {
        return SitePlugin(
            this.filePath,
            PROVIDER_STATUS_OK,
            maxOf(1, version),
            1,
            internalName,
            internalName,
            emptyList(),
            File(this.filePath).name,
            null,
            null,
            null,
            null,
            File(this.filePath).length(),
            // No file hash for local plugins. Local plugins have no use for the hash, and it's expensive to compute.
            null
        )
    }
}

// This is used as a placeholder / not set version
const val PLUGIN_VERSION_NOT_SET = Int.MIN_VALUE

// This always updates
const val PLUGIN_VERSION_ALWAYS_UPDATE = -1

private fun normalizePluginMatchKey(raw: String): String =
    raw.replace("provider", "", ignoreCase = true)
        .lowercase()
        .filter { it.isLetterOrDigit() }

private fun extensionRelTail(path: String): String? =
    path.replace('\\', '/').substringAfterLast("/files/${ONLINE_PLUGINS_FOLDER}/", "").takeIf { it.isNotEmpty() }

internal fun findHomePlugin(
    apiName: String, hint: Map<String, String>?, online: Array<PluginData>, local: () -> Array<PluginData>,
): PluginData? {
    // The hint only prioritizes a known installation. Never load a path from preferences directly.
    val offline by lazy(local)
    val hintedPath = hint?.get(apiName)
        ?: hint?.entries?.firstOrNull { it.key.equals(apiName, ignoreCase = true) }?.value
    if (hintedPath != null) {
        val tail = extensionRelTail(hintedPath)
        fun pathMatches(data: PluginData): Boolean =
            data.filePath == hintedPath || (tail != null && extensionRelTail(data.filePath) == tail)
        online.firstOrNull(::pathMatches)?.let { return it }
        offline.firstOrNull(::pathMatches)?.let { return it }
    }
    fun exactMatches(data: PluginData) = data.internalName.replace("provider", "", ignoreCase = true).equals(apiName, ignoreCase = true)
    online.firstOrNull(::exactMatches)?.let { return it }
    val targetKey = normalizePluginMatchKey(apiName)
    if (targetKey.isNotEmpty()) {
        fun looseMatches(data: PluginData) = normalizePluginMatchKey(data.internalName) == targetKey
        online.firstOrNull(::looseMatches)?.let { return it }
        offline.firstOrNull(::exactMatches)?.let { return it }
        return offline.firstOrNull(::looseMatches)
    }
    return offline.firstOrNull(::exactMatches)
}

object PluginManager {
    // Prevent multiple writes at once
    val lock = Mutex()

    const val TAG = "PluginManager"

    private var hasCreatedNotChanel = false

    /**
     * Store data about the plugin for fetching later
     * */
    private suspend fun setPluginData(data: PluginData) {
        // desktop: the sandbox worker receives PLUGINS_KEY from the host; writing it back per plugin wakes preference listeners needlessly
        if (System.getProperty("cloudstream.worker") != null) return
        // desktop: lock-free fast path when the stored entry already matches (avoids N-way startup mutex contention)
        if (data.isOnline && getPluginsOnline().any { it == data }) return
        if (!data.isOnline && getPluginsLocal().any { it == data }) return
        lock.withLock {
            if (data.isOnline) {
                val plugins = getPluginsOnline()
                // desktop: skip redundant JSON rewrite + WAL append when the stored entry already matches
                if (plugins.any { it == data }) return
                val newPlugins = plugins.filter { it.filePath != data.filePath } + data
                setKey(PLUGINS_KEY, newPlugins)
            } else {
                val plugins = getPluginsLocal()
                if (plugins.any { it == data }) return
                setKey(PLUGINS_KEY_LOCAL, plugins.filter { it.filePath != data.filePath } + data)
            }
        }
    }

    private suspend fun deletePluginData(data: PluginData?) {
        if (data == null) return
        lock.withLock {
            if (data.isOnline) {
                // desktop: by file, not by address: two repositories can list the same .cs3 address, and uninstalling one copy took the other off the list
                val plugins = getPluginsOnline().filter { it.filePath != data.filePath }
                setKey(PLUGINS_KEY, plugins)
            } else {
                val plugins = getPluginsLocal().filter { it.filePath != data.filePath }
                setKey(PLUGINS_KEY_LOCAL, plugins)
            }
        }
    }

    suspend fun deleteRepositoryData(repositoryPath: String) {
        lock.withLock {
            val plugins = getPluginsOnline().filter {
                !it.filePath.contains(repositoryPath)
            }
            val file = File(repositoryPath)
            safe {
                if (file.exists()) file.deleteRecursively()
            }
            setKey(PLUGINS_KEY, plugins)
        }
    }

    /**
     * Deletes all generated oat files which will force Android to recompile the dex extensions.
     * This might fix unrecoverable SIGSEGV exceptions when old oat files are loaded in a new app update.
     */
    fun deleteAllOatFiles(context: Context) {
        File("${context.filesDir}/${ONLINE_PLUGINS_FOLDER}").listFiles()?.forEach { repo ->
            repo.listFiles { file -> file.name == "oat" && file.isDirectory }?.forEach { file ->
                val success = file.deleteRecursively()
                Log.i(TAG, "Deleted oat directory: ${file.absolutePath} Success=$success")
            }
        }
    }


    // desktop: cache parsed + rebased PLUGINS_KEY array keyed by raw JSON string and filesDir path so warm startup & checks avoid O(N^2) JSON parsing and stat calls
    private class OnlinePluginsCache(val rawJson: String, val filesDirPath: String, val plugins: Array<PluginData>)
    @Volatile
    private var onlinePluginsCache: OnlinePluginsCache? = null

    fun getPluginsOnline(): Array<PluginData> {
        val raw = com.lagradost.cloudstream3.utils.DataStore.run {
            com.lagradost.desktop.runtime.AndroidRuntime.context.getSharedPrefs().getString(PLUGINS_KEY, null)
        } ?: return emptyArray()
        val filesDirPath = com.lagradost.desktop.runtime.AndroidRuntime.filesDir().path
        val hit = onlinePluginsCache
        if (hit != null && hit.rawJson == raw && hit.filesDirPath == filesDirPath) {
            return hit.plugins.copyOf()
        }
        val parsed = (getKey<Array<PluginData>>(PLUGINS_KEY) ?: emptyArray()).let { saved ->
            Array(saved.size) { saved[it].rebased() }
        }
        onlinePluginsCache = OnlinePluginsCache(raw, filesDirPath, parsed)
        return parsed.copyOf()
    }

    /**
     * desktop: the path of an extension is saved absolute, so a data folder that was copied or moved (a portable copy, an update unpacked into a
     * new folder next to the old one, a settings backup put back after a re-install) pointed at files of the old place: the extensions were listed
     * but never loaded, and gone with the old folder. What comes after `files/Extensions/` is looked for in this run's data folder instead.
     */
    private fun PluginData.rebased(): PluginData {
        if (!isOnline) return this
        val tail = filePath.replace('\\', '/').substringAfterLast("/files/$ONLINE_PLUGINS_FOLDER/", "")
        if (tail.isEmpty()) return this
        val here = File(com.lagradost.desktop.runtime.AndroidRuntime.filesDir(), "$ONLINE_PLUGINS_FOLDER/$tail")
        // the old file still works when nothing is here yet
        if (here.absolutePath == filePath || (!here.exists() && File(filePath).exists())) return this
        return copy(filePath = here.absolutePath)
    }

    /**
     * desktop: extensions that are listed but whose file is not in the data folder (it was moved without them, or the settings were put back
     * into a fresh folder) are downloaded again from the address they came from, a few at a time.
     * @return how many were downloaded
     */
    /**
     * desktop: extension files that are in the data folder but not in the list of installed extensions (the list was emptied: a sync extension
     * wiping the saved data, older settings put back) are taken back into the list and loaded. The repository page called them "installed" (the file
     * decides that) while "Installed extensions" and the loading at start, which go by the list, had none of them: the only way out was to
     * uninstall everything and install it again.
     * @return how many were taken back
     */
    suspend fun adoptDownloadedPlugins(context: Context, repositoryUrl: String, plugins: List<SitePlugin>): Int {
        val listed = getPluginsOnline()
        val known = listed.map { it.filePath }.toSet()
        var n = 0
        for (p in plugins) {
            val file = getPluginPath(context, p.internalName, repositoryUrl)
            if (!file.exists() || file.absolutePath in known) continue
            // the same extension is installed from another repository: this file is a leftover copy that is never loaded (one name, one copy). Taking it
            // back made a loop on every start with a sync extension (taken back, removed by the sync, kept by WipeGuard, its warning shown): it goes instead
            if (listed.any { it.internalName == p.internalName && File(it.filePath).exists() }) {
                Log.i(TAG, "${p.internalName} of $repositoryUrl is a leftover copy of an extension installed from another repository: its file is removed")
                runCatching { file.delete() }
                continue
            }
            Log.i(TAG, "${p.internalName} is on the disk but not in the list of installed extensions: taken back")
            if (loadPlugin(context, file, PluginData(p.internalName, p.url, true, file.absolutePath, PLUGIN_VERSION_NOT_SET))) n++
        }
        return n
    }

    /** Is there an extension file that the list of installed extensions does not know? (no network needed) */
    fun hasUnlistedFiles(context: Context): Boolean {
        val known = getPluginsOnline().map { it.filePath }.toSet()
        return File("${context.filesDir}/$ONLINE_PLUGINS_FOLDER").listFiles { f -> f.isDirectory }
            ?.any { dir -> dir.listFiles { f -> f.name.endsWith(".cs3") }?.any { it.absolutePath !in known } == true } == true
    }

    /** At the start: when files are unlisted, every repository is asked what its plugins are called and the files are taken back */
    suspend fun adoptUnlistedPlugins(activity: Activity): Int {
        if (!hasUnlistedFiles(activity)) return 0
        var n = 0
        for (repo in RepositoryManager.getRepositories()) {
            val list = runCatching { RepositoryManager.getRepoPlugins(repo)?.map { it.plugin } }.getOrNull() ?: continue
            n += runCatching { adoptDownloadedPlugins(activity, repo.url, list) }.getOrDefault(0)
        }
        return n
    }

    suspend fun downloadMissingPluginFiles(activity: Activity): Int {
        val missing = getPluginsOnline().filter { !it.url.isNullOrBlank() && !File(it.filePath).exists() }
        if (missing.isEmpty()) return 0
        Log.i(TAG, "${missing.size} extension files are missing, downloading them again")
        val gate = kotlinx.coroutines.sync.Semaphore(4)
        val done = java.util.concurrent.atomic.AtomicInteger()
        missing.amap { data ->
            gate.withPermit {
                // one more try: the connection can drop while many files are fetched
                if ((1..2).any { downloadPlugin(activity, data.url!!, null, data.internalName, File(data.filePath), false) }) done.incrementAndGet()
            }
        }
        return done.get()
    }

    fun getPluginsLocal(): Array<PluginData> {
        return getKey<Array<PluginData>>(PLUGINS_KEY_LOCAL) ?: emptyArray()
    }

    private val CLOUD_STREAM_FOLDER =
        Environment.getExternalStorageDirectory().absolutePath + "/Cloudstream3/"

    private val LOCAL_PLUGINS_PATH = CLOUD_STREAM_FOLDER + "plugins"

    var currentlyLoading: String? = null

    // Maps filepath to plugin
    val plugins: MutableMap<String, BasePlugin> =
        LinkedHashMap<String, BasePlugin>()

    // Maps urls to plugin
    val urlPlugins: MutableMap<String, BasePlugin> =
        LinkedHashMap<String, BasePlugin>()

    private val classLoaders: MutableMap<PathClassLoader, BasePlugin> =
        HashMap<PathClassLoader, BasePlugin>()

    /** desktop: the file name of the plugin whose classes [loader] loads (null for the app's own classes) */
    fun pluginFileOfLoader(loader: ClassLoader?): String? = synchronized(classLoaders) { classLoaders.entries.firstOrNull { it.key === loader }?.value?.filename }

    val localPluginsReady = CompletableDeferred<Unit>()
    @Volatile
    var onlinePluginsReady = CompletableDeferred<Unit>()
        private set

    var loadedLocalPlugins = false
        private set(value) {
            field = value
            if (value) localPluginsReady.complete(Unit)
        }

    var loadedOnlinePlugins = false
        internal set(value) {
            field = value
            if (value) onlinePluginsReady.complete(Unit)
        }

    internal fun setOnlineReadinessForTest(
        loaded: Boolean,
        ready: CompletableDeferred<Unit> = CompletableDeferred<Unit>().apply { if (loaded) complete(Unit) },
    ) {
        onlinePluginsReady = ready
        loadedOnlinePlugins = loaded
    }

    private suspend fun maybeLoadPlugin(context: Context, file: File) {
        val name = file.name
        if (file.extension == "zip" || file.extension == "cs3") {
            loadPlugin(
                context,
                file,
                PluginData(name, null, false, file.absolutePath, PLUGIN_VERSION_NOT_SET)
            )
        } else {
            Log.i(TAG, "Skipping invalid plugin file: $file")
        }
    }


    // Helper class for updateAllOnlinePluginsAndLoadThem
    data class OnlinePluginData(
        val savedData: PluginData,
        val onlineData: PluginWrapper,
    ) {
        val isOutdated =
            onlineData.plugin.version > savedData.version || onlineData.plugin.version == PLUGIN_VERSION_ALWAYS_UPDATE
        val isDisabled = onlineData.plugin.status == PROVIDER_STATUS_DOWN

        fun validOnlineData(context: Context): Boolean {
            return getPluginPath(
                context,
                savedData.internalName,
                onlineData.repositoryData.url
            ).absolutePath == savedData.filePath
        }
    }

    // var allCurrentOutDatedPlugins: Set<OnlinePluginData> = emptySet()

    // A single extension can register several providers whose names bear no
    // resemblance to its filename. Remember the last working Home selection.
    private const val HOME_PLUGIN = "desktop_home_plugin"

    internal fun rememberHomePlugin(api: MainAPI) {
        val path = api.sourcePlugin?.takeIf { it.isNotBlank() } ?: return
        if (api.name != com.lagradost.cloudstream3.utils.DataStoreHelper.currentHomePage) return
        val hint = mapOf(api.name to File(path).absolutePath)
        if (getKey<Map<String, String>>(HOME_PLUGIN) != hint) setKey(HOME_PLUGIN, hint)
    }

    suspend fun loadSinglePlugin(context: Context, apiName: String): Boolean {
        // desktop: combine remembered Home hint with persisted provider catalog so any previously loaded extension loads first
        val hints = buildMap {
            putAll(com.lagradost.desktop.net.PluginLoadState.cachedHints())
            getKey<Map<String, String>>(HOME_PLUGIN)?.let(::putAll)
        }
        val saved = findHomePlugin(apiName, hints.takeIf { it.isNotEmpty() }, getPluginsOnline(), ::getPluginsLocal)
            ?: return false
        return try {
            loadPluginNow(context, File(saved.filePath), saved)
        } finally {
            com.lagradost.desktop.net.PluginLoadState.onPluginFinished(saved.filePath)
        }
    }

    /** desktop: loads a user-selected extension immediately ahead of the background startup queue */
    suspend fun prioritizePluginByName(context: Context, apiName: String): Boolean {
        val loaded = loadSinglePlugin(context, apiName)
        if (loaded) com.lagradost.cloudstream3.MainActivity.mainPluginsLoadedEvent.invoke(true)
        return loaded
    }

    /**
     * Needs to be run before other plugin loading because plugin loading can not be overwritten
     * 1. Gets all online data about the downloaded plugins
     * 2. If disabled do nothing
     * 3. If outdated download and load the plugin
     * 4. Else load the plugin normally
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_updateAllOnlinePluginsAndLoadThem(activity: Activity) {
        assertNonRecursiveCallstack()

        // Load all plugins as fast as possible!
        ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(activity)

        // desktop: the update check downloads and converts extensions, which is not urgent and must not compete with the first minutes of use
        kotlinx.coroutines.delay(4_000)

        val urls = (getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            ?: emptyArray()) + PREBUILT_REPOSITORIES

        // desktop: kept per repository: two repositories that list the same .cs3 address kept only the first one's entry, so the copy installed
        // from the second one never matched its own repository and was never updated
        val onlinePlugins = urls.toList().amap {
            getRepoPlugins(it) ?: emptyList()
        }.flatten().distinctBy { it.repositoryData.url to it.plugin.url }

        // Iterates over all offline plugins, compares to remote repo and returns the plugins which are outdated
        val outdatedPlugins = getPluginsOnline().map { savedData ->
            onlinePlugins
                .filter { onlineData -> savedData.internalName == onlineData.plugin.internalName }
                .map { onlineData ->
                    OnlinePluginData(savedData, onlineData)
                }.filter {
                    it.validOnlineData(activity)
                }
        }.flatten().distinctBy { it.savedData.filePath }

        debugPrint {
            "Outdated plugins: ${outdatedPlugins.filter { it.isOutdated }}"
        }

        val updatedPlugins = java.util.Collections.synchronizedList(mutableListOf<String>())
        val updatedPaths = java.util.Collections.synchronizedSet(HashSet<String>())

        outdatedPlugins.amap { pluginData ->
            if (pluginData.isDisabled) {
                //updatedPlugins.add(activity.getString(R.string.single_plugin_disabled, pluginData.onlineData.second.name))
                unloadPlugin(pluginData.savedData.filePath)
            } else if (pluginData.isOutdated) {
                downloadPlugin(
                    activity,
                    pluginData.onlineData.plugin.url,
                    pluginData.onlineData.plugin.fileHash,
                    pluginData.savedData.internalName,
                    File(pluginData.savedData.filePath),
                    true
                ).let { success ->
                    if (success) {
                        updatedPlugins.add(pluginData.onlineData.plugin.name)
                        com.lagradost.desktop.platform.PluginUpdateLog.record(pluginData.onlineData.plugin.name, pluginData.onlineData.plugin.version)
                        updatedPaths.add(File(pluginData.savedData.filePath).absolutePath)
                    }
                }
            }
        }

        main {
            val uitext = txt(R.string.plugins_updated, updatedPlugins.size)
            createNotification(activity, uitext, updatedPlugins)
            /*val navBadge = (activity as MainActivity).binding?.navRailView?.getOrCreateBadge(R.id.navigation_settings)
            navBadge?.isVisible = true
            navBadge?.number = 5*/
        }

        // ioSafe {
        afterPluginsLoadedEvent.invoke(false)
        // desktop: Home already shows the extension that was just updated (it loaded with the old version): it loads again with the new one
        val home = com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(com.lagradost.cloudstream3.utils.DataStoreHelper.currentHomePage)
        if (home?.sourcePlugin != null && File(home.sourcePlugin!!).absolutePath in updatedPaths) {
            Log.i(TAG, "${home.name} was updated while Home showed it: Home loads again")
            com.lagradost.cloudstream3.MainActivity.reloadHomeEvent.invoke(true)
        }
        // }

        Log.i(TAG, "Plugin update done!")
    }

    /**
     * Automatically download plugins not yet existing on local
     * 1. Gets all online data from online plugins repo
     * 2. Fetch all not downloaded plugins
     * 3. Download them and reload plugins
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_downloadNotExistingPluginsAndLoad(
        activity: Activity,
        mode: AutoDownloadMode
    ) {
        assertNonRecursiveCallstack()

        val newDownloadPlugins = java.util.Collections.synchronizedList(mutableListOf<String>())
        val urls = (getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            ?: emptyArray()) + PREBUILT_REPOSITORIES
        val onlinePlugins = urls.toList().amap {
            getRepoPlugins(it)?.toList() ?: emptyList()
        }.flatten().distinctBy { it.plugin.url }

        val providerLang = activity.getApiProviderLangSettings()
        //Log.i(TAG, "providerLang => ${providerLang.toJson()}")

        // Iterate online repos and returns not downloaded plugins
        val notDownloadedPlugins = onlinePlugins.mapNotNull { onlineData ->
            val sitePlugin = onlineData.plugin
            val tvtypes = sitePlugin.tvTypes ?: listOf()

            //Don't include empty urls
            if (sitePlugin.url.isBlank()) {
                return@mapNotNull null
            }
            if (sitePlugin.repositoryUrl.isNullOrBlank()) {
                return@mapNotNull null
            }

            //Omit already existing plugins
            if (getPluginPath(activity, sitePlugin.internalName, onlineData.repositoryData.url).exists()) {
                Log.i(TAG, "Skip > ${sitePlugin.internalName}")
                return@mapNotNull null
            }

            //Omit non-NSFW if mode is set to NSFW only
            if (mode == AutoDownloadMode.NsfwOnly) {
                if (!tvtypes.contains(TvType.NSFW.name)) {
                    return@mapNotNull null
                }
            }
            //Omit NSFW, if disabled
            if (!settingsForProvider.enableAdult) {
                if (tvtypes.contains(TvType.NSFW.name)) {
                    return@mapNotNull null
                }
            }

            //Omit lang not selected on language setting
            if (mode == AutoDownloadMode.FilterByLang) {
                val lang = sitePlugin.language ?: return@mapNotNull null
                //If set to 'universal', don't skip any language
                if (!providerLang.contains(AllLanguagesName) && !providerLang.contains(lang)) {
                    return@mapNotNull null
                }
                //Log.i(TAG, "sitePlugin lang => $lang")
            }

            val savedData = PluginData(
                url = sitePlugin.url,
                internalName = sitePlugin.internalName,
                isOnline = true,
                filePath = "",
                version = sitePlugin.version
            )
            OnlinePluginData(savedData, onlineData)
        }
        //Log.i(TAG, "notDownloadedPlugins => ${notDownloadedPlugins.toJson()}")

        notDownloadedPlugins.amap { pluginData ->
            downloadPlugin(
                activity,
                pluginData.onlineData.plugin.url,
                pluginData.onlineData.plugin.fileHash,
                pluginData.savedData.internalName,
                pluginData.onlineData.repositoryData.url,
                !pluginData.isDisabled
            ).let { success ->
                if (success)
                    newDownloadPlugins.add(pluginData.onlineData.plugin.name)
            }
        }

        main {
            val uitext = txt(R.string.plugins_downloaded, newDownloadPlugins.size)
            createNotification(activity, uitext, newDownloadPlugins)
        }

        // ioSafe {
        afterPluginsLoadedEvent.invoke(false)
        // }

        Log.i(TAG, "Plugin download done!")
    }

    @Throws
    private fun assertNonRecursiveCallstack() {
        if (Thread.currentThread().stackTrace.any { it.methodName == "loadPlugin" }) {
            throw Error("You tried to call a function that will recursively call loadPlugin, this will cause crashes or memory leaks. Do not do this, there is better ways to implement the feature than reloading plugins. Are you sure you read the compile error or docs?")
        }
    }

    /**
     * Use updateAllOnlinePluginsAndLoadThem
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(context: Context) {
        assertNonRecursiveCallstack()

        var cancelled = false
        try {
            currentCoroutineContext().ensureActive()

            // desktop: files that are not in this data folder are fetched first
            (context as? Activity)?.let { act ->
                try {
                    downloadMissingPluginFiles(act)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError(e)
                }
            }

            // desktop: skip already-loaded extensions (like the prioritized Home extension), load pinned ones first, and report live progress
            val allOnline = getPluginsOnline().toList()
            val pending = allOnline.filter { pluginData ->
                val path = File(pluginData.filePath).absolutePath
                val already = synchronized(plugins) { plugins.containsKey(path) } ||
                    com.lagradost.desktop.isolate.IsolatedHost.owns(path)
                if (already) {
                    com.lagradost.desktop.net.PluginLoadState.onPluginFinished(path)
                }
                !already
            }.sortedBy { pluginData ->
                val base = pluginData.internalName.replace("provider", "", ignoreCase = true)
                minOf(
                    com.lagradost.desktop.net.ExtensionPriority.rank(pluginData.internalName),
                    com.lagradost.desktop.net.ExtensionPriority.rank(base),
                )
            }
            pending.amap { pluginData ->
                try {
                    loadPlugin(
                        context,
                        File(pluginData.filePath),
                        pluginData
                    )
                } finally {
                    com.lagradost.desktop.net.PluginLoadState.onPluginFinished(pluginData.filePath)
                }
            }
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            if (!cancelled) {
                loadedOnlinePlugins = true
                com.lagradost.desktop.net.PluginLoadState.finishOnlineLoad()
                afterPluginsLoadedEvent.invoke(false)
            }
        }
    }

    /**
     * Reloads all local plugins and forces a page update, used for hot reloading with deployWithAdb
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_hotReloadAllLocalPlugins(activity: FragmentActivity?) {
        assertNonRecursiveCallstack()

        Log.d(TAG, "Reloading all local plugins!")
        if (activity == null) return
        getPluginsLocal().forEach {
            unloadPlugin(it.filePath)
        }
        ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllLocalPlugins(activity, true)
    }

    /**
     * @param forceReload see afterPluginsLoadedEvent, basically a way to load all local plugins
     * and reload all pages even if they are previously valid
     *
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllLocalPlugins(context: Context, forceReload: Boolean) {
        assertNonRecursiveCallstack()

        val dir = File(LOCAL_PLUGINS_PATH)

        if (!dir.exists()) {
            val res = dir.mkdirs()
            if (!res) {
                Log.w(TAG, "Failed to create local directories")
                // We have tried to load local plugins, but exit early.
                // This needs to be true to prevent the downloader waiting for plugins.
                loadedLocalPlugins = true
                return
            }
        }

        val sortedPlugins = dir.listFiles()
        // Always sort plugins alphabetically for reproducible results

        Log.d(TAG, "Files in '${LOCAL_PLUGINS_PATH}' folder: ${sortedPlugins?.size}")

        // Use app-specific external files directory and copy the file there.
        // We have to do this because on Android 14+, it otherwise gives SecurityException
        // due to dex files and setReadOnly seems to have no effect unless it it here.
        val pluginDirectory = File(context.getExternalFilesDir(null), "plugins")
        if (!pluginDirectory.exists()) {
            pluginDirectory.mkdirs() // Ensure the plugins directory exists
        }

        // Make sure all local plugins are fully refreshed.
        removeKey(PLUGINS_KEY_LOCAL)

        sortedPlugins?.sortedBy { it.name }?.amap { file ->
            try {
                val destinationFile = File(pluginDirectory, file.name)

                // Only copy the file if the destination file doesn't exist or if it
                // has been modified (check file length and modification time).
                if (!destinationFile.exists() ||
                    destinationFile.length() != file.length() ||
                    destinationFile.lastModified() != file.lastModified()
                ) {

                    // Copy the file to the app-specific plugin directory
                    file.copyTo(destinationFile, overwrite = true)

                    // After copying, set the destination file's modification time
                    // to match the source file. We do this for performance so that we
                    // can check the modification time and not make redundant writes.
                    destinationFile.setLastModified(file.lastModified())
                }

                // Load the plugin after it has been copied
                maybeLoadPlugin(context, destinationFile)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to copy the file")
                logError(t)
            }
        }

        loadedLocalPlugins = true
        afterPluginsLoadedEvent.invoke(forceReload)
    }

    /** @return true if safe mode is enabled in any possible way. */
    fun isSafeMode(): Boolean {
        return checkSafeModeFile() || lastError != null
    }

    /**
     * This can be used to override any extension loading to fix crashes!
     * @return true if safe mode file is present
     **/
    fun checkSafeModeFile(): Boolean {
        return safe {
            val folder = File(CLOUD_STREAM_FOLDER)
            if (!folder.exists()) return@safe false
            val files = folder.listFiles { _, name ->
                name.equals("safe", ignoreCase = true)
            }
            files?.any()
        } ?: false
    }

    /**
     * @return True if successful, false if not
     * */
    private suspend fun loadPlugin(context: Context, file: File, data: PluginData): Boolean =
        PluginLoadGate.limit.withPermit { loadPluginNow(context, file, data) }

    /** The sandbox process (see ExtensionWorker) loads its extensions with this: it does nothing else, so no gate and no second sandbox */
    suspend fun loadPluginFile(context: Context, file: File, data: PluginData): Boolean = loadPluginNow(context, file, data)

    /**
     * Reads `manifest.json` directly from a `.cs3` ZIP archive without constructing a [PathClassLoader]
     * (which would eagerly trigger [com.lagradost.desktop.dex.DexCache.jarFor] on the host).
     */
    internal fun readManifestFromArchive(file: File): BasePlugin.Manifest? {
        java.util.zip.ZipFile(file).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: return null
            zip.getInputStream(entry).use { stream ->
                InputStreamReader(stream, Charsets.UTF_8).use { reader ->
                    return parseJson<BasePlugin.Manifest>(reader.readText())
                }
            }
        }
    }

    @Volatile
    internal var pathClassLoaderFactory: (String, ClassLoader) -> PathClassLoader = { path, parent ->
        PathClassLoader(path, parent)
    }

    @Volatile
    internal var tryLoadPlugin: suspend (File, PluginData) -> Boolean = { file, data ->
        com.lagradost.desktop.isolate.Isolation.tryLoad(file, data)
    }

    /** desktop: coalesces concurrent loads of the same plugin file (e.g. user priority click racing startup bulk load) */
    private val inFlightLoads = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private suspend fun loadPluginNow(context: Context, file: File, data: PluginData): Boolean {
        val filePath = file.absolutePath
        val mine = CompletableDeferred<Boolean>()
        val existing = inFlightLoads.putIfAbsent(filePath, mine)
        if (existing != null) return existing.await()
        try {
            val result = loadPluginNowInner(context, file, data)
            mine.complete(result)
            return result
        } catch (t: Throwable) {
            mine.complete(false)
            throw t
        } finally {
            inFlightLoads.remove(filePath, mine)
        }
    }

    private suspend fun loadPluginNowInner(context: Context, file: File, data: PluginData): Boolean {
        val fileName = file.nameWithoutExtension
        val filePath = file.absolutePath
        currentlyLoading = fileName
        Log.i(TAG, "Loading plugin: $data")
        // desktop: extensions are untrusted code; from the first one on, the sandbox watches what they do (Settings > General > Security)
        com.lagradost.desktop.sandbox.PluginSandbox.ensureInstalled()

        var loader: PathClassLoader? = null
        var loaderRegistered = false
        return try {
            // Desktop: upstream marks the file read-only here (Android 14 dynamic code loading rule).
            // That is not needed on desktop and would prevent replacing the file on Windows.

            val manifest = readManifestFromArchive(file) ?: run {
                Log.e(TAG, "Failed to load plugin  $fileName: No manifest found")
                return false
            }

            val name: String = manifest.name ?: "NO NAME".also {
                Log.d(TAG, "No manifest name for ${data.internalName}")
            }
            val version: Int = manifest.version ?: PLUGIN_VERSION_NOT_SET.also {
                Log.d(TAG, "No manifest version for ${data.internalName}")
            }

            // Sets with the proper version
            setPluginData(data.copy(version = version))

            if (plugins.containsKey(filePath) || com.lagradost.desktop.isolate.IsolatedHost.owns(filePath)) {
                Log.i(TAG, "Plugin with name $name already exists")
                return true
            }


            // desktop: two repositories can offer the same extension (VegaMovies is in two of them). Both would register an API of the same name: the Home
            // list shows it twice and a title page may be loaded by one and its links by the other. One is kept, the one with the higher version.
            val twinKey = data.internalName.lowercase()
            var twinToUnload: String? = null
            val skip = synchronized(loadedMeta) {
                val twin = loadedMeta.entries.firstOrNull { it.key != filePath && it.value.first == twinKey }
                if (twin != null && twin.value.second >= version) {
                    true
                } else {
                    if (twin != null) { twinToUnload = twin.key; loadedMeta.remove(twin.key) }
                    loadedMeta[filePath] = twinKey to version
                    false
                }
            }
            if (skip) {
                Log.w(TAG, "Plugin ${data.internalName} from ${data.url} is not loaded: another repository's copy of it is (same name, same or newer version)")
                return true
            }
            twinToUnload?.let { unloadPlugin(it) }

            // desktop: the extension runs in the sandbox process (a Windows AppContainer) when it can; none of its code is loaded into the app then
            if (tryLoadPlugin(file, data.copy(version = version))) {
                // desktop: repository installers in the sandbox cannot update the host's list.
                com.lagradost.desktop.net.RepositoryIndex.onAdded(data.url)
                Log.i(TAG, "Loaded plugin ${data.internalName} into the sandbox")
                return true
            }

            val pluginClassName = manifest.pluginClassName
                ?: throw IllegalStateException("Missing pluginClassName in manifest.json of $filePath")
            com.lagradost.desktop.DesktopBootstrap.ensurePluginCryptoProvider()
            val createdLoader = pathClassLoaderFactory(filePath, context.classLoader)
            loader = createdLoader

            @Suppress("UNCHECKED_CAST")
            val pluginClass: Class<*> =
                createdLoader.loadClass(pluginClassName) as Class<out BasePlugin?>
            val pluginInstance: BasePlugin =
                pluginClass.getDeclaredConstructor().newInstance() as BasePlugin

            pluginInstance.filename = file.absolutePath
            if (manifest.requiresResources) {
                Log.d(TAG, "Loading resources for ${data.internalName}")
                // based on https://stackoverflow.com/questions/7483568/dynamic-resource-loading-from-other-apk
                val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
                val addAssetPath =
                    AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                addAssetPath.invoke(assets, file.absolutePath)

                @Suppress("DEPRECATION")
                (pluginInstance as? Plugin)?.resources = Resources(
                    assets,
                    context.resources.displayMetrics,
                    context.resources.configuration
                )
            }
            synchronized(plugins) {
                plugins[filePath] = pluginInstance
            }
            synchronized(classLoaders) {
                classLoaders[createdLoader] = pluginInstance
                loaderRegistered = true
            }
            synchronized(urlPlugins) {
                urlPlugins[data.url ?: filePath] = pluginInstance
            }
            if (pluginInstance is Plugin) {
                pluginInstance.load(context)
            } else {
                pluginInstance.load()
            }
            Log.i(TAG, "Loaded plugin ${data.internalName} successfully")
            true
        } catch (e: Throwable) {
            // desktop: a failed load must not suppress a working copy in another repository.
            synchronized(loadedMeta) { loadedMeta.remove(filePath) }
            if (e is com.lagradost.desktop.isolate.Isolation.Blocked) {
                // the sandbox cannot start and the user did not allow the app to run extensions itself: one message for all of them was shown by the sandbox
                Log.w(TAG, e.message ?: "not loaded: the sandbox cannot start")
            } else {
                Log.e(TAG, "Failed to load $file: ${Log.getStackTraceString(e)}")
                showToast(
                    // context.getActivity(), // we are not always on the main thread
                    context.getString(R.string.plugin_load_fail).format(fileName),
                    Toast.LENGTH_LONG
                )
            }
            false
        } finally {
            if (!loaderRegistered) {
                runCatching { loader?.close() }
            }
            currentlyLoading = null
        }
    }

    private val settingsOnly = HashMap<String, Plugin>()
    private val settingsOnlyLock = Any()

    sealed class SettingsOnlyResult {
        data class Loaded(val plugin: Plugin) : SettingsOnlyResult()
        data class Skipped(val reason: String) : SettingsOnlyResult()
        data class Failed(val error: Throwable) : SettingsOnlyResult()
    }

    /**
     * A copy of an extension that runs in the sandbox, made in the app only to show its settings page (code that needs the app's window): its `load` runs with nothing registered, so
     * its providers, extractors and actions exist only in the sandbox. Distinguishes [BasePlugin] extensions (which cannot declare settings pages) from real load failures.
     */
    suspend fun settingsOnlyInstanceResult(context: Context, file: File): SettingsOnlyResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val path = file.absolutePath
        synchronized(settingsOnly) { settingsOnly[path] }?.let { return@withContext SettingsOnlyResult.Loaded(it) }
        var loader: PathClassLoader? = null
        var loaderRegistered = false
        try {
            val manifest = readManifestFromArchive(file)
                ?: return@withContext SettingsOnlyResult.Failed(IllegalStateException("Missing manifest.json in $path"))
            val className = manifest.pluginClassName
                ?: return@withContext SettingsOnlyResult.Failed(IllegalStateException("Missing pluginClassName in manifest.json of $path"))
            com.lagradost.desktop.DesktopBootstrap.ensurePluginCryptoProvider()
            val createdLoader = pathClassLoaderFactory(path, context.classLoader)
            loader = createdLoader
            val raw = createdLoader.loadClass(className).getDeclaredConstructor().newInstance()
            if (raw is BasePlugin && raw !is Plugin) {
                return@withContext SettingsOnlyResult.Skipped("BasePlugin does not support settings pages")
            }
            val instance = raw as? Plugin
                ?: return@withContext SettingsOnlyResult.Failed(ClassCastException("${raw.javaClass.name} does not extend Plugin or BasePlugin"))
            instance.filename = path
            if (manifest.requiresResources) {
                val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
                AssetManager::class.java.getMethod("addAssetPath", String::class.java).invoke(assets, path)
                @Suppress("DEPRECATION")
                instance.resources = Resources(assets, context.resources.displayMetrics, context.resources.configuration)
            }
            synchronized(classLoaders) {
                classLoaders[createdLoader] = instance
                loaderRegistered = true
            }
            synchronized(settingsOnlyLock) {
                val previousSuppressed = BasePlugin.registrationSuppressed
                BasePlugin.registrationSuppressed = true
                try { instance.load(context) } finally { BasePlugin.registrationSuppressed = previousSuppressed }
            }
            synchronized(settingsOnly) { settingsOnly[path] = instance }
            SettingsOnlyResult.Loaded(instance)
        } catch (t: Throwable) {
            Log.e(TAG, "settings page of $path: ${Log.getStackTraceString(t)}")
            SettingsOnlyResult.Failed(t)
        } finally {
            if (!loaderRegistered) {
                runCatching { loader?.close() }
            }
        }
    }

    /**
     * A copy of an extension that runs in the sandbox, made in the app only to show its settings page (code that needs the app's window): its `load` runs with nothing registered, so
     * its providers, extractors and actions exist only in the sandbox. Null when the file cannot be loaded or is a [BasePlugin] without settings pages.
     */
    suspend fun settingsOnlyInstance(context: Context, file: File): Plugin? =
        (settingsOnlyInstanceResult(context, file) as? SettingsOnlyResult.Loaded)?.plugin

    /** The extension was updated or removed: the next settings page is made from the new file */
    fun dropSettingsOnly(path: String) {
        val dropped = synchronized(settingsOnly) { settingsOnly.remove(path) } ?: return
        val toClose = ArrayList<PathClassLoader>(1)
        synchronized(classLoaders) {
            val it = classLoaders.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value === dropped) {
                    toClose += e.key
                    it.remove()
                }
            }
        }
        for (loader in toClose) runCatching { loader.close() }
    }

    /** desktop: file path -> (lower case internal name, version) of the loaded online and local plugins, to keep two copies of one extension from both loading */
    private val loadedMeta = LinkedHashMap<String, Pair<String, Int>>()

    fun unloadPlugin(absolutePath: String) {
        Log.i(TAG, "Unloading plugin: $absolutePath")
        synchronized(loadedMeta) { loadedMeta.remove(absolutePath) }
        if (com.lagradost.desktop.isolate.IsolatedHost.owns(absolutePath)) {
            kotlinx.coroutines.runBlocking { com.lagradost.desktop.isolate.Isolation.unload(absolutePath) }
            com.lagradost.desktop.net.PluginLoadState.onPluginsChanged()
            return
        }
        val plugin = plugins[absolutePath]
        if (plugin == null) {
            Log.w(TAG, "Couldn't find plugin $absolutePath")
            return
        }

        try {
            plugin.beforeUnload()
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to run beforeUnload $absolutePath: ${Log.getStackTraceString(e)}")
        }

        // remove all registered apis
        APIHolder.apis.filter { api -> api.sourcePlugin == plugin.filename }.forEach {
            removePluginMapping(it)
        }

        APIHolder.allProviders.withLock {
            APIHolder.allProviders.removeAll { provider -> provider.sourcePlugin == plugin.filename }
        }

        extractorApis.withLock {
            extractorApis.removeAll { provider -> provider.sourcePlugin == plugin.filename }
        }

        VideoClickActionHolder.allVideoClickActions.withLock {
            VideoClickActionHolder.allVideoClickActions.removeAll { action -> action.sourcePlugin == plugin.filename }
        }

        val toClose = ArrayList<PathClassLoader>(1)
        synchronized(classLoaders) {
            val it = classLoaders.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value == plugin) {
                    toClose += e.key
                    it.remove()
                }
            }
        }
        for (loader in toClose) runCatching { loader.close() }

        synchronized(plugins) {
            plugins.remove(absolutePath)
        }

        synchronized(urlPlugins) {
            urlPlugins.values.removeIf { v -> v == plugin }
        }
        com.lagradost.desktop.net.PluginLoadState.onPluginsChanged()
    }

    /**
     * Spits out a unique and safe filename based on name.
     * Used for repo folders (using repo url) and plugin file names (using internalName)
     * */
    fun getPluginSanitizedFileName(name: String): String {
        return sanitizeFilename(
            name,
            true
        ) + "." + name.hashCode()
    }

    /**
     * This should not be changed as it is used to also detect if a plugin is installed!
     **/
    fun getPluginPath(
        context: Context,
        internalName: String,
        repositoryUrl: String
    ): File {
        val folderName = getPluginSanitizedFileName(repositoryUrl) // Guaranteed unique
        val fileName = getPluginSanitizedFileName(internalName)
        return File("${context.filesDir}/${ONLINE_PLUGINS_FOLDER}/${folderName}/$fileName.cs3")
    }

    suspend fun downloadPlugin(
        activity: Activity,
        pluginUrl: String,
        pluginHash: String?,
        internalName: String,
        repositoryUrl: String,
        loadPlugin: Boolean
    ): Boolean {
        val file = getPluginPath(activity, internalName, repositoryUrl)
        return downloadPlugin(activity, pluginUrl, pluginHash, internalName, file, loadPlugin)
    }

    suspend fun downloadPlugin(
        activity: Activity,
        pluginUrl: String,
        pluginHash: String?,
        internalName: String,
        file: File,
        loadPlugin: Boolean,
    ): Boolean =
        // desktop: one download of a file at a time. "Install" on a card and "Install all" (or the update check) at once both loaded the extension
        // into the app before either saw the other's copy: its sources were listed twice on Home until the next start
        downloadLocks.computeIfAbsent(file.absolutePath) { Mutex() }.withLock {
            downloadPluginLocked(activity, pluginUrl, pluginHash, internalName, file, loadPlugin)
        }

    private val downloadLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private suspend fun downloadPluginLocked(
        activity: Activity,
        pluginUrl: String,
        pluginHash: String?,
        internalName: String,
        file: File,
        loadPlugin: Boolean,
    ): Boolean {
        try {
            Log.d(TAG, "Downloading plugin: $pluginUrl to ${file.absolutePath}")
            // The plugin file needs to be salted with the repository url hash as to allow multiple repositories with the same internal plugin names
            val updating = file.exists()
            val newFile = downloadPluginToFile(activity, pluginUrl, file, pluginHash) ?: return false

            val data = PluginData(
                internalName,
                pluginUrl,
                true,
                newFile.absolutePath,
                PLUGIN_VERSION_NOT_SET
            )

            return if (loadPlugin) {
                // desktop: the new version's code is converted while the old one still serves (see Isolation.prepareUpdate), and the old one is
                // unloaded only once a loading slot is held: it waited for one after the unload (3 s, with several updates at once)
                // desktop: first installs have no live copy to swap. Converting large bundles
                // in the host as well as the worker wastes time and memory.
                if (updating) com.lagradost.desktop.isolate.Isolation.prepareUpdate(file.absolutePath, newFile)
                PluginLoadGate.limit.withPermit {
                    if (updating) unloadPlugin(file.absolutePath)
                    val loaded = loadPluginNow(activity, newFile, data)
                    // desktop: the Install button checks file existence. Leave a failed first
                    // install retryable, without removing a previously installed extension.
                    if (!loaded && !updating && newFile.delete()) deletePluginData(data)
                    loaded
                }
            } else {
                setPluginData(data)
                true
            }
        } catch (e: Exception) {
            logError(e)
            return false
        }
    }

    suspend fun deletePlugin(file: File): Boolean {
        val list =
            (getPluginsLocal() + getPluginsOnline()).filter { it.filePath == file.absolutePath }

        return try {
            if (File(file.absolutePath).delete()) {
                unloadPlugin(file.absolutePath)
                list.forEach { deletePluginData(it) }
                return true
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * DO NOT USE THIS IN A PLUGIN! It may case an infinite recursive loop lagging or crashing everyone's devices.
     * If you use it from a plugin, do not expect a stable jvmName, SO DO NOT USE IT!
     */
    @Suppress("FunctionName")
    @InternalAPI
    @Throws
    suspend fun ___DO_NOT_CALL_FROM_A_PLUGIN_manuallyReloadAndUpdatePlugins(activity: Activity) {
        assertNonRecursiveCallstack()

        showToast(activity.getString(R.string.starting_plugin_update_manually), Toast.LENGTH_LONG)

        ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(activity)

        val urls = (getKey<Array<RepositoryData>>(REPOSITORIES_KEY)
            ?: emptyArray()) + PREBUILT_REPOSITORIES
        val onlinePlugins = urls.toList().amap {
            getRepoPlugins(it) ?: emptyList()
        }.flatten().distinctBy { it.repositoryData.url to it.plugin.url }

        val allPlugins = getPluginsOnline().flatMap { savedData ->
            onlinePlugins
                .filter { it.plugin.internalName == savedData.internalName }
                .mapNotNull { onlineData ->
                    OnlinePluginData(savedData, onlineData).takeIf { it.validOnlineData(activity) }
                }
        }.distinctBy { it.savedData.filePath }

        val updatedPlugins = java.util.Collections.synchronizedList(mutableListOf<String>())

        allPlugins.amap { pluginData ->
            if (pluginData.isDisabled) {
                Log.e(
                    "PluginManager",
                    "Unloading disabled plugin: ${pluginData.onlineData.plugin.name}"
                )
                unloadPlugin(pluginData.savedData.filePath)
            } else {
                // desktop: the file was deleted before the new one was downloaded, so "Update all" without a connection (or a repository that answered
                // with an error) removed every installed extension; the download replaces the file only once the new one is complete and checked
                val existingFile = File(pluginData.savedData.filePath)

                if (downloadPlugin(
                        activity,
                        pluginData.onlineData.plugin.url,
                        pluginData.onlineData.plugin.fileHash,
                        pluginData.savedData.internalName,
                        existingFile,
                        true
                    )
                ) {
                    updatedPlugins.add(pluginData.onlineData.plugin.name)
                    com.lagradost.desktop.platform.PluginUpdateLog.record(pluginData.onlineData.plugin.name, pluginData.onlineData.plugin.version)
                }
            }
        }.also {
            main {
                val message = if (updatedPlugins.isNotEmpty()) {
                    activity.getString(R.string.plugins_updated_manually, updatedPlugins.size)
                } else {
                    activity.getString(R.string.no_plugins_updated_manually)
                }
                showToast(message, Toast.LENGTH_LONG)

                val notificationText = UiText.StringResource(
                    R.string.plugins_updated_manually,
                    listOf(updatedPlugins.size)
                )
                createNotification(activity, notificationText, updatedPlugins)

            }
        }

        afterPluginsLoadedEvent.invoke(false)

        Log.i("PluginManager", "Plugin update done!")
    }

    private fun Context.createNotificationChannel() {
        hasCreatedNotChanel = true
        // Create the NotificationChannel, but only on API 26+ because
        // the NotificationChannel class is new and not in the support library
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = EXTENSIONS_CHANNEL_NAME //getString(R.string.channel_name)
            val descriptionText =
                EXTENSIONS_CHANNEL_DESCRIPT//getString(R.string.channel_description)
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(EXTENSIONS_CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            // Register the channel with the system
            val notificationManager: NotificationManager =
                this.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(
        context: Context,
        uitext: UiText,
        extensions: List<String>
    ): Notification? {
        try {

            if (extensions.isEmpty()) return null

            val content = extensions.joinToString(", ")
//        main { // DON'T WANT TO SLOW IT DOWN
            val builder = NotificationCompat.Builder(context, EXTENSIONS_CHANNEL_ID)
                .setAutoCancel(false)
                .setColorized(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setColor(context.colorFromAttribute(R.attr.colorPrimary))
                .setContentTitle(uitext.asString(context))
                //.setContentTitle(context.getString(title, extensionNames.size))
                .setSmallIcon(R.drawable.ic_baseline_extension_24)
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(content)
                )
                .setContentText(content)

            if (!hasCreatedNotChanel) {
                context.createNotificationChannel()
            }

            val notification = builder.build()
            // notificationId is a unique int for each notification that you must define
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                NotificationManagerCompat.from(context)
                    .notify((System.currentTimeMillis() / 1000).toInt(), notification)
            }
            return notification
        } catch (e: Exception) {
            logError(e)
            return null
        }
    }
}
