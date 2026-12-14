package com.lagradost.desktop

import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import com.google.android.material.snackbar.Snackbar
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.initAll
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey as appGetKey
import com.lagradost.cloudstream3.APIHolder
import kotlin.reflect.full.createInstance
import kotlinx.coroutines.sync.withLock
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiDubstatusSettings
import com.lagradost.cloudstream3.utils.AppContextUtils.isNetworkAvailable
import com.lagradost.cloudstream3.utils.AppContextUtils.loadCache
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.AppContextUtils.updateHasTrailers
import com.lagradost.cloudstream3.utils.BackupUtils.setUpBackup
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStore.removeKey
import com.lagradost.cloudstream3.utils.DataStoreHelper.migrateResumeWatching
import com.lagradost.cloudstream3.utils.SnackbarHelper.showSnackbar
import com.lagradost.cloudstream3.utils.USER_SELECTED_HOMEPAGE_API
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.safefile.SafeFile
import com.lagradost.cloudstream3.AutoDownloadMode
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.CommonActivity.updateLocale
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainActivity.Companion.lastError
import com.lagradost.cloudstream3.MainActivity.Companion.mainPluginsLoadedEvent
import com.lagradost.cloudstream3.MainActivity.Companion.setLastError
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SettingsJson
import com.lagradost.cloudstream3.UnsafeSSL
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.insecureApp
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins
import com.lagradost.cloudstream3.plugins.PluginManager.loadSinglePlugin
import com.lagradost.cloudstream3.ui.settings.Globals.updateTv
import com.lagradost.cloudstream3.utils.BackupUtils.backup
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.setKey
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.res.IndexedResourceTable
import java.io.File
import java.security.Security

/**
 * Process start of the desktop app: the Android runtime, the application object and the non UI part
 * of the upstream MainActivity.onCreate (network clients, provider settings, plugin loading).
 */
object DesktopBootstrap {
    internal fun installConscrypt() {
        runCatching {
            if (Security.getProvider("Conscrypt") == null) Security.insertProviderAt(org.conscrypt.Conscrypt.newProvider(), 1)
        }
    }

    private val cryptoProviderLock = Any()

    /**
     * Registers the BouncyCastle JCE provider (`"BC"`) once on demand for in-process `.cs3` extensions.
     * Thread-safe and idempotent; avoids loading and verifying `bcprov-jdk18on` during host cold startup
     * when extensions run inside [com.lagradost.desktop.isolate.ExtensionWorker].
     */
    fun ensurePluginCryptoProvider() {
        if (Security.getProvider("BC") != null) return
        synchronized(cryptoProviderLock) {
            BouncyCastleRegistrar.install()
        }
    }

    // Loading and verifying the provider JAR can take ~500 ms. Only ExtensionWorker overlaps it
    // asynchronously with worker startup; host processes register lazily via ensurePluginCryptoProvider().
    private val providerReady by lazy {
        com.lagradost.desktop.platform.StartupScheduler.submitFuture(
            com.lagradost.desktop.platform.StartupTaskExecutor.Priority.CRITICAL_LEAF,
            "bouncycastle-provider",
        ) { ensurePluginCryptoProvider() }
    }

    internal fun prepareWindowProviders() {
        installConscrypt()
    }

    /** Ensures the background BouncyCastle provider installation has completed before crypto/plugin code runs. */
    internal fun awaitCryptoProvider() {
        providerReady.join()
        ensurePluginCryptoProvider()
    }

    private const val TAG = "DesktopBootstrap"

    @Volatile
    lateinit var activity: MainActivity
        private set

    fun activityOrNull(): MainActivity? = if (::activity.isInitialized) activity else null

    internal fun setMainActivity(act: MainActivity) {
        activity = act
    }

    /** The launcher intent, like Android starting the app: the manifest's MAIN activity is AccountSelectActivity */
    fun launcherIntent(link: String? = null): android.content.Intent =
        android.content.Intent(if (link != null) android.content.Intent.ACTION_VIEW else android.content.Intent.ACTION_MAIN)
            .setClassName(AndroidRuntime.PACKAGE_NAME, com.lagradost.cloudstream3.ui.account.AccountSelectActivity::class.java.name)
            .also { if (link != null) it.setData(android.net.Uri.parse(link)) }

    private val resourceIndexLock = Any()
    @Volatile
    private var resourceIndexFuture: java.util.concurrent.CompletableFuture<IndexedResourceTable>? = null

