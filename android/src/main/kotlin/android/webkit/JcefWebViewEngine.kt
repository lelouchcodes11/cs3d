package android.webkit

import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.view.MotionEvent
import android.view.View
import com.lagradost.desktop.runtime.web.BrowserIdentity
import com.lagradost.desktop.runtime.web.JcefRuntime
import com.lagradost.desktop.runtime.web.WebRuntime
import com.lagradost.desktop.runtime.web.WebViewUrlKey
import org.cef.CefClient
import org.cef.CefSettings
import org.cef.browser.CefBrowser
import org.cef.browser.CefBrowserHeadlessOsr
import org.cef.browser.CefFrame
import org.cef.callback.CefBeforeDownloadCallback
import org.cef.callback.CefCallback
import org.cef.callback.CefDownloadItem
import org.cef.callback.CefJSDialogCallback
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefDownloadHandlerAdapter
import org.cef.handler.CefJSDialogHandler
import org.cef.handler.CefJSDialogHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceHandlerAdapter
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefPostData
import org.cef.network.CefPostDataElement
import org.cef.network.CefRequest
import org.cef.network.CefResponse
import org.json.JSONObject
import java.awt.EventQueue
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Lets a few browsers start at a time. A browser holds its place until it is destroyed; one that waits longer than
 * [MAX_WAIT_MS] starts anyway, so an extension that never destroys its WebView cannot block every later one.
 */
