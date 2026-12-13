package com.lagradost.desktop.runtime.web

import android.util.Log
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefBrowserHeadlessOsr
import org.cef.browser.CefFrame
import org.cef.callback.CefCallback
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
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.Vector
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * HeadlessBrowser on bundled Chromium (JCEF), where WebView2 is missing.
 */
internal class JcefHeadless(
    private val userAgent: String?,
    private val onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
    private val onPageFinished: ((String) -> Unit)? = null,
    private val clientFactory: () -> CefClient = { JcefRuntime.createClient() },
    private val browserFactory: (CefClient, String) -> CefBrowser = { c, url -> CefBrowserHeadlessOsr(c, url) },
    private val initExecutor: Executor = executor,
) : HeadlessBrowser.Impl {
    companion object {
        private const val TAG = "HeadlessBrowser"
        private const val MAX_REQUEST_BODY_BYTES = 1_048_576
        private val executor = com.lagradost.desktop.runtime.BoundedExecutors.newBoundedPool(
            maxThreads = 8,
            name = "headless-browser",
            queueCapacity = 256,
        )

        internal fun formatInitFailure(t: Throwable): String {
            var current: Throwable = t
            while ((current is ExecutionException || current is CompletionException) && current.cause != null) {
                current = current.cause!!
            }
            return current.message?.takeIf { it.isNotBlank() } ?: current.javaClass.simpleName
        }

        internal fun applyInitialEmulation(
            userAgent: String?,
            defaultUserAgent: String = JcefRuntime.defaultUserAgent,
            dispatch: (method: String, params: JSONObject) -> Unit,
        ) {
            val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: defaultUserAgent
            val mobile = BrowserIdentity.isMobileUserAgent(effectiveUa)
            dispatch(
                "Emulation.setDeviceMetricsOverride",
                JSONObject().put("width", 1280).put("height", 720).put("deviceScaleFactor", 1).put("mobile", mobile),
            )
            dispatch("Emulation.setUserAgentOverride", BrowserIdentity.userAgentOverrideParams(effectiveUa))
        }

        internal fun buildLoadRequest(
            url: String,
            headers: Map<String, String>,
            method: String,
            postData: ByteArray?,
            requestFactory: () -> CefRequest = { CefRequest.create() },
            postDataFactory: () -> CefPostData = { CefPostData.create() },
            elementFactory: () -> CefPostDataElement = { CefPostDataElement.create() },
        ): CefRequest {
            val effectiveMethod = method.trim().uppercase(Locale.ROOT).ifEmpty { if (postData != null) "POST" else "GET" }
            val req = requestFactory()
            req.url = url
            req.method = effectiveMethod
            for ((k, v) in headers) {
                if (k.equals("Referer", true)) req.setReferrer(v, CefRequest.ReferrerPolicy.REFERRER_POLICY_DEFAULT)
                else req.setHeaderByName(k, v, true)
            }
            if (postData != null || effectiveMethod == "POST") {
                val bytes = postData ?: ByteArray(0)
                val pd = postDataFactory()
                if (bytes.isNotEmpty()) {
                    val el = elementFactory()
                    el.setToBytes(bytes.size, bytes)
                    pd.addElement(el)
                }
                req.postData = pd
                if (headers.keys.none { it.equals("Content-Type", true) }) {
                    req.setHeaderByName("Content-Type", "application/x-www-form-urlencoded", true)
                }
            }
            return req
        }

        private fun readPostBody(req: CefRequest): ByteArray? = runCatching {
            val pd = req.postData ?: return@runCatching null
            val elements = Vector<CefPostDataElement>()
            pd.getElements(elements)
            if (elements.isEmpty()) return@runCatching null
            val out = ByteArrayOutputStream()
            for (el in elements) {
                if (el.type == CefPostDataElement.Type.PDE_TYPE_BYTES) {
                    val count = el.bytesCount
                    if (count > 0) {
                        if (out.size() + count > MAX_REQUEST_BODY_BYTES) return@runCatching null
                        val buf = ByteArray(count)
                        val read = el.getBytes(count, buf)
                        if (read > 0) out.write(buf, 0, read)
                    }
                }
            }
            out.toByteArray()
        }.getOrNull()

        internal fun createLoadHandler(
            expectedBrowser: () -> CefBrowser?,
            onStatusCode: (Int) -> Unit,
            onPageFinished: ((String) -> Unit)?,
        ): CefLoadHandlerAdapter = object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(b: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                if (b === expectedBrowser() && frame.isMain) {
                    val url = frame.url ?: return
                    if (url != "about:blank") {
                        if (httpStatusCode in 100..599) onStatusCode(httpStatusCode)
                        onPageFinished?.invoke(url)
                    }
                }
            }

            override fun onLoadError(b: CefBrowser?, frame: CefFrame?, errorCode: CefLoadHandler.ErrorCode?, errorText: String?, failedUrl: String?) {
                if (b === expectedBrowser() && frame?.isMain == true && errorCode != CefLoadHandler.ErrorCode.ERR_ABORTED) {
                    Log.w(TAG, "Load error $errorCode for $failedUrl")
                }
            }
        }

        internal fun applyResponseHeaders(
            resp: HeadlessBrowser.Decision.Respond,
            response: CefResponse,
            responseLength: IntRef,
        ) {
            response.status = resp.status
            response.statusText = resp.reason
            val contentType = resp.headerList.firstOrNull { it.first.equals("Content-Type", ignoreCase = true) }?.second
            val mime = contentType?.substringBefore(';')?.trim()?.ifBlank { null } ?: "application/octet-stream"
            response.mimeType = mime
            for ((name, value) in resp.headerList) {
                response.setHeaderByName(name, value, false)
            }
            responseLength.set(resp.body.size)
        }

        internal fun createRequestHandler(
            expectedBrowser: () -> CefBrowser?,
            pendingHeaders: ConcurrentHashMap<String, Map<String, String>>,
            asyncExecutor: Executor = executor,
            activeCancels: MutableSet<HeadlessBrowser.Decision.CancelToken> = ConcurrentHashMap.newKeySet(),
            isDestroyed: () -> Boolean = { false },
            onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
        ): CefRequestHandlerAdapter = object : CefRequestHandlerAdapter() {
            override fun getResourceRequestHandler(
                b: CefBrowser?, frame: CefFrame?, request: CefRequest, isNavigation: Boolean, isDownload: Boolean,
                requestInitiator: String?, disableDefaultHandling: BoolRef?
            ): CefResourceRequestHandler? {
                if (b !== expectedBrowser()) return null
                val main = frame?.isMain == true
                return object : CefResourceRequestHandlerAdapter() {
                    @Volatile
                    private var injectedResponse: HeadlessBrowser.Decision.Respond? = null
                    @Volatile
                    private var asyncDecision: HeadlessBrowser.Decision.RespondAsync? = null

                    override fun onBeforeResourceLoad(b: CefBrowser?, frame: CefFrame?, req: CefRequest): Boolean {
                        val url = req.url ?: return false
                        if (url == "about:blank") return false
                        if (isNavigation && main) {
                            pendingHeaders.remove(WebViewUrlKey.canonicalize(url))?.let { hs ->
                                for ((k, v) in hs) {
                                    if (k.equals("Referer", true)) req.setReferrer(v, CefRequest.ReferrerPolicy.REFERRER_POLICY_DEFAULT)
                                    else req.setHeaderByName(k, v, true)
                                }
                            }
                        }
                        val headers = HashMap<String, String>()
                        req.getHeaderMap(headers)
                        req.referrerURL?.takeIf { it.isNotEmpty() && headers.keys.none { k -> k.equals("Referer", true) } }?.let { headers["Referer"] = it }
                        val body = readPostBody(req)
                        val decision = try {
                            JcefRuntime.inNativeCookieCallback {
                                onRequest(HeadlessBrowser.Request(url, req.method ?: "GET", headers, main, isNavigation, req.resourceType?.name, body))
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "onRequest failed for ${url.take(120)}: ${t.message ?: t.javaClass.simpleName}", t)
                            HeadlessBrowser.Decision.Block
                        }
                        return when (decision) {
                            is HeadlessBrowser.Decision.Block -> true
                            is HeadlessBrowser.Decision.Continue -> false
                            is HeadlessBrowser.Decision.Respond -> {
                                injectedResponse = decision
                                false
                            }
                            is HeadlessBrowser.Decision.RespondAsync -> {
                                asyncDecision = decision
                                false
                            }
                        }
                    }

                    override fun getResourceHandler(b: CefBrowser?, frame: CefFrame?, req: CefRequest): CefResourceHandler? {
                        injectedResponse?.let { return InjectedResourceHandler(it) }
                        asyncDecision?.let { return AsyncResourceHandler(it, asyncExecutor, activeCancels, isDestroyed) }
                        return null
                    }
                }
            }

            override fun onCertificateError(b: CefBrowser?, certError: CefLoadHandler.ErrorCode?, requestUrl: String?, callback: CefCallback): Boolean {
                Log.w(TAG, "Rejected invalid TLS certificate ($certError) for ${requestUrl?.take(120)}")
                callback.cancel()
                return false
            }
        }
    }

    private class InjectedResourceHandler(
        private val resp: HeadlessBrowser.Decision.Respond,
    ) : CefResourceHandlerAdapter() {
        private var offset = 0

        override fun processRequest(request: CefRequest?, callback: CefCallback): Boolean {
            callback.Continue()
            return true
        }

        override fun getResponseHeaders(response: CefResponse, responseLength: IntRef, redirectUrl: StringRef?) {
            applyResponseHeaders(resp, response, responseLength)
        }

        override fun readResponse(dataOut: ByteArray, bytesToRead: Int, bytesRead: IntRef, callback: CefCallback?): Boolean {
            if (offset >= resp.body.size) {
                bytesRead.set(0)
                return false
            }
            val n = minOf(bytesToRead, resp.body.size - offset)
            System.arraycopy(resp.body, offset, dataOut, 0, n)
            offset += n
            bytesRead.set(n)
            return true
        }
    }

    private class AsyncResourceHandler(
        private val asyncDecision: HeadlessBrowser.Decision.RespondAsync,
        private val asyncExecutor: Executor,
        private val activeCancels: MutableSet<HeadlessBrowser.Decision.CancelToken>,
        private val isDestroyed: () -> Boolean = { false },
    ) : CefResourceHandlerAdapter() {
        private val cancelToken = HeadlessBrowser.Decision.CancelToken()
        @Volatile
        private var resolvedResponse: HeadlessBrowser.Decision.Respond? = null
        private var offset = 0

        override fun processRequest(request: CefRequest?, callback: CefCallback): Boolean {
            if (cancelToken.isCancelled || isDestroyed()) {
                cancelToken.cancel()
                callback.cancel()
                return false
            }
            activeCancels.add(cancelToken)
            if (isDestroyed()) {
                activeCancels.remove(cancelToken)
                cancelToken.cancel()
                callback.cancel()
                return false
            }
            val dispatched = runCatching {
                asyncExecutor.execute {
                    try {
                        if (cancelToken.isCancelled || isDestroyed()) {
                            callback.cancel()
                            return@execute
                        }
                        val resolved = try {
                            asyncDecision.execute(cancelToken)
                        } catch (t: Throwable) {
                            Log.w(TAG, "async request proxy failed: ${t.message ?: t.javaClass.simpleName}", t)
                            HeadlessBrowser.Decision.Block
                        }
                        if (cancelToken.isCancelled || isDestroyed()) {
                            callback.cancel()
                            return@execute
                        }
                        when (resolved) {
                            is HeadlessBrowser.Decision.Respond -> {
                                resolvedResponse = resolved
                                callback.Continue()
                            }
                            else -> callback.cancel()
                        }
                    } finally {
                        activeCancels.remove(cancelToken)
                    }
                }
            }.isSuccess
            if (!dispatched) {
                activeCancels.remove(cancelToken)
                callback.cancel()
                return false
            }
            return true
        }

        override fun getResponseHeaders(response: CefResponse, responseLength: IntRef, redirectUrl: StringRef?) {
            val resp = resolvedResponse ?: return
            applyResponseHeaders(resp, response, responseLength)
        }

        override fun readResponse(dataOut: ByteArray, bytesToRead: Int, bytesRead: IntRef, callback: CefCallback?): Boolean {
            val resp = resolvedResponse
            if (resp == null || offset >= resp.body.size) {
                bytesRead.set(0)
                return false
            }
            val n = minOf(bytesToRead, resp.body.size - offset)
            System.arraycopy(resp.body, offset, dataOut, 0, n)
            offset += n
            bytesRead.set(n)
            return true
        }

        override fun cancel() {
            activeCancels.remove(cancelToken)
            cancelToken.cancel()
        }
    }

    @Volatile private var client: CefClient? = null
    @Volatile private var browser: CefBrowser? = null
    private val created = CompletableFuture<CefBrowser>()
    @Volatile override var destroyed = false
        private set
    @Volatile override var failedReason: String? = null
        private set
    @Volatile override var lastHttpStatusCode: Int = 0
        private set
    private val pendingHeaders = ConcurrentHashMap<String, Map<String, String>>()
    private val activeCancels: MutableSet<HeadlessBrowser.Decision.CancelToken>? = ConcurrentHashMap.newKeySet()

    init {
        initExecutor.execute {
            if (destroyed) return@execute
            try {
                val c = clientFactory()
                client = c
                c.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
                    override fun onAfterCreated(b: CefBrowser) {
                        if (b !== browser) return
                        initExecutor.execute {
                            applyInitialEmulation(userAgent) { method, params -> devTools(b, method, params) }
                            created.complete(b)
                        }
                    }

                    override fun onBeforePopup(b: CefBrowser?, frame: CefFrame?, targetUrl: String?, targetFrameName: String?): Boolean = true
                })
                c.addLoadHandler(createLoadHandler({ browser }, { status -> lastHttpStatusCode = status }, onPageFinished))
                c.addRequestHandler(createRequestHandler({ browser }, pendingHeaders, initExecutor, activeCancels ?: ConcurrentHashMap.newKeySet(), { destroyed }, onRequest))
                val b = browserFactory(c, "about:blank")
                browser = b
                JcefRuntime.registerActivePage(this)
                if (destroyed) {
                    JcefRuntime.unregisterActivePage(this)
                    runCatching { b.close(true) }
                    runCatching { c.dispose() }
                    return@execute
                }
                b.createImmediately()
            } catch (t: Throwable) {
                JcefRuntime.unregisterActivePage(this)
                failedReason = formatInitFailure(t)
                Log.e(TAG, "Failed to create headless browser: ${Log.getStackTraceString(t)}")
                created.completeExceptionally(t)
            }
        }
    }

    private fun devTools(b: CefBrowser, method: String, params: JSONObject? = null): String? = try {
        b.devToolsClient.executeDevToolsMethod(method, params?.toString()).get(15, TimeUnit.SECONDS)
    } catch (t: Throwable) {
        null
    }

    private fun withBrowser(block: (CefBrowser) -> Unit) {
        created.thenAcceptAsync({ b -> if (!destroyed) block(b) }, executor)
    }

    override fun load(url: String, headers: Map<String, String>, method: String, postData: ByteArray?) {
        lastHttpStatusCode = 0
        val effectiveMethod = method.trim().uppercase(Locale.ROOT).ifEmpty { if (postData != null) "POST" else "GET" }
        if (effectiveMethod == "GET" && postData == null) {
            if (headers.isNotEmpty()) pendingHeaders[WebViewUrlKey.canonicalize(url)] = headers
            withBrowser { it.loadURL(url) }
        } else {
            withBrowser { b ->
                val req = buildLoadRequest(url, headers, effectiveMethod, postData)
                b.loadRequest(req)
            }
        }
    }

    /** Evaluate JavaScript in the page, [callback] gets the JSON encoded result */
    override fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)?) {
        if (destroyed) {
            val why = failedReason ?: "Headless browser destroyed"
            if (onError != null) runCatching { onError(why) } else runCatching { callback?.invoke("null") }
            return
        }
        created.whenCompleteAsync({ b, err ->
            if (err != null || b == null || destroyed) {
                val why = failedReason ?: err?.let(::formatInitFailure) ?: "Headless browser unavailable"
                if (onError != null) runCatching { onError(why) } else runCatching { callback?.invoke("null") }
                return@whenCompleteAsync
            }
            val r = devTools(
                b, "Runtime.evaluate",
                JSONObject().put("expression", script).put("returnByValue", true).put("allowUnsafeEvalBlockedByCSP", true).put("userGesture", true)
            )
            if (callback != null) {
                val value = try {
                    val result = JSONObject(r ?: "{}").optJSONObject("result")
                    if (result == null || result.optString("type") == "undefined" || !result.has("value")) "null"
                    else JSONObject.valueToString(result.opt("value"))
                } catch (t: Throwable) {
                    "null"
                }
                callback(value)
            }
        }, executor)
    }

    override fun currentUrl(): String? = browser?.url

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        JcefRuntime.unregisterActivePage(this)
        pendingHeaders.clear()
        activeCancels?.let { set ->
            val tokens = set.toList()
            set.clear()
            for (token in tokens) {
                token.cancel()
            }
        }
        val b = browser
        val c = client
        browser = null
        client = null
        executor.execute {
            try {
                b?.stopLoad()
                b?.close(true)
            } catch (_: Throwable) {
            }
            try {
                c?.dispose()
            } catch (_: Throwable) {
            }
        }
    }
}
