package com.lagradost.desktop.runtime.web

import android.util.Log
import android.webkit.JsBridge
import com.lagradost.desktop.runtime.AndroidRuntime
import me.friwi.jcefmaven.CefAppBuilder
import me.friwi.jcefmaven.EnumProgress
import me.friwi.jcefmaven.MavenCefAppHandlerAdapter
import org.cef.CefApp
import org.cef.CefClient
import org.cef.CefSettings
import org.cef.callback.CefCookieVisitor
import org.cef.misc.BoolRef
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import org.json.JSONObject
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.io.File
import java.net.URI
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns the Chromium Embedded Framework instance used for every WebView (extension WebViews,
 * WebViewResolver, Cloudflare bypass and the in-app browser).
 */
object JcefRuntime {
    private const val TAG = "JcefRuntime"
    private const val SENTINEL_URL = "https://cloudstream-cookie-sentinel.invalid/"
    private const val GPU_MODE_PROPERTY = "cloudstream.jcef.gpu"
    private const val GPU_INIT_MARKER_FILE = "jcef-gpu-init.marker"
    const val BRIDGE_ORIGIN = JsBridge.ORIGIN

    /** Policy mode for Chromium GPU acceleration (`-Dcloudstream.jcef.gpu=auto|on|off`). */
    enum class GpuMode {
        AUTO,
        ON,
        OFF,
    }

    /** Evaluated GPU policy decision for JCEF startup. */
    data class GpuDecision(
        val disableGpu: Boolean,
        val reason: String,
    )

    /** Snapshot of host environment signals used to decide whether Chromium GPU acceleration is safe. */
    internal data class GpuEnvironment(
        val osName: String,
        val gpuProperty: String?,
        val gpuVideoAllowed: Boolean,
        val skikoRenderApi: String?,
        val awtHeadless: Boolean,
        val display: String?,
        val waylandDisplay: String?,
        val hasReadableDriRenderNode: Boolean,
        val priorCrashMarkerPresent: Boolean,
    )

    /**
     * Supplied by the desktop app (`Graphics.gpuVideoAllowed`) so `--safe-graphics`, `--software`,
     * and automatic renderer fallback disable Chromium hardware GPU acceleration as well.
     */
    @Volatile
    var gpuAllowedProvider: () -> Boolean = { true }