    /**
     * Starts loading the packaged Android resource index once on a background daemon thread.
     * Both [resourceIndex] and the lazy [ContextImpl.appResourceTable] delegate share this future.
     */
    fun preloadResourceIndexAsync(): java.util.concurrent.CompletableFuture<IndexedResourceTable> {
        resourceIndexFuture?.let { return it }
        return synchronized(resourceIndexLock) {
            resourceIndexFuture ?: java.util.concurrent.CompletableFuture<IndexedResourceTable>().also { future ->
                resourceIndexFuture = future
                com.lagradost.desktop.platform.StartupScheduler.submit(
                    com.lagradost.desktop.platform.StartupTaskExecutor.Priority.CRITICAL_LEAF,
                    "resource-index",
                ) {
                    try {
                        future.complete(IndexedResourceTable(DesktopBootstrap::class.java.classLoader))
                    } catch (t: Throwable) {
                        future.completeExceptionally(t)
                    }
                }
            }
        }
    }

    /** The index of the packaged Android resources takes about 0.6 s to read: main() starts it on a worker, and callers share that future */
    fun resourceIndex(): IndexedResourceTable = preloadResourceIndexAsync().get()

    /** Completed once the background (or synchronous) engine startup finishes [onCreate] and attaches lifecycle/fragment hosts. */
    val engineReady = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Starts the app's task. Must run on the main thread after [initApplication]. */
    fun launch(link: String? = null) = ActivityStack.start(launcherIntent(link))

    private val appInitialised = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    internal var windowsHelloWarmupRunnerForTest: (() -> Unit)? = null

    internal fun maybeWarmWindowsHello(
        context: android.content.Context,
        policy: com.lagradost.desktop.platform.StartupPolicy = com.lagradost.desktop.platform.StartupPolicy.forEarlyStartup(context),
    ): Boolean {
        if (!policy.warmWindowsHelloOnStartup) return false
        val runner = windowsHelloWarmupRunnerForTest ?: { runCatching { com.lagradost.desktop.WindowsHello.isAvailable() } }
        ioSafe { runner() }
        return true
    }

    /** Initialise the runtime and the application object (no activity yet) */
    fun initApplication(dataDir: File? = null) {
        if (!appInitialised.compareAndSet(false, true)) return
        installConscrypt() // before OkHttp is first used, see main()
        val wasInitialized = AndroidRuntime.isInitialized
        if (dataDir != null) AndroidRuntime.init(dataDir) else if (!wasInitialized) AndroidRuntime.init()
        // a new data folder after an update (a fresh portable copy, a wiped install folder) gets the settings of the last version back
        if (dataDir == null && !wasInitialized) {
            com.lagradost.desktop.platform.DataKeep.restoreIfFresh(AndroidRuntime.dataDir)
            com.lagradost.desktop.platform.DataKeep.start()
        }
        // First-launch PKCS12 generation and TrustManagerFactory.init() run once on a shared background future
        // so neither the EDT nor pre-window setup stalls; outbound client init synchronizes on it off the EDT.
        TrustStore.installAsync(AndroidRuntime.dataDir)
        // Chromium (WebView) is needed by few extensions and its start takes the UI thread for about two seconds (it pumps its message loop there),
        // so it starts when an extension first asks for it (JcefRuntime.await), not in the background of every session.
        preloadResourceIndexAsync()
        ContextImpl.appResourceTable = com.lagradost.desktop.runtime.res.LazyResourceTable { resourceIndex() }
        AndroidRuntime.startApplication(CloudStreamApp())
        com.lagradost.desktop.isolate.ExtensionKeyRegistry.install()
        // Windows Hello availability requires a PowerShell run on Windows: warm it in the background only when app lock is enabled.
        maybeWarmWindowsHello(AndroidRuntime.context)
        // work the window's thread would otherwise do the first time a page needs it, and Chromium when the last run needed it
        Warmups.start()
    }

    internal fun initWindowApplication() = initApplication(null)

    /** Whether headless bootstrap should start JCEF eagerly (off by default; `-Dcloudstream.jcefearly=true` opts in, matching [Warmups.start]). */
    internal fun shouldStartJcefEarly(
        isWorker: Boolean = System.getProperty("cloudstream.worker") != null,
        usesWebView2: Boolean = com.lagradost.desktop.runtime.web.WebRuntime.usesWebView2,
        earlyProperty: String? = System.getProperty("cloudstream.jcefearly"),
    ): Boolean = !isWorker && !usesWebView2 && earlyProperty == "true"

