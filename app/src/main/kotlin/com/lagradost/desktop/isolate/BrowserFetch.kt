package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.web.HeadlessBrowser
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.runtime.web.WebRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * A page that the app's own browser fetches for an extension in the sandbox, when a Cloudflare check refused the extension's request although the check was passed in the browser:
 * Cloudflare ties a clearance to the handshake of the browser that earned it, which the HTTP client of the sandbox does not have, so the same cookie is good for the first request
 * (AnimePahe's Home) and refused for the next (its search). The browser has the right handshake and the cookies.
 *
 * The first request of a site loads its address in a hidden page (the check is passed there, if it can be passed without the user) and the page stays open, idle for a few minutes at
 * most: every later request of that site is one `fetch` inside that page, a fraction of a second, instead of a page of its own (AnimePahe asks for ten addresses at once when its
 * Home opens: ten page loads queued behind each other kept a bar on the screen until the user pressed Cancel). A site that is asked several times while its page is being made waits
 * for that page.
 *
 * Only a GET of a public address, for a site whose check the user's rules allow ([CloudflareGate.allowsSolving]); the extension gets the text of the answer (a JSON document or
 * the HTML), never the cookies of the browser.
 */
internal object BrowserFetch {
    private const val TAG = "BrowserFetch"
    private const val MAX_CHARS = 8_000_000
    private const val IDLE_MS = 5 * 60_000L
    private const val DEFAULT_ACCEPT = "application/json, text/plain, */*"
    private const val MAX_HEADERS = 12
    private const val MAX_HEADER_VALUE_BYTES = 4_096
    private const val MAX_TOTAL_HEADER_BYTES = 16_384
    internal const val MAX_REQUEST_BODY_BYTES = 1_048_576

    private val allowedHeaders = mapOf(
        "accept" to "Accept",
        "accept-language" to "Accept-Language",
        "authorization" to "Authorization",
        "content-type" to "Content-Type",
        "referer" to "Referer",
        "x-requested-with" to "X-Requested-With",
        "x-api-key" to "X-API-Key",
        "x-csrf-token" to "X-CSRF-Token",
        "x-xsrf-token" to "X-XSRF-Token",
    )

    private val forbiddenHeaderNames = setOf(
        "cookie", "set-cookie", "host", "origin", "connection", "keep-alive",
        "te", "trailer", "transfer-encoding", "upgrade", "user-agent", "content-length", "via", "forwarded",
    )

    private fun hasControlChars(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7F }

