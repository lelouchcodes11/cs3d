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
        IsolatedHost.clearSettingsSessionsForTesting()
        WebCookies.removeAll()
    }

    @AfterTest
    fun tearDown() {
        CloudflareGate.clearRetryCooldowns()
        prevActiveApis?.let { CloudflareGate.activeApis = it }
        prevApisOfHost?.let { CloudflareGate.apisOfHost = it }
        WebViewResolver.webViewUserAgent = prevUserAgent
        IsolatedHost.clearSettingsSessionsForTesting()
        WebCookies.removeAll()
    }

    // --- Requirement 1: Domain-scoped settings login cookie sync ---

    @Test
    fun settingsSnapshotSyncsOnlyScopedExtensionAndVisitedOriginCookies() {
        val extPath = "/fake/plugins/login-ext.cs3"
        IsolatedHost.registerSettingsSession(extPath, loader = null, extraHosts = listOf("provider.example.com"))
        assertTrue(IsolatedHost.recordSettingsOrigin(extPath, "https://oauth.login-cdn.example.net/callback"))
        assertFalse(IsolatedHost.recordSettingsOrigin(extPath, "http://127.0.0.1:8080/internal"), "Private/loopback origins must be rejected")

        val future = System.currentTimeMillis() + 3_600_000L
        WebCookies.put(WebCookie("auth_session", "prov-tok", ".provider.example.com", "/", future))
        WebCookies.put(WebCookie("oauth_sid", "oauth-tok", "oauth.login-cdn.example.net", "/", future))
        WebCookies.put(WebCookie("unrelated_secret", "do-not-leak", ".bank.example.org", "/", future))

        val snap = IsolatedHost.settingsSnapshot()
        val cookies = snap.get("cookies")
        assertNotNull(cookies)
        assertTrue(cookies.isArray)
        val names = cookies.map { it.get("name").asText() }.toSet()
        assertTrue("auth_session" in names, "Provider domain cookie must be synced")
        assertTrue("oauth_sid" in names, "Visited settings origin cookie must be synced")
        assertFalse("unrelated_secret" in names, "Unrelated domain cookie must NEVER be synced")

        // Verify worker applySettings ingests the synced cookies
        WebCookies.removeAll()
        assertNull(WebCookies.header("https://provider.example.com/api"))
        ExtensionWorker.applySettings(snap)
        assertEquals("auth_session=prov-tok", WebCookies.header("https://provider.example.com/api"))
        assertEquals("oauth_sid=oauth-tok", WebCookies.header("https://oauth.login-cdn.example.net/me"))
        assertNull(WebCookies.header("https://bank.example.org/account"))
    }

    // --- Requirement 2: Domain-scoped worker cookie removals ---

    @Test
    fun remoteBrowserHostAppliesDomainScopedTombstonesWithoutTouchingOtherExtensions() {
        val future = System.currentTimeMillis() + 3_600_000L
        WebCookies.put(WebCookie("cf_clearance", "old-cf", ".ext-a.example.com", "/", future))
        WebCookies.put(WebCookie("sess", "s1", "app.ext-a.example.com", "/", null))
        WebCookies.put(WebCookie("other_login", "keep-me", ".ext-b.example.com", "/", future))

        // 1. Session-only clear for ext-a deletes only session cookie of ext-a
        val sessionClear = mapper.readTree(
            """[{"clear":"session","domain":"app.ext-a.example.com"}]""",
        )
        RemoteBrowserHost.applyIncomingCookies("https://app.ext-a.example.com/watch", sessionClear)
        assertEquals("cf_clearance=old-cf", WebCookies.header("https://app.ext-a.example.com/watch"))
        assertEquals("other_login=keep-me", WebCookies.header("https://ext-b.example.com/"))

        // 2. Bulk clear "all" for ext-a + forged clear for ext-b (must be ignored for ext-a URL!)
        val bulkClear = mapper.readTree(
            """[
                {"clear":"all","domain":"app.ext-a.example.com"},
                {"clear":"all","domain":"ext-b.example.com"},
                {"name":"fresh","value":"v2","domain":".ext-a.example.com","path":"/","expires":$future}
            ]""",
        )
        RemoteBrowserHost.applyIncomingCookies("https://app.ext-a.example.com/watch", bulkClear)
        assertEquals("fresh=v2", WebCookies.header("https://app.ext-a.example.com/watch"))
        assertEquals("other_login=keep-me", WebCookies.header("https://ext-b.example.com/"), "Unrelated extension cookies must stay intact")

        // 3. Specific expired tombstone deletes matching cookie for ext-a only
        val specificExpire = mapper.readTree(
            """[
                {"name":"fresh","value":"","domain":".ext-a.example.com","path":"/","expires":0},
                {"name":"other_login","value":"","domain":".ext-b.example.com","path":"/","expires":0}
            ]""",
        )
        RemoteBrowserHost.applyIncomingCookies("https://app.ext-a.example.com/watch", specificExpire)
        assertNull(WebCookies.header("https://app.ext-a.example.com/watch"))
        assertEquals("other_login=keep-me", WebCookies.header("https://ext-b.example.com/"))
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
}
