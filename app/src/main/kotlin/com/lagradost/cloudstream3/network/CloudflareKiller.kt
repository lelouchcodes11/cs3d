package com.lagradost.cloudstream3.network

import android.util.Log
import android.webkit.CookieManager
import androidx.annotation.AnyThread
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.cookies
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.net.URI


@AnyThread
class CloudflareKiller : Interceptor {
    companion object {
        const val TAG = "CloudflareKiller"
        private val ERROR_CODES = listOf(403, 503)
        private val CLOUDFLARE_SERVERS = listOf("cloudflare-nginx", "cloudflare")
        fun parseCookieMap(cookie: String): Map<String, String> {
            return cookie.split(";").associate { entry ->
                val eq = entry.indexOf('=')
                val name = if (eq >= 0) entry.substring(0, eq).trim() else ""
                val value = if (eq >= 0) entry.substring(eq + 1).trim() else ""
                name to value
            }.filter { it.key.isNotBlank() && it.value.isNotBlank() }
        }
    }

    val savedCookies: MutableMap<String, Map<String, String>> = java.util.concurrent.ConcurrentHashMap()

    /**
     * Gets the headers with cookies, webview user agent included!
     * */
    fun getCookieHeaders(url: String): Headers {
        val userAgentHeaders = WebViewResolver.webViewUserAgent?.let {
            mapOf("user-agent" to it)
        } ?: emptyMap()

        return getHeaders(userAgentHeaders, savedCookies[URI(url).host] ?: emptyMap())
    }

    override fun intercept(chain: Interceptor.Chain): Response = runBlocking {
        val request = chain.request()

        when (val cookies = savedCookies[request.url.host]) {
            null -> {
                val response = chain.proceed(request)
                if(!(response.header("Server") in CLOUDFLARE_SERVERS && response.code in ERROR_CODES)) {
                    return@runBlocking response
                } else if (!com.lagradost.desktop.runtime.web.CloudflareGate.allowsSolving(request.url.host)) {
                    // Settings > General > Pass Cloudflare checks is off, or the user just cancelled this site's: no page is opened, the extension gets the answer as it is
                    return@runBlocking response
                } else {
                    response.close()
                    bypassCloudflare(request)?.let {
                        Log.d(TAG, "Succeeded bypassing cloudflare: ${request.url}")
                        return@runBlocking it
                    }
                }
            }
            else -> {
                val response = proceed(request, cookies)
                if (!(response.header("Server") in CLOUDFLARE_SERVERS && response.code in ERROR_CODES)) {
                    return@runBlocking response
                }
                savedCookies.remove(request.url.host, cookies)
                cookies["cf_clearance"]?.let { staleClearance ->
                    safe {
                        com.lagradost.desktop.runtime.web.WebCookies.dropCloudflareCookies(
                            request.url.host,
                            onlyClearance = true,
                            onlyValue = staleClearance,
                        )
                    }
                }
                if (!com.lagradost.desktop.runtime.web.CloudflareGate.allowsSolving(request.url.host)) {
                    return@runBlocking response
                }
                response.close()
                bypassCloudflare(request)?.let {
                    Log.d(TAG, "Succeeded bypassing cloudflare: ${request.url}")
                    return@runBlocking it
                }
            }
        }

        debugWarning({ true }) { "Failed cloudflare at: ${request.url}" }
        return@runBlocking chain.proceed(request)
    }

    private fun getWebViewCookie(url: String): String? {
        return safe {
            CookieManager.getInstance()?.getCookie(url)
        }
    }

    /**
     * Returns true if the cf cookies were successfully fetched from the CookieManager
     * Also saves the cookies.
     * */
    private fun trySolveWithSavedCookies(request: Request): Boolean {
        // Not sure if this takes expiration into account
        return getWebViewCookie(request.url.toString())?.let { cookie ->
            cookie.contains("cf_clearance").also { solved ->
                if (solved) savedCookies[request.url.host] = parseCookieMap(cookie)
            }
        } ?: false
    }

