package com.lagradost.cloudstream3.network

import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.web.WebCookie
import com.lagradost.desktop.runtime.web.WebCookies
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudflareKillerTest {
    private var server: HttpServer? = null
    private var prevBackend: WebCookies.BrowserBackend? = null
    private var prevRemote: WebViewResolver.Remote? = null
    private var prevUserAgent: String? = null

    private fun ensureInit() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-cf-killer-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    @BeforeTest
    fun setUp() {
        ensureInit()
        prevBackend = WebCookies.backend
        prevRemote = WebViewResolver.remote
        prevUserAgent = WebViewResolver.webViewUserAgent
        WebCookies.backend = null
        WebCookies.removeAll()
        CloudflareGate.clearRetryCooldowns()
    }

    @AfterTest
    fun tearDown() {
        server?.stop(0)
        server = null
        WebViewResolver.remote = prevRemote
        WebViewResolver.webViewUserAgent = prevUserAgent
        WebCookies.removeAll()
        WebCookies.backend = prevBackend
        CloudflareGate.clearRetryCooldowns()
    }

    private fun startChallengeServer(challengeStatus: Int): HttpServer {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/page") { ex ->
            val cookieHeader = ex.requestHeaders.getFirst("Cookie").orEmpty()
            if (cookieHeader.contains("cf_clearance=fresh-token")) {
                val body = "unlocked".toByteArray()
                ex.responseHeaders.add("Server", "cloudflare")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = "Just a moment...".toByteArray()
                ex.responseHeaders.add("Server", "cloudflare")
                ex.sendResponseHeaders(challengeStatus, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        http.start()
        server = http
        return http
    }

    @Test
    fun constructingCloudflareKillerDoesNotRemoveUnrelatedHostCookies() {
        WebCookies.put(WebCookie("session_id", "login-alpha", "alpha.example", "/"))
        WebCookies.put(WebCookie("cf_clearance", "clear-alpha", ".alpha.example", "/"))
        WebCookies.put(WebCookie("cf_clearance", "clear-beta", ".beta.example", "/"))

        CloudflareKiller()

        val alphaHeader = WebCookies.header("https://alpha.example/")
        assertTrue(alphaHeader?.contains("session_id=login-alpha") == true)
        assertTrue(alphaHeader?.contains("cf_clearance=clear-alpha") == true)
        assertTrue(WebCookies.hasClearance("beta.example"))
    }

    @Test
    fun interceptEvictsStaleClearanceAndReSolvesOnCloudflare403() {
        verifyStaleClearanceReSolve(403)
    }

    @Test
    fun interceptEvictsStaleClearanceAndReSolvesOnCloudflare503() {
        verifyStaleClearanceReSolve(503)
    }

    private fun verifyStaleClearanceReSolve(challengeStatus: Int) {
        val http = startChallengeServer(challengeStatus)
        val port = http.address.port

        WebCookies.put(WebCookie("cf_clearance", "stale-token", "127.0.0.1", "/"))
        WebCookies.put(WebCookie("session_id", "keep-session", "127.0.0.1", "/"))
        WebCookies.put(WebCookie("cf_clearance", "other-clearance", ".other.example", "/"))

        val killer = CloudflareKiller()
        killer.savedCookies["127.0.0.1"] = mapOf("cf_clearance" to "stale-token")

        val solveCalls = AtomicInteger(0)
        var staleEvictedBeforeSolve = false
        var savedCookiesClearedBeforeSolve = false
        var otherHostPreservedBeforeSolve = false
        var sessionCookiePreservedBeforeSolve = false

        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                solveCalls.incrementAndGet()
                staleEvictedBeforeSolve = !WebCookies.hasClearance("127.0.0.1")
                savedCookiesClearedBeforeSolve = killer.savedCookies["127.0.0.1"] == null
                otherHostPreservedBeforeSolve = WebCookies.hasClearance("other.example")
                sessionCookiePreservedBeforeSolve = WebCookies.header("http://127.0.0.1:$port/page") == "session_id=keep-session"
                WebCookies.put(WebCookie("cf_clearance", "fresh-token", "127.0.0.1", "/"))
                return null to emptyList()
            }
        }

        val client = OkHttpClient.Builder().addInterceptor(killer).build()
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/page").build()).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("unlocked", response.body.string())
        }

        assertEquals(1, solveCalls.get(), "Expected a single fresh solve after stale $challengeStatus response")
        assertTrue(staleEvictedBeforeSolve, "Stale cf_clearance must be dropped from WebCookies before solving")
        assertTrue(savedCookiesClearedBeforeSolve, "Stale savedCookies[host] entry must be removed before solving")
        assertTrue(otherHostPreservedBeforeSolve, "Other hosts' cf_clearance must remain untouched")
        assertTrue(sessionCookiePreservedBeforeSolve, "Non-clearance cookies on the same host must remain untouched")
        assertEquals("fresh-token", killer.savedCookies["127.0.0.1"]?.get("cf_clearance"))
        assertTrue(WebCookies.hasClearance("other.example"))
    }

    @Test
    fun interceptEvictsStaleClearanceWithoutSolvingWhenGateDisallows() {
        val http = startChallengeServer(403)
        val port = http.address.port

        WebCookies.put(WebCookie("cf_clearance", "stale-token", "127.0.0.1", "/"))
        WebCookies.put(WebCookie("cf_clearance", "other-clearance", ".other.example", "/"))

        CloudflareGate.markFailed("127.0.0.1")
        assertFalse(CloudflareGate.allowsSolving("127.0.0.1"))

        val killer = CloudflareKiller()
        killer.savedCookies["127.0.0.1"] = mapOf("cf_clearance" to "stale-token")

        val solveCalls = AtomicInteger(0)
        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                solveCalls.incrementAndGet()
                return null to emptyList()
            }
        }

        val client = OkHttpClient.Builder().addInterceptor(killer).build()
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/page").build()).execute().use { response ->
            assertEquals(403, response.code)
        }

        assertEquals(0, solveCalls.get(), "Must not trigger solve when CloudflareGate.allowsSolving is false")
        assertNull(killer.savedCookies["127.0.0.1"])
        assertFalse(WebCookies.hasClearance("127.0.0.1"))
        assertTrue(WebCookies.hasClearance("other.example"))
    }

    @Test
    fun bypassCloudflareCancelAndReloadDoesNotLockOutHostWhenRemoteIsNull() {
        val http = startChallengeServer(403)
        val port = http.address.port

        WebViewResolver.remote = null
        val killer = CloudflareKiller()
        killer.resolveChallengeForTest = { _, _ ->
            // Simulate Home Reload clicking cancelSolves() + clearRetryCooldowns() while solve is active
            CloudflareGate.cancelSolves()
            CloudflareGate.clearRetryCooldowns()
            // Return without cf_clearance
        }

        val client = OkHttpClient.Builder().addInterceptor(killer).build()
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/page").build()).execute().use { response ->
            assertEquals(403, response.code)
        }

        assertTrue(
            CloudflareGate.allowsSolvingPolicy("127.0.0.1"),
            "Home Reload during CloudflareKiller solve must not record failedHosts lockout",
        )
    }

    @Test
    fun bypassCloudflareClearCooldownsMidSolveBlocksStaleMarkFailedWhenRemoteIsNull() {
        val http = startChallengeServer(403)
        val port = http.address.port

        WebViewResolver.remote = null
        val killer = CloudflareKiller()
        killer.resolveChallengeForTest = { _, _ ->
            CloudflareGate.clearRetryCooldowns()
        }

        val client = OkHttpClient.Builder().addInterceptor(killer).build()
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/page").build()).execute().use { response ->
            assertEquals(403, response.code)
        }

        assertTrue(
            CloudflareGate.allowsSolvingPolicy("127.0.0.1"),
            "clearRetryCooldowns mid-solve must block stale epoch markFailed in CloudflareKiller",
        )
    }

    @Test
    fun bypassCloudflareUncancelledFailureStillRecordsFailedCooldownWhenRemoteIsNull() {
        val http = startChallengeServer(403)
        val port = http.address.port

        WebViewResolver.remote = null
        val killer = CloudflareKiller()
        killer.resolveChallengeForTest = { _, _ ->
            // Genuine failure/timeout without user cancel or clearRetryCooldowns
        }

        val client = OkHttpClient.Builder().addInterceptor(killer).build()
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/page").build()).execute().use { response ->
            assertEquals(403, response.code)
        }

        assertFalse(
            CloudflareGate.allowsSolvingPolicy("127.0.0.1"),
            "Genuine uncancelled CloudflareKiller failure must still record 10-minute failedHosts lockout",
        )
    }

    @Test
    fun parseCookieMapPreservesEqualsCharactersInCookieValues() {
        val parsed = CloudflareKiller.parseCookieMap(
            "cf_clearance=eyJ0eXAiOiJKV1Qi==; session=a=b=c==; plain=ok; malformed; empty=; =noname"
        )
        assertEquals(
            mapOf(
                "cf_clearance" to "eyJ0eXAiOiJKV1Qi==",
                "session" to "a=b=c==",
                "plain" to "ok",
            ),
            parsed,
        )
    }
}
