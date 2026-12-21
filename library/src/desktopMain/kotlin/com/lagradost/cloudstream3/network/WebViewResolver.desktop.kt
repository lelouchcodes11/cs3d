@file:JvmName("WebViewResolver_androidKt")

package com.lagradost.cloudstream3.network

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.debugException
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.utils.Coroutines.atomicListOf
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.desktop.runtime.web.HeadlessBrowser
import com.lagradost.desktop.runtime.web.WebRuntime
import com.lagradost.nicehttp.requestCreator
import io.ktor.http.Url
import io.ktor.http.decodeURLPart
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.internal.http.HttpMethod
import okio.Buffer
import java.util.Locale

/**
 * Desktop implementation of WebViewResolver on a hidden browser (Edge WebView2, or bundled Chromium where it is missing).
 *
 * Same contract as the Android implementation: the page is loaded in a hidden browser, every
 * request is matched against [interceptUrl] / [additionalUrls], [script] is evaluated on each
 * request and the browser is destroyed on match or after [timeout]. When [useOkhttp] is true,
 * non-blacklisted GET and POST requests (excluding recaptcha and /cdn-cgi/) are proxied through
 * CloudStream's OkHttp client (configured with DoH DNS) and injected into the browser.
 *
 * @param interceptUrl will stop the WebView when reaching this url.
 * @param additionalUrls this will make resolveUsingWebView also return all other requests matching the list of Regex.
 * @param userAgent if null then will use the default user agent
 * @param useOkhttp proxy eligible GET/POST requests through OkHttp instead of the browser's native stack
 * @param script pass custom js to execute
 * @param scriptCallback will be called with the result from custom js
 * @param timeout close webview after timeout
 * */