internal object BrowserGate {
    private const val MAX_WAIT_MS = 20_000L
    private val lock = Any()
    private var active = 0
    private val waiting = ArrayDeque<Ticket>()
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "webview-gate").also { it.isDaemon = true } }

    internal fun limit(): Int = WebRuntime.policy.jcefBrowserGateLimit

    private class Ticket(val start: () -> Unit) {
        val started = AtomicBoolean(false)
    }

    fun enter(start: () -> Unit) {
        val ticket = Ticket(start)
        val now = synchronized(lock) {
            if (active < limit()) { active++; true } else { waiting.addLast(ticket); false }
        }
        if (now) {
            ticket.started.set(true)
            start()
        } else {
            timer.schedule({ force(ticket) }, MAX_WAIT_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun force(ticket: Ticket) {
        val go = synchronized(lock) {
            if (ticket.started.compareAndSet(false, true)) { waiting.remove(ticket); active++; true } else false
        }
        if (go) ticket.start()
    }

    fun leave() {
        var next: Ticket? = null
        synchronized(lock) {
            if (active - 1 < limit()) {
                while (waiting.isNotEmpty()) {
                    val candidate = waiting.removeFirst()
                    if (candidate.started.compareAndSet(false, true)) { next = candidate; break }
                }
            }
            if (next == null) active = (active - 1).coerceAtLeast(0)
        }
        next?.start?.invoke()
    }

    internal fun resetForTest() {
        synchronized(lock) {
            active = 0
            waiting.clear()
        }
    }
}

/**
 * Bridges one android.webkit.WebView to a JCEF off-screen browser, translating Chromium events to
 * WebViewClient/WebChromeClient callbacks with Android threading semantics: page callbacks on the
 * main (UI) thread, shouldInterceptRequest on a background thread.
 */
internal class JcefWebViewEngine(private val view: WebView) : WebViewBackend {
    companion object {
        private const val TAG = "WebView"
        private const val DEFAULT_WIDTH = 1280
        private const val DEFAULT_HEIGHT = 720
        private val bridgeExecutor = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
            maxThreads = 8,
            name = "JavaBridge",
            queueCapacity = 128,
        )
        private val setupExecutor = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
            maxThreads = 4,
            name = "webview-setup",
            queueCapacity = 128,
        )
    }

    private val main = Handler(Looper.getMainLooper())
    private val browserLock = Object()
    private val serialLock = Any()
    private val serialQueue = ArrayDeque<() -> Unit>()
    private var serialRunning = false
    @Volatile private var client: CefClient? = null
    @Volatile private var browser: CefBrowser? = null
    @Volatile private var created = false
    @Volatile private var destroyed = false
    private val pending = CopyOnWriteArrayList<(CefBrowser) -> Unit>()
    private var creating = AtomicBoolean(false)

    @Volatile override var title: String? = null
    @Volatile override var progress: Int = 0
    @Volatile override var originalUrl: String? = null
    @Volatile override var contentHeight: Int = 0
    @Volatile private var lastUrl: String? = null
    @Volatile private var navigating: String? = null
    @Volatile private var attached = false
    internal var bridgeExecutorForTest: Executor? = null

    /** URLs whose next main frame navigation is initiated by loadUrl (no shouldOverrideUrlLoading) */
    private val programmatic = ConcurrentHashMap.newKeySet<String>()
    private val pendingHeaders = ConcurrentHashMap<String, Map<String, String>>()
    private val pendingPost = ConcurrentHashMap<String, ByteArray>()
    private val pendingData = ConcurrentHashMap<String, Triple<String, String, String>>()
    @Volatile private var inlinePage: InlineHtmlPage? = null
    private val jsInterfaces = ConcurrentHashMap<String, Any>()
    private var bridgeScriptId: String? = null
    private val docScriptSerial = java.util.concurrent.atomic.AtomicInteger()
    private val docScripts = ConcurrentHashMap<Int, String>()
    private val docScriptNativeIds = ConcurrentHashMap<Int, String>()
    @Volatile private var audioMuted = true

    @Volatile private var overridesIntercept = false
    @Volatile private var overridesLoadResource = false
    @Volatile private var overridesHttpError = false
    @Volatile private var overridesOverrideUrl = false

    init {
        clientChanged()
    }

    override fun clientChanged() {
        val c = view.client
        fun overridden(name: String, vararg types: Class<*>): Boolean = try {
            c.javaClass.getMethod(name, *types).declaringClass != WebViewClient::class.java
        } catch (e: NoSuchMethodException) {
            false
        }
        overridesIntercept = overridden("shouldInterceptRequest", WebView::class.java, WebResourceRequest::class.java) ||
                overridden("shouldInterceptRequest", WebView::class.java, String::class.java)
        overridesLoadResource = overridden("onLoadResource", WebView::class.java, String::class.java)
        overridesHttpError = overridden("onReceivedHttpError", WebView::class.java, WebResourceRequest::class.java, WebResourceResponse::class.java)
        overridesOverrideUrl = overridden("shouldOverrideUrlLoading", WebView::class.java, WebResourceRequest::class.java) ||
                overridden("shouldOverrideUrlLoading", WebView::class.java, String::class.java)
    }

    // ------------------------------------------------------------------ browser lifecycle

    internal fun runSerialized(task: () -> Unit) {
        val shouldStart = synchronized(serialLock) {
            serialQueue.addLast(task)
            if (serialRunning) {
                false
            } else {
                serialRunning = true
                true
            }
        }
        if (shouldStart) {
            setupExecutor.execute { drainSerialQueue() }
        }
    }

    private fun drainSerialQueue() {
        while (true) {
            val next = synchronized(serialLock) {
                if (serialQueue.isEmpty()) {
                    serialRunning = false
                    return
                }
                serialQueue.removeFirst()
            }
            try {
                next()
            } catch (t: Throwable) {
                if (!destroyed) Log.w(TAG, "Browser task failed: ${t.message}")
            }
        }
    }

    private fun withBrowser(action: (CefBrowser) -> Unit) {
        if (destroyed) return
        val b = browser
        if (b != null && created) {
            action(b)
            return
        }
        pending.add(action)
        ensureCreated()
    }

    private fun ensureCreated() {
        if (!creating.compareAndSet(false, true)) return
        // Chromium browsers are heavy: an extension (or a search over many providers) that opens dozens at once leaves every one
        // of them starved (DevTools calls time out, pages stay black). They start in turns.
        BrowserGate.enter {
            hasPermit.set(true)
            if (destroyed) {
                releasePermit()
                return@enter
            }
            runSerialized {
                if (destroyed) {
                    releasePermit()
                    return@runSerialized
                }
                var c: CefClient? = null
                var b: CefBrowser? = null
                try {
                    c = JcefRuntime.createClient()
                    installHandlers(c)
                    b = createBrowser(c)
                    val aborted = synchronized(browserLock) {
                        if (destroyed) {
                            true
                        } else {
                            client = c
                            browser = b
                            JcefRuntime.registerActivePage(this)
                            false
                        }
                    }
                    if (aborted) {
                        JcefRuntime.unregisterActivePage(this)
                        runCatching { b.close(true) }
                        runCatching { c.dispose() }
                        releasePermit()
                        return@runSerialized
                    }
                    b.createImmediately()
                } catch (t: Throwable) {
                    if (!destroyed) Log.e(TAG, "Failed to create browser: ${Log.getStackTraceString(t)}")
                    JcefRuntime.unregisterActivePage(this)
                    synchronized(browserLock) {
                        if (browser === b) browser = null
                        if (client === c) client = null
                    }
                    runCatching { b?.close(true) }
                    runCatching { c?.dispose() }
                    pending.clear()
                    releasePermit()
                }
            }
        }
    }

    internal fun createBrowser(c: CefClient, headless: Boolean = java.awt.GraphicsEnvironment.isHeadless()): CefBrowser =
        if (headless) CefBrowserHeadlessOsr(c, "about:blank") else c.createBrowser("about:blank", true, false)

    private val hasPermit = AtomicBoolean(false)

    private fun releasePermit() {
        if (hasPermit.compareAndSet(true, false)) BrowserGate.leave()
    }

    private fun onBrowserCreated(b: CefBrowser) {
        runSerialized {
            if (destroyed || browser !== b) return@runSerialized
            try {
                applyViewport(b)
                if (destroyed || browser !== b) return@runSerialized
                devTools(b, "Browser.getVersion")?.let { response ->
                    runCatching { JcefRuntime.observeDefaultUserAgent(JSONObject(response).optString("userAgent")) }
                }
                if (destroyed || browser !== b) return@runSerialized
                applyUserAgentInternal(b, view.jcefSettings().getUserAgentString())
                if (destroyed || browser !== b) return@runSerialized
                installBridgeScript(b)
                installDocumentStartScripts(b)
            } catch (t: Throwable) {
                if (!destroyed && browser === b) Log.w(TAG, "Browser setup failed: ${t.message}")
            }
            if (destroyed || browser !== b) {
                pending.clear()
                return@runSerialized
            }
            created = true
            val actions = pending.toList()
            pending.clear()
            for (a in actions) {
                if (destroyed || browser !== b) break
                try {
                    a(b)
                } catch (t: Throwable) {
                    Log.e(TAG, Log.getStackTraceString(t))
                }
            }
        }
    }

    internal fun devTools(b: CefBrowser, method: String, params: JSONObject? = null): String? {
        if (destroyed || browser !== b) return null
        val devToolsClient = try {
            b.devToolsClient
        } catch (t: Throwable) {
            if (!destroyed && browser === b) Log.w(TAG, "DevTools $method failed: ${t.message}")
            return null
        } ?: return null
        if (destroyed || browser !== b) return null
        return try {
            devToolsClient.executeDevToolsMethod(method, params?.toString())?.get(15, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            if (!destroyed && browser === b) Log.w(TAG, "DevTools $method failed: ${t.message}")
            null
        }
    }

    private fun viewportSize(): Pair<Int, Int> {
        val lp = view.getLayoutParams()
        val w = view.getWidth().takeIf { it > 0 } ?: lp?.width?.takeIf { it > 0 } ?: DEFAULT_WIDTH
        val h = view.getHeight().takeIf { it > 0 } ?: lp?.height?.takeIf { it > 0 } ?: DEFAULT_HEIGHT
        return w to h
    }

    /**
     * Windows screen scale (1.5 on a 150% display). Compose and Android views are in physical px;
     * the Swing surface JCEF paints into is that size divided by this scale.
     */
    internal fun screenScale(): Double {
        val scale = runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                .defaultScreenDevice.defaultConfiguration.defaultTransform.scaleX
        }.getOrDefault(1.0)
        return if (scale.isFinite() && scale > 0.0) scale else 1.0
    }

    private fun applyViewport(b: CefBrowser) {
        val (pxW, pxH) = viewportSize()
        val scale = screenScale()
        // CSS pixels must match the Swing component. Forcing the raw px size with scale 1 makes the
        // page 1.5× the visible surface, so a dialog clips the Cloudflare check.
        val w = max(1, (pxW / scale).roundToInt())
        val h = max(1, (pxH / scale).roundToInt())
        val ua = view.jcefSettings().getUserAgentString()
        val mobile = BrowserIdentity.isMobileUserAgent(ua)
        devTools(b, "Emulation.setDeviceMetricsOverride", JSONObject().put("width", w).put("height", h).put("deviceScaleFactor", scale).put("mobile", mobile))
        devTools(b, "Emulation.setFocusEmulationEnabled", JSONObject().put("enabled", true))
        // A headless WebView with zero bounds still behaves like a laid out view for extensions
        if (view.getWidth() == 0) main.post { view.layout(0, 0, pxW, pxH) }
    }

    override fun applyUserAgent(ua: String) {
        withBrowser { b -> runSerialized { applyUserAgentInternal(b, ua) } }
    }

    private fun applyUserAgentInternal(b: CefBrowser, ua: String) {
        if (destroyed || browser !== b) return
        devTools(b, "Emulation.setUserAgentOverride", BrowserIdentity.userAgentOverrideParams(ua))
    }

    override fun layoutChanged() {
        val b = browser ?: return
        if (created && !destroyed) runSerialized { if (!destroyed && browser === b) applyViewport(b) }
    }

    override fun visibilityChanged() {}

    override fun attachedChanged(isAttached: Boolean) {
        attached = isAttached
    }

    override fun uiComponent(): java.awt.Component? = browser?.uiComponent

    override fun destroy() {
        val (b, c) = synchronized(browserLock) {
            if (destroyed) return
            destroyed = true
            val pair = browser to client
            browser = null
            client = null
            pair
        }
        JcefRuntime.unregisterActivePage(this)
        pending.clear()
        programmatic.clear()
        pendingHeaders.clear()
        pendingPost.clear()
        pendingData.clear()
        inlinePage = null
        navigating = null
        runSerialized {
            try {
                b?.stopLoad()
                b?.close(true)
            } catch (_: Throwable) {
            }
            try {
                c?.dispose()
            } catch (_: Throwable) {
            }
            releasePermit()
        }
    }

    // ------------------------------------------------------------------ navigation

    private fun publicUrl(url: String): String = inlinePage?.takeIf { it.documentUrl == url }?.dataUrl ?: url

    private fun isActiveInlineBridge(b: CefBrowser?, url: String): Boolean {
        val inline = inlinePage ?: return false
        val activeUrl = lastUrl ?: b?.url
        if (activeUrl != inline.documentUrl && navigating != inline.documentUrl) return false
        val browserId = b?.identifier ?: browser?.identifier ?: return false
        return inline.isBridgeRequest(url, browserId)
    }

    private fun isOwnBridgeUrl(b: CefBrowser?, url: String): Boolean =
        url == JcefRuntime.BRIDGE_ORIGIN || url.startsWith("${JcefRuntime.BRIDGE_ORIGIN}/") || isActiveInlineBridge(b, url)

    override fun currentUrl(): String? = (lastUrl ?: browser?.url?.takeIf { it != "about:blank" })?.let(::publicUrl)

    override fun load(url: String, headers: Map<String, String>, postData: ByteArray?) {
        if (destroyed) return
        if (originalUrl == null) originalUrl = url
        val inline = if (postData == null) InlineHtmlPage.parse(url) else null
        val target = inline?.documentUrl ?: url
        inlinePage = inline
        navigating = target
        val key = WebViewUrlKey.canonicalize(target)
        programmatic.add(key)
        if (headers.isNotEmpty()) pendingHeaders[key] = headers
        if (postData != null) pendingPost[key] = postData
        withBrowser { it.loadURL(target) }
    }

    override fun loadDataAt(baseUrl: String, data: String, mime: String, encoding: String) {
        pendingData[WebViewUrlKey.canonicalize(baseUrl)] = Triple(data, mime, encoding)
        load(baseUrl, emptyMap(), null)
    }

    override fun reload() = withBrowser { it.reload() }
    override fun stopLoading() {
        browser?.takeIf { created }?.stopLoad()
    }

    override fun canGoBack(): Boolean = browser?.canGoBack() ?: false
    override fun canGoForward(): Boolean = browser?.canGoForward() ?: false
    override fun goBack() = withBrowser { it.goBack() }
    override fun goForward() = withBrowser { it.goForward() }

    override fun clearCache() = withBrowser { b -> runSerialized { devTools(b, "Network.clearBrowserCache") } }

    override fun clearStorage(origin: String?) = withBrowser { b ->
        runSerialized {
            val o = origin ?: currentUrl()?.let { u -> try { val uri = java.net.URI(u); "${uri.scheme}://${uri.authority}" } catch (_: Exception) { null } }
            if (o != null) devTools(b, "Storage.clearDataForOrigin", JSONObject().put("origin", o).put("storageTypes", "all"))
        }
    }

    override fun find(text: String) {
        evaluate(WebViewFind.findScript(text)) { raw ->
            val (active, count) = WebViewFind.parseResult(raw)
            view.reportFind(active, count)
        }
    }

    override fun findNext(forward: Boolean) {
        evaluate(WebViewFind.findNextScript(forward)) { raw ->
            val (active, count) = WebViewFind.parseResult(raw)
            view.reportFind(active, count)
        }
    }

    override fun clearMatches() {
        browser?.takeIf { created }?.let { runCatching { it.stopFinding(true) } }
        evaluate(WebViewFind.clearMatchesScript()) { raw ->
            val (active, count) = WebViewFind.parseResult(raw)
            view.reportFind(active, count)
        }
    }

    // ------------------------------------------------------------------ javascript

    override fun evaluate(script: String, callback: ValueCallback<String>?) {
        withBrowser { b ->
            runSerialized {
                val response = devTools(
                    b, "Runtime.evaluate", JSONObject()
                        .put("expression", script)
                        .put("returnByValue", true)
                        .put("awaitPromise", false)
                        .put("userGesture", true)
                        .put("allowUnsafeEvalBlockedByCSP", true)
                )
                if (callback != null) {
                    val value = try {
                        val result = JSONObject(response ?: "{}").optJSONObject("result")
                        if (result == null || result.optString("type") == "undefined" || !result.has("value")) "null"
                        else JSONObject.valueToString(result.opt("value"))
                    } catch (t: Throwable) {
                        "null"
                    }
                    main.post { callback.onReceiveValue(value) }
                }
            }
        }
    }

    override fun addJavascriptInterface(obj: Any, name: String) {
        jsInterfaces[name] = obj
        withBrowser { b -> runSerialized { installBridgeScript(b) } }
    }

    override fun removeJavascriptInterface(name: String) {
        jsInterfaces.remove(name)
        withBrowser { b -> runSerialized { installBridgeScript(b) } }
    }

    override fun addDocumentStartScript(script: String, allowedOriginRules: Set<String>): () -> Unit {
        val key = docScriptSerial.incrementAndGet()
        val wrapped = WebViewBackend.wrapDocumentStartScript(script, allowedOriginRules)
        docScripts[key] = wrapped
        withBrowser { b -> runSerialized { registerDocumentStartScript(b, key, wrapped) } }
        return {
            docScripts.remove(key)
            val nativeId = docScriptNativeIds.remove(key)
            if (nativeId != null) {
                withBrowser { b ->
                    runSerialized {
                        if (!destroyed && browser === b) {
                            devTools(b, "Page.removeScriptToEvaluateOnNewDocument", JSONObject().put("identifier", nativeId))
                        }
                    }
                }
            }
        }
    }

    override fun setAudioMuted(muted: Boolean) {
        audioMuted = muted
    }

    override fun isAudioMuted(): Boolean = audioMuted

    @Synchronized
    private fun installDocumentStartScripts(b: CefBrowser) {
        docScriptNativeIds.clear()
        for ((key, wrapped) in docScripts) {
            registerDocumentStartScript(b, key, wrapped)
        }
    }

    @Synchronized
    private fun registerDocumentStartScript(b: CefBrowser, key: Int, wrapped: String) {
        if (destroyed || browser !== b || !docScripts.containsKey(key)) return
        devTools(b, "Page.enable")
        val resp = devTools(b, "Page.addScriptToEvaluateOnNewDocument", JSONObject().put("source", wrapped))
        val nativeId = try {
            JSONObject(resp ?: "{}").optString("identifier").ifEmpty { null }
        } catch (_: Throwable) {
            null
        }
        if (nativeId != null) {
            if (docScripts.containsKey(key)) {
                docScriptNativeIds[key] = nativeId
            } else {
                devTools(b, "Page.removeScriptToEvaluateOnNewDocument", JSONObject().put("identifier", nativeId))
            }
        }
    }

    @Synchronized
    private fun installBridgeScript(b: CefBrowser) {
        if (destroyed || browser !== b) return
        bridgeScriptId?.let { devTools(b, "Page.removeScriptToEvaluateOnNewDocument", JSONObject().put("identifier", it)) }
        bridgeScriptId = null
        val source = JsBridge.script(b.identifier, jsInterfaces, InlineHtmlPage.HOST_SUFFIX) ?: return
        devTools(b, "Page.enable")
        val resp = devTools(b, "Page.addScriptToEvaluateOnNewDocument", JSONObject().put("source", source))
        bridgeScriptId = try {
            JSONObject(resp ?: "{}").optString("identifier").ifEmpty { null }
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------ input

    override fun dispatchMouse(event: MotionEvent) {
        val type = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> "mousePressed"
            MotionEvent.ACTION_UP -> "mouseReleased"
            MotionEvent.ACTION_MOVE -> "mouseMoved"
            MotionEvent.ACTION_SCROLL -> "mouseWheel"
            else -> return
        }
        // DevTools mouse coordinates are CSS pixels, which are view px divided by the screen scale
        val scale = screenScale()
        val x = event.x / scale
        val y = event.y / scale
        val wheel = event.getAxisValue(MotionEvent.AXIS_VSCROLL).toDouble()
        withBrowser { b ->
            runSerialized {
                val params = JSONObject().put("type", type).put("x", x).put("y", y)
                if (type == "mouseWheel") params.put("deltaX", 0).put("deltaY", -wheel * 100)
                else params.put("button", if (type == "mouseMoved") "none" else "left").put("clickCount", if (type == "mouseMoved") 0 else 1)
                devTools(b, "Input.dispatchMouseEvent", params)
            }
        }
    }

    // ------------------------------------------------------------------ handlers

    private fun <T> onMainSync(timeoutMs: Long, default: T, block: () -> T): T {
        if (EventQueue.isDispatchThread()) return block()
        val task = FutureTask(block)
        main.post(task)
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            default
        }
    }

    private fun isOurs(b: CefBrowser?): Boolean = b != null && b === browser

    private fun headersOf(request: CefRequest): Map<String, String> {
        val map = HashMap<String, String>()
        request.getHeaderMap(map)
        request.referrerURL?.takeIf { it.isNotEmpty() && !map.keys.any { k -> k.equals("Referer", true) } }?.let { map["Referer"] = it }
        return map
    }

    private fun toRequest(request: CefRequest, mainFrame: Boolean, redirect: Boolean = false, gesture: Boolean = false): WebResourceRequest =
        WebResourceRequestImpl(Uri.parse(request.url), request.method ?: "GET", headersOf(request), mainFrame, redirect, gesture)

    private fun installHandlers(c: CefClient) {
        c.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onAfterCreated(b: CefBrowser) {
                if (b === browser) onBrowserCreated(b)
            }

            override fun onBeforePopup(b: CefBrowser, frame: CefFrame?, targetUrl: String?, targetFrameName: String?): Boolean {
                if (!isOurs(b) || targetUrl.isNullOrEmpty()) return true
                main.post { handlePopup(targetUrl) }
                return true
            }
        })

        c.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadStart(b: CefBrowser, frame: CefFrame, transitionType: CefRequest.TransitionType?) {
                if (!isOurs(b) || !frame.isMain) return
                val url = frame.url ?: return
                if (url == "about:blank" && lastUrl == null) return
                lastUrl = url
                progress = 10
                val displayUrl = publicUrl(url)
                main.post {
                    view.client.onPageStarted(view, displayUrl, null)
                    view.chromeClient?.onProgressChanged(view, 10)
                }
            }

            override fun onLoadEnd(b: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                if (!isOurs(b) || !frame.isMain) return
                val url = frame.url ?: return
                if (url == "about:blank" && lastUrl == null) return
                lastUrl = url
                progress = 100
                val displayUrl = publicUrl(url)
                // the cookies the page has just set are read before onPageFinished: logins look for their cookie there with
                // CookieManager.getCookie (FebBox `ui` in StreamPlay / CineStream), and the UI thread only sees the last snapshot
                com.lagradost.desktop.runtime.web.JcefRuntime.refreshCookiesThen {
                    main.post {
                        view.chromeClient?.onProgressChanged(view, 100)
                        view.client.onPageCommitVisible(view, displayUrl)
                        view.client.onPageFinished(view, displayUrl)
                    }
                }
                runSerialized {
                    try {
                        val r = devTools(b, "Runtime.evaluate", JSONObject().put("expression", "document.documentElement.scrollHeight").put("returnByValue", true))
                        contentHeight = JSONObject(r ?: "{}").optJSONObject("result")?.optInt("value") ?: 0
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun onLoadError(b: CefBrowser, frame: CefFrame, errorCode: CefLoadHandler.ErrorCode, errorText: String?, failedUrl: String?) {
                if (!isOurs(b) || errorCode == CefLoadHandler.ErrorCode.ERR_ABORTED) return
                val url = failedUrl ?: return
                val displayUrl = publicUrl(url)
                val req = WebResourceRequestImpl(Uri.parse(displayUrl), "GET", emptyMap(), frame.isMain, false, false)
                val err = WebResourceErrorImpl(mapError(errorCode), errorText ?: errorCode.name)
                main.post { view.client.onReceivedError(view, req, err) }
            }
        })

        c.addDisplayHandler(object : CefDisplayHandlerAdapter() {
            override fun onTitleChange(b: CefBrowser, newTitle: String?) {
                if (!isOurs(b)) return
                title = newTitle
                main.post { view.chromeClient?.onReceivedTitle(view, newTitle) }
            }

            override fun onAddressChange(b: CefBrowser, frame: CefFrame?, url: String?) {
                if (!isOurs(b) || frame?.isMain != true || url == null || url == "about:blank") return
                lastUrl = url
                val displayUrl = publicUrl(url)
                main.post { view.client.doUpdateVisitedHistory(view, displayUrl, false) }
            }

            override fun onConsoleMessage(b: CefBrowser, level: CefSettings.LogSeverity?, message: String?, source: String?, line: Int): Boolean {
                if (!isOurs(b)) return false
                val lvl = when (level) {
                    CefSettings.LogSeverity.LOGSEVERITY_ERROR, CefSettings.LogSeverity.LOGSEVERITY_FATAL -> ConsoleMessage.MessageLevel.ERROR
                    CefSettings.LogSeverity.LOGSEVERITY_WARNING -> ConsoleMessage.MessageLevel.WARNING
                    CefSettings.LogSeverity.LOGSEVERITY_VERBOSE -> ConsoleMessage.MessageLevel.DEBUG
                    else -> ConsoleMessage.MessageLevel.LOG
                }
                val chrome = view.chromeClient ?: return true
                main.post { chrome.onConsoleMessage(ConsoleMessage(message, source, line, lvl)) }
                return true
            }
        })

        c.addJSDialogHandler(object : CefJSDialogHandlerAdapter() {
            override fun onJSDialog(
                b: CefBrowser, originUrl: String?, dialogType: CefJSDialogHandler.JSDialogType?, messageText: String?,
                defaultPromptText: String?, callback: CefJSDialogCallback, suppressMessage: BoolRef?
            ): Boolean {
                val chrome = view.chromeClient
                if (chrome == null) {
                    callback.Continue(dialogType == CefJSDialogHandler.JSDialogType.JSDIALOGTYPE_ALERT, "")
                    return true
                }
                main.post {
                    val handled = when (dialogType) {
                        CefJSDialogHandler.JSDialogType.JSDIALOGTYPE_CONFIRM ->
                            chrome.onJsConfirm(view, originUrl, messageText, JsResult { ok, _ -> callback.Continue(ok, "") })
                        CefJSDialogHandler.JSDialogType.JSDIALOGTYPE_PROMPT ->
                            chrome.onJsPrompt(view, originUrl, messageText, defaultPromptText, JsPromptResult { ok, v -> callback.Continue(ok, v ?: "") })
                        else -> chrome.onJsAlert(view, originUrl, messageText, JsResult { ok, _ -> callback.Continue(ok, "") })
                    }
                    if (!handled) callback.Continue(dialogType == CefJSDialogHandler.JSDialogType.JSDIALOGTYPE_ALERT, defaultPromptText ?: "")
                }
                return true
            }

            override fun onBeforeUnloadDialog(b: CefBrowser?, messageText: String?, isReload: Boolean, callback: CefJSDialogCallback): Boolean {
                callback.Continue(true, "")
                return true
            }
        })

        c.addDownloadHandler(object : CefDownloadHandlerAdapter() {
            override fun onBeforeDownload(b: CefBrowser, item: CefDownloadItem, suggestedName: String?, callback: CefBeforeDownloadCallback?): Boolean {
                val listener = view.downloadListener ?: return true
                val url = item.url
                val mime = item.mimeType
                val len = item.totalBytes
                val disposition = item.contentDisposition
                main.post { listener.onDownloadStart(url, view.jcefSettings().getUserAgentString(), disposition, mime, len) }
                return true
            }
        })

        c.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun onBeforeBrowse(b: CefBrowser, frame: CefFrame, request: CefRequest, userGesture: Boolean, isRedirect: Boolean): Boolean {
                if (!isOurs(b)) return false
                val url = request.url ?: return false
                if (url == "about:blank") return false
                val isInlineDoc = inlinePage?.documentUrl == url
                if (!isInlineDoc && isBlockedByNetworkGuard(url, "navigation")) return true
                if (frame.isMain) navigating = url
                if (!isRedirect && programmatic.remove(WebViewUrlKey.canonicalize(url))) return false
                if (!overridesOverrideUrl || !frame.isMain) return false
                val req = toRequest(request, frame.isMain, isRedirect, userGesture)
                return onMainSync(5000, false) { view.client.shouldOverrideUrlLoading(view, req) }
            }

            override fun getResourceRequestHandler(
                b: CefBrowser?, frame: CefFrame?, request: CefRequest, isNavigation: Boolean, isDownload: Boolean,
                requestInitiator: String?, disableDefaultHandling: BoolRef?
            ): CefResourceRequestHandler? {
                if (!isOurs(b)) return null
                return ResourceHandlerForRequest(frame?.isMain == true && isNavigation)
            }

            override fun onCertificateError(b: CefBrowser?, certError: CefLoadHandler.ErrorCode?, requestUrl: String?, callback: CefCallback): Boolean {
                if (!isOurs(b)) return false
                val error = SslError(SslError.SSL_UNTRUSTED, null, requestUrl)
                main.post {
                    view.client.onReceivedSslError(view, SslErrorHandler({ callback.Continue() }, { callback.cancel() }), error)
                }
                return true
            }

            override fun onRenderProcessTerminated(b: CefBrowser?, status: org.cef.handler.CefRequestHandler.TerminationStatus?, errorCode: Int, errorString: String?) {
                if (!isOurs(b)) return
                main.post { view.client.onRenderProcessGone(view, RenderProcessGoneDetail()) }
            }
        })
    }

    /** Returns true when [url] is refused by [WebView.networkGuard] (failing closed if the guard throws). */
    private fun isBlockedByNetworkGuard(url: String, kind: String): Boolean {
        val guard = view.networkGuard ?: return false
        val allowed = try {
            guard(url)
        } catch (t: Throwable) {
            Log.w(TAG, "$kind refused (networkGuard threw ${t.javaClass.simpleName}): ${url.take(120)}")
            return true
        }
        if (!allowed) {
            Log.w(TAG, "$kind refused (an address of this PC or its network): ${url.take(120)}")
            return true
        }
        return false
    }

    private fun handlePopup(targetUrl: String) {
        if (isBlockedByNetworkGuard(targetUrl, "popup")) return
        val settings = view.jcefSettings()
        val chrome = view.chromeClient
        if (settings.multipleWindows && chrome != null) {
            val transport = view.WebViewTransport()
            val handler = object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(msg: Message) {
                    val newView = transport.getWebView() ?: return
                    newView.loadUrl(targetUrl)
                }
            }
            val msg = handler.obtainMessage(0, transport)
            if (chrome.onCreateWindow(view, false, true, msg)) return
        }
        view.loadUrl(targetUrl)
    }

    private fun mapError(code: CefLoadHandler.ErrorCode): Int = when (code) {
        CefLoadHandler.ErrorCode.ERR_NAME_NOT_RESOLVED, CefLoadHandler.ErrorCode.ERR_NAME_RESOLUTION_FAILED -> WebViewClient.ERROR_HOST_LOOKUP
        CefLoadHandler.ErrorCode.ERR_CONNECTION_REFUSED, CefLoadHandler.ErrorCode.ERR_CONNECTION_FAILED,
        CefLoadHandler.ErrorCode.ERR_CONNECTION_RESET, CefLoadHandler.ErrorCode.ERR_INTERNET_DISCONNECTED -> WebViewClient.ERROR_CONNECT
        CefLoadHandler.ErrorCode.ERR_TIMED_OUT, CefLoadHandler.ErrorCode.ERR_CONNECTION_TIMED_OUT -> WebViewClient.ERROR_TIMEOUT
        CefLoadHandler.ErrorCode.ERR_TOO_MANY_REDIRECTS -> WebViewClient.ERROR_REDIRECT_LOOP
        CefLoadHandler.ErrorCode.ERR_UNKNOWN_URL_SCHEME, CefLoadHandler.ErrorCode.ERR_DISALLOWED_URL_SCHEME -> WebViewClient.ERROR_UNSUPPORTED_SCHEME
        CefLoadHandler.ErrorCode.ERR_SSL_PROTOCOL_ERROR, CefLoadHandler.ErrorCode.ERR_CERT_AUTHORITY_INVALID,
        CefLoadHandler.ErrorCode.ERR_CERT_COMMON_NAME_INVALID, CefLoadHandler.ErrorCode.ERR_CERT_DATE_INVALID -> WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
        CefLoadHandler.ErrorCode.ERR_INVALID_URL -> WebViewClient.ERROR_BAD_URL
        CefLoadHandler.ErrorCode.ERR_FILE_NOT_FOUND -> WebViewClient.ERROR_FILE_NOT_FOUND
        else -> WebViewClient.ERROR_UNKNOWN
    }

    /** Per request handler: headers for programmatic loads, bridge calls and shouldInterceptRequest */
    private inner class ResourceHandlerForRequest(private val mainNavigation: Boolean) : CefResourceRequestHandlerAdapter() {
        override fun onBeforeResourceLoad(b: CefBrowser?, frame: CefFrame?, request: CefRequest): Boolean {
            val url = request.url ?: return false
            val isInlineDoc = inlinePage?.documentUrl == url
            val isBridge = isOwnBridgeUrl(b, url)
            if (!isInlineDoc && !isBridge && isBlockedByNetworkGuard(url, "request")) return true
            val settings = view.jcefSettings()
            if (settings.blockNetwork && !isInlineDoc && !isBridge) return true
            if ((settings.blockImages || !settings.loadImages) && request.resourceType == CefRequest.ResourceType.RT_IMAGE) return true
            if (mainNavigation) {
                val key = WebViewUrlKey.canonicalize(url)
                pendingHeaders.remove(key)?.let { headers ->
                    for ((k, v) in headers) {
                        if (k.equals("Referer", true)) request.setReferrer(v, CefRequest.ReferrerPolicy.REFERRER_POLICY_DEFAULT)
                        else request.setHeaderByName(k, v, true)
                    }
                }
                pendingPost.remove(key)?.let { body ->
                    request.method = "POST"
                    val pd = CefPostData.create()
                    val el = CefPostDataElement.create()
                    el.setToBytes(body.size, body)
                    pd.addElement(el)
                    request.postData = pd
                    if (request.getHeaderByName("Content-Type").isNullOrEmpty()) {
                        request.setHeaderByName("Content-Type", "application/x-www-form-urlencoded", true)
                    }
                }
            }
            if (overridesLoadResource) {
                main.post { view.client.onLoadResource(view, url) }
            }
            return false
        }

        override fun getResourceHandler(b: CefBrowser?, frame: CefFrame?, request: CefRequest): CefResourceHandler? {
            val url = request.url ?: return null
            val inline = inlinePage
            if (inline != null && url == inline.documentUrl) {
                return StaticResourceHandler(
                    200,
                    "OK",
                    inline.mimeType,
                    inline.charsetName,
                    mapOf("Content-Type" to inline.contentType),
                    ByteArrayInputStream(inline.bytes),
                )
            }
            if (inline != null && isActiveInlineBridge(b, url)) {
                return BridgeResourceHandler(inline.toCanonicalBridgeUrl(url))
            }
            if (url.startsWith("${JcefRuntime.BRIDGE_ORIGIN}/")) return BridgeResourceHandler()
            if (mainNavigation) {
                pendingData.remove(WebViewUrlKey.canonicalize(url))?.let { (data, mime, enc) ->
                    val decoded = WebViewDataPayload.decode(data, mime, enc)
                    return StaticResourceHandler(
                        200,
                        "OK",
                        decoded.mimeType,
                        decoded.charsetName,
                        mapOf("Content-Type" to decoded.contentType),
                        ByteArrayInputStream(decoded.bytes),
                    )
                }
            }
            val swClient = ServiceWorkerController.currentClient()
            if (!overridesIntercept && swClient == null) return null
            val req = toRequest(request, frame?.isMain == true && mainNavigation)
            val clientResponse = if (overridesIntercept) {
                try {
                    JcefRuntime.inNativeCookieCallback { view.client.shouldInterceptRequest(view, req) }
                } catch (t: Throwable) {
                    Log.e(TAG, "shouldInterceptRequest threw: ${Log.getStackTraceString(t)}")
                    null
                }
            } else {
                null
            }
            val response = clientResponse ?: swClient?.let { sw ->
                try {
                    JcefRuntime.inNativeCookieCallback { sw.shouldInterceptRequest(req) }
                } catch (t: Throwable) {
                    Log.e(TAG, "ServiceWorkerClient.shouldInterceptRequest threw: ${Log.getStackTraceString(t)}")
                    null
                }
            } ?: return null
            return StaticResourceHandler(
                response.getStatusCode(), response.getReasonPhrase() ?: "OK", response.getMimeType() ?: "text/plain",
                response.getEncoding(), response.getResponseHeaders() ?: emptyMap(), response.getData()
            )
        }

        override fun onResourceRedirect(
            b: CefBrowser?,
            frame: CefFrame?,
            request: CefRequest?,
            response: CefResponse?,
            newUrl: org.cef.misc.StringRef?,
        ) {
            val target = newUrl?.get() ?: return
            val isInlineDoc = inlinePage?.documentUrl == target
            val isBridge = isOwnBridgeUrl(b, target)
            if (!isInlineDoc && !isBridge && isBlockedByNetworkGuard(target, "redirect")) {
                newUrl.set("")
            }
        }

        override fun onResourceResponse(b: CefBrowser?, frame: CefFrame?, request: CefRequest, response: CefResponse): Boolean {
            if (overridesHttpError && response.status >= 400) {
                val headers = HashMap<String, String>()
                response.getHeaderMap(headers)
                val req = toRequest(request, mainNavigation)
                val resp = WebResourceResponse(response.mimeType, null, response.status, response.statusText, headers, null)
                main.post { view.client.onReceivedHttpError(view, req, resp) }
            }
            return false
        }
    }

    /** Serves a response produced by Java code */
    private class StaticResourceHandler(
        private val status: Int,
        private val reason: String,
        private val mime: String,
        private val encoding: String?,
        private val headers: Map<String, String>,
        private val data: InputStream?,
    ) : CefResourceHandlerAdapter() {
        override fun processRequest(request: CefRequest?, callback: CefCallback): Boolean {
            callback.Continue()
            return true
        }

        override fun getResponseHeaders(response: CefResponse, responseLength: IntRef, redirectUrl: StringRef?) {
            response.status = status
            response.statusText = reason
            response.mimeType = mime
            val map = HashMap(headers)
            if (encoding != null && !map.keys.any { it.equals("Content-Type", true) }) map["Content-Type"] = "$mime; charset=$encoding"
            if (!map.keys.any { it.equals("Access-Control-Allow-Origin", true) }) map["Access-Control-Allow-Origin"] = "*"
            response.setHeaderMap(map)
            responseLength.set(-1)
        }

        override fun readResponse(dataOut: ByteArray, bytesToRead: Int, bytesRead: IntRef, callback: CefCallback?): Boolean {
            val input = data ?: run {
                bytesRead.set(0)
                return false
            }
            val n = try {
                input.read(dataOut, 0, bytesToRead)
            } catch (e: Exception) {
                -1
            }
            if (n <= 0) {
                bytesRead.set(0)
                try {
                    input.close()
                } catch (_: Exception) {
                }
                return false
            }
            bytesRead.set(n)
            return true
        }

        override fun cancel() {
            try {
                data?.close()
            } catch (_: Exception) {
            }
        }
    }

    /** Runs a @JavascriptInterface call on the JavaBridge thread and returns its JSON result */
    private inner class BridgeResourceHandler(private val canonicalUrl: String? = null) : CefResourceHandlerAdapter() {
        @Volatile private var body: ByteArray = ByteArray(0)
        private var offset = 0

        override fun processRequest(request: CefRequest, callback: CefCallback): Boolean {
            val (name, method) = JsBridge.target(canonicalUrl ?: request.url)
            val sb = StringBuilder()
            request.postData?.let { pd ->
                val elements = java.util.Vector<CefPostDataElement>()
                pd.getElements(elements)
                for (e in elements) {
                    val bytes = ByteArray(e.bytesCount)
                    e.getBytes(bytes.size, bytes)
                    sb.append(String(bytes, Charsets.UTF_8))
                }
            }
            val executor = bridgeExecutorForTest ?: bridgeExecutor
            val dispatchResult = runCatching {
                executor.execute {
                    val result = try {
                        JsBridge.invoke(jsInterfaces, name, method, sb.toString()).toByteArray(Charsets.UTF_8)
                    } catch (t: Throwable) {
                        Log.w(TAG, "BridgeResourceHandler failed for $name.$method: ${t.message ?: t.javaClass.simpleName}", t)
                        runCatching { callback.cancel() }
                        return@execute
                    }
                    body = result
                    callback.Continue()
                }
            }
            if (dispatchResult.isFailure) {
                val err = dispatchResult.exceptionOrNull()
                Log.w(TAG, "bridgeExecutor rejected $name.$method: ${err?.message ?: err?.javaClass?.simpleName}")
                callback.cancel()
                return false
            }
            return true
        }

        override fun getResponseHeaders(response: CefResponse, responseLength: IntRef, redirectUrl: StringRef?) {
            response.status = 200
            response.statusText = "OK"
            response.mimeType = "application/json"
            response.setHeaderMap(mapOf("Access-Control-Allow-Origin" to "*", "Content-Type" to "application/json; charset=utf-8"))
            responseLength.set(body.size)
        }

        override fun readResponse(dataOut: ByteArray, bytesToRead: Int, bytesRead: IntRef, callback: CefCallback?): Boolean {
            val remaining = body.size - offset
            if (remaining <= 0) {
                bytesRead.set(0)
                return false
            }
            val n = minOf(remaining, bytesToRead)
            System.arraycopy(body, offset, dataOut, 0, n)
            offset += n
            bytesRead.set(n)
            return true
        }
    }

}