    internal fun parseGpuMode(raw: String?): GpuMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "on", "true", "1", "hardware" -> GpuMode.ON
        "off", "false", "0", "software" -> GpuMode.OFF
        else -> GpuMode.AUTO
    }

    internal fun startupMarkerFile(dataDir: File): File = File(dataDir, GPU_INIT_MARKER_FILE)

    internal fun recordStartupMarker(marker: File) {
        runCatching {
            marker.parentFile?.mkdirs()
            marker.writeText("jcef-gpu-init=${System.currentTimeMillis()}\n")
        }
    }

    internal fun clearStartupMarker(marker: File) {
        runCatching {
            if (marker.exists()) marker.delete()
        }
    }

    internal fun hasReadableDriRenderNode(driDir: File = File("/dev/dri")): Boolean {
        if (!driDir.isDirectory) return false
        return runCatching {
            driDir.listFiles()?.any { node ->
                node.name.startsWith("renderD") && node.exists() && !node.isDirectory && node.canRead()
            } == true
        }.getOrDefault(false)
    }

    private fun isSoftwareSkikoApi(renderApi: String?): Boolean {
        val normalized = renderApi?.trim()?.uppercase(Locale.ROOT) ?: return false
        return normalized == "SOFTWARE" || normalized.startsWith("SOFTWARE_")
    }

    internal fun evaluateGpuPolicy(env: GpuEnvironment): GpuDecision {
        val isLinux = env.osName.lowercase(Locale.ROOT).contains("linux")
        return when (parseGpuMode(env.gpuProperty)) {
            GpuMode.ON -> GpuDecision(disableGpu = false, reason = "explicit -D$GPU_MODE_PROPERTY=on")
            GpuMode.OFF -> GpuDecision(disableGpu = true, reason = "explicit -D$GPU_MODE_PROPERTY=off")
            GpuMode.AUTO -> when {
                !env.gpuVideoAllowed || isSoftwareSkikoApi(env.skikoRenderApi) ->
                    GpuDecision(disableGpu = true, reason = "safe graphics / software renderer")
                !isLinux ->
                    GpuDecision(disableGpu = false, reason = "hardware GPU allowed")
                env.priorCrashMarkerPresent ->
                    GpuDecision(disableGpu = true, reason = "prior JCEF GPU startup crash marker present")
                env.awtHeadless ->
                    GpuDecision(disableGpu = true, reason = "AWT headless environment")
                env.display.isNullOrBlank() && env.waylandDisplay.isNullOrBlank() ->
                    GpuDecision(disableGpu = true, reason = "DISPLAY and WAYLAND_DISPLAY are unset")
                !env.hasReadableDriRenderNode ->
                    GpuDecision(disableGpu = true, reason = "no readable DRI3 render node under /dev/dri")
                else ->
                    GpuDecision(disableGpu = false, reason = "DRI3 render node available")
            }
        }
    }

    internal fun gpuArgs(decision: GpuDecision): List<String> =
        if (decision.disableGpu) listOf("--disable-gpu", "--disable-gpu-compositing") else emptyList()

    internal fun buildJcefArgs(policy: BrowserRuntimePolicy, gpuDecision: GpuDecision): List<String> = buildList {
        // Headless and background browsers must run at full speed (Cloudflare challenges rely on timers)
        add("--disable-background-timer-throttling")
        add("--disable-renderer-backgrounding")
        add("--disable-backgrounding-occluded-windows")
        // the on-device AI model service is a helper process that outlives its parent for hours; nothing here needs it
        add("--disable-features=CalculateNativeWinOcclusion,HardwareMediaKeyHandling,MediaSessionService,OptimizationGuideModelExecution,OptimizationGuideOnDeviceModel,OnDeviceModelService")
        add("--autoplay-policy=no-user-gesture-required")
        add("--mute-audio")
        // no page may ask for the camera, the microphone, the location or notifications
        add("--deny-permission-prompts")
        add("--use-fake-device-for-media-stream")
        add("--disable-blink-features=AutomationControlled")
        add("--no-first-run")
        add("--no-default-browser-check")
        // no Chrome components (Widevine, speech, AI models: 110 MB in the profile), fewer renderer processes
        add("--disable-component-update")
        add("--renderer-process-limit=${policy.rendererProcessLimit}")
        addAll(gpuArgs(gpuDecision))
    }

    private fun currentGpuEnvironment(dataDir: File, policy: BrowserRuntimePolicy): GpuEnvironment = GpuEnvironment(
        osName = System.getProperty("os.name").orEmpty(),
        gpuProperty = System.getProperty(GPU_MODE_PROPERTY),
        gpuVideoAllowed = policy.gpuAllowed && runCatching { gpuAllowedProvider() }.getOrDefault(true),
        skikoRenderApi = System.getProperty("skiko.renderApi"),
        awtHeadless = runCatching { GraphicsEnvironment.isHeadless() }.getOrDefault(true),
        display = System.getenv("DISPLAY"),
        waylandDisplay = System.getenv("WAYLAND_DISPLAY"),
        hasReadableDriRenderNode = hasReadableDriRenderNode(),
        priorCrashMarkerPresent = runCatching { startupMarkerFile(dataDir).isFile }.getOrDefault(false),
    )

    private val activePages = ConcurrentHashMap.newKeySet<Any>()

    internal fun registerActivePage(page: Any) {
        activePages.add(page)
    }

    internal fun unregisterActivePage(page: Any) {
        activePages.remove(page)
    }

    internal val activePageCount: Int get() = activePages.size

    internal fun hasActivePages(): Boolean = activePages.isNotEmpty()

    internal fun clearActivePagesForTest() {
        activePages.clear()
    }

    internal fun runPeriodicCookiePull(refresh: (() -> Unit) -> Unit = { then -> refreshCookiesThen(then = then) }): Boolean {
        if (!hasActivePages()) return false
        refresh {}
        return true
    }

    /** Chrome version shipped by the bundled CEF, used for the default user agent */
    const val CHROME_VERSION = "146.0.7680.179"

    /** Builds CDP `Emulation.setUserAgentOverride` parameters including structured `userAgentMetadata` for Sec-CH-UA headers. */
    internal fun userAgentOverrideParams(ua: String): JSONObject =
        BrowserIdentity.userAgentOverrideParams(ua, CHROME_VERSION)

    /** Derives the default Chromium user agent for a given host OS name. */
    internal fun configuredUserAgentFor(osName: String, chromeVersion: String = CHROME_VERSION): String =
        BrowserIdentity.defaultChromiumUserAgent(chromeVersion, osName)

    /** Desktop Chrome user agent used by all browsers (and reported by WebSettings) */
    internal val configuredUserAgent: String = configuredUserAgentFor(System.getProperty("os.name").orEmpty())

    @Volatile private var observedUserAgent: String? = null
    val defaultUserAgent: String get() = observedUserAgent ?: configuredUserAgent

    internal fun observeDefaultUserAgent(value: String?) {
        if (!value.isNullOrBlank()) observedUserAgent = value
    }

    @Volatile
    private var app: CefApp? = null
    @Volatile private var cookieBackend: WebCookies.BrowserBackend? = null
    private val initFuture = CompletableFuture<CefApp>()
    private val nativeCookieCallback = ThreadLocal.withInitial { false }
    internal val canWaitForCookieRead: Boolean get() = !nativeCookieCallback.get()

    private fun detachCookieBackend() {
        if (WebCookies.backend === cookieBackend) WebCookies.backend = null
        cookieBackend = null
    }

    /** shouldInterceptRequest runs on CEF's cookie/IO thread, unlike Android UI callbacks. */
    internal fun <T> inNativeCookieCallback(block: () -> T): T {
        val previous = nativeCookieCallback.get()
        nativeCookieCallback.set(true)
        return try { block() } finally { nativeCookieCallback.set(previous) }
    }

    @Volatile
    var progressListener: ((state: String, percent: Float) -> Unit)? = null

    @Volatile
    var initError: Throwable? = null
        private set

    val isReady: Boolean get() = app != null

    private var started = false

    /** Called once when Chromium is started (the app remembers it was needed, to start it early next time) */
    @Volatile
    var onStarted: (() -> Unit)? = null

    /** Start initialisation in the background (idempotent) */
    fun startAsync() {
        synchronized(this) {
            if (started) return
            started = true
        }
        runCatching { onStarted?.invoke() }
        // who needed Chromium (it takes the window's thread for its pump and its start), for the log of a bug report
        Log.i(TAG, "started by: " + Throwable().stackTrace.drop(1).filter { !it.className.startsWith("kotlin") }.take(10).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" })
        Thread({
            try {
                initFuture.complete(init())
            } catch (t: Throwable) {
                initError = t
                Log.e(TAG, "Failed to initialise JCEF: ${Log.getStackTraceString(t)}")
                initFuture.completeExceptionally(t)
            }
        }, "jcef-init").apply { isDaemon = true }.start()
    }

    /** Blocks until CEF is ready. Must not be called from the CEF UI thread. */
    fun await(timeoutMs: Long = 120_000): CefApp {
        app?.let { return it }
        startAsync()
        return initFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Returns true when [command] is a Chromium helper binary (`jcef_helper` or `jcef_helper.exe`) inside [dir]. */
    internal fun isHelperExecutable(command: String, dir: File): Boolean {
        val installDir = dir.toPath().toAbsolutePath().normalize()
        val executable = runCatching { File(command.replace('\\', '/')).toPath().normalize() }.getOrNull() ?: return false
        if (!executable.isAbsolute || executable == installDir || !executable.startsWith(installDir)) return false
        val fileName = executable.fileName.toString()
        return fileName == "jcef_helper" || fileName.equals("jcef_helper.exe", ignoreCase = true)
    }

    /** Chromium's helper processes (`jcef_helper` / `jcef_helper.exe`: gpu, renderer, network) that run from [dir] */
    internal fun helperProcesses(dir: File): List<ProcessHandle> {
        return runCatching {
            ProcessHandle.allProcesses().filter { p ->
                p.info().command().map { c -> isHelperExecutable(c, dir) }.orElse(false)
            }.toList()
        }.getOrDefault(emptyList())
    }

    /**
     * The helpers are separate processes and the app ends with exitProcess(), CEF is never disposed: a helper that outlives the app keeps files of
     * the data folder open for ever (one ran for 26 hours and made the installer fail with "another application has exclusive access to
     * chrome_debug.log"). So the helpers of this run are stopped when the app ends, and the ones that a crashed or killed run left behind
     * (their parent is gone) are stopped before the next start.
     */
    private fun stopStrayHelpers(dir: File) {
        helperProcesses(dir).filter { it.parent().isEmpty }.forEach { runCatching { it.destroyForcibly() } }
    }

    private fun stopOwnHelpers(dir: File) {
        val mine = runCatching { ProcessHandle.current().descendants().map { it.pid() }.toList().toSet() }.getOrDefault(emptySet())
        helperProcesses(dir).filter { it.pid() in mine || it.parent().isEmpty }.forEach { runCatching { it.destroyForcibly() } }
    }

    private fun init(): CefApp {
        val installDir = File(AndroidRuntime.dataDir, "jcef")
        val cacheDir = File(AndroidRuntime.dataDir, "webview")
        cacheDir.mkdirs()
        stopStrayHelpers(installDir)
        Runtime.getRuntime().addShutdownHook(Thread({ stopOwnHelpers(installDir) }, "jcef-helpers-stop"))
        val builder = CefAppBuilder()
        builder.setInstallDir(installDir)
        builder.setProgressHandler { state, percent ->
            val name = when (state) {
                EnumProgress.LOCATING -> "locating"
                EnumProgress.DOWNLOADING -> "downloading"
                EnumProgress.EXTRACTING -> "extracting"
                EnumProgress.INSTALL -> "installing"
                EnumProgress.INITIALIZING -> "initializing"
                EnumProgress.INITIALIZED -> "initialized"
                else -> state.name.lowercase()
            }
            progressListener?.invoke(name, percent)
        }
        val settings = builder.cefSettings
        settings.windowless_rendering_enabled = true
        settings.root_cache_path = cacheDir.absolutePath
        settings.cache_path = File(cacheDir, "Default").absolutePath
        settings.persist_session_cookies = true
        settings.user_agent = defaultUserAgent
        settings.log_severity = CefSettings.LogSeverity.LOGSEVERITY_DISABLE
        settings.locale = java.util.Locale.getDefault().toLanguageTag()
        val runtimePolicy = WebRuntime.policy
        val gpuEnv = currentGpuEnvironment(AndroidRuntime.dataDir, runtimePolicy)
        val isLinux = gpuEnv.osName.lowercase(Locale.ROOT).contains("linux")
        val gpuDecision = evaluateGpuPolicy(gpuEnv)
        if (isLinux || gpuDecision.disableGpu) {
            Log.i(TAG, "JCEF GPU policy (${gpuEnv.osName}): disableGpu=${gpuDecision.disableGpu} (${gpuDecision.reason}), lowEnd=${runtimePolicy.lowEnd}")
        }
        builder.addJcefArgs(*buildJcefArgs(runtimePolicy, gpuDecision).toTypedArray())
        builder.setAppHandler(object : MavenCefAppHandlerAdapter() {
            override fun stateHasChanged(state: CefApp.CefAppState) {
                if (state == CefApp.CefAppState.TERMINATED) {
                    app = null
                    detachCookieBackend()
                }
            }
        })
        val markerFile = startupMarkerFile(AndroidRuntime.dataDir)
        val trackGpuCrashMarker = isLinux && !gpuDecision.disableGpu
        if (trackGpuCrashMarker) {
            recordStartupMarker(markerFile)
        }
        val cefApp = builder.build()
        if (trackGpuCrashMarker) {
            clearStartupMarker(markerFile)
        }
        app = cefApp
        Log.i(TAG, "JCEF ${cefApp.version} initialised")
        // Guarantees that cookie visitors are called at least once, see visitCookies
        CefCookieManager.getGlobalManager()?.setCookie(
            SENTINEL_URL, CefCookie("cs_sentinel", "1", "cloudstream-cookie-sentinel.invalid", "/", false, false, Date(), Date(), false, Date())
        )
        // the app's jar (WebCookies) is the one that counts: Chromium gets it now, mirrors every change, and hands its jar back after page
        // loads and every two seconds (a Cloudflare check sets its cookie without a new page)
        runCatching {
            val jarCookies = WebCookies.all()
            val existingCookies = if (jarCookies.isEmpty()) null else runCatching { readCookies(1200).map(::toWebCookie) }.getOrNull()
            syncInitialCookies(
                jarCookies = jarCookies,
                browserCookies = existingCookies,
                deleteAll = { deleteCookies(null, null) },
                deleteOne = ::deleteCookie,
                pushOne = ::pushCookie,
            )
            WebCookies.backend = object : WebCookies.BrowserBackend {
                override fun push(cookie: WebCookie) = cookieReads.execute { pushCookie(cookie) }
                override fun delete(cookie: WebCookie) = cookieReads.execute { deleteCookie(cookie) }
                override fun deleteAll() = cookieReads.execute { deleteCookies(null, null) }
                override fun canWaitForCookies(): Boolean = canWaitForCookieRead
                override fun readCookies(complete: (List<WebCookie>?) -> Unit) = cookieReads.execute {
                    complete(if (isReady) runCatching { readCookies(1200).map(::toWebCookie) }.getOrNull() else null)
                }
            }.also { cookieBackend = it }
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "jcef-cookie-pull").also { it.isDaemon = true } }
                .scheduleWithFixedDelay({ runPeriodicCookiePull() }, 2, 2, TimeUnit.SECONDS)
        }.onFailure { Log.w(TAG, "cookies not shared with Chromium: ${it.message}") }
        return cefApp
    }

    internal fun syncInitialCookies(
        jarCookies: List<WebCookie>,
        browserCookies: List<WebCookie>?,
        deleteAll: () -> Unit,
        deleteOne: (WebCookie) -> Unit,
        pushOne: (WebCookie) -> Unit,
    ) {
        if (jarCookies.isEmpty()) {
            deleteAll()
            return
        }
        if (browserCookies == null) {
            jarCookies.forEach(pushOne)
            return
        }
        val jarByKey = jarCookies.associateBy { it.key }
        val browserByKey = browserCookies.associateBy { it.key }
        for ((key, existing) in browserByKey) {
            if (key !in jarByKey) {
                deleteOne(existing)
            }
        }
        for ((key, desired) in jarByKey) {
            val existing = browserByKey[key]
            if (existing == null || !sameJcefCookie(existing, desired)) {
                pushOne(desired)
            }
        }
    }

    private fun sameJcefCookie(a: WebCookie, b: WebCookie): Boolean {
        if (a.value != b.value || a.secure != b.secure || a.httpOnly != b.httpOnly) return false
        val ae = a.expires
        val be = b.expires
        if (ae == null || be == null) return ae == be
        return kotlin.math.abs(ae - be) < 2_000L
    }

    private fun deleteCookie(cookie: WebCookie) {
        deleteCookies("https://${cookie.domain.removePrefix(".")}${cookie.path}", cookie.name)
        deleteCookies("http://${cookie.domain.removePrefix(".")}${cookie.path}", cookie.name)
    }

    private fun toWebCookie(c: CefCookie): WebCookie =
        WebCookie(c.name, c.value ?: "", c.domain ?: "", c.path ?: "/", if (c.hasExpires) c.expires?.time else null, c.secure, c.httponly)

    private fun pushCookie(c: WebCookie) {
        val cm = CefCookieManager.getGlobalManager() ?: return
        val hostOnly = !c.domain.startsWith(".")
        val cookie = CefCookie(
            c.name, c.value, if (hostOnly) "" else c.domain, c.path, c.secure, c.httpOnly, Date(), Date(), c.expires != null, Date(c.expires ?: 0L),
        )
        cm.setCookie("https://${c.domain.removePrefix(".")}${c.path}", cookie)
    }

    fun createClient(): CefClient = await().createClient()

    fun shutdown() {
        detachCookieBackend()
        try {
            app?.dispose()
        } catch (_: Throwable) {
        }
        app = null
    }

    // ------------------------------------------------------------------ cookies

    private val cookieSnapshot = AtomicReference<List<CefCookie>>(emptyList())

    /** Until when the UI thread does not wait for the browser's cookie answer (it was slow, see [allCookies]) */
    @Volatile
    private var slowUntil = 0L
    private val cookieRefreshPosted = AtomicBoolean(false)
    private val cookieReads = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jcef-cookies").apply { isDaemon = true }
    }

    private fun cookieManager(): CefCookieManager? {
        await()
        return CefCookieManager.getGlobalManager()
    }

    /**
     * All cookies in the store.
     * Plugins poll this from the UI thread (Cloudflare dialogs). An empty jar never calls the
     * visitor, so a blocking wait there freezes the window for the whole timeout. The UI thread
     * gets the last snapshot and a refresh runs beside it.
     */
    fun allCookies(timeoutMs: Long = 5000): List<CefCookie> {
        // A running browser answers in milliseconds (the sentinel cookie makes the visitor run even for an empty jar), so the UI
        // thread reads the real jar, briefly. Logins read the cookie their page has just set in onPageFinished (FebBox `ui`
        // in StreamPlay / CineStream): the last snapshot did not have it yet and the token was never saved.
        // A browser that is busy (rendering a Cloudflare challenge page) does not answer in time, and a Cloudflare dialog asks every
        // moment: each of those reads held the window for the whole wait and the app seemed frozen. After a slow answer the UI thread
        // does not wait for a few seconds, it gets the snapshot (a refresh runs beside it).
        if (EventQueue.isDispatchThread() && isReady && System.currentTimeMillis() >= slowUntil) {
            val started = System.currentTimeMillis()
            val fresh = runCatching { readCookies(250) }.getOrNull()
            if (System.currentTimeMillis() - started > 120) slowUntil = System.currentTimeMillis() + 5000
            if (fresh != null && fresh.isNotEmpty()) {
                cookieSnapshot.set(fresh)
                return fresh
            }
        }
        if (EventQueue.isDispatchThread()) {
            if (cookieRefreshPosted.compareAndSet(false, true)) {
                cookieReads.execute {
                    try {
                        runCatching { readCookies(timeoutMs) }.getOrNull()?.let(cookieSnapshot::set)
                    } finally {
                        cookieRefreshPosted.set(false)
                    }
                }
            }
            return cookieSnapshot.get()
        }
        val fresh = runCatching { readCookies(timeoutMs) }.getOrNull() ?: return cookieSnapshot.get()
        cookieSnapshot.set(fresh)
        return fresh
    }

    /** Reads the jar into the snapshot (off the UI thread, at most [timeoutMs]), then runs [then] */
    fun refreshCookiesThen(timeoutMs: Long = 3000, then: () -> Unit) {
        val ticket = WebCookies.beginBrowserRead()
        cookieReads.execute {
            try {
                if (!isReady) return@execute
                runCatching {
                    readCookies(timeoutMs).also {
                        if (WebCookies.replaceAll(it.map(::toWebCookie), ticket)) cookieSnapshot.set(it)
                    }
                }
            } finally {
                then()
            }
        }
    }

    private fun readCookies(timeoutMs: Long): List<CefCookie> {
        val cm = cookieManager() ?: error("Cookie manager unavailable")
        val result = ArrayList<CefCookie>()
        val latch = CountDownLatch(1)
        val visitor = CefCookieVisitor { cookie: CefCookie, count: Int, total: Int, _: BoolRef ->
            synchronized(result) { result.add(cookie) }
            if (total <= 0 || count + 1 >= total) latch.countDown()
            true
        }
        check(cm.visitAllCookies(visitor)) { "Cookie enumeration rejected" }
        check(latch.await(timeoutMs, TimeUnit.MILLISECONDS)) { "Cookie enumeration timed out" }
        return synchronized(result) { result.filter { it.domain?.removePrefix(".") != "cloudstream-cookie-sentinel.invalid" } }
    }

    private fun domainMatches(host: String, domain: String): Boolean {
        val d = domain.removePrefix(".").lowercase()
        val h = host.lowercase()
        return h == d || h.endsWith(".$d")
    }

    /** Cookies that would be sent to [url], in "name=value; name2=value2" form (Android CookieManager.getCookie) */
    fun cookieHeader(url: String): String? {
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return null
        }
        val host = uri.host ?: return null
        val path = (uri.rawPath ?: "/").ifEmpty { "/" }
        val secure = uri.scheme.equals("https", true) || uri.scheme.equals("wss", true)
        val now = Date()
        val matching = allCookies().filter { c ->
            domainMatches(host, c.domain ?: "") &&
                    (path.startsWith(c.path ?: "/")) &&
                    (!c.secure || secure) &&
                    (!c.hasExpires || c.expires == null || c.expires.after(now))
        }.sortedByDescending { it.path?.length ?: 0 }
        if (matching.isEmpty()) return null
        return matching.joinToString("; ") { "${it.name}=${it.value}" }
    }

    /** Parse a Set-Cookie style string and store it (Android CookieManager.setCookie) */
    fun setCookie(url: String, value: String): Boolean {
        val cm = cookieManager() ?: return false
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return false
        }
        val parts = value.split(';').map { it.trim() }
        val nv = parts.firstOrNull() ?: return false
        val eq = nv.indexOf('=')
        val name = if (eq >= 0) nv.substring(0, eq).trim() else nv
        val v = if (eq >= 0) nv.substring(eq + 1).trim() else ""
        var domain = ""
        var path = "/"
        var secure = false
        var httpOnly = false
        var expires: Date? = null
        for (attr in parts.drop(1)) {
            val i = attr.indexOf('=')
            val k = (if (i >= 0) attr.substring(0, i) else attr).trim().lowercase()
            val av = if (i >= 0) attr.substring(i + 1).trim() else ""
            when (k) {
                "domain" -> domain = av
                "path" -> path = av.ifEmpty { "/" }
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "max-age" -> av.toLongOrNull()?.let { expires = Date(System.currentTimeMillis() + it * 1000) }
                "expires" -> if (expires == null) expires = parseHttpDate(av)
            }
        }
        val cookie = CefCookie(name, v, domain, path, secure, httpOnly, Date(), Date(), expires != null, expires ?: Date())
        val target = if (uri.scheme == null) "https://$url" else url
        return cm.setCookie(target, cookie)
    }

    private fun parseHttpDate(s: String): Date? {
        val formats = arrayOf("EEE, dd MMM yyyy HH:mm:ss zzz", "EEE, dd-MMM-yyyy HH:mm:ss zzz", "EEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy")
        for (f in formats) {
            try {
                return java.text.SimpleDateFormat(f, java.util.Locale.US).parse(s)
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun deleteCookies(url: String?, name: String?): Boolean {
        val cm = cookieManager() ?: return false
        val ok = cm.deleteCookies(url ?: "", name ?: "")
        if (url.isNullOrEmpty()) {
            cm.setCookie(
                SENTINEL_URL, CefCookie("cs_sentinel", "1", "cloudstream-cookie-sentinel.invalid", "/", false, false, Date(), Date(), false, Date())
            )
        }
        return ok
    }
}
