package com.lagradost.desktop.runtime.web

import android.util.Log
import com.lagradost.desktop.runtime.web.wv2.Com
import com.lagradost.desktop.runtime.web.wv2.WebView2Runtime
import com.lagradost.desktop.runtime.web.wv2.Wv2Browser
import com.sun.jna.Pointer
import com.sun.jna.WString

/**
 * Minimal hidden browser used by WebViewResolver and CloudflareKiller: every request of the page goes through [onRequest], which can block it.
 * Edge WebView2 when Windows has it, bundled Chromium (JCEF) otherwise.
 */
class HeadlessBrowser(
    userAgent: String?,
    onRequest: (Request) -> Decision,
    onPageFinished: ((String) -> Unit)? = null,
) {
    data class Request(
        val url: String,
        val method: String,
        val headers: Map<String, String>,
        val isMainFrame: Boolean,
        val isNavigation: Boolean,
        val resourceType: String?,
        val body: ByteArray? = null,
    )

    sealed class Decision {
        data object Continue : Decision()
        data object Block : Decision()
        class Respond(
            val status: Int,
            val reason: String,
            val headers: Map<String, String>,
            val body: ByteArray,
        ) : Decision()

        companion object {
            @JvmField
            val CONTINUE: Decision = Continue

            @JvmField
            val BLOCK: Decision = Block
        }
    }

    internal interface Impl {
        val destroyed: Boolean
        val lastHttpStatusCode: Int
        fun load(url: String, headers: Map<String, String>, method: String = "GET", postData: ByteArray? = null)
        val failedReason: String? get() = null
        fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)? = null)
        fun currentUrl(): String?
        fun destroy()
    }

    private val impl: Impl =
        if (WebView2Runtime.isAvailable) Wv2Headless(userAgent, onRequest, onPageFinished) else JcefHeadless(userAgent, onRequest, onPageFinished)

    val destroyed: Boolean get() = impl.destroyed

    val failedReason: String? get() = impl.failedReason

    val lastHttpStatusCode: Int get() = impl.lastHttpStatusCode

    @JvmOverloads
    fun load(
        url: String,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        postData: ByteArray? = null,
    ) = impl.load(url, headers, method, postData)

    /** Evaluate JavaScript in the page, [callback] gets the JSON encoded result */
    fun evaluate(script: String, callback: ((String) -> Unit)?) = impl.evaluate(script, callback, null)

    /** Evaluate JavaScript in the page, invoking [onError] immediately if the browser runtime fails to initialize or closes. */
    fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)?) = impl.evaluate(script, callback, onError)

    fun currentUrl(): String? = impl.currentUrl()

    fun destroy() = impl.destroy()
}