    /** Headless tools (ExtensionHarness): the runtime, the application and a MainActivity instance */
    fun init(dataDir: File? = null): MainActivity {
        installConscrypt() // before OkHttp is first used, see main()
        if (dataDir != null) AndroidRuntime.init(dataDir) else AndroidRuntime.init()
        TrustStore.installAsync(AndroidRuntime.dataDir)
        // Bundled Chromium (JCEF) starts lazily on first HeadlessBrowser or WebView demand;
        // -Dcloudstream.jcefearly=true opts into background startup (matching Warmups.start).
        if (shouldStartJcefEarly()) com.lagradost.desktop.runtime.web.JcefRuntime.startAsync()

        // BouncyCastle ("BC") is registered lazily via ensurePluginCryptoProvider() when an in-process plugin loads.
        ContextImpl.appResourceTable = resourceIndex()
        val application = CloudStreamApp()
        AndroidRuntime.startApplication(application)
        com.lagradost.desktop.isolate.ExtensionKeyRegistry.install()

        val act = MainActivity()
        act.attach(AndroidRuntime.context, application)
        act.getWindow().attachToWindow()
        activity = act
        CommonActivity.setActivityInstance(act)
        return act
    }

    private val engineActivityLock = Any()
    private val engineStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Lightweight synchronous pre-window step: ensures [initApplication] has run and [activity] is
     * attached so `DesktopBootstrap.activity` is non-null before `NativeWindow()` composes.
     */
    fun attachEngineActivity(): MainActivity {
        initApplication()
        return synchronized(engineActivityLock) {
            if (::activity.isInitialized) return@synchronized activity
            val act = MainActivity()
            act.attach(AndroidRuntime.context, AndroidRuntime.applicationContext as? android.app.Application)
            act.getWindow().attachToWindow()
            activity = act
            CommonActivity.setActivityInstance(act)
            act
        }
    }

    /** Whether startup should eagerly prewarm the AppContainer worker (skipped in low-end mode so worker boot is lazy). */
    internal fun shouldPrewarmWorker(
        isolationEnabled: Boolean = com.lagradost.desktop.isolate.Isolation.enabledSetting(),
        hasOnlinePlugins: Boolean = PluginManager.getPluginsOnline().isNotEmpty(),
        budget: com.lagradost.desktop.isolate.WorkerResourceBudget = com.lagradost.desktop.isolate.WorkerResourceBudget.atStart(),
    ): Boolean = isolationEnabled && hasOnlinePlugins && budget.allowPrewarm

    private fun finishEngineStartup(act: MainActivity) {
        try {
            // Overlap provider catalog cache and AppContainer worker launch with OkHttp startup
            if (!PluginManager.isSafeMode()) {
                com.lagradost.desktop.net.PluginLoadState.initCacheAsync()
                if (shouldPrewarmWorker()) {
                    com.lagradost.desktop.isolate.IsolatedHost.prewarmAsync()
                }
            }
            onCreate(act, loadPlugins = true, activityLifecycle = false)
            // fragments of the engine activity (extension settings dialogs) run although the activity never started
            act.startFragmentHost()
            DesktopLifecycle.install(act)
            ioSafe {
                com.lagradost.desktop.ui.Startup.awaitRevealed()
                com.lagradost.desktop.platform.PrefsBackup.maybeBackup("start")
            }
            // a sync extension that tries to empty the data store is stopped in SharedPreferencesImpl (WipeGuard); the person is told
            com.lagradost.desktop.runtime.WipeGuard.onBlocked = { _, kept, _ ->
                runCatching { com.lagradost.desktop.ui.Toasts.show("A sync extension tried to delete $kept of your saved items (extensions, library, history). They were kept.", false) }
            }
            com.lagradost.desktop.platform.StartupProfile.mark("engine started")
        } catch (t: Throwable) {
            Log.e(TAG, "Engine startup failed", t)
            throw t
        } finally {
            engineReady.complete(Unit)
        }
    }