actual class WebViewResolver actual constructor(
    val interceptUrl: Regex,
    val additionalUrls: List<Regex>,
    val userAgent: String?,
    val useOkhttp: Boolean,
    val script: String?,
    val scriptCallback: ((String) -> Unit)?,
    val timeout: Long
) : Interceptor {

    /** In the extension sandbox the hidden browser is the app's, not this process's: the app opens it and sends what it sees back (see ExtensionWorker) */
    interface Remote {
        suspend fun resolve(resolver: WebViewResolver, request: Request, requestCallBack: (Request) -> Boolean): Pair<Request?, List<Request>>
    }

    /** Set for a resolve made on behalf of an extension in the sandbox: a request to an address it refuses (this PC, the local network) is blocked, see PrivateNetworkGuard */
    @Volatile
    var urlGuard: ((String) -> Boolean)? = null

    /** Optional per-resolver OkHttp client provider used when [useOkhttp] is true (e.g. CloudflarePass.publicClient() for sandboxed resolves). */
    @Volatile
    var okHttpClientProvider: (() -> OkHttpClient)? = null

    interface BrowserHandle {
        fun load(url: String, headers: Map<String, String>)
        fun load(url: String, headers: Map<String, String>, method: String, postData: ByteArray?) {
            load(url, headers)
        }
        fun evaluate(script: String, callback: ((String) -> Unit)?)
        fun destroy()
    }

    /** Optional callback invoked with each [urlGuard]-approved navigation URL (used to track redirect hosts for cookie collection). */
    @Volatile
    var onAllowedNavigation: ((String) -> Unit)? = null

    actual companion object {
        /** Set only in the sandbox process; null in the app, which opens the browser itself */
        @Volatile
        var remote: Remote? = null

        /** Default OkHttp client provider for [useOkhttp] proxying; reads [app.baseClient] dynamically so DoH DNS changes take effect immediately. */
        @Volatile
        var defaultOkHttpClientProvider: () -> OkHttpClient = { app.baseClient }

        private const val MAX_REQUEST_BODY_BYTES = 1_048_576L
        private const val MAX_PROXY_RESPONSE_BYTES = 16L * 1024L * 1024L

        private val skippedRequestHeaders = setOf(
            "host", "content-length", "transfer-encoding", "connection", "accept-encoding",
        )
        private val skippedResponseHeaders = setOf(
            "content-length", "transfer-encoding", "content-encoding", "connection",
        )

        @Volatile
        var browserFactory: (
            userAgent: String?,
            onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
            onPageFinished: (String) -> Unit,
        ) -> BrowserHandle = { ua, onRequest, onPageFinished ->
            val headless = HeadlessBrowser(ua, onRequest = onRequest, onPageFinished = onPageFinished)
            object : BrowserHandle {
                override fun load(url: String, headers: Map<String, String>) = headless.load(url, headers)
                override fun load(url: String, headers: Map<String, String>, method: String, postData: ByteArray?) =
                    headless.load(url, headers, method, postData)
                override fun evaluate(script: String, callback: ((String) -> Unit)?) = headless.evaluate(script, callback)
                override fun destroy() = headless.destroy()
            }
        }

        actual var webViewUserAgent: String? = null
        actual val DEFAULT_TIMEOUT = 60_000L
        private const val TAG = "WebViewResolver"

        @JvmName("getWebViewUserAgent1")
        fun getWebViewUserAgent(): String? {
            return webViewUserAgent ?: WebRuntime.defaultUserAgent.also { webViewUserAgent = it }
        }

        // Suppress media and asset requests as we don't display them anywhere
        private val blacklistedFiles = listOf(
            ".jpg", ".png", ".webp", ".mpg", ".mpeg", ".jpeg", ".webm", ".mp4", ".mp3", ".gifv", ".flv", ".asf",
            ".mov", ".mng", ".mkv", ".ogg", ".avi", ".wav", ".woff2", ".woff", ".ttf", ".css", ".vtt", ".srt", ".ts",
            ".gif",
            // Warning, this might fuck some future sites, but it's used to make Sflix work.
            "wss://"
        )
    }

    private val activeCancels = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Stops every page this resolver has open (the user's Cancel while a Cloudflare check is being passed): the call returns without a request */
    fun cancel() {
        activeCancels.toList().forEach { it() }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return runBlocking {
            val fixedRequest = resolveUsingWebView(request).first
            return@runBlocking chain.proceed(fixedRequest ?: request)
        }
    }

    actual suspend fun resolveUsingWebView(
        url: String,
        referer: String?,
        method: String,
        requestCallBack: (Request) -> Boolean,
    ): Pair<Request?, List<Request>> =
        resolveUsingWebView(url, referer, emptyMap(), method, requestCallBack)

    actual suspend fun resolveUsingWebView(
        url: String,
        referer: String?,
        headers: Map<String, String>,
        method: String,
        requestCallBack: (Request) -> Boolean,
    ): Pair<Request?, List<Request>> {
        return try {
            resolveUsingWebView(
                requestCreator(method, url, referer = referer, headers = headers), requestCallBack
            )
        } catch (e: java.lang.IllegalArgumentException) {
            logError(e)
            debugException { "ILLEGAL URL IN resolveUsingWebView!" }
            return null to emptyList()
        }
    }

    actual suspend fun resolveUsingWebView(
        request: Request,
        requestCallBack: (Request) -> Boolean
    ): Pair<Request?, List<Request>> {
        remote?.let { return it.resolve(this, request, requestCallBack) }
        val url = request.url.toString()
        val headers = request.headers
        Log.i(TAG, "Initial web-view request: $url")
        // Extra assurance it exits as it should.
        var shouldExit = false
        var fixedRequest: Request? = null
        val extraRequestList = atomicListOf<Request>()
        var browser: BrowserHandle? = null

        fun destroyWebView() {
            main {
                browser?.destroy()
                browser = null
                shouldExit = true
                Log.i(TAG, "Destroyed webview")
            }
        }

        var cancelled = false
        val cancelHook: () -> Unit = {
            cancelled = true
            Log.i(TAG, "Web-view cancelled")
            destroyWebView()
        }
        activeCancels.add(cancelHook)
        getWebViewUserAgent()
        try {
            browser = browserFactory(
                userAgent,
                { r ->
                    val webViewUrl = r.url
                    urlGuard?.let { guard -> if (!guard(webViewUrl)) { Log.w(TAG, "a request to an address of this PC or its network was refused: ${webViewUrl.take(120)}"); return@browserFactory HeadlessBrowser.Decision.BLOCK } }
                    if (r.isMainFrame || r.isNavigation) {
                        runCatching { onAllowedNavigation?.invoke(webViewUrl) }
                    }
                    Log.i(TAG, "Loading WebView URL: $webViewUrl")
                    if (script != null) {
                        // The extension's callback runs on the browser/UI thread here, far from
                        // the coroutine that would catch what it throws
                        browser?.evaluate(script) { result -> safe { scriptCallback?.invoke(result) } }
                    }
                    if (interceptUrl.containsMatchIn(webViewUrl)) {
                        fixedRequest = r.toOkHttpRequest()?.also { requestCallBack(it) }
                        Log.i(TAG, "Web-view request finished: $webViewUrl")
                        destroyWebView()
                        return@browserFactory HeadlessBrowser.Decision.BLOCK
                    }
                    if (additionalUrls.any { it.containsMatchIn(webViewUrl) }) {
                        r.toOkHttpRequest()?.also {
                            if (requestCallBack(it)) destroyWebView()
                        }?.let(extraRequestList::add)
                    }
                    val isBypassed = webViewUrl.contains("recaptcha") || webViewUrl.contains("/cdn-cgi/")
                    val blocked = try {
                        blacklistedFiles.any { Url(webViewUrl).encodedPath.decodeURLPart().contains(it) } || webViewUrl.endsWith("/favicon.ico")
                    } catch (_: Exception) {
                        false
                    }
                    if (blocked && !isBypassed) return@browserFactory HeadlessBrowser.Decision.Block
                    val reqMethod = r.method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
                    if (useOkhttp && !isBypassed && (reqMethod == "GET" || reqMethod == "POST") &&
                        (webViewUrl.startsWith("http://", ignoreCase = true) || webViewUrl.startsWith("https://", ignoreCase = true))
                    ) {
                        return@browserFactory HeadlessBrowser.Decision.RespondAsync { cancelToken ->
                            proxyWithOkHttp(r, reqMethod, cancelToken)
                        }
                    }
                    HeadlessBrowser.Decision.Continue
                },
                { finishedUrl ->
                    if (urlGuard?.invoke(finishedUrl) != false) {
                        runCatching { onAllowedNavigation?.invoke(finishedUrl) }
                    }
                },
            )
            val initialMethod = request.method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
            val initialBodyBytes = readBoundedRequestBody(request.body)
            val loadHeaders = LinkedHashMap(headers.toMap())
            val bodyContentType = request.body?.contentType()?.toString()
            if (bodyContentType != null && loadHeaders.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                loadHeaders["Content-Type"] = bodyContentType
            }
            if (initialMethod == "GET" && initialBodyBytes == null) {
                browser?.load(url, loadHeaders)
            } else {
                browser?.load(url, loadHeaders, initialMethod, initialBodyBytes)
            }
        } catch (e: Exception) {
            logError(e)
        }

        var loop = 0
        // Timeouts after this amount, 60s
        val totalTime = timeout
        val delayTime = 100L

        // A bit sloppy, but couldn't find a better way
        while (loop < totalTime / delayTime && !shouldExit) {
            if (fixedRequest != null) {
                activeCancels.remove(cancelHook)
                return fixedRequest to extraRequestList
            }
            delay(delayTime)
            loop += 1
        }

        if (!cancelled) Log.i(TAG, "Web-view timeout after ${totalTime / 1000}s")
        destroyWebView()
        activeCancels.remove(cancelHook)
        return fixedRequest to extraRequestList
    }

    private fun readBoundedRequestBody(body: okhttp3.RequestBody?): ByteArray? {
        if (body == null || body.isOneShot()) return null
        val declared = runCatching { body.contentLength() }.getOrDefault(-1L)
        if (declared > MAX_REQUEST_BODY_BYTES) return null
        return runCatching {
            val buf = Buffer()
            body.writeTo(buf)
            if (buf.size > MAX_REQUEST_BODY_BYTES) null else buf.readByteArray()
        }.getOrNull()
    }

    private fun proxyWithOkHttp(
        r: HeadlessBrowser.Request,
        method: String,
        cancelToken: HeadlessBrowser.Decision.CancelToken = HeadlessBrowser.Decision.CancelToken(),
    ): HeadlessBrowser.Decision {
        if (cancelToken.isCancelled) return HeadlessBrowser.Decision.Block
        val client = (okHttpClientProvider ?: defaultOkHttpClientProvider).invoke()
        val builder = Request.Builder().url(r.url)
        var hasUserAgent = false
        var contentTypeHeader: String? = null
        for ((k, v) in r.headers) {
            val lower = k.lowercase(Locale.ROOT)
            if (lower in skippedRequestHeaders) continue
            if (lower == "user-agent") hasUserAgent = true
            if (lower == "content-type") contentTypeHeader = v
            runCatching { builder.header(k, v) }
        }
        if (!hasUserAgent) {
            val ua = userAgent ?: getWebViewUserAgent()
            if (!ua.isNullOrBlank()) runCatching { builder.header("User-Agent", ua) }
        }
        val reqBody = if (method == "POST") {
            val bytes = r.body ?: ByteArray(0)
            bytes.toRequestBody(contentTypeHeader?.toMediaTypeOrNull())
        } else {
            null
        }
        builder.method(method, reqBody)
        val call = client.newCall(builder.build())
        cancelToken.onCancel { call.cancel() }
        if (cancelToken.isCancelled) {
            call.cancel()
            return HeadlessBrowser.Decision.Block
        }
        return try {
            call.execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                if (urlGuard?.invoke(finalUrl) == false) {
                    Log.w(TAG, "useOkhttp refused redirected URL: ${finalUrl.take(120)}")
                    return HeadlessBrowser.Decision.Block
                }
                if (r.isMainFrame || r.isNavigation) {
                    runCatching { onAllowedNavigation?.invoke(finalUrl) }
                }
                val bodyBytes = resp.body.let { b ->
                    val len = b.contentLength()
                    if (len > MAX_PROXY_RESPONSE_BYTES) {
                        return if (urlGuard != null) HeadlessBrowser.Decision.Block else HeadlessBrowser.Decision.Continue
                    }
                    val src = b.source()
                    src.request(MAX_PROXY_RESPONSE_BYTES + 1)
                    if (src.buffer.size > MAX_PROXY_RESPONSE_BYTES) {
                        return if (urlGuard != null) HeadlessBrowser.Decision.Block else HeadlessBrowser.Decision.Continue
                    }
                    src.readByteArray()
                }
                val responseHeaders = ArrayList<Pair<String, String>>(resp.headers.size)
                for (i in 0 until resp.headers.size) {
                    val name = resp.headers.name(i)
                    if (name.lowercase(Locale.ROOT) in skippedResponseHeaders) continue
                    responseHeaders.add(name to resp.headers.value(i))
                }
                HeadlessBrowser.Decision.Respond(
                    status = resp.code.takeIf { it in 100..599 } ?: 200,
                    reason = resp.message.ifBlank { "OK" },
                    headerList = responseHeaders,
                    body = bodyBytes,
                )
            }
        } catch (t: Throwable) {
            if (cancelToken.isCancelled || call.isCanceled()) {
                return HeadlessBrowser.Decision.Block
            }
            Log.w(TAG, "useOkhttp proxy failed for ${r.url.take(120)}: ${t.message ?: t.javaClass.simpleName}")
            val refused = t.message?.contains("Refused", ignoreCase = true) == true
            if (urlGuard != null || refused) HeadlessBrowser.Decision.Block else HeadlessBrowser.Decision.Continue
        }
    }

    private fun HeadlessBrowser.Request.toOkHttpRequest(): Request? = safe {
        val m = method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
        val builder = Request.Builder().url(url)
        var contentType: String? = null
        for ((k, v) in headers) {
            if (k.equals("Content-Type", ignoreCase = true)) contentType = v
            runCatching { builder.header(k, v) }
        }
        val mediaType = contentType?.toMediaTypeOrNull()
        val reqBodyBytes = body
        val reqBody = when {
            reqBodyBytes != null && HttpMethod.permitsRequestBody(m) -> reqBodyBytes.toRequestBody(mediaType)
            HttpMethod.requiresRequestBody(m) -> ByteArray(0).toRequestBody(mediaType)
            else -> null
        }
        builder.method(m, reqBody).build()
    }
}

fun WebResourceRequest.toRequest(): Request? {
    val webViewUrl = this.url.toString()

    // If invalid url then it can crash with
    // java.lang.IllegalArgumentException: Expected URL scheme 'http' or 'https' but was 'data'
    // At Request.Builder().url(addParamsToUrl(url, params))
    return safe {
        requestCreator(
            this.method,
            webViewUrl,
            this.requestHeaders,
        )
    }
}

fun Response.toWebResourceResponse(): WebResourceResponse {
    val contentTypeValue = this.header("Content-Type")
    // 1. contentType. 2. charset
    val typeRegex = Regex("""(.*);(?:.*charset=(.*)(?:|;)|)""")
    return if (contentTypeValue != null) {
        val found = typeRegex.find(contentTypeValue)
        val contentType = found?.groupValues?.getOrNull(1)?.ifBlank { null } ?: contentTypeValue
        val charset = found?.groupValues?.getOrNull(2)?.ifBlank { null }
        WebResourceResponse(contentType, charset, this.body.byteStream())
    } else {
        WebResourceResponse("application/octet-stream", null, this.body.byteStream())
    }
}