    private suspend fun proceed(request: Request, cookies: Map<String, String>): Response {
        val userAgentMap = WebViewResolver.getWebViewUserAgent()?.let {
            mapOf("user-agent" to it)
        } ?: emptyMap()

        val headers =
            getHeaders(request.headers.toMap() + userAgentMap, cookies + request.cookies)
        // Not await(): that queues the call on the dispatcher this request already has a place
        // on, and with requests to the host waiting here none of the queued calls can ever start.
        return app.baseClient.newCall(
            request.newBuilder()
                .headers(headers)
                .build()
        ).execute()
    }

    internal var resolveChallengeForTest: (suspend (WebViewResolver, String) -> Unit)? = null

    private suspend fun bypassCloudflare(request: Request): Response? {
        val url = request.url.toString()

        var solve: com.lagradost.desktop.runtime.web.CloudflareGate.Solve? = null
        // If no cookies then try to get them
        // Remove this if statement if cookies expire
        if (!trySolveWithSavedCookies(request)) {
            Log.d(TAG, "Loading webview to solve cloudflare for ${request.url}")
            val resolver = WebViewResolver(
                // Never exit based on url
                Regex(".^"),
                // Cloudflare needs default user agent
                userAgent = null,
                // Cannot use okhttp (i think intercepting cookies fails which causes the issues)
                useOkhttp = false,
                // Match every url for the requestCallBack
                additionalUrls = listOf(Regex(".")),
                // desktop: a check nobody sees ends at CloudflareGate.UNATTENDED_MS, one shown to the user in a window may take minutes (CheckWindow ends it)
                timeout = com.lagradost.desktop.net.CheckWindow.ATTENDED_MS + 60_000,
            )
            // the bar with a Cancel button shows while the page works (see CloudflareGate)
            val activeSolve = com.lagradost.desktop.runtime.web.CloudflareGate.beginSolve(request.url.host) { resolver.cancel() }
            solve = activeSolve
            // desktop: the page's own requests are seen on the browser's thread, where the browser's cookies can not be waited for, so the check
            // there never saw the pass: a passed check was waited on for the whole time limit and the site then counted as failed (measured: a
            // check passed after 6 s, given up at 25 s). The cookies are looked at from here instead, and a pass is tried on the request itself
            // before it is believed (a check page hands out a cookie before it is through: such a one is not taken, the page works on).
            var passed: Response? = null
            val watcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                var tried: String? = null
                while (true) {
                    kotlinx.coroutines.delay(400)
                    if (!trySolveWithSavedCookies(request)) continue
                    val cookies = savedCookies[request.url.host] ?: continue
                    val clearance = cookies["cf_clearance"]
                    if (clearance == tried) { savedCookies.remove(request.url.host); continue }
                    tried = clearance
                    val answer = runCatching { proceed(request, cookies) }.getOrNull()
                    if (answer != null && !(answer.header("Server") in CLOUDFLARE_SERVERS && answer.code in ERROR_CODES)) {
                        passed = answer
                        resolver.cancel()
                        return@launch
                    }
                    answer?.close()
                    savedCookies.remove(request.url.host)
                }
            }
            // desktop: a check that does not pass by itself is shown to the user (a box to tick), and ended when nobody can see it. In the sandbox the
            // page is the app's, and so is this (IsolatedHost.webview)
            val window = if (WebViewResolver.remote != null) null else kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                com.lagradost.desktop.net.CheckWindow.supervise(url, request.url.host, null, stop = { resolver.cancel() })
            }
            try {
                val testResolver = resolveChallengeForTest
                if (testResolver != null) {
                    testResolver(resolver, url)
                } else {
                    resolver.resolveUsingWebView(
                        url
                    ) {
                        false
                    }
                }
            } finally {
                watcher.cancel()
                window?.cancel()
                com.lagradost.desktop.runtime.web.CloudflareGate.endSolve(activeSolve)
            }
            watcher.join()
            passed?.let { return it }
            // the last look, with the page gone
            if (savedCookies[request.url.host] == null) trySolveWithSavedCookies(request)
        }

        val cookies = savedCookies[request.url.host] ?: run {
            if (WebViewResolver.remote == null) {
                solve?.let { com.lagradost.desktop.runtime.web.CloudflareGate.markFailed(it) }
                    ?: com.lagradost.desktop.runtime.web.CloudflareGate.markFailed(request.url.host)
            }
            return null
        }
        return proceed(request, cookies)
    }
}