    /**
     * Native UI (non-blocking): attaches [MainActivity] synchronously so [activity] is available
     * before `NativeWindow()` composes, then runs [onCreate] on a dedicated background engine thread
     * and signals completion via [engineReady].
     */
    fun startEngineAsync(): MainActivity {
        val act = attachEngineActivity()
        com.lagradost.desktop.platform.StartupProfile.mark("startEngineAsync: activity attached")
        if (engineStarted.compareAndSet(false, true)) {
            com.lagradost.desktop.platform.StartupScheduler.submit(
                com.lagradost.desktop.platform.StartupTaskExecutor.Priority.CRITICAL_ENGINE,
                "desktop-engine-start",
            ) { runCatching { finishEngineStartup(act) } }
        }
        return act
    }

    /**
     * Lightweight bootstrap for [com.lagradost.desktop.isolate.ExtensionWorker]: initializes the Android runtime,
     * security providers, application, and activity context without synchronously constructing [IndexedResourceTable].
     */
    fun initWorker(dataDir: File): MainActivity {
        installConscrypt()
        AndroidRuntime.init(dataDir)
        TrustStore.installAsync(AndroidRuntime.dataDir)
        // Overlap BouncyCastle JAR verification with runtime/RPC bootstrap; joined before HTTP/plugin load.
        providerReady

        ContextImpl.appResourceTable = com.lagradost.desktop.runtime.res.LazyResourceTable { resourceIndex() }
        ContextImpl.invalidateResources()
        val application = CloudStreamApp()
        AndroidRuntime.startApplication(application)
        com.lagradost.desktop.isolate.ExtensionKeyRegistry.install()

        val act = MainActivity()
        act.attach(AndroidRuntime.context, application)
        act.getWindow().attachToWindow()
        activity = act
        CommonActivity.setActivityInstance(act)
        return act
    }

