package com.lagradost.desktop.isolate

import android.os.Handler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RemoteBridge
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.web.BrowserRuntimePolicy
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.runtime.web.WebCookie
import com.lagradost.desktop.runtime.web.WebCookies
import com.lagradost.desktop.runtime.web.WebRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The app's side of the browser of the extension sandbox (see [WorkerBrowser]): for each WebView that an extension builds in the sandbox process the app makes a real
 * page (WebView2), hidden, does what the extension asks of it and sends back what happens in it. When an extension shows a dialog with a page in it (a Cloudflare
 * check that the user must pass) the page is shown in a window of the app, under the same rules as for an extension that runs in the app ([CloudflareGate]).
 *
 * What comes from the sandbox is data of an untrusted program and is checked here: only http(s) pages are opened, scripts, headers, cookies and the number of pages are
 * bounded, cookies are accepted only for the site of the page that is opened, and the page's pipe to the extension (JavascriptInterface) carries text only.
 */
object RemoteBrowserHost {
    private const val TAG = "RemoteBrowserHost"
    private const val MAX_SCRIPT = 2_000_000
    private const val MAX_DOC_SCRIPTS = 32
    private const val MAX_DATA = 4_000_000
    internal const val MAX_FIND_QUERY = 1_000

    internal fun maxPages(policy: BrowserRuntimePolicy = WebRuntime.policy): Int = policy.maxRemotePages
    internal fun maxPerExtension(policy: BrowserRuntimePolicy = WebRuntime.policy): Int = policy.maxRemotePagesPerExtension
    internal fun pageIdleMs(policy: BrowserRuntimePolicy = WebRuntime.policy): Long = policy.remotePageIdleMs
    internal fun sweepIntervalMs(policy: BrowserRuntimePolicy = WebRuntime.policy): Long = policy.remoteSweepIntervalMs
    private val idPattern = Regex("r[0-9]{1,9}")
    private val namePattern = Regex("[A-Za-z_\$][A-Za-z0-9_\$]{0,63}")

    /** What the extension's own clients answer to (the page only asks the sandbox about what it overrides, as on the phone) */
    private class Flags {
        @Volatile var intercept = false
        @Volatile var override = false
        @Volatile var loadResource = false
        @Volatile var httpError = false
        @Volatile var console = false
        @Volatile var alert = false
        @Volatile var confirm = false
        @Volatile var prompt = false
        @Volatile var serviceWorker = false
    }

    private class Page(val id: String, val path: String) {
        lateinit var view: WebView
        val flags = Flags()
        val workerCookies = WorkerCookies()
        val docScripts = ConcurrentHashMap<String, () -> Unit>()
        @Volatile var dialog: CheckDialog? = null
        @Volatile var handoffHost: String? = null
        @Volatile var completing = false
        @Volatile var closed = false
        /** When the extension last used the page, or the page last told it something (see [sweepIdle]) */
        @Volatile var lastUse = System.currentTimeMillis()

        /** When the page first showed a Cloudflare check that it has not passed since (0: it does not show one); the window for it opens if the page does not pass by itself */
        @Volatile var challengeSince = 0L
        @Volatile var autoShown = false
        /** The "not shown" line was logged for this challenge (it is looked at again every 3 s: 164 identical lines in 11 minutes) */
        @Volatile var refusalLogged = false
        @Volatile var refusedByUser = false
        private val queue = Executors.newSingleThreadExecutor { r -> Thread(r, "wvhost-$id").also { it.isDaemon = true } }

        /** Work on the page's queue, in order with its events */
        fun later(block: () -> Unit) {
            // WebView callbacks can race with close() shutting down the executor; ignore RejectedExecutionException
            if (!closed && !queue.isShutdown) runCatching { queue.execute { runCatching(block) } }
        }

        /** An event for the extension, in the order the page made them */
        fun send(event: String, data: ObjectNode = mapper.createObjectNode()) {
            if (closed || queue.isShutdown) return
            lastUse = System.currentTimeMillis()
            runCatching { queue.execute { ask(event, data, 15_000) } }
        }

        /** An event that asks the extension something and waits for the answer (null: no answer) */
        fun ask(event: String, data: ObjectNode, timeoutMs: Long): JsonNode? {
            val peer = rpcProvider() ?: return null
            val body = mapper.createObjectNode().put("id", id).put("event", event).also { it.set<JsonNode>("data", data) }
            return runCatching { runBlocking { peer.call("wvEvent", body, timeoutMs) } }.getOrNull()?.takeIf { !it.isNull }
        }

        fun shutdown() { queue.shutdown() }
    }

    private val pages = ConcurrentHashMap<String, Page>()
    private val main = Handler(Looper.getMainLooper())