    private fun isSafeHttpUrl(s: String): Boolean {
        val uri = runCatching { java.net.URI(s) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    private fun isValidContentType(s: String): Boolean =
        okhttp3.MediaType.run { s.toMediaTypeOrNull() } != null

    internal fun sanitizeHeaders(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        var totalBytes = 0
        for ((k, v) in raw) {
            if (out.size >= MAX_HEADERS) break
            val nameTrimmed = k.trim()
            val lower = nameTrimmed.lowercase()
            if (lower in forbiddenHeaderNames || lower.startsWith("proxy-") || lower.startsWith("sec-") || lower.startsWith("x-forwarded-")) continue
            val canonical = allowedHeaders[lower] ?: continue
            val valueTrimmed = v.trim()
            if (valueTrimmed.isEmpty() || hasControlChars(nameTrimmed) || hasControlChars(valueTrimmed)) continue
            if (canonical == "Referer" && !isSafeHttpUrl(valueTrimmed)) continue
            if (canonical == "Content-Type" && !isValidContentType(valueTrimmed)) continue
            val valueBytes = valueTrimmed.toByteArray(Charsets.UTF_8).size
            if (valueBytes > MAX_HEADER_VALUE_BYTES) continue
            val entryBytes = canonical.toByteArray(Charsets.UTF_8).size + valueBytes
            if (totalBytes + entryBytes > MAX_TOTAL_HEADER_BYTES) continue
            out[canonical] = valueTrimmed
            totalBytes += entryBytes
        }
        return out
    }

    internal fun sanitizeHeaders(headers: okhttp3.Headers): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (i in 0 until headers.size) {
            val name = headers.name(i)
            val value = headers.value(i)
            if (!map.containsKey(name)) map[name] = value
        }
        return sanitizeHeaders(map)
    }

    internal fun sanitizeHeaders(node: JsonNode?): Map<String, String> {
        if (node == null || !node.isObject) return emptyMap()
        val map = LinkedHashMap<String, String>()
        node.fields().forEach { (k, v) -> if (v.isTextual) map[k] = v.asText() }
        return sanitizeHeaders(map)
    }

    internal fun buildInPageFetchScript(
        url: String,
        pageOrigin: String,
        headers: Map<String, String>,
        method: String = "GET",
        body: String? = null,
    ): String {
        val safe = sanitizeHeaders(headers)
        val effectiveMethod = method.trim().uppercase(java.util.Locale.ROOT).takeIf { it == "GET" || it == "POST" } ?: "GET"
        val fetchHeaders = LinkedHashMap<String, String>()
        if (safe.keys.none { it.equals("Accept", ignoreCase = true) }) {
            fetchHeaders["Accept"] = DEFAULT_ACCEPT
        }
        var sameOriginReferrer: String? = null
        for ((k, v) in safe) {
            if (k.equals("Referer", ignoreCase = true)) {
                if (originOf(v) == pageOrigin) sameOriginReferrer = v
            } else {
                fetchHeaders[k] = v
            }
        }
        val urlLiteral = mapper.writeValueAsString(url)
        val methodLiteral = mapper.writeValueAsString(effectiveMethod)
        val headersLiteral = mapper.writeValueAsString(fetchHeaders)
        val referrerPart = sameOriginReferrer?.let { ",referrer:${mapper.writeValueAsString(it)}" } ?: ""
        val bodyPart = if (effectiveMethod == "POST" && body != null) ",body:${mapper.writeValueAsString(body)}" else ""
        return "(function(){var i='f'+Math.random().toString(36).slice(2);window.__bf=window.__bf||{};window.__bf[i]=null;" +
            "fetch($urlLiteral,{method:$methodLiteral,mode:'same-origin',redirect:'follow',credentials:'include',headers:$headersLiteral$referrerPart$bodyPart}).then(function(r){return r.text().then(function(t){window.__bf[i]={s:r.status,t:r.headers.get('content-type')||'',b:t,u:r.url||''};});})" +
            ".catch(function(){window.__bf[i]={s:0,t:'',b:'',u:''};});return i;})()"
    }

    private fun navigationHeaders(headers: Map<String, String>): Map<String, String> {
        val safe = sanitizeHeaders(headers)
        val nav = LinkedHashMap<String, String>()
        if (safe.keys.none { it.equals("Accept", ignoreCase = true) }) {
            nav["Accept"] = DEFAULT_ACCEPT
        }
        for (name in listOf("Accept", "Accept-Language")) safe[name]?.let { nav[name] = it }
        return nav
    }

    private val pageLoads = Semaphore(3)
    private val inPage = Semaphore(8)

    class Page(val code: Int, val type: String, val text: String)

    internal interface PageHandle {
        val destroyed: Boolean
        val lastHttpStatusCode: Int get() = 0
        val failedReason: String? get() = null
        fun load(url: String, headers: Map<String, String>) {}
        fun evaluate(script: String, callback: ((String) -> Unit)?)
        fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)?) {
            evaluate(script, callback)
        }
        fun destroy()
    }

    private class BrowserPageHandle(private val browser: HeadlessBrowser) : PageHandle {
        override val destroyed: Boolean get() = browser.destroyed
        override val lastHttpStatusCode: Int get() = browser.lastHttpStatusCode
        override val failedReason: String? get() = browser.failedReason
        override fun load(url: String, headers: Map<String, String>) = browser.load(url, headers)
        override fun evaluate(script: String, callback: ((String) -> Unit)?) = browser.evaluate(script, callback)
        override fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)?) =
            browser.evaluate(script, callback, onError)
        override fun destroy() = browser.destroy()
    }

    @Volatile
    internal var pageHandleFactory: ((onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision) -> PageHandle) = { onRequest ->
        BrowserPageHandle(HeadlessBrowser(userAgent = null, onRequest = onRequest))
    }

    @Volatile
    internal var usesWebView2Provider: () -> Boolean = { WebRuntime.usesWebView2 }

    private fun backendName(usesWebView2: Boolean): String = if (usesWebView2) "WebView2" else "Chromium (JCEF)"

    /** A hidden page that is open on [origin] with the clearance in it */
    internal class Session(val origin: String, val browser: PageHandle) {
        @Volatile var lastUsed = System.currentTimeMillis()
    }

    internal val sessions = ConcurrentHashMap<String, Session>()
    private val making = ConcurrentHashMap<String, Mutex>()

    /** The state of the page as the script below reports it */
    private class State(val ready: String, val challenge: Boolean, val type: String, val length: Int)

    private const val CHALLENGE = "!!(window._cf_chl_opt||document.querySelector('#challenge-running,#challenge-form,#challenge-stage,.cf-browser-verification'))||/just a moment|un instant|attention required/i.test(document.title||'')"
    private const val STATE_SCRIPT = "(function(){return JSON.stringify({r:document.readyState,c:$CHALLENGE,t:document.contentType||'',n:document.body?document.body.innerText.length:0});})()"
    private const val CONTENT_SCRIPT = "(function(){var t=document.contentType||'';if(t.indexOf('json')>=0||t.indexOf('text/plain')>=0)return document.body?document.body.innerText:'';return document.documentElement.outerHTML;})()"

    private fun originOf(url: String): String? = runCatching { java.net.URI(url).let { "${it.scheme}://${it.host}" + (if (it.port > 0) ":${it.port}" else "") } }.getOrNull()

    private val janitor by lazy {
        Thread({
            while (true) {
                try { Thread.sleep(60_000) } catch (_: InterruptedException) { return@Thread }
                val now = System.currentTimeMillis()
                for ((host, s) in sessions) if (now - s.lastUsed > IDLE_MS && sessions.remove(host, s)) close(s.browser)
            }
        }, "browser-fetch-idle").apply { isDaemon = true; start() }
    }

    private fun close(browser: PageHandle) = main { runCatching { browser.destroy() } }

    /** [url] answered by the browser: a page of the site that is open, or a new page; a 403 when no clearance came in time */
    suspend fun get(
        url: String,
        host: String,
        timeoutMs: Long = com.lagradost.desktop.net.CheckWindow.ATTENDED_MS + 30_000,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        body: String? = null,
    ): Page = getWithSolve(url, host, timeoutMs, headers, method, body).first

    private suspend fun getWithSolve(
        url: String,
        host: String,
        timeoutMs: Long = com.lagradost.desktop.net.CheckWindow.ATTENDED_MS + 30_000,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        body: String? = null,
    ): Pair<Page, CloudflareGate.Solve?> {
        janitor
        val safeHeaders = sanitizeHeaders(headers)
        val effectiveMethod = method.trim().uppercase(java.util.Locale.ROOT).takeIf { it == "GET" || it == "POST" } ?: "GET"
        sessions[host]?.let { s -> inOpenPage(s, host, url, headers = safeHeaders, method = effectiveMethod, body = body)?.let { return it to null } }
        // one page per site at a time: the others wait for it and ask it (see the description)
        val gate = making.getOrPut(host) { Mutex() }
        return gate.withLock {
            sessions[host]?.let { s -> inOpenPage(s, host, url, headers = safeHeaders, method = effectiveMethod, body = body)?.let { return@withLock it to null } }
            val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            // the bar with Cancel is for a page that has to be made, which takes seconds; a request in an open page takes none
            val solve = CloudflareGate.beginSolve(host) { job?.cancel() }
            try {
                val page = if (effectiveMethod == "POST") {
                    val bootstrapUrl = originOf(url)?.let { "$it/" } ?: url
                    val loaded = loadPage(bootstrapUrl, host, timeoutMs, safeHeaders)
                    val session = sessions[host]
                    if (session != null && loaded.code != 403 && loaded.code != 503) {
                        inOpenPage(session, host, url, headers = safeHeaders, method = "POST", body = body) ?: Page(403, "text/html", "")
                    } else {
                        Page(403, "text/html", "")
                    }
                } else {
                    loadPage(url, host, timeoutMs, safeHeaders)
                }
                page to solve
            } finally {
                CloudflareGate.endSolve(solve)
            }
        }
    }

    /** One `fetch` in the page that is open (null: the page does not serve this address, or the answer was a Cloudflare check: a new page is made) */
    internal suspend fun inOpenPage(
        s: Session,
        host: String,
        url: String,
        evalTimeoutMs: Long = 5_000,
        answerTimeoutMs: Long = 20_000,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        body: String? = null,
    ): Page? = inPage.withPermit {
        if (originOf(url) != s.origin || s.browser.destroyed) {
            if (sessions.remove(host, s)) close(s.browser)
            return@withPermit null
        }
        val id = evaluate(
            s.browser,
            buildInPageFetchScript(url, s.origin, headers, method, body),
            evalTimeoutMs,
        )
        if (id == null) {
            if (sessions.remove(host, s)) close(s.browser)
            return@withPermit null
        }
        val answer = withTimeoutOrNull(answerTimeoutMs) {
            var json: JsonNode? = null
            while (json == null && !s.browser.destroyed) {
                delay(120)
                val text = evaluate(s.browser, "JSON.stringify(window.__bf['$id']||null)", evalTimeoutMs) ?: continue
                json = runCatching { mapper.readTree(text) }.getOrNull()?.takeIf { it.isObject }
            }
            json
        }
        runCatching { s.browser.evaluate("delete window.__bf['$id']", null) }
        if (answer == null) {
            if (sessions.remove(host, s)) close(s.browser)
            return@withPermit null
        }
        val finalUrl = answer.get("u")?.asText().orEmpty()
        if (finalUrl.isNotBlank()) {
            val finalAllowed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                PrivateNetworkGuard.isAllowed(finalUrl)
            }
            if (!finalAllowed) {
                Log.w(TAG, "Refused in-page fetch redirect to private/disallowed URL: ${finalUrl.take(120)}")
                return@withPermit Page(403, "text/html", "")
            }
        }
        val code = answer.get("s")?.asInt() ?: 0
        val responseBody = answer.get("b")?.asText().orEmpty()
        val refused = code == 0 || ((code == 403 || code == 503) && (responseBody.contains("Just a moment", true) || responseBody.contains("challenge-platform", true) || responseBody.isBlank()))
        if (refused) {
            if (sessions.remove(host, s)) close(s.browser)
            return@withPermit null
        }
        s.lastUsed = System.currentTimeMillis()
        Page(code, answer.get("t")?.asText().orEmpty().ifBlank { "text/html" }, responseBody.take(MAX_CHARS))
    }

    /** [url] loaded in a new hidden page; the page is kept (as the page of the site) when it passed */
    internal suspend fun loadPage(url: String, host: String, timeoutMs: Long, headers: Map<String, String> = emptyMap()): Page = pageLoads.withPermit {
        val allowed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PrivateNetworkGuard.isAllowed(url) }
        if (!allowed) return@withPermit Page(403, "text/html", "")
        val navHeaders = navigationHeaders(headers)
        var handle: PageHandle? = null
        var kept = false
        try {
            handle = pageHandleFactory { r ->
                // the page may not be used to reach this PC or its network, whatever it redirects to
                if (PrivateNetworkGuard.isAllowed(r.url)) HeadlessBrowser.Decision.Continue else HeadlessBrowser.Decision.Block
            }
            handle.load(url, navHeaders)
            val initError = handle.failedReason
            if (initError != null) {
                val usesWv2 = usesWebView2Provider()
                Log.w(TAG, "${backendName(usesWv2)} init failed for $host: $initError")
                CloudflareGate.publishNotice(host, CloudflareGate.browserInitFailureReason(usesWv2), initError)
                return@withPermit Page(403, "text/html", "")
            }
            // a check that does not pass by itself is shown to the user (a box to tick), and this page loads again once that page is through; one nobody can see
            // ends at the unattended limit (see CheckWindow)
            val stopped = CompletableDeferred<Unit>()
            val activeHandle = handle
            val window = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                com.lagradost.desktop.net.CheckWindow.supervise(url, host, null, stop = { stopped.complete(Unit) }, onPassed = { runCatching { activeHandle.load(url, navHeaders) } })
            }
            var fatalError: String? = null
            val found = try { withTimeoutOrNull(timeoutMs) {
                var page: Page? = null
                while (page == null && !stopped.isCompleted && fatalError == null) {
                    val existingErr = handle.failedReason
                    if (existingErr != null) {
                        fatalError = existingErr
                        break
                    }
                    delay(450)
                    val postDelayErr = handle.failedReason
                    if (postDelayErr != null) {
                        fatalError = postDelayErr
                        break
                    }
                    val stateOutcome = stateResult(handle)
                    if (stateOutcome.error != null) {
                        fatalError = stateOutcome.error
                        break
                    }
                    val s = stateOutcome.value ?: continue
                    val observedStatus = activeHandle.lastHttpStatusCode
                    if (s.ready == "complete" && !s.challenge && (s.length > 0 || observedStatus in 100..599)) {
                        val contentOutcome = evaluateOutcome(handle, CONTENT_SCRIPT)
                        if (contentOutcome.error != null) {
                            fatalError = contentOutcome.error
                            break
                        }
                        val text = contentOutcome.value ?: continue
                        page = Page(observedStatus.takeIf { it in 100..599 } ?: 200, s.type.ifBlank { "text/html" }, text.take(MAX_CHARS))
                    }
                }
                page
            } } finally { window.cancel() }
            if (fatalError != null) {
                val usesWv2 = usesWebView2Provider()
                Log.w(TAG, "${backendName(usesWv2)} init/eval failed for $host: $fatalError")
                CloudflareGate.publishNotice(host, CloudflareGate.browserInitFailureReason(usesWv2), fatalError)
                return@withPermit Page(403, "text/html", "")
            }
            if (found != null) {
                val origin = originOf(url)
                if (origin != null) {
                    sessions.put(host, Session(origin, handle))?.let { close(it.browser) }
                    kept = true
                }
            }
            found ?: Page(403, "text/html", "")
        } finally {
            // a page that was not kept is closed on the thread that owns the browser
            val h = handle
            if (h != null && !kept) close(h)
        }
    }

    private class EvalOutcome<T>(val value: T? = null, val error: String? = null)

    private suspend fun evaluateOutcome(browser: PageHandle, script: String, timeoutMs: Long = 5_000): EvalOutcome<String> {
        val out = CompletableDeferred<EvalOutcome<String>>()
        runCatching {
            browser.evaluate(
                script,
                callback = { json ->
                    out.complete(EvalOutcome(value = runCatching { mapper.readTree(json).takeIf { it.isTextual }?.asText() }.getOrNull()))
                },
                onError = { reason ->
                    out.complete(EvalOutcome(error = reason))
                },
            )
        }.onFailure { t -> out.complete(EvalOutcome(error = t.message ?: t.javaClass.simpleName)) }
        return withTimeoutOrNull(timeoutMs) { out.await() } ?: EvalOutcome()
    }

    private suspend fun evaluate(browser: PageHandle, script: String, timeoutMs: Long = 5_000): String? =
        evaluateOutcome(browser, script, timeoutMs).value

    private suspend fun stateResult(browser: PageHandle): EvalOutcome<State> {
        val outcome = evaluateOutcome(browser, STATE_SCRIPT)
        if (outcome.error != null) return EvalOutcome(error = outcome.error)
        val text = outcome.value ?: return EvalOutcome()
        val n: JsonNode = runCatching { mapper.readTree(text) }.getOrNull() ?: return EvalOutcome()
        return EvalOutcome(State(n.get("r")?.asText().orEmpty(), n.get("c")?.asBoolean() == true, n.get("t")?.asText().orEmpty(), n.get("n")?.asInt() ?: 0))
    }

    /** What the sandbox may ask: the address, as the answer of the site (code 0: the rules do not let the app open a page for that site) */
    suspend fun serve(b: JsonNode): JsonNode {
        val url = b.get("url")?.asText().orEmpty()
        require(url.length <= 8_000 && (url.startsWith("https://") || url.startsWith("http://"))) { "not a web address" }
        require(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { PrivateNetworkGuard.isAllowed(url) }) { "that address is not allowed" }
        val method = b.get("method")?.asText()?.trim()?.uppercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "GET"
        require(method == "GET" || method == "POST") { "unsupported method" }
        val body = b.get("body")?.takeIf { !it.isNull && it.isTextual }?.asText()
        if (body != null) {
            require(body.toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BODY_BYTES) { "request body too large" }
        }
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: error("no host")
        val out = mapper.createObjectNode()
        if (!CloudflareGate.allowsSolving(host)) return out.put("code", 0)
        val headers = sanitizeHeaders(b.get("headers"))
        val started = System.currentTimeMillis()
        val (page, solve) = getWithSolve(url, host, headers = headers, method = method, body = body)
        if (page.code == 403) {
            if (solve != null) CloudflareGate.markFailed(solve) else CloudflareGate.markFailed(host)
        }
        Log.i(TAG, "${page.code} for $host (${page.text.length} characters, ${System.currentTimeMillis() - started} ms)")
        return out.put("code", page.code).put("type", page.type).put("text", page.text)
    }
}
