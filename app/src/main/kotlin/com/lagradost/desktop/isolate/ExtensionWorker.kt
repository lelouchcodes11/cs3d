package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.lagradost.cloudstream3.APIHolder
import kotlin.reflect.full.createInstance
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.UnsafeSSL
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.insecureApp
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.UiHost
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import java.io.File
import kotlin.system.exitProcess

/**
 * The program that runs in the AppContainer (see [AppContainerLauncher] and [IsolatedHost]): the engine of the app without a window, with the extensions
 * loaded into it. It answers the app's requests (load an extension, search, load a title, get the links of an episode) and asks the app for the few
 * things that need a screen or the user's rights: a hidden browser for a Cloudflare check, a message for the user, an address to open.
 * Everything it can reach on this PC is what the container was granted: its own data folder, the extension files (read only), the program files.
 */
object ExtensionWorker {
    private const val TAG = "ExtensionWorker"

    @Volatile
    private var peer: RpcPeer? = null

    private val browser = WorkerBrowser({ peer }, { callingExtension() })

    /** A request of this process to the app, answered on the calling thread (null: there is no app to ask, or it did not answer) */
    internal fun askApp(op: String, body: JsonNode, timeoutMs: Long): JsonNode? =
        runCatching { runBlocking { peer?.call(op, body, timeoutMs) } }.getOrNull()

    /**
     * What an extension's load(context) is given: the activity, as in the app (CNCVerse's plugins cast it to AppCompatActivity; the application object fails that cast and
     * the extension does not load at all)
     */
    @Volatile internal var pluginContext: android.content.Context? = null
    @Volatile private var appliedDns: Int = -1