/** HeadlessBrowser on WebView2: [onRequest] runs off the WebView2 COM UI thread via deferral; a blocked one gets an empty 403 */
internal class Wv2Headless(
    private val userAgent: String?,
    private val onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
    private val onPageFinished: ((String) -> Unit)?,
) : Wv2Browser(), HeadlessBrowser.Impl {
    companion object {
        private const val TAG = "HeadlessBrowser"
        private const val CERT_ERROR_ACTION_CANCEL = 1
        private val interceptExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "wv2-headless-intercept").apply { isDaemon = true }
        }
        private val contexts = arrayOf(
            "All", "Document", "Stylesheet", "Image", "Media", "Font", "Script", "XHR", "Fetch", "TextTrack", "EventSource", "WebSocket",
            "Manifest", "SignedExchange", "Ping", "CSPViolationReport", "Other",
        )

        internal fun evaluateRequest(
            request: HeadlessBrowser.Request,
            onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
        ): HeadlessBrowser.Decision = try {
            onRequest(request)
        } catch (t: Throwable) {
            Log.w(TAG, "onRequest failed for ${request.url.take(120)}: ${t.message ?: t.javaClass.simpleName}", t)
            HeadlessBrowser.Decision.Block
        }
    }

    @Volatile override var destroyed = false
        private set
    @Volatile override var failedReason: String? = null
        private set
    @Volatile override var lastHttpStatusCode: Int = 0
        private set
    @Volatile private var url: String? = null
    private var mobileMetricsApplied = false
    @Volatile private var mainFrameUrl: String? = null

    internal fun applyUserAgentNow(core: Pointer, ua: String) {
        Com.getPtr(core, 3)?.let { settings ->
            Com.query(settings, IID_SETTINGS2)?.let { s2 ->
                Com.call(s2, 22, WString(ua))
                Com.release(s2)
            }
            Com.release(settings)
        }
        devTools(core, "Emulation.setUserAgentOverride", BrowserIdentity.userAgentOverrideParams(ua).toString())
        syncDeviceMetrics(core, ua)
    }

    private fun syncDeviceMetrics(core: Pointer, ua: String) {
        if (BrowserIdentity.isMobileUserAgent(ua)) {
            val (w, h) = hiddenSize()
            devTools(
                core,
                "Emulation.setDeviceMetricsOverride",
                BrowserIdentity.deviceMetricsOverrideParams(w, h, 1.0, mobile = true).toString(),
            )
            mobileMetricsApplied = true
        } else if (mobileMetricsApplied) {
            devTools(core, "Emulation.clearDeviceMetricsOverride")
            mobileMetricsApplied = false
        }
    }

    override fun setup(core: Pointer) {
        mobileMetricsApplied = false
        Com.getPtr(core, 3)?.let { settings ->
            Com.putBool(settings, 8, false)
            Com.release(settings)
        }
        if (userAgent != null && userAgent != WebView2Runtime.userAgent) {
            applyUserAgentNow(core, userAgent)
        }
        Com.call(core, 57, WString("*"), CONTEXT_ALL)
        on(core, 55, IID_RESOURCE_REQUESTED) { _, a ->
            if (a == null) return@on
            val request = Com.getPtr(a, 3) ?: return@on
            val r: HeadlessBrowser.Request
            try {
                val u = Com.getString(request, 3) ?: return@on
                if (u == "about:blank") return@on
                val context = Com.getInt(a, 7) ?: 0
                if (context == CONTEXT_DOCUMENT) mainFrameUrl = u
                r = HeadlessBrowser.Request(
                    u,
                    Com.getString(request, 5) ?: "GET",
                    requestHeaders(request),
                    context == CONTEXT_DOCUMENT,
                    context == CONTEXT_DOCUMENT,
                    contexts.getOrNull(context),
                )
            } finally {
                Com.release(request)
            }
            val deferral = Com.getPtr(a, 6)
            if (deferral != null) {
                Com.addRef(a)
                val dispatched = runCatching {
                    interceptExecutor.execute {
                        val decision = evaluateRequest(r, onRequest)
                        rt.post {
                            try {
                                applyDecision(a, decision)
                            } finally {
                                Com.call(deferral, 3)
                                Com.release(deferral)
                                Com.release(a)
                            }
                        }
                    }
                }.isSuccess
                if (!dispatched) {
                    Com.call(deferral, 3)
                    Com.release(deferral)
                    Com.release(a)
                }
            } else {
                applyDecision(a, evaluateRequest(r, onRequest))
            }
        }
        core2?.let { c2 ->
            on(c2, 61, IID_RESPONSE_RECEIVED) { _, a ->
                if (a == null) return@on
                val req = Com.getPtr(a, 3)
                val resp = Com.getPtr(a, 4)
                try {
                    if (req != null && resp != null) {
                        val reqUrl = Com.getString(req, 3)
                        val status = Com.getInt(resp, 4) ?: 0
                        if (status in 100..599 && reqUrl != null && reqUrl != "about:blank") {
                            if (reqUrl == mainFrameUrl || reqUrl == url) {
                                lastHttpStatusCode = status
                            }
                        }
                    }
                } finally {
                    Com.release(resp)
                    Com.release(req)
                }
            }
        }
        on(core, 11, IID_SOURCE_CHANGED) { _, _ -> url = source(core) }
        on(core, 15, IID_NAVIGATION_COMPLETED) { _, _ ->
            val u = source(core) ?: return@on
            url = u
            if (u != "about:blank") runCatching { onPageFinished?.invoke(u) }
        }
        // alerts would wait for an answer for ever: accepted (confirm and prompt are cancelled)
        on(core, 21, IID_SCRIPT_DIALOG) { _, a -> if (a != null && (Com.getInt(a, 4) ?: 0).let { it == 0 || it == 3 }) Com.call(a, 6) }
        on(core, 44, IID_NEW_WINDOW) { _, a -> if (a != null) Com.putBool(a, 6, true) }
        Com.query(core, IID_CORE4)?.let { c4 ->
            on(c4, 75, IID_DOWNLOAD_STARTING) { _, a -> if (a != null) Com.putBool(a, 5, true) }
            Com.release(c4)
        }
        Com.query(core, IID_CORE14)?.let { c14 ->
            on(c14, 106, IID_CERTIFICATE_ERROR) { _, a ->
                if (a != null) {
                    val certUrl = Com.getString(a, 4)
                    Log.w(TAG, "Rejected invalid TLS certificate for ${certUrl?.take(120)}")
                    Com.call(a, 7, CERT_ERROR_ACTION_CANCEL)
                }
            }
            Com.release(c14)
        }
        devTools(core, "Emulation.setFocusEmulationEnabled", "{\"enabled\":true}")
    }

    private fun applyDecision(a: Pointer, decision: HeadlessBrowser.Decision) {
        when (decision) {
            is HeadlessBrowser.Decision.Continue -> {}
            is HeadlessBrowser.Decision.Block -> respond(a, 403, "Blocked", emptyMap(), null)
            is HeadlessBrowser.Decision.Respond -> respond(a, decision.status, decision.reason, decision.headers, decision.body)
        }
    }

    override fun load(url: String, headers: Map<String, String>, method: String, postData: ByteArray?) {
        if (destroyed) return
        lastHttpStatusCode = 0
        mainFrameUrl = url
        withCore(onFailed = { reason -> failedReason = reason }) { navigate(it, url, headers, postData, method) }
    }

    override fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)?) {
        if (destroyed) {
            val why = failedReason ?: "WebView2 browser destroyed"
            if (onError != null) runCatching { onError(why) }.onFailure { Log.w(TAG, "error callback: ${it.message}") }
            else runCatching { callback?.invoke("null") }.onFailure { Log.w(TAG, "callback: ${it.message}") }
            return
        }
        withCore(onFailed = { reason ->
            failedReason = reason
            if (onError != null) runCatching { onError(reason) }.onFailure { Log.w(TAG, "error callback: ${it.message}") }
            else runCatching { callback?.invoke("null") }.onFailure { Log.w(TAG, "callback: ${it.message}") }
        }) { core -> execute(core, script) { v -> runCatching { callback?.invoke(v) }.onFailure { Log.w(TAG, "callback: ${it.message}") } } }
    }

    override fun currentUrl(): String? = url

    override fun dropAfterCrash() {
        destroyed = true
        super.dropAfterCrash()
        state = State.CLOSED
        rt.unregister(this)
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        close()
    }
}