    /**
     * Minimal non-UI setup for [com.lagradost.desktop.isolate.ExtensionWorker] before RPC starts:
     * skips UI-only work (`loadThemes`, `updateTv`, `SafeFile.check`), skips redundant pre-settings `initClient()`,
     * initializes `LoadResponse` sync prefixes and `NewPipe`, and defers heavy warmup to [warmWorkerAsync] after `RpcPeer.start()`.
     */
    fun onCreateWorker(act: MainActivity) {
        // Single-process private worker storage does not need 1 Hz cross-process SharedPreferences disk polling.
        com.lagradost.desktop.runtime.SharedPreferencesImpl.pollingEnabled = false
        CommonActivity.setActivityInstance(act)
        act.desktopSetResumed(true)
        if (!act.getWindow().getDecorView().isAttachedToWindow()) {
            act.getWindow().attachToWindow()
        }
        (AndroidRuntime.applicationContext as? android.app.Application)?.onLifecycleCallbackRegistered = { callback ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    callback.onActivityCreated(act, null)
                    callback.onActivityStarted(act)
                    callback.onActivityResumed(act)
                }.onFailure { Log.w(TAG, "worker lifecycle callback failed: ${it.message}", it) }
            }
        }
        com.lagradost.desktop.net.ActiveProviders.install()
        // Set LoadResponse sync prefixes directly so ExtensionWorker does not eagerly instantiate
        // AccountManager's 12 sync/subtitle repos and read 24 preference keys it never uses.
        com.lagradost.cloudstream3.LoadResponse.malIdPrefix = "mal"
        com.lagradost.cloudstream3.LoadResponse.kitsuIdPrefix = "kitsu"
        com.lagradost.cloudstream3.LoadResponse.aniListIdPrefix = "anilist"
        com.lagradost.cloudstream3.LoadResponse.simklIdPrefix = "simkl"
        org.schabi.newpipe.extractor.NewPipe.init(com.lagradost.cloudstream3.DownloaderTestImpl.getInstance())
    }

    /**
     * Background warmup executed after `RpcPeer.start()` in [com.lagradost.desktop.isolate.ExtensionWorker]
     * so `ping` is answered immediately without blocking on [IndexedResourceTable] or cache warmup.
     * Leaves [com.lagradost.desktop.runtime.res.LazyResourceTable] in place so resources load only on demand.
     */
    fun warmWorkerAsync(act: MainActivity): Thread = Thread({
        runCatching { act.loadCache() }
    }, "worker-warmup").apply { isDaemon = true; start() }

    /**
     * Synchronous engine start for headless tools and automated tests: initializes the runtime,
     * attaches [MainActivity], and runs [onCreate] on the calling thread.
     */
    fun startEngine(): MainActivity {
        val act = attachEngineActivity()
        com.lagradost.desktop.platform.StartupProfile.mark("startEngine: application ready")
        if (engineStarted.compareAndSet(false, true)) {
            finishEngineStartup(act)
        }
        return act
    }

    private val cloneLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Settings > General > Clone site: a copy of an extension's site under another address (a site that moved, an ISP block). Upstream
     * makes them after each load of the extensions in MainActivity.onCreate, which the native UI never runs: the clones were saved but
     * never appeared. They are made again after every load, and when one is added.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun loadClonedSites(success: Boolean) {
        ioSafe {
            cloneLock.withLock {
                allProviders.withLock {
                    try {
                        appGetKey<Array<com.lagradost.cloudstream3.ui.settings.SettingsGeneral.CustomSite>>(com.lagradost.cloudstream3.utils.USER_PROVIDER_API)?.let { list ->
                            list.forEach { custom ->
                                if (allProviders.any { it.name == custom.name && it.mainUrl == custom.url.trimEnd('/') }) return@forEach
                                // an extension in the sandbox: its provider here is a stand-in, the copy is made of the real one, in the sandbox
                                val remote = allProviders.firstOrNull { it is com.lagradost.desktop.isolate.RemoteMainAPI && !it.isClone && it.className == custom.parentClassName } as? com.lagradost.desktop.isolate.RemoteMainAPI
                                if (remote != null) {
                                    allProviders.add(remote.cloned(custom.name, custom.url, custom.lang))
                                    Log.i(TAG, "cloned site ${custom.name} (${custom.url}) of ${custom.parentClassName}, in the sandbox")
                                    return@forEach
                                }
                                allProviders.firstOrNull { it !is com.lagradost.desktop.isolate.RemoteMainAPI && it::class.simpleName == custom.parentClassName }?.let {
                                    allProviders.add(
                                        it::class.createInstance().apply {
                                            name = custom.name
                                            lang = custom.lang
                                            mainUrl = custom.url.trimEnd('/')
                                            canBeOverridden = false
                                        },
                                    )
                                    Log.i(TAG, "cloned site ${custom.name} (${custom.url}) of ${custom.parentClassName}")
                                }
                            }
                        }
                        apis = allProviders.distinctBy { it.lang + it.name + it.mainUrl + it::class.qualifiedName }
                        APIHolder.apiMap = null
                    } catch (e: Exception) {
                        logError(e)
                    }
                }
            }
        }
    }

    /**
     * The non-UI part of upstream MainActivity.onCreate. Headless tools and the native UI call it;
     * the legacy Android UI runs the real activity lifecycle through [launch]. [loadPlugins] false is
     * for tools that load plugins themselves. [activityLifecycle] false: no Activity.onCreate/onStart/onResume.
     */
    @OptIn(UnsafeSSL::class)
    fun onCreate(act: MainActivity, loadPlugins: Boolean = true, activityLifecycle: Boolean = true) {
        // the extension sandbox process runs this too: it only loads extensions and answers the app, so the app's own chores (Stremio add-ons, backups,
        // the GitHub reachability check) are not done there; they cost about half a second of its start and made network calls from the sandbox
        val worker = System.getProperty("cloudstream.worker") != null
        app.initClient(act, ignoreSSL = false)
        insecureApp.initClient(act, ignoreSSL = true)
        com.lagradost.desktop.platform.StartupProfile.mark("onCreate: clients ready")

        val settingsManager = PreferenceManager.getDefaultSharedPreferences(act)
        setLastError(act)
        // desktop: prewarm provider catalog cache and AppContainer worker in parallel with theme/locale/addon setup
        if (!worker && loadPlugins && !PluginManager.isSafeMode()) {
            com.lagradost.desktop.net.PluginLoadState.initCacheAsync()
            if (shouldPrewarmWorker()) {
                com.lagradost.desktop.isolate.IsolatedHost.prewarmAsync()
            }
        }

        val settingsForProvider = SettingsJson()
        settingsForProvider.enableAdult =
            settingsManager.getBoolean(act.getString(R.string.enable_nsfw_on_providers_key), false)
        MainAPI.settingsForProvider = settingsForProvider

        if (activityLifecycle) CommonActivity.loadThemes(act)
        act.updateLocale()
        com.lagradost.desktop.platform.StartupProfile.mark("onCreate: theme and locale")
        if (!activityLifecycle) MainActivity.afterPluginsLoadedEvent += ::loadClonedSites
        // Stremio add-ons with catalogs are providers: made after every load of the extensions (which may rebuild the list) and at the start
        if (!worker) {
            MainActivity.afterPluginsLoadedEvent += { com.lagradost.desktop.net.PluginLoadState.onPluginsChanged() }
            MainActivity.afterPluginsLoadedEvent += { ioSafe { com.lagradost.desktop.stremio.StremioAddons.syncProviders() } }
            com.lagradost.desktop.stremio.StremioAddons.start()
            // TV playlists (IPTV) the same way
            MainActivity.afterPluginsLoadedEvent += { ioSafe { com.lagradost.desktop.iptv.IptvPlaylists.syncProviders() } }
            com.lagradost.desktop.iptv.IptvPlaylists.start()
        }
        if (activityLifecycle) {
            act.performCreate(null as Bundle?)
            act.updateTv()
        }

        // backup when we update the app, I don't trust myself to not boot lock users, might want to make this a setting?
        if (!worker) safe {
            val appVer = BuildConfig.VERSION_NAME
            val lastAppAutoBackup: String = act.getKey<String>("VERSION_NAME") ?: ""
            if (appVer != lastAppAutoBackup) {
                act.setKey("VERSION_NAME", BuildConfig.VERSION_NAME)
                if (lastAppAutoBackup.isEmpty()) return@safe

                safe {
                    backup(act)
                }
                safe {
                    // Recompile oat on new version
                    PluginManager.deleteAllOatFiles(act)
                }
            }
        }

        // Automatically enable jsdelivr if cant connect to raw.githubusercontent.com
        if (!worker && act.getKey<Boolean>(act.getString(R.string.jsdelivr_proxy_key)) == null) {
            main {
                // probe network reachability off the UI thread (isNetworkAvailable does blocking socket connects)
                if (!kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { act.isNetworkAvailable() }) return@main
                // Desktop: one retry, the first launch converts every extension and can starve the 5s check
                if (act.checkGithubConnectivity() || kotlinx.coroutines.delay(3000).let { act.checkGithubConnectivity() }) {
                    act.setKey(act.getString(R.string.jsdelivr_proxy_key), false)
                } else {
                    act.setKey(act.getString(R.string.jsdelivr_proxy_key), true)
                    showSnackbar(
                        act,
                        R.string.jsdelivr_enabled,
                        Snackbar.LENGTH_LONG,
                        R.string.revert
                    ) { act.setKey(act.getString(R.string.jsdelivr_proxy_key), false) }
                }
            }
        }

        ioSafe { SafeFile.check(act) }
        com.lagradost.desktop.platform.StartupProfile.mark("onCreate: before plugins")

        // Cloudflare check windows only for the extension in use (a plugin that checks its site while it loads must not open one)
        com.lagradost.desktop.net.ActiveProviders.install()
        if (loadPlugins) loadPlugins(act, settingsManager)

        ioSafe {
            initAll()
            // No duplicates (which can happen by registerMainAPI)
            apis = allProviders.distinctBy { it }
        }

        com.lagradost.desktop.platform.StartupProfile.mark("onCreate: plugins launched")
        if (!worker) act.setUpBackup()

        CommonActivity.init(act)

        act.loadCache()
        act.updateHasTrailers()

        // Desktop: deep links from the command line are passed to handleAppIntentUrl by main().
        // OAuthCallback loopback HTTP servers start lazily on demand in OAuthCallback.arm() when sign-in begins.

        com.lagradost.desktop.platform.StartupProfile.mark("onCreate: before fcast")
        // desktop: no search for FCast receivers. Nothing in the app reads the devices it finds, and it kept a multicast DNS search going on every
        // network adapter for as long as the app ran (its own threads, a packet every few seconds, processor time while idle)
        com.lagradost.desktop.platform.StartupProfile.mark("onCreate: after fcast")

        APIRepository.dubStatusActive = act.getApiDubstatusSettings()

        try {
            // this ensures that no unnecessary space is taken (act.loadCache() already ran above)
            ioSafe {
                runCatching { File(act.filesDir, "exoplayer").deleteRecursively() } // old cache
                    .onFailure { logError(it) }
            }
            MainActivity.deleteFileOnExit(File(act.cacheDir, "exoplayer"))   // current cache
        } catch (e: Exception) {
            logError(e)
        }
        println("Loaded everything")
        com.lagradost.desktop.platform.StartupProfile.mark("onCreate: loaded everything")

        ioSafe {
            migrateResumeWatching()
        }

        act.getKey<String>(USER_SELECTED_HOMEPAGE_API)?.let { homepage ->
            DataStoreHelper.currentHomePage = homepage
            act.removeKey(USER_SELECTED_HOMEPAGE_API)
        }

        // Start the download queue: only the window that holds the downloads lock resumes what was left (two windows of one data folder wrote into the same files)
        DownloadQueueManager.init(act, resume = DownloadsOwner.claim())

        // onCreate is done, the activity becomes visible
        if (activityLifecycle) {
            act.performStart()
            act.performResume()
        }
    }

    private fun loadPlugins(act: MainActivity, settingsManager: android.content.SharedPreferences) {
        if (PluginManager.checkSafeModeFile()) {
            safe {
                showToast(R.string.safe_mode_file, Toast.LENGTH_LONG)
            }
        } else if (lastError == null) {
            ioSafe {
                com.lagradost.desktop.net.PluginLoadState.loadCacheSync()
                val onlinePaths = PluginManager.getPluginsOnline().map { it.filePath }.toSet()
                com.lagradost.desktop.net.PluginLoadState.beginStartupLoad(onlinePaths)
                val loadedHome = try {
                    DataStoreHelper.currentHomePage?.let { loadSinglePlugin(act, it) } ?: false
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A broken preferred extension must not prevent the rest from loading.
                    Log.w(TAG, "Could not preload Home extension: $e")
                    false
                }
                mainPluginsLoadedEvent.invoke(loadedHome)

                ioSafe {
                    // the first screen is built first: loading every extension at the same time took the CPU from it
                    com.lagradost.cloudstream3.plugins.PluginLoadGate.awaitFirstFrame()
                    if (settingsManager.getBoolean(act.getString(R.string.auto_update_plugins_key), true)) {
                        PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_updateAllOnlinePluginsAndLoadThem(act)
                    } else {
                        ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(act)
                    }

                    val autoDownloadPlugin = AutoDownloadMode.getEnum(
                        settingsManager.getInt(act.getString(R.string.auto_download_plugins_key), 0)
                    ) ?: AutoDownloadMode.Disable
                    if (autoDownloadPlugin != AutoDownloadMode.Disable) {
                        PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_downloadNotExistingPluginsAndLoad(
                            act,
                            autoDownloadPlugin
                        )
                    }
                }

                ioSafe {
                    com.lagradost.cloudstream3.plugins.PluginLoadGate.awaitFirstFrame()
                    PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllLocalPlugins(act, false)
                }
            }
        } else {
            Log.e(TAG, "Previous session crashed, plugins are not loaded (safe mode):\n$lastError")
            val builder: AlertDialog.Builder = AlertDialog.Builder(act)
            builder.setTitle(R.string.safe_mode_title)
            builder.setMessage(R.string.safe_mode_description)
            builder.apply {
                setPositiveButton(R.string.safe_mode_crash_info) { _, _ ->
                    val tbBuilder: AlertDialog.Builder = AlertDialog.Builder(getContext())
                    tbBuilder.setTitle(R.string.safe_mode_title)
                    tbBuilder.setMessage(lastError)
                    tbBuilder.show()
                }

                setNegativeButton("Ok") { _, _ -> }
            }
            builder.show().setDefaultFocus()
        }
    }
}

/**
 * Isolated holder for [org.bouncycastle.jce.provider.BouncyCastleProvider] so verifying [DesktopBootstrap]
 * does not load `BouncyCastleProvider` or trigger `bcprov-jdk18on` JAR signature verification on host startup.
 */
private object BouncyCastleRegistrar {
    fun install() {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(org.bouncycastle.jce.provider.BouncyCastleProvider())
        }
    }
}

/** The one app window of a data folder that resumes unfinished downloads: a lock on a file there, held until the process ends (Windows frees it then, also after a crash) */
private object DownloadsOwner {
    private var channel: java.nio.channels.FileChannel? = null
    private var lock: java.nio.channels.FileLock? = null

    fun claim(): Boolean = synchronized(this) {
        if (lock != null) return true
        runCatching {
            val f = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "downloads.lock")
            val ch = java.nio.channels.FileChannel.open(f.toPath(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)
            val l = ch.tryLock()
            if (l == null) { ch.close(); android.util.Log.i("Downloads", "another window of this data folder runs the downloads"); false }
            else { channel = ch; lock = l; true }
        }.getOrDefault(true)
    }
}
