package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.net.CheckWindow
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.web.WebCookie
import com.lagradost.desktop.runtime.web.WebCookies
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostAuthoritativeRpcStateSyncTest {
    private var prevActiveApis: (() -> Set<String>?)? = null
    private var prevApisOfHost: ((String) -> Set<String>)? = null
    private var prevUserAgent: String? = null

    @BeforeTest
    fun setUp() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || com.lagradost.desktop.runtime.ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("rpc-state-sync", "").also { it.delete(); it.mkdirs() }
            DesktopBootstrap.init(dir)
        }
        prevActiveApis = CloudflareGate.activeApis
        prevApisOfHost = CloudflareGate.apisOfHost
        prevUserAgent = WebViewResolver.webViewUserAgent
        CloudflareGate.clearRetryCooldowns()
        WebCookies.removeAll()
    }

    @AfterTest
    fun tearDown() {
        CloudflareGate.clearRetryCooldowns()
        prevActiveApis?.let { CloudflareGate.activeApis = it }
        prevApisOfHost?.let { CloudflareGate.apisOfHost = it }
        WebViewResolver.webViewUserAgent = prevUserAgent
        WebCookies.removeAll()
    }

    @Test
    fun workerCookieRemovalsPreserveHostAndOtherPageCookies() {
        val url = "https://app.example.com/watch"
        val jar = RemoteBrowserHost.WorkerCookies()
        val otherPage = RemoteBrowserHost.WorkerCookies()
        val future = System.currentTimeMillis() + 3_600_000L
        WebCookies.put(WebCookie("login", "host-session", "app.example.com", "/", future))
        jar.apply(url, mapper.readTree("""[
            {"name":"worker_session","value":"s1","domain":"app.example.com","path":"/"},
            {"name":"worker_persistent","value":"p1","domain":"app.example.com","path":"/","expires":$future}
        ]"""))
        otherPage.apply(url, mapper.readTree("""[
            {"name":"other_page","value":"s2","domain":"app.example.com","path":"/"}
        ]"""))

        jar.apply(url, mapper.readTree("""[{"clear":"session","domain":"app.example.com"}]"""))
        assertEquals(
            setOf("login", "worker_persistent", "other_page"),
            WebCookies.all().map { it.name }.toSet(),
        )

        WebCookies.put(WebCookie("worker_persistent", "updated-by-browser", "app.example.com", "/", future))
        jar.apply(url, mapper.readTree("""[
            {"name":"login","domain":"app.example.com","path":"/","expires":0},
            {"clear":"all","domain":"app.example.com"}
        ]"""))
        assertEquals("host-session", WebCookies.all().single { it.name == "login" }.value)
        assertEquals("updated-by-browser", WebCookies.all().single { it.name == "worker_persistent" }.value)
        assertEquals("s2", WebCookies.all().single { it.name == "other_page" }.value)
    }

    // --- Requirement 3: Redirect-host cookie & cf_clearance tracking ---

    @Test
    fun cookiesForVisitedHostsReturnsRedirectClearanceAndExcludesUnvisitedHosts() {
        val future = System.currentTimeMillis() + 3_600_000L
        val jar = listOf(
            WebCookie("init_sess", "1", "old.example.com", "/", future),
            WebCookie("cf_clearance", "redir-clear", ".mirror.example.net", "/", future),
            WebCookie("mirror_uid", "u42", "www.mirror.example.net", "/", future),
            WebCookie("unrelated", "secret", ".unrelated.example.org", "/", future),
        )
        val collected = IsolatedHost.cookiesForVisitedHosts(
            setOf("old.example.com", "www.mirror.example.net"),
            jar,
        )
        val names = collected.map { it.name }.toSet()
        assertEquals(setOf("init_sess", "cf_clearance", "mirror_uid"), names)
    }

    @Test
    fun workerCookiesApplyPreservesSameSiteForLoadAndLoadData() {
        val url = "https://embed.example.com/frame"
        val jar = RemoteBrowserHost.WorkerCookies()
        val future = System.currentTimeMillis() + 3_600_000L

        jar.apply(
            url,
            mapper.readTree(
                """[
                    {"name":"third_party","value":"tp1","domain":".example.com","path":"/","expires":$future,"secure":true,"httpOnly":true,"sameSite":"NONE"},
                    {"name":"strict_tok","value":"st1","domain":"embed.example.com","path":"/","expires":$future,"secure":false,"httpOnly":false,"sameSite":"strict"},
                    {"name":"bad_ss","value":"b1","domain":"embed.example.com","path":"/","expires":$future,"sameSite":"bogus"}
                ]""",
            ),
        )

        val stored = WebCookies.all().associateBy { it.name }
        assertEquals("NONE", stored["third_party"]?.sameSite)
        assertEquals("STRICT", stored["strict_tok"]?.sameSite)
        assertNull(stored["bad_ss"]?.sameSite)
    }

    @Test
    fun extensionWorkerReconcilesVisitedRedirectHostsAndEvictsHostDeletedCookies() = runBlocking {
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        val future = System.currentTimeMillis() + 3_600_000L
        // Worker starts with stale cookies on initial + redirect host, plus an unrelated host cookie
        WebCookies.put(WebCookie("cf_clearance", "stale-cf", ".initial.example.com", "/", future))
        WebCookies.put(WebCookie("old_mirror_sid", "expired-on-host", "mirror.example.net", "/", future))
        WebCookies.put(WebCookie("unrelated_sess", "keep-me", "other.example.org", "/", future))

        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { req ->
            when (req.op) {
                "webview" -> {
                    // Host visited initial.example.com -> redirected to mirror.example.net;
                    // host dropped cf_clearance and old_mirror_sid, and set a non-cf_clearance session cookie with SameSite=NONE on mirror.example.net
                    val hostJar = listOf(
                        WebCookie("mirror_session", "live-mirror-42", ".mirror.example.net", "/", future, secure = true, httpOnly = true, sameSite = "NONE"),
                        WebCookie("unrelated_host_cookie", "do-not-leak", "secret.example.org", "/", future),
                    )
                    val hostsFinal = setOf("initial.example.com", "mirror.example.net")
                    val cookies = IsolatedHost.cookiesForVisitedHosts(hostsFinal, hostJar).distinctBy { it.key }
                    mapper.createObjectNode().also { n ->
                        n.putNull("final")
                        n.set<com.fasterxml.jackson.databind.JsonNode>("cookies", mapper.valueToTree(cookies))
                        n.set<com.fasterxml.jackson.databind.JsonNode>("hosts", mapper.valueToTree(hostsFinal.toList()))
                        n.put("userAgent", "Mozilla/5.0 ReconcileTestUA")
                    }
                }
                else -> error("unexpected op ${req.op}")
            }
        }
        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut) { null }
        hostPeer.start()
        workerPeer.start()
        try {
            val remote = ExtensionWorker.RemoteBrowser { workerPeer }
            val resolver = WebViewResolver(Regex("never-matches"))
            val req = Request.Builder().url("https://initial.example.com/login").build()

            remote.resolve(resolver, req) { false }

            val workerCookies = WebCookies.all().associateBy { it.name }
            assertEquals("live-mirror-42", workerCookies["mirror_session"]?.value, "Non-cf_clearance redirect cookie must reach worker jar")
            assertEquals("NONE", workerCookies["mirror_session"]?.sameSite, "SameSite must be preserved across RPC")
            assertFalse("cf_clearance" in workerCookies, "Host-deleted cf_clearance on initial host must be evicted")
            assertFalse("old_mirror_sid" in workerCookies, "Host-deleted cookie on redirect host must be evicted")
            assertFalse("unrelated_host_cookie" in workerCookies, "Unvisited host cookies must not leak to worker")
            assertEquals("keep-me", workerCookies["unrelated_sess"]?.value, "Unrelated worker cookies must remain intact")
        } finally {
            hostPeer.close("done")
            workerPeer.close("done")
        }
    }

    // --- Requirement 4: Cooperative webviewStop preserves cookies and userAgent on early callback exit ---

    @Test
    fun cooperativeWebviewStopStillIngestsCookiesAndUserAgentOnEarlyCallbackExit() = runBlocking {
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        val stopReceived = CountDownLatch(1)
        val stopSignal = AtomicBoolean(false)

        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { req ->
            when (req.op) {
                "webview" -> {
                    val resolveId = req.body.get("resolveId")?.asText().orEmpty()
                    assertTrue(resolveId.isNotBlank(), "worker must send resolveId")
                    req.emit(
                        "request",
                        mapper.createObjectNode()
                            .put("url", "https://video.example.com/stream.m3u8")
                            .put("method", "GET")
                            .set("headers", mapper.createObjectNode()),
                    )
                    // Wait for cooperative webviewStop from worker
                    assertTrue(stopReceived.await(5, TimeUnit.SECONDS), "host must receive cooperative webviewStop")
                    val future = System.currentTimeMillis() + 3_600_000L
                    val cookies = listOf(WebCookie("stream_auth", "ok-999", ".video.example.com", "/", future))
                    mapper.createObjectNode().also { n ->
                        n.putNull("final")
                        n.set<com.fasterxml.jackson.databind.JsonNode>("cookies", mapper.valueToTree(cookies))
                        n.put("userAgent", "Mozilla/5.0 CooperativeTestUA")
                    }
                }
                "webviewStop" -> {
                    stopSignal.set(true)
                    stopReceived.countDown()
                    null
                }
                else -> error("unexpected op ${req.op}")
            }
        }
        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut) { null }
        hostPeer.start()
        workerPeer.start()
        try {
            WebViewResolver.webViewUserAgent = "OldUA"
            val remote = ExtensionWorker.RemoteBrowser { workerPeer }
            val resolver = WebViewResolver(Regex("never-matches"), listOf(Regex(".*\\.m3u8.*")))
            val req = Request.Builder().url("https://video.example.com/embed").build()

            val (_, extra) = remote.resolve(resolver, req) { r ->
                r.url.toString().endsWith(".m3u8") // early exit!
            }

            assertTrue(stopSignal.get(), "webviewStop must be sent on early callback exit")
            assertEquals(1, extra.size)
            assertEquals("stream_auth=ok-999", WebCookies.header("https://video.example.com/stream.m3u8"))
            assertEquals("Mozilla/5.0 CooperativeTestUA", WebViewResolver.webViewUserAgent)
        } finally {
            hostPeer.close("done")
            workerPeer.close("done")
        }
    }

    // --- Requirement 5: awaitCloudflareEligibility waits until background extension becomes active ---

    @Test
    fun awaitCloudflareEligibilityWaitsForInUseHostAndProceeds() = runBlocking {
        val host = "wait-ext.example.com"
        CloudflareGate.apisOfHost = { if (it == host) setOf("WaitExt") else emptySet() }
        CloudflareGate.activeApis = { setOf("OtherExt") }

        val deferred = async {
            IsolatedHost.awaitCloudflareEligibility(host, maxWaitMs = 3_000L, pollMs = 50L)
        }
        delay(150L)
        assertFalse(deferred.isCompleted, "Should still be waiting while extension is not active")

        // User switches to WaitExt
        CloudflareGate.activeApis = { setOf("WaitExt") }
        assertTrue(deferred.await(), "Should proceed once extension becomes active")

        // When policy blocks solving (failed host), returns false immediately
        CloudflareGate.markFailed(host)
        assertFalse(IsolatedHost.awaitCloudflareEligibility(host, maxWaitMs = 3_000L, pollMs = 50L))
    }

    // --- Requirement 6: clearRetryCooldowns propagates to ExtensionWorker via RPC ---

    @Test
    fun clearRetryCooldownsPropagatesOverRpcToWorker() = runBlocking {
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { null }
        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut) { req ->
            ExtensionWorker.handle(req)
        }
        hostPeer.start()
        workerPeer.start()
        try {
            val host = "retry-me.example.com"
            CloudflareGate.markFailed(host)
            assertFalse(CloudflareGate.allowsSolvingPolicy(host))

            // Simulate host calling worker clearCooldowns RPC (as syncCooldowns does on Reload)
            hostPeer.call("clearCooldowns", mapper.createObjectNode(), 5_000)
            assertTrue(CloudflareGate.allowsSolvingPolicy(host), "Worker CloudflareGate cooldowns must be cleared")
        } finally {
            hostPeer.close("done")
            workerPeer.close("done")
        }
    }

    // --- Requirements 7 & 8: BrowserFetchInterceptor timeout & safe custom header forwarding ---

    @Test
    fun browserFetchInterceptorTimeoutExceedsAttendedWindow() {
        assertEquals(CheckWindow.ATTENDED_MS + 45_000L, BrowserFetchInterceptor.FETCH_TIMEOUT_MS)
        assertTrue(BrowserFetchInterceptor.FETCH_TIMEOUT_MS > CheckWindow.ATTENDED_MS + 30_000L)
    }

    @Test
    fun browserFetchSanitizesAllowlistedHeadersAndPreservesAcceptFallback() = runBlocking {
        val raw = Headers.Builder()
            .add("Referer", "https://api.example.com/page")
            .add("Authorization", "Bearer tok-123")
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Cookie", "session=stolen")
            .add("Host", "evil.example.com")
            .add("Origin", "https://evil.example.com")
            .add("Proxy-Authorization", "Basic secret")
            .add("Sec-Fetch-Site", "same-origin")
            .add("User-Agent", "SpoofedUA")
            .build()

        val sanitized = BrowserFetch.sanitizeHeaders(raw)
        assertEquals(
            mapOf(
                "Referer" to "https://api.example.com/page",
                "Authorization" to "Bearer tok-123",
                "X-Requested-With" to "XMLHttpRequest",
            ),
            sanitized,
        )

        // Reject unsafe Referer scheme and control chars
        val unsafe = BrowserFetch.sanitizeHeaders(
            mapOf(
                "Referer" to "javascript:alert(1)",
                "Authorization" to "Bearer bad\r\nX-Injected: 1",
                "X-API-Key" to "ok-key",
            ),
        )
        assertEquals(mapOf("X-API-Key" to "ok-key"), unsafe)

        // Verify inOpenPage script preserves default Accept fallback, includes allowlisted headers, and passes same-origin referrer
        val capturedScript = AtomicReference<String>()
        val handle = object : BrowserFetch.PageHandle {
            override var destroyed: Boolean = false
            override fun evaluate(script: String, callback: ((String) -> Unit)?) {
                if (script.contains("window.__bf[i]=null")) {
                    capturedScript.set(script)
                    callback?.invoke("\"f1\"")
                } else if (script.contains("JSON.stringify")) {
                    callback?.invoke("\"${mapper.writeValueAsString(mapOf("s" to 200, "t" to "application/json", "b" to "{\"ok\":true}")).replace("\\", "\\\\").replace("\"", "\\\"")}\"")
                }
            }
            override fun destroy() { destroyed = true }
        }
        val session = BrowserFetch.Session("https://api.example.com", handle)
        val page = BrowserFetch.inOpenPage(
            session,
            "api.example.com",
            "https://api.example.com/v1/data",
            headers = sanitized,
        )
        assertNotNull(page)
        assertEquals(200, page.code)
        val script = capturedScript.get()
        assertNotNull(script)
        assertTrue(script.contains("\"Accept\":\"application/json, text/plain, */*\""), "Default Accept fallback must be preserved")
        assertTrue(script.contains("\"Authorization\":\"Bearer tok-123\""))
        assertTrue(script.contains("\"X-Requested-With\":\"XMLHttpRequest\""))
        assertTrue(script.contains("referrer:\"https://api.example.com/page\""), "Same-origin Referer must be forwarded via referrer option")
        assertFalse(script.contains("Cookie", ignoreCase = true))
        assertFalse(script.contains("Proxy-Authorization", ignoreCase = true))
        assertFalse(script.contains("Sec-Fetch-Site", ignoreCase = true))
    }

    @Test
    fun isolatedHostWebviewCancelAndReloadDoesNotLockOutHost() = runBlocking {
        val host = "isolated-reload-race.example.com"
        val prevAllowed = com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts
        val prevRemote = WebViewResolver.remote
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts = prevAllowed + host
        CloudflareGate.apisOfHost = { emptySet() }
        CloudflareGate.activeApis = { null }

        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                // Simulate Home Reload arriving while the Cloudflare solve is active
                CloudflareGate.cancelSolves()
                CloudflareGate.clearRetryCooldowns()
                // Solve unwinds asynchronously without cf_clearance
                return null to emptyList()
            }
        }

        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { req ->
            when (req.op) {
                "webview" -> IsolatedHost.webview(req)
                else -> error("unexpected op ${req.op}")
            }
        }
        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut) { null }
        hostPeer.start()
        workerPeer.start()
        try {
            val body = mapper.createObjectNode()
                .put("url", "https://$host/home")
                .put("intercept", ".^")
                .put("method", "GET")
            hostPeer.let {
                workerPeer.call("webview", body, 10_000)
            }
            assertTrue(
                CloudflareGate.allowsSolvingPolicy(host),
                "Home Reload during active IsolatedHost.webview solve must not lock out host",
            )
        } finally {
            hostPeer.close("done")
            workerPeer.close("done")
            WebViewResolver.remote = prevRemote
            com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts = prevAllowed
        }
    }

    @Test
    fun isolatedHostWebviewClearCooldownsAndUncancelledFailureBehavior() = runBlocking {
        val staleHost = "isolated-epoch-race.example.com"
        val failHost = "isolated-genuine-fail.example.com"
        val prevAllowed = com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts
        val prevRemote = WebViewResolver.remote
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts = prevAllowed + staleHost + failHost
        CloudflareGate.apisOfHost = { emptySet() }
        CloudflareGate.activeApis = { null }

        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                if (request.url.host == staleHost) {
                    // clearRetryCooldowns() runs while solve is winding down without cancelSolves()
                    CloudflareGate.clearRetryCooldowns()
                }
                return null to emptyList()
            }
        }

        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { req ->
            when (req.op) {
                "webview" -> IsolatedHost.webview(req)
                else -> error("unexpected op ${req.op}")
            }
        }
        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut) { null }
        hostPeer.start()
        workerPeer.start()
        try {
            val staleBody = mapper.createObjectNode()
                .put("url", "https://$staleHost/home")
                .put("intercept", ".^")
                .put("method", "GET")
            workerPeer.call("webview", staleBody, 10_000)
            assertTrue(
                CloudflareGate.allowsSolvingPolicy(staleHost),
                "clearRetryCooldowns mid-solve must block stale markFailed in IsolatedHost.webview",
            )

            val failBody = mapper.createObjectNode()
                .put("url", "https://$failHost/home")
                .put("intercept", ".^")
                .put("method", "GET")
            workerPeer.call("webview", failBody, 10_000)
            assertFalse(
                CloudflareGate.allowsSolvingPolicy(failHost),
                "Genuine uncancelled failure in IsolatedHost.webview must still record failedHosts lockout",
            )
        } finally {
            hostPeer.close("done")
            workerPeer.close("done")
            WebViewResolver.remote = prevRemote
            com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts = prevAllowed
        }
    }

    @Test
    fun isolatedHostWebviewReturnsChangedRedirectCookiesAndExcludesUnchangedPreExistingCookies() = runBlocking {
        val initialHost = "login-start.example.com"
        val redirectHost = "login-mirror.example.net"
        val unrelatedHost = "unrelated-bank.example.org"
        val prevAllowed = com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts
        val prevRemote = WebViewResolver.remote
        val future = System.currentTimeMillis() + 3_600_000L

        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts = prevAllowed + initialHost + redirectHost

        // Pre-existing host cookies before webview opens
        WebCookies.put(WebCookie("init_sid", "init-1", initialHost, "/", future))
        WebCookies.put(WebCookie("preexisting_unchanged", "secret-old", redirectHost, "/", future))
        WebCookies.put(WebCookie("preexisting_updated", "v1", redirectHost, "/", future))
        WebCookies.put(WebCookie("preexisting_attr", "same-val", redirectHost, "/", future, sameSite = "LAX"))
        WebCookies.put(WebCookie("unrelated_secret", "do-not-leak", unrelatedHost, "/", future))

        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                resolver.onAllowedNavigation?.invoke("https://$redirectHost/auth")
                // Session creates a new non-Cloudflare cookie, rotates one value, updates one attribute, and touches an unvisited host
                WebCookies.put(WebCookie("mirror_session", "fresh-token", redirectHost, "/", future, secure = true, httpOnly = true, sameSite = "NONE"))
                WebCookies.put(WebCookie("preexisting_updated", "v2", redirectHost, "/", future))
                WebCookies.put(WebCookie("preexisting_attr", "same-val", redirectHost, "/", future, sameSite = "STRICT"))
                WebCookies.put(WebCookie("unvisited_new", "not-visited", unrelatedHost, "/", future))
                return Request.Builder().url("https://$redirectHost/done").build() to emptyList()
            }
        }

        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { req ->
            when (req.op) {
                "webview" -> IsolatedHost.webview(req)
                else -> error("unexpected op ${req.op}")
            }
        }
        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut) { null }
        hostPeer.start()
        workerPeer.start()
        try {
            val body = mapper.createObjectNode()
                .put("url", "https://$initialHost/login")
                .put("intercept", ".*/done")
                .put("method", "GET")
            val reply = workerPeer.call("webview", body, 10_000)

            val hosts = reply.get("hosts").map { it.asText() }
            assertEquals(listOf(initialHost), hosts, "hosts must remain scoped to listOf(host)")

            val returned = reply.get("cookies").map { mapper.treeToValue(it, WebCookie::class.java) }.associateBy { it.name }
            assertEquals("init-1", returned["init_sid"]?.value)
            assertEquals("fresh-token", returned["mirror_session"]?.value)
            assertEquals("NONE", returned["mirror_session"]?.sameSite)
            assertEquals("v2", returned["preexisting_updated"]?.value)
            assertEquals("STRICT", returned["preexisting_attr"]?.sameSite)
            assertFalse("preexisting_unchanged" in returned, "Unchanged pre-existing cookie on redirect host must not leak")
            assertFalse("unrelated_secret" in returned, "Unvisited host cookie must not leak")
            assertFalse("unvisited_new" in returned, "New cookie on unvisited host must not leak")

            // Verify worker-side reconcileHosts inserts redirect cookies without evicting unrelated worker cookies on redirectHost
            WebCookies.removeAll()
            WebCookies.put(WebCookie("stale_init", "evict-me", initialHost, "/", future))
            WebCookies.put(WebCookie("worker_mirror_keep", "keep-me", redirectHost, "/", future))
            WebCookies.reconcileHosts(hosts, returned.values.toList())
            val afterReconcile = WebCookies.all().associateBy { it.name }
            assertFalse("stale_init" in afterReconcile, "Stale cookie on initial host should be reconciled away")
            assertEquals("keep-me", afterReconcile["worker_mirror_keep"]?.value, "Existing worker cookie on redirect host must not be evicted")
            assertEquals("fresh-token", afterReconcile["mirror_session"]?.value)
            assertEquals("v2", afterReconcile["preexisting_updated"]?.value)
        } finally {
            hostPeer.close("done")
            workerPeer.close("done")
            WebViewResolver.remote = prevRemote
            com.lagradost.desktop.runtime.web.PrivateNetworkGuard.testAllowedHosts = prevAllowed
        }
    }
}