    /** The sandbox's pipe and the extensions it holds: the sandbox host's, and what the tests put in their place */
    @Volatile internal var rpcProvider: () -> RpcPeer? = { IsolatedHost.rpcOrNull() }
    @Volatile internal var owns: (String) -> Boolean = { IsolatedHost.ownsOrLoads(it) }

    private suspend fun <T> onMain(timeoutMs: Long = 20_000, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val done = CompletableDeferred<Result<T>>()
        main.post { done.complete(runCatching(block)) }
        return withTimeout(timeoutMs) { done.await() }.getOrThrow()
    }

    // ---- what the sandbox asks ----------------------------------------------------------------------------------------------------------------------

    suspend fun serve(b: JsonNode): JsonNode? {
        val id = b.get("id")?.asText().orEmpty()
        require(idPattern.matches(id)) { "not a page" }
        val op = b.get("op")?.asText().orEmpty()
        if (op == "open") return open(id, b.get("path")?.asText().orEmpty())
        val page = pages[id] ?: error("no page $id")
        page.lastUse = System.currentTimeMillis()
        return when (op) {
            "client" -> {
                page.flags.apply {
                    intercept = b.get("intercept")?.asBoolean() == true; override = b.get("override")?.asBoolean() == true
                    loadResource = b.get("loadResource")?.asBoolean() == true; httpError = b.get("httpError")?.asBoolean() == true
                    console = b.get("console")?.asBoolean() == true; alert = b.get("alert")?.asBoolean() == true
                    confirm = b.get("confirm")?.asBoolean() == true; prompt = b.get("prompt")?.asBoolean() == true
                    serviceWorker = b.get("serviceWorker")?.asBoolean() == true
                }
                null
            }
            "settings" -> { onMain { applySettings(page.view, b.get("settings")) }; null }
            // the address is checked and pre-resolved here, off the UI thread (its name look-up can take seconds)
            "load" -> {
                val url = b.get("url")?.asText().orEmpty()
                val isData = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    validateLoad(url, b.hasNonNull("post"))
                }
                onMain { load(page, b, url, isData) }
                null
            }
            "loadData" -> {
                val base = b.get("base")?.asText().orEmpty()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { requireWeb(base) }
                onMain { loadData(page, b, base) }
                null
            }
            "reload" -> { onMain { page.view.reload() }; null }
            "stop" -> { onMain { page.view.stopLoading() }; null }
            "back" -> { onMain { page.view.goBack() }; null }
            "forward" -> { onMain { page.view.goForward() }; null }
            "clearCache" -> { onMain { page.view.clearCache(true) }; null }
            "clearStorage" -> {
                val origin = b.get("origin")?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
                val current = onMain { page.view.getUrl() }
                val validated = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    validateClearStorage(origin, current)
                }
                if (validated != null) onMain {
                    // A worker may clear the DOM storage it can access on this page. The
                    // host's broader storage command also clears cookies in the shared profile.
                    val expectedOrigin = mapper.writeValueAsString(validated)
                    page.view.evaluateJavascript(
                        "if (location.origin === $expectedOrigin) { localStorage.clear(); sessionStorage.clear(); }",
                        null,
                    )
                }
                null
            }
            "bridge" -> { onMain { bridge(page, b) }; null }
            "unbridge" -> { onMain { page.view.removeJavascriptInterface(b.get("name")?.asText().orEmpty()) }; null }
            "addDocScript" -> {
                val key = b.get("key")?.asText().orEmpty()
                val script = b.get("script")?.asText().orEmpty()
                require(key.isNotBlank() && key.length <= 32) { "invalid script key" }
                require(script.length <= MAX_SCRIPT) { "script too long" }
                require(page.docScripts.size < MAX_DOC_SCRIPTS || page.docScripts.containsKey(key)) { "too many document-start scripts" }
                onMain {
                    page.docScripts.remove(key)?.invoke()
                    page.docScripts[key] = page.view.addDocumentStartScript(script, setOf("*"))
                }
                null
            }
            "removeDocScript" -> {
                val key = b.get("key")?.asText().orEmpty()
                onMain { page.docScripts.remove(key)?.invoke() }
                null
            }
            "mouse" -> { onMain { mouse(page, b) }; null }
            "find" -> {
                val text = b.get("text")?.asText().orEmpty()
                validateFindQuery(text)
                val current = onMain { page.view.getUrl() }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    require(current == null || PrivateNetworkGuard.isAllowed(current)) { "the page is on an address that is not allowed" }
                }
                onMain { page.view.findAllAsync(text) }
                null
            }
            "findNext" -> {
                val forward = b.get("forward")?.asBoolean() != false
                val current = onMain { page.view.getUrl() }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    require(current == null || PrivateNetworkGuard.isAllowed(current)) { "the page is on an address that is not allowed" }
                }
                onMain { page.view.findNext(forward) }
                null
            }
            "clearMatches" -> { onMain { page.view.clearMatches() }; null }
            "eval" -> {
                val script = b.get("script")?.asText().orEmpty()
                require(script.length <= MAX_SCRIPT) { "script too long" }
                // what the page is on now (a name that was public when it was opened may have been turned toward this PC since)
                val current = onMain { page.view.getUrl() }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    require(current == null || PrivateNetworkGuard.isAllowed(current)) { "the page is on an address that is not allowed" }
                }
                val result = CompletableDeferred<String?>()
                onMain { page.view.evaluateJavascript(script) { result.complete(it) } }
                mapper.createObjectNode().put("v", withTimeout(80_000) { result.await() })
            }
            "destroy" -> { close(page, notifyWorker = false); null }
            else -> error("unknown page operation $op")
        }
    }

    @Volatile internal var viewFactory: () -> WebView = { WebView(DesktopBootstrap.activity) }
    @Volatile internal var usesWebView2Provider: () -> Boolean = { WebRuntime.usesWebView2 }

    private suspend fun open(id: String, path: String): JsonNode {
        val policy = WebRuntime.policy
        val ok = owns(path) &&
            pages.size < maxPages(policy) &&
            pages.values.count { it.path == path } < maxPerExtension(policy) &&
            !pages.containsKey(id)
        if (!ok) return mapper.createObjectNode().put("ok", false)
        val page = Page(id, path)
        val made = runCatching {
            onMain {
                page.view = viewFactory().also { v ->
                    v.getSettings().setAllowFileAccess(false)
                    v.networkGuard = PrivateNetworkGuard::isAllowed
                    v.setBackgroundColor(com.lagradost.desktop.net.CheckWindow.pageColor())
                    v.setWebViewClient(forwardClient(page))
                    v.setWebChromeClient(forwardChrome(page))
                    v.popupHandler = { target, gesture ->
                        page.send("popup", mapper.createObjectNode().put("target", target).put("gesture", gesture))
                    }
                    v.setFindListener { active, count, _ ->
                        page.send("findResult", mapper.createObjectNode().put("active", active).put("count", count))
                    }
                }
            }
        }.onFailure { Log.w(TAG, "no page could be made for ${File(path).name}: $it") }.isSuccess
        if (made) {
            pages[id] = page
            startSweep()
        } else {
            page.shutdown()
            val label = runCatching { APIHolder.allProviders.toList().firstOrNull { it.sourcePlugin == path }?.name }.getOrNull()
                ?: File(path).nameWithoutExtension.ifBlank { "extension" }
            CloudflareGate.publishNotice(label, CloudflareGate.browserInitFailureReason(usesWebView2Provider()))
        }
        return mapper.createObjectNode().put("ok", made)
    }

    internal fun validateFindQuery(text: String) {
        require(text.length <= MAX_FIND_QUERY) { "find query too long" }
    }

    internal fun validateLoad(url: String, hasPost: Boolean): Boolean {
        val isData = url.startsWith("data:", ignoreCase = true)
        if (isData) {
            require(url.length <= android.webkit.RemoteBrowsers.MAX_INLINE_DATA_CHARS) { "too much data" }
            require(!hasPost) { "post is not allowed for data URIs" }
            require(PrivateNetworkGuard.isAllowed(url)) { "that address is not allowed" }
            return true
        }
        requireWeb(url)
        return false
    }

    internal fun validateClearStorage(origin: String?, currentUrl: String?): String? {
        if (origin != null) {
            requireWeb(origin)
            require(origin != "about:blank") { "not a web address" }
        }
        val current = currentUrl?.toHttpUrlOrNull()
        if (origin == null && current == null) return null
        require(current != null && (origin == null || origin.toHttpUrlOrNull()?.origin() == current.origin())) {
            "origin does not match current page"
        }
        require(PrivateNetworkGuard.isAllowed(current.toString())) { "the page is on an address that is not allowed" }
        return current.origin()
    }

    private fun HttpUrl.origin(): String = HttpUrl.Builder().scheme(scheme).host(host).port(port).build().toString().removeSuffix("/")

    private fun requireWeb(url: String) {
        require(url.length <= 8_000 && (url.startsWith("https://") || url.startsWith("http://") || url == "about:blank")) { "not a web address" }
        // not this PC, not the local network: the sandbox may not use the app's browser to get there
        require(PrivateNetworkGuard.isAllowed(url)) { "that address is not allowed" }
    }

    private fun applySettings(view: WebView, s: JsonNode?) {
        if (s == null || !s.isObject) return
        view.getSettings().apply {
            setSupportMultipleWindows(s.get("multipleWindows")?.asBoolean() == true)
            setJavaScriptCanOpenWindowsAutomatically(s.get("jsOpenWindows")?.asBoolean() == true)
            setJavaScriptEnabled(s.get("js")?.asBoolean() == true)
            setDomStorageEnabled(s.get("dom")?.asBoolean() == true)
            s.get("ua")?.takeIf { it.isTextual && it.asText().length <= 600 }?.let { setUserAgentString(it.asText()) }
            setBlockNetworkImage(s.get("blockImages")?.asBoolean() == true)
            setLoadsImagesAutomatically(s.get("blockImages")?.asBoolean() != true)
            setBlockNetworkLoads(s.get("blockNetwork")?.asBoolean() == true)
        }
    }

    internal fun host(url: String): String? = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()

    /** A page may remove only cookies it introduced into the browser's jar. */
    internal class WorkerCookies {
        private val written = LinkedHashMap<Pair<String, String>, WebCookie>()

        fun apply(url: String, cookiesNode: JsonNode?) {
            val site = host(url) ?: return
            cookiesNode?.takeIf { it.isArray }?.take(200)?.forEach { node ->
                val domain = node.get("domain")?.takeIf { it.isTextual }?.asText() ?: return@forEach
                val bareDomain = domain.trimStart('.').lowercase()
                if (bareDomain.isEmpty() || (site != bareDomain &&
                        !(domain.startsWith('.') && site.endsWith(".$bareDomain")))) return@forEach

                val clear = node.get("clear")?.asText()
                if (clear == "all" || clear == "session") {
                    if (site != bareDomain) return@forEach
                    written.entries.removeIf { (key, cookie) ->
                        if (key.first != site || (clear == "session" && cookie.expires != null)) false
                        else {
                            WebCookies.removeIfUnchanged(cookie)
                            true
                        }
                    }
                    return@forEach
                }
                val name = node.get("name")?.takeIf { it.isTextual }?.asText()?.take(256) ?: return@forEach
                val cookie = WebCookie(
                    name = name,
                    value = node.get("value")?.asText().orEmpty().take(4096),
                    domain = domain,
                    path = node.get("path")?.takeIf { it.isTextual }?.asText()?.ifEmpty { "/" } ?: "/",
                    expires = node.get("expires")?.takeIf { it.isNumber }?.asLong(),
                    secure = node.get("secure")?.asBoolean() == true,
                    httpOnly = node.get("httpOnly")?.asBoolean() == true,
                    sameSite = WebCookies.normalizeSameSite(node.get("sameSite")?.takeIf { it.isTextual }?.asText()),
                )
                val key = site to cookie.key
                val previous = written.remove(key)
                if (cookie.expired()) {
                    previous?.let(WebCookies::removeIfUnchanged)
                } else {
                    val existing = WebCookies.all().firstOrNull { it.key == cookie.key }
                    WebCookies.put(cookie)
                    if (existing == null || existing == previous) {
                        written[key] = cookie
                        if (written.size > 256) written.remove(written.keys.first())
                    }
                }
            }
        }
    }

    private fun load(page: Page, b: JsonNode, url: String, isData: Boolean) {
        applySettings(page.view, b.get("settings"))
        if (isData) {
            page.view.loadUrl(url, emptyMap())
            return
        }
        // the cookies (and domain-scoped removal tombstones) the extension holds for this site go into the app's jar, for this site only
        page.workerCookies.apply(url, b.get("cookies"))
        val headers = HashMap<String, String>()
        b.get("headers")?.fields()?.asSequence()?.take(40)?.forEach { (k, v) -> if (k.length <= 100 && v.asText().length <= 4_000) headers[k] = v.asText() }
        val post = b.get("post")?.asText()?.takeIf { it.isNotEmpty() }?.let { Base64.getDecoder().decode(it) }
        if (post != null) {
            require(post.size <= MAX_DATA) { "too much data" }
            page.view.postUrl(url, post)
        } else page.view.loadUrl(url, headers)
    }

    private fun loadData(page: Page, b: JsonNode, base: String) {
        val data = b.get("data")?.asText().orEmpty()
        require(data.length <= android.webkit.RemoteBrowsers.MAX_INLINE_DATA_CHARS) { "too much data" }
        applySettings(page.view, b.get("settings"))
        page.workerCookies.apply(base, b.get("cookies"))
        page.view.loadDataWithBaseURL(base, data, b.get("mime")?.asText()?.take(100) ?: "text/html", b.get("encoding")?.asText()?.take(40) ?: "utf-8", null)
    }

    private fun bridge(page: Page, b: JsonNode) {
        val name = b.get("name")?.asText().orEmpty()
        require(namePattern.matches(name)) { "not a name" }
        val methods = HashMap<String, Set<Int>>()
        b.get("methods")?.takeIf { it.isArray }?.take(64)?.forEach { m ->
            val n = m.get("name")?.asText().orEmpty()
            if (namePattern.matches(n)) methods[n] = m.get("counts")?.map { it.asInt() }?.toSet().orEmpty()
        }
        page.view.addJavascriptInterface(
            RemoteBridge(methods) { method, args ->
                // the page's call runs in the extension; its answer is the page's ({"v": result} or {"e": error})
                page.ask("bridge", mapper.createObjectNode().put("name", name).put("method", method).put("args", args.take(1_000_000)), 60_000)?.toString() ?: "{\"e\":\"no answer\"}"
            },
            name,
        )
    }

    private fun mouse(page: Page, b: JsonNode) {
        val action = b.get("action")?.asInt() ?: return
        val x = (b.get("x")?.asDouble() ?: 0.0).toFloat()
        val y = (b.get("y")?.asDouble() ?: 0.0).toFloat()
        val time = b.get("eventTime")?.asLong() ?: System.currentTimeMillis()
        val event = if (action == MotionEvent.ACTION_SCROLL) MotionEvent.obtainScroll(time, x, y, (b.get("vscroll")?.asDouble() ?: 0.0).toFloat())
        else MotionEvent.obtain(b.get("downTime")?.asLong() ?: time, time, action, x, y, 0)
        try { page.view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    // ---- what the page does: sent to the extension ---------------------------------------------------------------------------------------------------

    private fun state(view: WebView, url: String?): ObjectNode =
        mapper.createObjectNode().put("url", view.getUrl() ?: url).put("back", view.canGoBack()).put("forward", view.canGoForward()).put("title", view.getTitle()).put("ua", view.getSettings().getUserAgentString())

    private fun requestNode(r: WebResourceRequest): ObjectNode =
        mapper.createObjectNode().put("url", r.url.toString()).put("method", r.method).put("main", r.isForMainFrame).put("redirect", r.isRedirect).put("gesture", r.hasGesture())
            .also { n -> n.set<JsonNode>("headers", mapper.valueToTree(r.requestHeaders.entries.take(60).associate { it.key to it.value.take(2_000) })) }

    private fun cookiesFor(url: String?): JsonNode {
        val site = url?.let { host(it) } ?: return mapper.createArrayNode()
        return mapper.valueToTree(WebCookies.all().filter { c -> val d = c.domain.trimStart('.').lowercase(); site == d || site.endsWith(".$d") })
    }

    private fun forwardClient(page: Page) = object : WebViewClient() {
        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
            if (view != null) page.send("started", state(view, url))
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (view == null) return
            noteTitle(page, view.getTitle())
            val node = state(view, url).put("height", view.getContentHeight())
            val target = view.getUrl() ?: url
            // the cookies are read from the browser itself on the page's queue (not on the main thread): the clearance a check has just given is what the extension must see
            page.later {
                if (target != null) runCatching { WebCookies.freshHeader(target) }
                val hosts = listOfNotNull(target?.let { host(it) }).distinct()
                node.set<JsonNode>("hosts", mapper.valueToTree(hosts))
                node.set<JsonNode>("cookies", cookiesFor(target))
                page.ask("finished", node, 15_000)
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            page.send("history", state(view, url))
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            page.send("error", requestNode(request).put("code", error.getErrorCode()).put("description", error.getDescription().toString().take(300)))
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (page.flags.httpError) page.send("httpError", requestNode(request).put("status", errorResponse.getStatusCode()).put("reason", errorResponse.getReasonPhrase()).put("mime", errorResponse.getMimeType()))
        }

        override fun onLoadResource(view: WebView?, url: String?) {
            if (page.flags.loadResource) page.send("loadResource", mapper.createObjectNode().put("url", url))
        }

        // called by the page's engine on its own threads: the answer is waited for, briefly
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            if (request == null || (!page.flags.intercept && !page.flags.serviceWorker)) return null
            val r = page.ask("intercept", requestNode(request), 4_000) ?: return null
            val body = runCatching { Base64.getDecoder().decode(r.get("body")?.asText().orEmpty()) }.getOrDefault(ByteArray(0))
            val headers = HashMap<String, String>()
            r.get("headers")?.fields()?.forEach { (k, v) -> headers[k] = v.asText() }
            return WebResourceResponse(r.get("mime")?.asText() ?: "text/plain", r.get("enc")?.asText() ?: "utf-8", r.get("status")?.asInt() ?: 200, r.get("reason")?.asText() ?: "OK", headers, ByteArrayInputStream(body))
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            if (request == null || !page.flags.override) return false
            return page.ask("override", requestNode(request), 3_000)?.get("v")?.asBoolean() == true
        }
    }

    private fun forwardChrome(page: Page) = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            page.send("progress", mapper.createObjectNode().put("p", newProgress))
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            noteTitle(page, title)
            page.send("title", mapper.createObjectNode().put("t", title))
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            if (page.flags.console) {
                page.send(
                    "console",
                    mapper.createObjectNode().put("message", consoleMessage.message()?.take(20_000)).put("source", consoleMessage.sourceId()?.take(500)).put("line", consoleMessage.lineNumber())
                        .put("level", consoleMessage.messageLevel().name),
                )
            }
            return false
        }

        private fun answer(flag: Boolean, event: String, url: String?, message: String?, default: String? = null, result: JsResult): Boolean {
            if (!flag) return false
            // asked off the window's thread: this runs on it, and an extension that answers late (or never) froze the whole app for up to 65 s. The result
            // is given later (the engine accepts it from any thread); not handled by the extension: what the browser does by itself (an alert is closed with OK,
            // a confirm or prompt is cancelled)
            Thread({
                val r = page.ask(event, mapper.createObjectNode().put("url", url).put("message", message?.take(5_000)).put("default", default), 65_000)
                when {
                    r == null || r.get("handled")?.asBoolean() != true -> if (event == "alert") result.confirm() else result.cancel()
                    r.get("ok")?.asBoolean() == true -> if (result is JsPromptResult && r.get("text")?.isNull == false) result.confirm(r.get("text").asText()) else result.confirm()
                    else -> result.cancel()
                }
            }, "browser-dialog").apply { isDaemon = true }.start()
            return true
        }

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult) = answer(page.flags.alert, "alert", url, message, null, result)
        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult) = answer(page.flags.confirm, "confirm", url, message, null, result)
        override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult) = answer(page.flags.prompt, "prompt", url, message, defaultValue, result)
    }

    // ---- the window ------------------------------------------------------------------------------------------------------------------------------

    /** An extension showed a dialog with a page in it: the page is shown here, when the rules for such windows allow it (false: not shown) */
    suspend fun dialogShow(b: JsonNode): Boolean {
        val page = pages[b.get("id")?.asText().orEmpty()] ?: return false
        val names = APIHolder.allProviders.toList().filter { it.sourcePlugin == page.path }.map { it.name }.toSet()
        val allowed = CloudflareGate.allowsDialogFor(names, File(page.path).name)
        Log.i(TAG, "a window for a page of ${File(page.path).name} (${names.joinToString()}): " + if (allowed) "shown" else "refused (solvers off or the extension is not the one in use)")
        if (!allowed) return false
        return onMain { showWindow(page, names.firstOrNull()) }
    }

    suspend fun dialogHide(b: JsonNode) {
        val page = pages[b.get("id")?.asText().orEmpty()] ?: return
        onMain { hideWindow(page) }
    }

    private val challengeTitle = Regex("just a moment|attention required|verify you are human|checking your browser|one more step|security check|performing security verification|human verification|ddos-guard|un instant|einen moment|un momento", RegexOption.IGNORE_CASE)

    /**
     * What the page's title says. An extension's check often runs in a dialog that the sandbox cannot show (the dialog is a fragment of an activity that has no screen
     * there), so the page runs hidden; most checks pass by themselves within seconds. One that is still on screen after [CHALLENGE_SHOW_MS] is shown to the user in a
     * window of the app (under the same rules as any such window), and the window goes when the page has passed. Called on the main thread.
     */
    private fun noteTitle(page: Page, title: String?) {
        if (page.closed || title.isNullOrBlank()) return
        if (challengeTitle.containsMatchIn(title)) {
            if (page.challengeSince != 0L) return
            page.challengeSince = System.currentTimeMillis()
            main.postDelayed({ showChallenge(page) }, CHALLENGE_SHOW_MS)
        } else {
            page.challengeSince = 0L
            page.refusalLogged = false
            if (page.autoShown) {
                page.autoShown = false
                val dialog = page.dialog
                if (dialog != null && !page.completing) {
                    page.completing = true
                    dialog.passed = true
                    page.handoffHost?.let { CloudflareGate.markCompleting(it) }
                    main.postDelayed({
                        if (page.dialog === dialog) hideWindow(page)
                    }, 700)
                }
            }
        }
    }

    private fun showChallenge(page: Page) {
        if (page.closed || page.challengeSince == 0L || page.dialog != null || page.refusedByUser) return
        if (System.currentTimeMillis() - page.challengeSince < CHALLENGE_SHOW_MS - 500) return
        val names = APIHolder.allProviders.toList().filter { it.sourcePlugin == page.path }.map { it.name }.toSet()
        val allowed = CloudflareGate.allowsDialogFor(names, File(page.path).name)
        if (allowed || !page.refusalLogged) Log.i(TAG, "the check of ${names.joinToString()} is still on after ${CHALLENGE_SHOW_MS / 1000} s: " + if (allowed) "its page is shown" else "not shown (solvers off or the extension is not the one in use)")
        if (!allowed) {
            page.refusalLogged = true
            // looked at again later: the user may switch to that extension
            main.postDelayed({ showChallenge(page) }, 3_000)
            return
        }
        page.autoShown = true
        showWindow(page, names.firstOrNull())
    }

    private fun handoffKeyFor(page: Page, extension: String?): String =
        runCatching { page.view.getUrl()?.let { host(it) } }.getOrNull()
            ?: extension?.takeIf { it.isNotBlank() }
            ?: File(page.path).nameWithoutExtension.ifBlank { page.id }

    private fun showWindow(page: Page, extension: String?): Boolean {
        if (!CloudflareGate.windowsAllowed()) return false
        if (page.dialog != null) return true
        // once an hour at most after the user cancelled a check of this extension, also across restarts
        if (com.lagradost.desktop.runtime.web.CaptchaQuiet.recentlyShown(File(page.path).name)) {
            Log.i(TAG, "a check window of ${File(page.path).name} was dismissed less than an hour ago: not again")
            CloudflareGate.publishNotice(handoffKeyFor(page, extension), CloudflareGate.NoticeReason.CANCELLED_COOLDOWN)
            return false
        }
        val ctx = DesktopBootstrap.activity
        (page.view.getParent() as? ViewGroup)?.removeView(page.view)
        // the page alone: the window around it (title, what to do, the site, Cancel) is drawn by the app (see CheckDialog), like an extension's own
        // check window looks when it runs in the app; it was a bare line of text, the page and a grey button
        val dialog = CheckDialog(
            ctx,
            extension,
            url = { runCatching { page.view.getUrl() }.getOrNull() },
            reload = {
                main.post {
                    runCatching { page.view.getUrl()?.let { host(it) }?.let { WebCookies.dropCloudflareCookies(it) } }
                    runCatching { page.view.reload() }
                }
            },
            ownWindow = true,
        )
        dialog.setContentView(page.view)
        dialog.setOnCancelListener { userCancelled(page, markQuiet = true) }
        page.dialog = dialog
        dialog.show()
        // the app's own rules for such windows may have refused it: then there is no window to keep
        if (!dialog.isShowing()) { page.dialog = null; (page.view.getParent() as? ViewGroup)?.removeView(page.view); return false }
        val handoffKey = handoffKeyFor(page, extension)
        page.handoffHost = handoffKey
        page.completing = false
        CloudflareGate.markWindowOpen(handoffKey)
        com.lagradost.desktop.net.CheckWindow.attention()
        // the extension lays its own clicks out by the size of its view (Turnstile's box): it is told the size the page really has
        for (delay in longArrayOf(600, 1_800)) main.postDelayed({
            val v = page.view
            if (!page.closed && page.dialog != null && v.getWidth() > 0 && v.getHeight() > 0) page.send("size", mapper.createObjectNode().put("w", v.getWidth()).put("h", v.getHeight()))
        }, delay)
        // If a challenge page sits completely blank 8 s after being shown (stalled precursor/compositor), drop stale CF cookies and reload once
        main.postDelayed({
            if (page.closed || page.dialog !== dialog) return@postDelayed
            runCatching {
                page.view.evaluateJavascript(
                    "(function(){var t=(document.body&&document.body.innerText||'').trim().length;var f=document.querySelectorAll('iframe').length;return t+','+f;})()",
                ) { raw ->
                    val parts = raw?.trim()?.trim('"')?.split(',') ?: return@evaluateJavascript
                    val textLen = parts.getOrNull(0)?.toIntOrNull() ?: return@evaluateJavascript
                    val iframes = parts.getOrNull(1)?.toIntOrNull() ?: return@evaluateJavascript
                    if (textLen == 0 && iframes == 0 && !page.closed && page.dialog === dialog) {
                        val h = runCatching { page.view.getUrl()?.let { host(it) } }.getOrNull()
                        Log.i(TAG, "the check page of ${h ?: File(page.path).name} is still blank after 8 s: reloading")
                        if (h != null) runCatching { WebCookies.dropCloudflareCookies(h) }
                        runCatching { page.view.reload() }
                    }
                }
            }
        }, 8_000)
        return true
    }

    private fun hideWindow(page: Page) {
        val dialog = page.dialog
        page.dialog = null
        page.completing = false
        page.handoffHost?.let { CloudflareGate.clearPhase(it) }
        page.handoffHost = null
        if (dialog == null) return
        runCatching { dialog.setOnCancelListener(null) }
        runCatching { dialog.dismiss() }
        (page.view.getParent() as? ViewGroup)?.removeView(page.view)
    }

    private fun userCancelled(page: Page, markQuiet: Boolean = true) {
        if (page.dialog == null) return
        page.refusedByUser = true // the window is not put up again for this page
        if (markQuiet) com.lagradost.desktop.runtime.web.CaptchaQuiet.markShown(File(page.path).name)
        hideWindow(page)
        val peer = rpcProvider() ?: return
        Thread({ runCatching { runBlocking { peer.call("dialogCancel", mapper.createObjectNode().put("id", page.id), 10_000) } } }, "wvhost-cancel").apply { isDaemon = true }.start()
    }

    // ---- ending ---------------------------------------------------------------------------------------------------------------------------------

    private fun close(page: Page, notifyWorker: Boolean = true) {
        if (pages.remove(page.id, page).not()) return
        if (notifyWorker) {
            page.later { page.ask("closed", mapper.createObjectNode(), 2_000) }
        }
        page.closed = true
        page.docScripts.clear()
        main.post {
            runCatching { page.view.destroy() }
            hideWindow(page)
            page.shutdown()
        }
    }

    internal fun registerPageForTest(
        id: String,
        path: String,
        view: WebView,
        dialog: CheckDialog? = null,
        lastUse: Long = System.currentTimeMillis(),
    ) {
        val page = Page(id, path).apply {
            this.view = view
            this.dialog = dialog
            this.lastUse = lastUse
        }
        pages[id] = page
    }

    @Volatile private var sweeping = false

    private fun startSweep() {
        if (sweeping) return
        sweeping = true
        main.postDelayed(::sweepIdle, sweepIntervalMs())
    }

    /**
     * A hidden page that its extension has neither used nor heard from for [pageIdleMs] is closed: an extension that made a page at start
     * (a token from hexa.su) and never destroyed it kept the browser engine running for good (about 340 MB in its processes, with nothing on
     * screen). A page shown to the user (a check window) stays. Used again later, the extension gets "no page", as after the sandbox restarts.
     */
    internal fun sweepIdleAt(now: Long, policy: BrowserRuntimePolicy = WebRuntime.policy): Int {
        val idleLimit = pageIdleMs(policy)
        var evicted = 0
        for (p in pages.values.toList()) {
            if (p.dialog == null && now - p.lastUse > idleLimit) {
                Log.i(TAG, "page ${p.id} of ${File(p.path).name} unused for ${(now - p.lastUse) / 1000} s: closed")
                close(p)
                evicted++
            }
        }
        return evicted
    }

    private fun sweepIdle() {
        val policy = WebRuntime.policy
        sweepIdleAt(System.currentTimeMillis(), policy)
        if (pages.isEmpty()) sweeping = false else main.postDelayed(::sweepIdle, sweepIntervalMs(policy))
    }

    /** The Reload button of Home: every check window that is up is closed, as if its Cancel was pressed */
    fun cancelWindows(fromReload: Boolean = false) {
        main.post { for (p in pages.values.toList()) if (p.dialog != null) userCancelled(p, markQuiet = !fromReload) }
    }

    /** The sandbox ended, or the extension was unloaded: its pages go with it */
    fun closeFor(path: String?) {
        for (p in pages.values.toList()) if (path == null || p.path == path) close(p)
    }

    internal fun activePageCount(): Int = pages.size

    /** A check that is still on this long after it appeared is shown to the user */
    private const val CHALLENGE_SHOW_MS = 6_000L

}

/**
 * The window of a Cloudflare (or other "are you human") check that an extension in the sandbox needs passed: only its page is the content; the app draws the
 * rest around it (see AndroidDialogHost). [extension] is the name shown, [url] the page's address (its site is shown under the page).
 */
class CheckDialog(
    context: android.content.Context,
    val extension: String?,
    val url: () -> String?,
    val reload: () -> Unit = {},
    /** The app's own window for a hidden Cloudflare solve (see net/CheckWindow): its rules are decided there */
    private val ownWindow: Boolean = false,
) : android.app.Dialog(context) {
    override val appCheckWindow: Boolean get() = ownWindow

    /** Other checks waiting for this window (a search in all extensions): shown as a count, with Skip all */
    var more by androidx.compose.runtime.mutableIntStateOf(0)

    /** The page got through: a moment of "Done" before the window goes */
    var passed by androidx.compose.runtime.mutableStateOf(false)
}