    private val applyingHostSettings = ThreadLocal.withInitial { false }
    private val prefSyncLock = Any()
    private val pendingPrefDeltas = LinkedHashMap<String, LinkedHashMap<String, JsonNode>>()
    private val pendingClearedFiles = LinkedHashSet<String>()
    private val extensionPrefFileName = Regex("[A-Za-z0-9._-]{1,120}")
    private val prefSyncScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "worker-pref-sync").also { it.isDaemon = true }
    }
    private var pendingPrefFlush: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var prefDeltaSender: (suspend (JsonNode) -> Unit)? = null

    @JvmStatic
    fun main(args: Array<String>) {
        // the protocol owns standard output; whatever an extension prints goes to standard error (the app logs it)
        val protocolOut = System.out
        System.setOut(System.err)
        System.setProperty("java.awt.headless", "true")
        val dataDir = File(System.getProperty("cloudstream.data") ?: error("no data folder"))
        val activity = DesktopBootstrap.init(dataDir)
        pluginContext = activity
        AndroidRuntime.host = WorkerUiHost
        DesktopBootstrap.onCreate(activity, loadPlugins = false, activityLifecycle = false)
        appliedDns = runCatching { androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity).getInt(activity.getString(R.string.dns_key), 0) }.getOrDefault(0)
        val rpc = RpcPeer("worker", System.`in`, protocolOut) { handle(it) }
        peer = rpc
        installPrefSyncHook()
        rpc.onClosed = { reason -> System.err.println("worker: $reason"); exitProcess(0) }
        WebViewResolver.remote = RemoteBrowser { rpc }
        // an extension that builds a browser view of its own gets a page in the app's browser (see WorkerBrowser); it can also show it to the user in a window of the app
        android.webkit.RemoteBrowsers.factory = browser
        // when the app cannot make a page, the extension is taken out of the sandbox, as before: the app is told which extension it is and moves it into the app
        android.webkit.WebBrowserGate.unavailable = {
            val path = callingExtension()
            if (path != null) runCatching { runBlocking { rpc.call("needsApp", mapper.createObjectNode().put("path", path).put("reason", "a browser of its own"), 60_000) } }
            throw UnsupportedOperationException("a browser is not available in the extension sandbox")
        }
        rpc.start()
        System.err.println("worker: ready (pid ${ProcessHandle.current().pid()})")
        Thread.currentThread().join()
    }

    /** What the app can be asked for by an extension: toasts and links to open go to the app, which decides */
    private object WorkerUiHost : UiHost by UiHost.Headless {
        override fun showToast(message: CharSequence, long: Boolean) {
            val p = peer ?: return
            runCatching { runBlocking { p.call("toast", mapper.createObjectNode().put("text", message.toString()).put("long", long), 3_000) } }
        }

        override fun openUrl(url: String): Boolean {
            val p = peer ?: return false
            return runCatching { runBlocking { p.call("openUrl", mapper.createObjectNode().put("url", url), 3_000).asBoolean() } }.getOrDefault(false)
        }

        // a dialog with a page in it (a Cloudflare check): the page is the app's, and so is the window it is shown in
        override fun showDialog(dialog: android.app.Dialog) = browser.dialogShown(dialog)
        override fun dismissDialog(dialog: android.app.Dialog) = browser.dialogDismissed(dialog)
    }

    /** The extension a probe of the tests acts as (set only by the probe operation, which exists only when the tests ask for it) */
    @Volatile internal var probeExtension: String? = null

    /** The file of the extension whose code is on the call stack (the first class of a dex class loader), or null */
    private fun callingExtension(): String? =
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
            frames.map { it.declaringClass.classLoader }.filter { it is dalvik.system.BaseDexClassLoader }.findFirst().orElse(null)
        }?.let { PluginManager.pluginFileOfLoader(it) } ?: probeExtension

    private fun provider(path: String, name: String): MainAPI =
        APIHolder.allProviders.toList().firstOrNull { it.name == name && it.sourcePlugin == path } ?: error("no provider $name in $path")

    private val cloneLock = Any()

    /**
     * A call for a cloned site (Settings > General > Clone site: an extension's provider under another address). The copy is made here, from the
     * extension's own class, the first time it is called for (and again after the extension was loaded anew): the app only knows what it is a copy of.
     */
    private fun ensureClone(b: JsonNode) {
        val parentName = b.get("cloneOf")?.asText() ?: return
        val path = b.get("path")?.asText() ?: return
        val name = b.get("api")?.asText() ?: return
        synchronized(cloneLock) {
            val all = APIHolder.allProviders.toList()
            if (all.any { it.name == name && it.sourcePlugin == path }) return
            val parent = all.firstOrNull { it.name == parentName && it.sourcePlugin == path } ?: return
            val copy = parent::class.createInstance().apply {
                this.name = name
                b.get("cloneLang")?.asText()?.takeIf { it.isNotBlank() }?.let { lang = it }
                mainUrl = b.get("cloneUrl").asText().trimEnd('/')
                canBeOverridden = false
                sourcePlugin = path
            }
            APIHolder.allProviders.add(copy)
            System.err.println("worker: cloned site $name (${copy.mainUrl}) of $parentName")
        }
    }

    internal suspend fun handle(req: RpcPeer.Incoming): JsonNode? {
        val b = req.body
        if (b.has("cloneOf")) ensureClone(b)
        return when (req.op) {
            "ping" -> mapper.createObjectNode().put("pid", ProcessHandle.current().pid())
            // how much of its memory the program uses (the app shows it in the log when something is slow)
            "stats" -> Runtime.getRuntime().let { r -> mapper.createObjectNode().put("usedMb", (r.totalMemory() - r.freeMemory()) / 1_048_576).put("committedMb", r.totalMemory() / 1_048_576).put("maxMb", r.maxMemory() / 1_048_576).put("threads", Thread.activeCount()) }
            // what the tests ask: what this process can do on the PC (only when the app that started it asked for the probe)
            "probe" -> if (System.getProperty("cloudstream.workerprobe") != null) SandboxProbe.run(b) else error("unknown operation probe")
            "settings" -> { applySettings(b); null }
            "clearCooldowns" -> {
                com.lagradost.desktop.runtime.web.CloudflareGate.clearRetryCooldowns()
                null
            }
            "loadPlugin" -> loadPlugin(b)
            "unloadPlugin" -> {
                val path = b.get("path").asText()
                WorkerVerifiers.stopForPlugin(path)
                WorkerInterceptors.clearForPlugin(path)
                PluginManager.unloadPlugin(path)
                null
            }
            // an update that is about to replace a loaded extension: its code is converted now, so the swap (unload, load) finds it ready
            "prepare" -> { com.lagradost.desktop.dex.DexCache.jarFor(File(b.get("path").asText())); null }
            "mainPage" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val page = api.getMainPage(b.get("page").asInt(1), MainPageRequest(b.get("name").asText(), b.get("data").asText(), b.get("horizontal").asBoolean()))
                page?.let { response ->
                    val lists = mapper.createArrayNode()
                    for (list in response.items) {
                        lists.add(mapper.createObjectNode().put("name", list.name).put("horizontal", list.isHorizontalImages).also { n ->
                            n.set<JsonNode>("list", mapper.createArrayNode().also { a -> list.list.forEach { a.add(IsolationSerde.write(it, com.lagradost.cloudstream3.SearchResponse::class.java)) } })
                        })
                    }
                    mapper.createObjectNode().put("hasNext", response.hasNext).also { it.set<JsonNode>("lists", lists) }
                }
            }
            "search" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val result = api.search(b.get("q").asText(), b.get("page").asInt(1))
                result?.let { r -> mapper.createObjectNode().put("hasNext", r.hasNext).also { n -> n.set<JsonNode>("items", searchItems(r.items)) } }
            }
            "quickSearch" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                api.quickSearch(b.get("q").asText())?.let { mapper.createObjectNode().also { n -> n.set<JsonNode>("items", searchItems(it)) } }
            }
            "load" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                api.load(b.get("url").asText())?.let { IsolationSerde.write(it, com.lagradost.cloudstream3.LoadResponse::class.java) }
            }
            "getLoadUrl" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val syncNameText = b.get("syncName").asText()
                val syncName = SyncIdName.values().firstOrNull { it.name == syncNameText } ?: return null
                api.getLoadUrl(syncName, b.get("id").asText())?.let { mapper.valueToTree<JsonNode>(it) }
            }
            "verifierStart" -> {
                val path = b.get("path").asText()
                val api = provider(path, b.get("api").asText())
                val data = b.get("data")?.takeIf { !it.isNull }?.asText()
                val requestedId = b.get("id")?.takeIf { !it.isNull }?.asText()
                WorkerVerifiers.start(path, api, data, requestedId)
            }
            "verifierStop" -> {
                WorkerVerifiers.stop(b.get("id").asText())
                null
            }
            "loadLinks" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val ok = api.loadLinks(
                    b.get("data").asText(), b.get("casting").asBoolean(),
                    { sub: SubtitleFile -> req.emit("sub", mapper.valueToTree<JsonNode>(sub)) },
                    { link: ExtractorLink -> req.emit("link", IsolationSerde.write(link, ExtractorLink::class.java)) },
                )
                mapper.createObjectNode().put("ok", ok)
            }
            // an extractor the extension registered, asked for by the app (a trailer, an extension in the app that meets that host)
            "extract" -> {
                val api = extractor(b)
                api.getUrl(
                    b.get("url").asText(), b.get("referer")?.takeIf { !it.isNull }?.asText(),
                    { sub: SubtitleFile -> req.emit("sub", mapper.valueToTree<JsonNode>(sub)) },
                    { link: ExtractorLink -> req.emit("link", IsolationSerde.write(link, ExtractorLink::class.java)) },
                )
                null
            }
            "extractorUrl" -> {
                val api = extractor(b)
                mapper.valueToTree<JsonNode>(api.getExtractorUrl(b.get("id").asText()))
            }
            "hasInterceptor" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val link = IsolationSerde.read(b.get("link"), ExtractorLink::class.java) ?: error("not a link")
                mapper.valueToTree<JsonNode>(WorkerInterceptors.interceptorOf(api, link) != null)
            }
            "interceptOpen" -> WorkerInterceptors.open(provider(b.get("path").asText(), b.get("api").asText()), b)
            "interceptRead" -> WorkerInterceptors.read(b)
            "interceptClose" -> { WorkerInterceptors.close(b.get("id").asLong()); null }
            // what the app's page of an extension's browser did (see RemoteBrowserHost), and the user's Cancel in the window that shows it
            "wvEvent" -> browser.event(b)
            "dialogCancel" -> { browser.cancel(b.get("id").asText()); null }
            else -> error("unknown operation ${req.op}")
        }
    }

    private fun searchItems(items: List<com.lagradost.cloudstream3.SearchResponse>): ArrayNode =
        mapper.createArrayNode().also { a -> items.forEach { a.add(IsolationSerde.write(it, com.lagradost.cloudstream3.SearchResponse::class.java)) } }

    /**
     * Installs the worker-side SharedPreferences commit hook that batches non-reserved preference deltas
     * and pushes them back to the host process via `"prefsDelta"`. Local reads remain purely in-memory.
     */
    internal fun installPrefSyncHook(sender: (suspend (JsonNode) -> Unit)? = null) {
        prefDeltaSender = sender ?: { payload -> peer?.call("prefsDelta", payload, 10_000) }
        com.lagradost.desktop.runtime.SharedPreferencesImpl.onCommitted = ::onWorkerPreferencesCommitted
    }

    private fun encodeTypedValue(value: Any?): JsonNode? = when (value) {
        is String -> mapper.createObjectNode().put("t", "s").put("v", value)
        is Int -> mapper.createObjectNode().put("t", "i").put("v", value)
        is Long -> mapper.createObjectNode().put("t", "l").put("v", value)
        is Float -> mapper.createObjectNode().put("t", "f").put("v", value)
        is Boolean -> mapper.createObjectNode().put("t", "b").put("v", value)
        is Set<*> -> mapper.createObjectNode().put("t", "set").also { it.set<JsonNode>("v", mapper.valueToTree(value.map { s -> s.toString() })) }
        else -> null
    }

    internal fun onWorkerPreferencesCommitted(store: String, putKeys: Set<String>, removedKeys: Set<String>, cleared: Boolean) {
        if (applyingHostSettings.get() == true) return
        val isDefault = store == ExtensionKeyRegistry.DEFAULT_STORE
        val isDataStore = store == ExtensionKeyRegistry.DATA_STORE
        val isExtFile = !isDefault && !isDataStore && extensionPrefFileName.matches(store) && !store.contains("..")
        if (!isDefault && !isDataStore && !isExtFile) return

        val allowedPuts = if (isExtFile) putKeys else putKeys.filter { !ExtensionKeyRegistry.isAppReserved(it) }
        val allowedRemovals = if (isExtFile) removedKeys else removedKeys.filter { !ExtensionKeyRegistry.isAppReserved(it) }
        val forwardClear = isExtFile && cleared
        if (!forwardClear && allowedPuts.isEmpty() && allowedRemovals.isEmpty()) return

        // Read updated values directly from in-memory SharedPreferences (zero IPC on read)
        val snapshot: Map<String, Any?> = if (allowedPuts.isNotEmpty()) com.lagradost.desktop.runtime.ContextImpl.sharedPreferences(store).all else emptyMap()
        val encodedPuts = LinkedHashMap<String, JsonNode>()
        for (k in allowedPuts) {
            encodeTypedValue(snapshot[k])?.let { encodedPuts[k] = it }
        }
        if (!forwardClear && encodedPuts.isEmpty() && allowedRemovals.isEmpty()) return

        synchronized(prefSyncLock) {
            if (forwardClear) {
                pendingClearedFiles += store
                pendingPrefDeltas.remove(store)
            }
            if (encodedPuts.isNotEmpty() || allowedRemovals.isNotEmpty()) {
                val map = pendingPrefDeltas.getOrPut(store) { LinkedHashMap() }
                for (k in allowedRemovals) map[k] = mapper.createObjectNode().put("t", "rm")
                map.putAll(encodedPuts)
            }
            pendingPrefFlush?.cancel(false)
            pendingPrefFlush = prefSyncScheduler.schedule({ flushPendingPrefs() }, 50, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    /** Drains any batched worker preference deltas and sends them to the host process. */
    internal fun flushPendingPrefs() {
        val drainedDeltas: Map<String, Map<String, JsonNode>>
        val drainedClears: Set<String>
        synchronized(prefSyncLock) {
            pendingPrefFlush?.cancel(false)
            pendingPrefFlush = null
            if (pendingPrefDeltas.isEmpty() && pendingClearedFiles.isEmpty()) return
            drainedDeltas = pendingPrefDeltas.mapValues { LinkedHashMap(it.value) }
            drainedClears = LinkedHashSet(pendingClearedFiles)
            pendingPrefDeltas.clear()
            pendingClearedFiles.clear()
        }
        val payload = mapper.createObjectNode()
        val filesNode = mapper.createObjectNode()
        for ((store, entries) in drainedDeltas) {
            if (entries.isEmpty()) continue
            val obj = mapper.createObjectNode()
            entries.forEach { (k, spec) -> obj.set<JsonNode>(k, spec) }
            when (store) {
                ExtensionKeyRegistry.DEFAULT_STORE -> payload.set<JsonNode>("default", obj)
                ExtensionKeyRegistry.DATA_STORE -> payload.set<JsonNode>("store", obj)
                else -> filesNode.set<JsonNode>(store, obj)
            }
        }
        if (filesNode.size() > 0) payload.set<JsonNode>("files", filesNode)
        if (drainedClears.isNotEmpty()) {
            val arr = mapper.createArrayNode()
            drainedClears.forEach { arr.add(it) }
            payload.set<JsonNode>("clearedFiles", arr)
        }
        if (payload.size() == 0) return
        val sender = prefDeltaSender ?: return
        runCatching { runBlocking { sender(payload) } }
            .onFailure { Log.w(TAG, "failed to sync worker preference delta to host: ${it.message}") }
    }

    /**
     * What the app tells this process (see IsolatedHost.settingsSnapshot): its settings that extensions read, the data store keys that are an extension's, the
     * extensions' own preference files (what the user changes on an extension's settings page) and the browser's user agent. Merged into this process's preferences:
     * what an extension saved here itself (a token it refreshed) is not taken away.
     */
    internal fun applySettings(payload: JsonNode) {
        val ctx = AndroidRuntime.context
        applyingHostSettings.set(true)
        try {
            payload.get("userAgent")?.asText()?.takeIf { it.isNotBlank() }?.let { Log.i(TAG, "the app's user agent: $it"); WebViewResolver.webViewUserAgent = it; com.lagradost.desktop.runtime.web.WebRuntime.reportedUserAgent = it }
            val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            merge(defaultPrefs, payload.get("default"))
            merge(ctx.getSharedPreferences("rebuild_preference", 0), payload.get("store"))
            payload.get("files")?.fields()?.forEach { (name, values) -> if (Regex("[A-Za-z0-9._-]{1,120}").matches(name)) merge(ctx.getSharedPreferences(name, 0), values) }
            // settings that take effect only when the HTTP client or provider config is updated (the worker started before it received the app's settings,
            // and the user can also change DNS at runtime without restarting)
            runCatching {
                val dns = defaultPrefs.getInt(ctx.getString(R.string.dns_key), 0)
                if (dns != appliedDns) {
                    appliedDns = dns
                    app.initClient(ctx, ignoreSSL = false)
                    @OptIn(UnsafeSSL::class)
                    insecureApp.initClient(ctx, ignoreSSL = true)
                    Log.i(TAG, "applied DNS setting $dns in the sandbox")
                }
                MainAPI.settingsForProvider.enableAdult = defaultPrefs.getBoolean(ctx.getString(R.string.enable_nsfw_on_providers_key), false)
            }
        } finally {
            applyingHostSettings.set(false)
        }
    }

    private fun merge(prefs: android.content.SharedPreferences, settings: JsonNode?) {
        if (settings == null || !settings.isObject) return
        val edit = prefs.edit()
        settings.fields().forEach { (key, spec) ->
            val v = spec.get("v")
            when (spec.get("t")?.asText()) {
                "s" -> edit.putString(key, v.asText())
                "i" -> edit.putInt(key, v.asInt())
                "l" -> edit.putLong(key, v.asLong())
                "f" -> edit.putFloat(key, v.floatValue())
                "b" -> edit.putBoolean(key, v.asBoolean())
                "set" -> edit.putStringSet(key, v.map { it.asText() }.toSet())
                "rm" -> edit.remove(key) // removed in the app since the last copy
            }
        }
        edit.apply()
    }

    private suspend fun loadPlugin(b: JsonNode): JsonNode {
        val path = b.get("path").asText()
        val data = PluginData(b.get("internalName").asText(), b.get("url")?.asText(), true, path, -1)
        val loaded = PluginManager.loadPluginFile(pluginContext ?: AndroidRuntime.context, File(path), data)
        val result = mapper.createObjectNode().put("loaded", loaded)
        if (!loaded) return result
        val plugin = PluginManager.plugins[path]
        val providers = APIHolder.allProviders.toList().filter { it.sourcePlugin == path }
        // the extension's settings page is code that needs the app's window: the app runs it when the user opens it (see Isolation.openSettings), so it only says that it has one;
        // a video interceptor is run here, for the app's player (see WorkerInterceptors); a browser view gets a page in the app (see WorkerBrowser). The video actions an extension
        // registers (open in another player) have nothing to run in on the desktop (the app lists none), so they stay here, unused.
        val hasSettings = (plugin as? Plugin)?.openSettings != null
        val array = mapper.createArrayNode()
        for (p in providers) {
            array.add(ProviderDescriptor.from(p, overridesInterceptor(p), overridesVerifier(p)).toJson())
        }
        result.set<JsonNode>("providers", array)
        result.set<JsonNode>(
            "extractors",
            mapper.createArrayNode().also { a ->
                com.lagradost.cloudstream3.utils.extractorApis.toList().filter { it.sourcePlugin == path }
                    .forEach {
                        a.add(
                            mapper.createObjectNode()
                                .put("name", it.name)
                                .put("mainUrl", it.mainUrl)
                                .put("requiresReferer", it.requiresReferer)
                                .put("hasCustomExtractorUrl", overridesExtractorUrl(it)),
                        )
                    }
            },
        )
        result.put("hasSettings", hasSettings)
        return result
    }

    private fun extractor(b: JsonNode): ExtractorApi {
        val path = b.get("path")?.asText()
        val name = b.get("name")?.asText().orEmpty()
        val mainUrl = b.get("mainUrl")?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotEmpty() }
        val all = com.lagradost.cloudstream3.utils.extractorApis.toList()
        val found = if (mainUrl != null) {
            all.firstOrNull { it.sourcePlugin == path && it.name == name && it.mainUrl == mainUrl }
        } else {
            all.firstOrNull { it.sourcePlugin == path && it.name == name }
        }
        return found ?: error("no extractor $name" + (if (mainUrl != null) " ($mainUrl)" else ""))
    }

    internal fun overridesExtractorUrl(api: ExtractorApi): Boolean =
        runCatching { api.javaClass.getMethod("getExtractorUrl", String::class.java).declaringClass != ExtractorApi::class.java }.getOrDefault(false)

    internal fun overridesInterceptor(api: MainAPI): Boolean =
        runCatching { api.javaClass.getMethod("getVideoInterceptor", ExtractorLink::class.java).declaringClass != MainAPI::class.java }.getOrDefault(false)

    internal fun overridesVerifier(api: MainAPI): Boolean =
        runCatching {
            api.javaClass.getMethod("extractorVerifierJob", String::class.java, kotlin.coroutines.Continuation::class.java).declaringClass != MainAPI::class.java
        }.getOrDefault(false)

    private val resolveSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /** The hidden browser of an extension (a Cloudflare check, a page that shows the video address only to a browser) is the app's: the app opens it and sends what it sees */
    internal class RemoteBrowser(private val rpc: () -> RpcPeer) : WebViewResolver.Remote {
        companion object {
            internal const val MAX_REQUEST_BODY_BYTES = 1_048_576
        }

        override suspend fun resolve(
            resolver: WebViewResolver, request: Request, requestCallBack: (Request) -> Boolean,
        ): Pair<Request?, List<Request>> {
            val resolveId = "wv-${resolveSeq.incrementAndGet()}"
            val body = mapper.createObjectNode()
                .put("resolveId", resolveId)
                .put("url", request.url.toString())
                .put("method", request.method)
                .put("useOkhttp", resolver.useOkhttp)
                .put("intercept", source(resolver.interceptUrl))
                .put("userAgent", resolver.userAgent)
                .put("script", resolver.script)
                .put("timeout", resolver.timeout)
            body.set<JsonNode>("headers", mapper.valueToTree(request.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }))
            body.set<JsonNode>("additional", mapper.valueToTree(resolver.additionalUrls.map { source(it) }))
            request.body?.takeIf { !it.isOneShot() }?.let { reqBody ->
                val declared = runCatching { reqBody.contentLength() }.getOrDefault(-1L)
                if (declared <= MAX_REQUEST_BODY_BYTES) {
                    val buf = okio.Buffer()
                    if (runCatching { reqBody.writeTo(buf) }.isSuccess && buf.size <= MAX_REQUEST_BODY_BYTES) {
                        val bytes = buf.readByteArray()
                        body.put("body", java.util.Base64.getEncoder().encodeToString(bytes))
                        val contentType = reqBody.contentType()?.toString() ?: request.header("Content-Type")
                        if (!contentType.isNullOrBlank()) body.put("contentType", contentType)
                    } else {
                        Log.w(TAG, "initial webview request body exceeded $MAX_REQUEST_BODY_BYTES bytes and was omitted")
                    }
                } else {
                    Log.w(TAG, "initial webview request body ($declared bytes) exceeded $MAX_REQUEST_BODY_BYTES bytes and was omitted")
                }
            }
            val collected = ArrayList<Request>()
            var final: Request? = null
            // a Cloudflare check may be held until its extension is the one in use (see IsolatedHost.webview): the call waits as long
            val cloudflareSolve = source(resolver.interceptUrl) == ".^"
            val hold = if (cloudflareSolve) 190_000 else 15_000
            // the extension says "enough" by returning true from its callback (it saw the .m3u8 it waits for): ask the host to stop the page cooperatively
            // so the host still emits final cookies and webViewUserAgent before closing the page instead of losing them to abrupt cancellation
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            val reply: JsonNode? = kotlinx.coroutines.coroutineScope {
                val peerRef = rpc()
                val stopBody = mapper.createObjectNode().put("resolveId", resolveId)
                val d = async {
                    peerRef.call("webview", body, resolver.timeout + hold) { op, node ->
                        when (op) {
                            "request" -> runCatching { toRequest(node) }
                                .onFailure { Log.w(TAG, "failed to reconstruct webview request: ${it.message ?: it.javaClass.simpleName}", it) }
                                .getOrNull()?.let { r ->
                                    synchronized(collected) { collected += r }
                                    if (requestCallBack(r) && !cloudflareSolve && stop.compareAndSet(false, true)) {
                                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                                            runCatching { peerRef.call("webviewStop", stopBody, 5_000) }
                                        }
                                    }
                                }
                            "script" -> resolver.scriptCallback?.invoke(node.asText())
                        }
                    }
                }
                d.await()
            }
            if (reply == null) return null to synchronized(collected) { collected.toList() }
            // the cookies the app's browser holds for this site (and allowed redirect hosts) are reconciled into this process's jar
            val reconciledHosts = reply.get("hosts")?.mapNotNull { it.asText()?.takeIf { h -> h.isNotBlank() } }.orEmpty()
            val incomingCookies = reply.get("cookies")?.mapNotNull { c ->
                runCatching {
                    val parsed = mapper.treeToValue(c, com.lagradost.desktop.runtime.web.WebCookie::class.java)
                    parsed.copy(sameSite = com.lagradost.desktop.runtime.web.WebCookies.normalizeSameSite(parsed.sameSite))
                }.getOrNull()
            }.orEmpty()
            if (reconciledHosts.isNotEmpty() || incomingCookies.isNotEmpty()) {
                com.lagradost.desktop.runtime.web.WebCookies.reconcileHosts(reconciledHosts, incomingCookies)
            }
            // Cloudflare ties its clearance to the user agent that passed the check: this process's requests use the browser's from now on
            reply.get("userAgent")?.asText()?.takeIf { it.isNotBlank() }?.let { WebViewResolver.webViewUserAgent = it }
            // the extension looks for the clearance in the cookies while its page works (CloudflareKiller does, at every request of the page); here the cookies come only when the page
            // has ended, so it looks once more now that they are in: without that look it never found the clearance the app's browser had earned and went on without it
            if (cloudflareSolve) runCatching { requestCallBack(request) }
            reply.get("final")?.takeIf { !it.isNull }?.let {
                final = runCatching { toRequest(it) }
                    .onFailure { err -> Log.w(TAG, "failed to reconstruct final webview request: ${err.message ?: err.javaClass.simpleName}", err) }
                    .getOrNull()
            }
            val extra = synchronized(collected) { collected.filter { it.url != final?.url } }
            return final to extra
        }

        /** A pattern as text, with the case flag (the browser side builds a Regex from it) */
        private fun source(r: Regex) = if (RegexOption.IGNORE_CASE in r.options) "(?i)" + r.pattern else r.pattern

        internal fun toRequest(node: JsonNode): Request {
            val builder = Request.Builder().url(node.get("url").asText())
            var contentType: String? = node.get("contentType")?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
            node.get("headers")?.fields()?.forEach { (k, v) ->
                val value = v.asText()
                if (contentType == null && k.equals("Content-Type", ignoreCase = true)) contentType = value
                builder.header(k, value)
            }
            val method = node.get("method")?.asText()?.trim()?.uppercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "GET"
            val bodyBytes = node.get("body")?.takeIf { !it.isNull && it.isTextual }?.asText()?.let { encoded ->
                val decoded = java.util.Base64.getDecoder().decode(encoded)
                if (decoded.size <= MAX_REQUEST_BODY_BYTES) decoded else null
            }
            val mediaType = contentType?.let { okhttp3.MediaType.run { it.toMediaTypeOrNull() } }
            val reqBody = when {
                bodyBytes != null && okhttp3.internal.http.HttpMethod.permitsRequestBody(method) ->
                    okhttp3.RequestBody.run { bodyBytes.toRequestBody(mediaType) }
                okhttp3.internal.http.HttpMethod.requiresRequestBody(method) ->
                    okhttp3.RequestBody.run { ByteArray(0).toRequestBody(mediaType) }
                else -> null
            }
            return builder.method(method, reqBody).build()
        }
    }
}
