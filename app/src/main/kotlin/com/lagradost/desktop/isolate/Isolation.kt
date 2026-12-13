package com.lagradost.desktop.isolate

import android.util.Log
import kotlinx.coroutines.sync.withPermit
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.sandbox.PluginSandbox
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Which extensions run in the sandbox process (a Windows AppContainer, see [IsolatedHost]) and which run in the app.
 *
 * Automatic (the default): every extension is loaded into the sandbox, whatever it does: a settings page is opened by the app on a click, a video interceptor and
 * the video actions it registers run or stay in the sandbox, a browser view of its own gets a page of the app's browser ([RemoteBrowserHost]) and, when it shows that
 * page in a dialog, a window of the app. What runs in the app, under the Java sandbox of [PluginSandbox] (and the Extensions page says so): an extension the user has
 * marked *Trust* (Settings > General > Security), everything when the sandbox cannot start on this PC, and an extension whose browser the app could not make a page for.
 */
object Isolation {
    private const val TAG = "Isolation"
    private const val PREF = "desktop_extension_isolation"

    enum class Where { Sandbox, App }

    /** An extension that is not loaded because the sandbox cannot start: it would otherwise run in the app, with the rights of the user */
    class Blocked(message: String) : RuntimeException(message)

    private const val FALLBACK = "desktop_sandbox_fallback_in_app"

