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
    )

    enum class Decision { CONTINUE, BLOCK }

    internal interface Impl {
        val destroyed: Boolean
        val failedReason: String? get() = null
        fun load(url: String, headers: Map<String, String>)
        fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)? = null)
        fun currentUrl(): String?
        fun destroy()
    }

    private val impl: Impl =
        if (WebView2Runtime.isAvailable) Wv2Headless(userAgent, onRequest, onPageFinished) else JcefHeadless(userAgent, onRequest, onPageFinished)

    val destroyed: Boolean get() = impl.destroyed

    val failedReason: String? get() = impl.failedReason

    fun load(url: String, headers: Map<String, String> = emptyMap()) = impl.load(url, headers)

    /** Evaluate JavaScript in the page, [callback] gets the JSON encoded result */
    fun evaluate(script: String, callback: ((String) -> Unit)?) = impl.evaluate(script, callback, null)

    /** Evaluate JavaScript in the page, invoking [onError] immediately if the browser runtime fails to initialize or closes. */
    fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)?) = impl.evaluate(script, callback, onError)

    fun currentUrl(): String? = impl.currentUrl()

    fun destroy() = impl.destroy()
}

/** HeadlessBrowser on WebView2: [onRequest] runs on the WebView2 thread for every request, a blocked one gets an empty 403 */
internal class Wv2Headless(
    private val userAgent: String?,
    private val onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
    private val onPageFinished: ((String) -> Unit)?,
) : Wv2Browser(), HeadlessBrowser.Impl {
    companion object {
        private const val TAG = "HeadlessBrowser"
        private const val CERT_ERROR_ACTION_CANCEL = 1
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
            HeadlessBrowser.Decision.BLOCK
        }
    }

    @Volatile override var destroyed = false
        private set
    @Volatile override var failedReason: String? = null
        private set
    @Volatile private var url: String? = null

    override fun setup(core: Pointer) {
        Com.getPtr(core, 3)?.let { settings ->
            Com.putBool(settings, 8, false)
            if (userAgent != null && userAgent != WebView2Runtime.userAgent) {
                Com.query(settings, IID_SETTINGS2)?.let { s2 ->
                    Com.call(s2, 22, WString(userAgent))
                    Com.release(s2)
                }
            }
            Com.release(settings)
        }
        Com.call(core, 57, WString("*"), CONTEXT_ALL)
        on(core, 55, IID_RESOURCE_REQUESTED) { _, a ->
            if (a == null) return@on
            val request = Com.getPtr(a, 3) ?: return@on
            try {
                val u = Com.getString(request, 3) ?: return@on
                if (u == "about:blank") return@on
                val context = Com.getInt(a, 7) ?: 0
                val r = HeadlessBrowser.Request(
                    u, Com.getString(request, 5) ?: "GET", requestHeaders(request), context == CONTEXT_DOCUMENT, context == CONTEXT_DOCUMENT,
                    contexts.getOrNull(context),
                )
                val decision = evaluateRequest(r, onRequest)
                if (decision == HeadlessBrowser.Decision.BLOCK) respond(a, 403, "Blocked", emptyMap(), null)
            } finally {
                Com.release(request)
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

    override fun load(url: String, headers: Map<String, String>) {
        if (destroyed) return
        withCore(onFailed = { reason -> failedReason = reason }) { navigate(it, url, headers, null) }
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