    /**
     * What happens when the sandbox cannot start (Windows refuses it, its files cannot be read): by default **nothing is run**, because an extension in the app can do to this PC
     * what the user can. The user may allow the app to run them anyway (a weaker Java guard then watches them).
     */
    fun fallbackAllowed(): Boolean = runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).getBoolean(FALLBACK, false) }.getOrDefault(false)

    fun setFallbackAllowed(on: Boolean) {
        runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit().putBoolean(FALLBACK, on).apply() }
    }

    /** The extensions that were not loaded because the sandbox could not start (file -> name) */
    private val blocked = ConcurrentHashMap<String, String>()

    fun blockedNames(): List<String> = blocked.values.distinct().sorted()

    private var lastAnnounced = 0L

    /** The sandbox cannot run [name]: it runs in the app when the user allowed that, else it is not loaded (and the user is told, once in a while) */
    private fun cannotSandbox(path: String, name: String, why: String): Boolean {
        if (fallbackAllowed()) { inApp[path] = why; return false }
        blocked[path] = name
        inApp[path] = "blocked: $why"
        val now = System.currentTimeMillis()
        if (now - lastAnnounced > 120_000) {
            lastAnnounced = now
            runCatching { com.lagradost.desktop.ui.Toasts.show(com.lagradost.desktop.i18n.Tr.f("Extensions are not loaded: the sandbox could not start ({0}). Settings > Advanced > Network and security > Sandbox for extensions.", why.take(140)), true) }
        }
        throw Blocked("$name is not loaded: the sandbox cannot start ($why)")
    }

    /** Why an extension that is not in the sandbox is in the app; the Extensions page shows it */
    private val inApp = ConcurrentHashMap<String, String>()

    fun enabledSetting(): Boolean = System.getProperty("cloudstream.isolation") != "off" && runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).getBoolean(PREF, true) }.getOrDefault(true)

    fun setEnabled(on: Boolean) {
        runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit().putBoolean(PREF, on).apply() }
    }

    // (the list of an earlier version, "desktop_isolation_in_app", held every extension that built a browser view: those run in the sandbox now, so it is not read any more)
    private const val MOVED = "desktop_isolation_in_app_v2"

    /** Extensions found to need the app (by name): the next start loads them into the app at once */
    private fun moved(): Set<String> = runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).getStringSet(MOVED, emptySet()) }.getOrNull().orEmpty()

    private fun remember(name: String) {
        runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit().putStringSet(MOVED, moved() + name.lowercase()).apply() }
    }

    /**
     * An extension in the sandbox turned out to need the app (it builds a browser view of its own, which exists only in the app): it is taken out of the
     * sandbox and loaded into the app, its providers there take over the ones that were in use, and the choice is remembered.
     */
    suspend fun moveToApp(path: String, reason: String) {
        val spec = IsolatedHost.specOf(path) ?: return
        if (!fallbackAllowed()) {
            // the sandbox could not give it the browser page it asked for this time (no Edge WebView2 on this PC, too many pages open at once, a page
            // that failed): only that page fails, the extension stays in the sandbox with everything else it does. It used to be unloaded and
            // remembered as "needs the app", so it was never loaded again, even after the cause was gone: needing a browser is not dangerous.
            Log.w(TAG, "${spec.internalName}: a browser page could not be made ($reason); it stays in the sandbox")
            return
        }
        remember(spec.internalName)
        Log.i(TAG, "${spec.internalName}: moves to the app ($reason)")
        val remote = APIHolder.allProviders.toList().filter { it.sourcePlugin == path }.filterIsInstance<RemoteMainAPI>()
        unload(path)
        inApp[path] = reason
        val loaded = com.lagradost.cloudstream3.plugins.PluginManager.loadPluginFile(com.lagradost.desktop.DesktopBootstrap.activityOrNull() ?: AndroidRuntime.context, File(path), PluginData(spec.internalName, spec.url, true, path, -1))
        if (loaded) {
            val now = APIHolder.allProviders.toList().filter { it.sourcePlugin == path }
            for (r in remote) r.moved = now.firstOrNull { it.name == r.name }
        }
    }

    /** Where the extension with this file runs (null: it is not loaded) */
    fun whereIs(path: String): Where? = when {
        IsolatedHost.owns(path) -> Where.Sandbox
        else -> null
    }

    /** Whether the sandboxed extension of this file has a settings page of its own */
    fun hasSettings(path: String): Boolean = IsolatedHost.hasSettings(path)

    /** The file of the sandboxed extension installed from this address or file (null: it is not in the sandbox) */
    fun sandboxedPathFor(urlOrPath: String): String? = IsolatedHost.pathOfUrl(urlOrPath)

    /**
     * An update of a loaded extension was downloaded to [newFile]: its code is converted (dex to JVM, 1-4 s) BEFORE the old version is unloaded, where it
     * runs (the sandbox, or this app). The swap then finds it converted: the extension was gone for those seconds (~30 s after start, when the update check
     * runs), and a title, search or Home of it failed meanwhile ("This provider does not exist"). Best effort: a failure here is the old wait.
     */
    // three at a time, as extensions load (PluginLoadGate): the update check prepares all its updates at once, a CPU burst in both processes while the window is in use
    private val prepareGate = kotlinx.coroutines.sync.Semaphore(3)

    @Volatile
    internal var sandboxedPathLookup: (String) -> String? = ::sandboxedPathFor

    @Volatile
    internal var workerPrepareHook: suspend (String) -> Unit = { path -> IsolatedHost.prepare(path) }

    @Volatile
    internal var hostPrepareHook: (java.io.File) -> java.io.File = { file -> com.lagradost.desktop.dex.DexCache.jarFor(file) }

    suspend fun prepareUpdate(oldPath: String, newFile: java.io.File) = prepareGate.withPermit {
        val started = System.currentTimeMillis()
        IsolatedHost.beginPrepare()
        try {
            runCatching {
                if (sandboxedPathLookup(oldPath) != null) {
                    workerPrepareHook(newFile.absolutePath)
                } else {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        hostPrepareHook(newFile)
                    }
                }
            }.onFailure { Log.d(TAG, "${newFile.name} not prepared: $it") }
                .onSuccess { Log.i(TAG, "${newFile.name} prepared before the swap in ${System.currentTimeMillis() - started} ms") }
        } finally {
            IsolatedHost.endPrepare()
        }
    }

    private val settingsSessionLock = Any()
    private var settingsOpeningDepth = 0
    private val trackedSettingsDialogs: MutableSet<android.app.Dialog> =
        java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    @Volatile
    internal var onSettingsSessionSync: () -> Unit = { IsolatedHost.notifySettingsChanged() }

    init {
        android.app.Dialog.addLifecycleListener(
            onShown = ::onSettingsDialogShown,
            onDismissed = ::onSettingsDialogDismissed,
        )
    }

    /** True while an extension settings page is opening or any dialog opened during that settings session remains shown. */
    fun isSettingsSessionActive(): Boolean = synchronized(settingsSessionLock) {
        settingsOpeningDepth > 0 || trackedSettingsDialogs.isNotEmpty()
    }

    internal fun onSettingsDialogShown(dialog: android.app.Dialog) {
        synchronized(settingsSessionLock) {
            if (settingsOpeningDepth > 0 || trackedSettingsDialogs.isNotEmpty()) {
                trackedSettingsDialogs.add(dialog)
            }
        }
    }

    internal fun onSettingsDialogDismissed(dialog: android.app.Dialog) {
        val shouldNotify = synchronized(settingsSessionLock) {
            val removed = trackedSettingsDialogs.remove(dialog)
            removed && settingsOpeningDepth == 0 && trackedSettingsDialogs.isEmpty()
        }
        if (shouldNotify) {
            onSettingsSessionSync()
        }
    }

    internal fun resetSettingsSessionForTest() {
        synchronized(settingsSessionLock) {
            settingsOpeningDepth = 0
            trackedSettingsDialogs.clear()
        }
        onSettingsSessionSync = { IsolatedHost.notifySettingsChanged() }
    }

    internal fun runSettingsSession(action: () -> Unit) {
        synchronized(settingsSessionLock) { settingsOpeningDepth++ }
        try {
            runCatching { action() }.onFailure { Log.w(TAG, "settings page: $it") }
        } finally {
            // Posted after action() so any DialogFragment.show() / Handler.post scheduled during open(context)
            // executes first and registers its Dialog before we check whether any dialogs remain open.
            java.awt.EventQueue.invokeLater {
                val shouldNotify = synchronized(settingsSessionLock) {
                    if (settingsOpeningDepth > 0) settingsOpeningDepth--
                    settingsOpeningDepth == 0 && trackedSettingsDialogs.isEmpty()
                }
                if (shouldNotify) {
                    onSettingsSessionSync()
                }
            }
        }
    }

    /**
     * The settings page of an extension in the sandbox. The page is code of the extension that needs the app's window, so it is run in the app: on this click and not
     * before, from a copy of the extension that registers nothing (its search and links stay in the sandbox). What the page saves reaches the sandbox when its dialog closes.
     */
    suspend fun openSettings(context: android.content.Context, path: String): Boolean {
        val plugin = com.lagradost.cloudstream3.plugins.PluginManager.settingsOnlyInstance(context, File(path)) ?: return false
        val open = plugin.openSettings ?: return false
        java.awt.EventQueue.invokeLater {
            runSettingsSession { open(context) }
        }
        return true
    }

    /** The reason an extension of this file runs in the app, or null */
    fun reasonInApp(path: String): String? = inApp[path]

    /**
     * Tries to load [file] into the sandbox. True: it is loaded there and its providers are registered (as [RemoteMainAPI]); nothing of it runs in the
     * app. False: the caller loads it into the app.
     */
    suspend fun tryLoad(file: File, data: PluginData): Boolean {
        val path = file.absolutePath
        inApp.remove(path)
        if (System.getProperty("cloudstream.worker") != null) return false
        blocked.remove(path)
        // record identity so in-app sandbox checks can verify URL/hash without disk or preference lookups
        PluginSandbox.registerPluginIdentity(path, data.internalName, data.url)
        // the user switched the sandbox off, or trusts this extension: it runs in the app, as they decided
        if (!enabledSetting()) { inApp[path] = "sandbox off"; return false }
        if (PluginSandbox.isTrusted(data, file)) { inApp[path] = "trusted"; return false }
        // the sandbox is made of Windows parts (AppContainer); on Linux and macOS extensions run in the app, watched by the Java guard of PluginSandbox
        if (!com.lagradost.desktop.DesktopPlatform.isWindows) { inApp[path] = "the sandbox needs Windows"; return false }
        if (!AppContainerLauncher.available) return cannotSandbox(path, data.internalName, "Windows cannot start it on this PC")
        // found earlier to need the app's own browser: in the app only when the user allows extensions there; else the sandbox is tried again
        if (data.internalName.lowercase() in moved() && fallbackAllowed()) { inApp[path] = "its browser page could not be made"; return false }
        return when (val result = IsolatedHost.loadPlugin(IsolatedHost.Spec(path, data.internalName, data.url, data.version))) {
            is IsolatedHost.Loaded.Providers -> {
                val apis = result.providers.map { RemoteMainAPI(it) }
                for (api in apis) {
                    APIHolder.allProviders.add(api)
                    APIHolder.addPluginMapping(api)
                }
                // the video hosts the extension reads: the app's own lookups find them too (a trailer), the work is done in the sandbox
                for (meta in result.extractors) com.lagradost.cloudstream3.utils.extractorApis.add(RemoteExtractorApi(meta, path))
                Log.i(TAG, "${data.internalName}: in the sandbox, ${apis.size} providers, ${result.extractors.size} extractors")
                true
            }
            is IsolatedHost.Loaded.NeedsApp -> {
                val why = result.reasons.joinToString(", ")
                Log.i(TAG, "${data.internalName}: cannot run in the sandbox ($why)")
                cannotSandbox(path, data.internalName, why)
            }
            is IsolatedHost.Loaded.Failed -> throw IllegalStateException("${data.internalName} did not load in the sandbox: ${result.reason}")
            IsolatedHost.Loaded.Unavailable -> cannotSandbox(path, data.internalName, IsolatedHost.startFailure() ?: "sandbox unavailable")
        }
    }

    /** An extension of the sandbox is unloaded: its providers leave the app's lists */
    suspend fun unload(path: String) {
        IsolatedHost.unloadPlugin(path)
        com.lagradost.cloudstream3.plugins.PluginManager.dropSettingsOnly(path)
        APIHolder.apis.filter { it.sourcePlugin == path }.forEach { APIHolder.removePluginMapping(it) }
        APIHolder.allProviders.withLock { APIHolder.allProviders.removeAll { it.sourcePlugin == path } }
        com.lagradost.cloudstream3.utils.extractorApis.withLock { com.lagradost.cloudstream3.utils.extractorApis.removeAll { it.sourcePlugin == path && it is RemoteExtractorApi } }
        inApp.remove(path)
        blocked.remove(path)
    }
}
