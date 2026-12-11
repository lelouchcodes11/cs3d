package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.runtime.web.WebCookie
import com.lagradost.desktop.runtime.web.WebCookies
import com.lagradost.desktop.runtime.web.WebRuntime
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IsolatedHostClearanceTest {
    private var server: HttpServer? = null
    private var prevBackend: WebCookies.BrowserBackend? = null
    private var prevRemote: WebViewResolver.Remote? = null
    private var prevUserAgent: String? = null
    private var prevReportedUa: String? = null
    private var prevPollMs: Long = 500L

    private fun ensureInit() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-isolated-cf-test").toFile()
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
        prevReportedUa = WebRuntime.reportedUserAgent
        prevPollMs = IsolatedHost.clearancePollMs
        WebViewResolver.remote = null
        WebCookies.backend = null
        WebCookies.removeAll()
        CloudflareGate.clearRetryCooldowns()
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        IsolatedHost.clearancePollMs = 50L
    }

    @AfterTest
    fun tearDown() {
        server?.stop(0)
        server = null
        WebViewResolver.remote = prevRemote
        WebViewResolver.webViewUserAgent = prevUserAgent
        WebRuntime.reportedUserAgent = prevReportedUa
        IsolatedHost.clearancePollMs = prevPollMs
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        WebCookies.removeAll()
        WebCookies.backend = prevBackend
        CloudflareGate.clearRetryCooldowns()
    }

    @Suppress("UNCHECKED_CAST")
    private fun observeCancel(resolver: WebViewResolver, onCancel: () -> Unit) {
        val field = WebViewResolver::class.java.getDeclaredField("activeCancels")
        field.isAccessible = true
        val cancels = field.get(resolver) as MutableList<() -> Unit>
        cancels.add(onCancel)
    }

    private fun startServer(
        validClearance: String,
        recordedMethods: MutableList<String> = CopyOnWriteArrayList(),
        recordedCookies: MutableList<String> = CopyOnWriteArrayList(),
    ): HttpServer {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/target") { ex ->
            recordedMethods.add(ex.requestMethod)
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            recordedCookies.add(cookie)
            if (cookie.contains("cf_clearance=$validClearance")) {
                val body = "ok".toByteArray()
                ex.responseHeaders.add("Server", "cloudflare")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = "Just a moment...".toByteArray()
                ex.responseHeaders.add("Server", "cloudflare")
                ex.responseHeaders.add("cf-mitigated", "challenge")
                ex.sendResponseHeaders(403, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        http.start()
        server = http
        return http
    }

    private fun webviewBody(url: String, method: String = "GET"): com.fasterxml.jackson.databind.JsonNode =
        mapper.createObjectNode()
            .put("url", url)
            .put("method", method)
            .put("intercept", ".^")

    @Test
    fun validPreExistingHostClearanceReturnsImmediatelyWithoutOpeningWebViewResolver() = runBlocking {
        val methods = CopyOnWriteArrayList<String>()
        val http = startServer("valid-host-pass", recordedMethods = methods)
        val url = "http://127.0.0.1:${http.address.port}/target"

        WebCookies.put(WebCookie("cf_clearance", "valid-host-pass", "127.0.0.1", "/"))
        WebCookies.put(WebCookie("session", "abc", "127.0.0.1", "/"))
        WebCookies.put(WebCookie("cf_clearance", "other-host", "other.example", "/"))

        val resolverCalls = AtomicInteger(0)
        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                resolverCalls.incrementAndGet()
                return null to emptyList()
            }
        }

        val startMs = System.currentTimeMillis()
        val result = IsolatedHost.webview(webviewBody(url))
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(0, resolverCalls.get(), "WebViewResolver must not be opened when host holds valid cf_clearance")
        assertTrue(elapsedMs < 2_000L, "Pre-check should return in under 2s, took ${elapsedMs}ms")
        assertEquals(listOf("GET"), methods)
        val cookies = result.get("cookies").map { it.get("name").asText() to it.get("value").asText() }
        assertTrue(cookies.contains("cf_clearance" to "valid-host-pass"))
        assertTrue(cookies.contains("session" to "abc"))
        assertFalse(cookies.any { it.second == "other-host" }, "Unrelated host cookies must not be exported")
    }

    @Test
    fun staleHostClearanceIsDroppedBeforeStartingSolve() = runBlocking {
        val http = startServer("fresh-pass")
        val url = "http://127.0.0.1:${http.address.port}/target"

        WebCookies.put(WebCookie("cf_clearance", "stale-pass", "127.0.0.1", "/"))
        WebCookies.put(WebCookie("session", "keep-me", "127.0.0.1", "/"))
        WebCookies.put(WebCookie("cf_clearance", "other-host", "other.example", "/"))

        val resolverCalls = AtomicInteger(0)
        val staleDroppedBeforeSolve = AtomicBoolean(false)
        val sessionKeptBeforeSolve = AtomicBoolean(false)
        val otherHostKeptBeforeSolve = AtomicBoolean(false)

        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                resolverCalls.incrementAndGet()
                staleDroppedBeforeSolve.set(!WebCookies.hasClearance("127.0.0.1"))
                sessionKeptBeforeSolve.set(WebCookies.header(url)?.contains("session=keep-me") == true)
                otherHostKeptBeforeSolve.set(WebCookies.hasClearance("other.example"))
                WebCookies.put(WebCookie("cf_clearance", "fresh-pass", "127.0.0.1", "/"))
                return null to emptyList()
            }
        }

        val result = IsolatedHost.webview(webviewBody(url))

        assertEquals(1, resolverCalls.get())
        assertTrue(staleDroppedBeforeSolve.get(), "Stale cf_clearance must be dropped before starting solve")
        assertTrue(sessionKeptBeforeSolve.get(), "Non-CF session cookie must be preserved")
        assertTrue(otherHostKeptBeforeSolve.get(), "Unrelated host cf_clearance must be preserved")
        val cookies = result.get("cookies").map { it.get("name").asText() to it.get("value").asText() }
        assertTrue(cookies.contains("cf_clearance" to "fresh-pass"))
    }

    @Test
    fun watcherIgnoresIntermediateRejectedClearanceAndCancelsOnValidatedClearance() = runBlocking {
        val recordedCookies = CopyOnWriteArrayList<String>()
        val http = startServer("validated-pass", recordedCookies = recordedCookies)
        val url = "http://127.0.0.1:${http.address.port}/target"

        val resolverCancelled = AtomicBoolean(false)
        val cancelledOnIntermediate = AtomicBoolean(false)
        val validatedInjected = AtomicBoolean(false)

        WebViewResolver.remote = object : WebViewResolver.Remote {
            override suspend fun resolve(
                resolver: WebViewResolver,
                request: Request,
                requestCallBack: (Request) -> Boolean,
            ): Pair<Request?, List<Request>> {
                observeCancel(resolver) { resolverCancelled.set(true) }
                // Step 1: emit an intermediate/rejected cf_clearance cookie
                WebCookies.put(WebCookie("cf_clearance", "intermediate-rejected", "127.0.0.1", "/"))
                delay(300)
                if (resolverCancelled.get()) {
                    cancelledOnIntermediate.set(true)
                    return null to emptyList()
                }
                // Step 2: emit the real validated cf_clearance cookie
                validatedInjected.set(true)
                WebCookies.put(WebCookie("cf_clearance", "validated-pass", "127.0.0.1", "/"))
                val deadline = System.currentTimeMillis() + 3_000L
                while (!resolverCancelled.get() && System.currentTimeMillis() < deadline) {
                    delay(25)
                }
                return null to emptyList()
            }
        }

        val startMs = System.currentTimeMillis()
        val result = IsolatedHost.webview(webviewBody(url))
        val elapsedMs = System.currentTimeMillis() - startMs

        assertFalse(cancelledOnIntermediate.get(), "Watcher must NOT cancel resolver on unvalidated intermediate cf_clearance")
        assertTrue(validatedInjected.get(), "Solver should have reached validated cookie phase before cancel")
        assertTrue(resolverCancelled.get(), "Watcher must cancel resolver promptly after validated cf_clearance")
        assertTrue(elapsedMs < 3_000L, "Validated solve should complete promptly, took ${elapsedMs}ms")
        assertTrue(recordedCookies.any { it.contains("cf_clearance=intermediate-rejected") })
        assertTrue(recordedCookies.any { it.contains("cf_clearance=validated-pass") })
        val cookies = result.get("cookies").map { it.get("name").asText() to it.get("value").asText() }
        assertTrue(cookies.contains("cf_clearance" to "validated-pass"))
    }

    @Test
    fun nonIdempotentPostRequestIsProbedWithGetAndNoBody() = runBlocking {
        val postReq = Request.Builder()
            .url("https://example.com/submit")
            .header("Content-Type", "application/json")
            .header("X-Custom", "keep")
            .post("""{"action":"delete"}""".toRequestBody("application/json".toMediaType()))
            .build()

        val probe = IsolatedHost.buildClearanceProbeRequest(postReq, "cf_clearance=tok", "TestUA/1.0")
        assertEquals("GET", probe.method)
        assertNull(probe.body)
        assertNull(probe.header("Content-Type"))
        assertEquals("keep", probe.header("X-Custom"))
        assertEquals("cf_clearance=tok", probe.header("Cookie"))
        assertEquals("TestUA/1.0", probe.header("User-Agent"))

        val headReq = Request.Builder().url("https://example.com/check").head().build()
        val headProbe = IsolatedHost.buildClearanceProbeRequest(headReq, "cf_clearance=tok", "TestUA/1.0")
        assertEquals("HEAD", headProbe.method)
        assertNull(headProbe.body)

        // End-to-end pre-check with POST method must send GET to the server
        val methods = CopyOnWriteArrayList<String>()
        val http = startServer("valid-post-pass", recordedMethods = methods)
        val url = "http://127.0.0.1:${http.address.port}/target"
        WebCookies.put(WebCookie("cf_clearance", "valid-post-pass", "127.0.0.1", "/"))

        IsolatedHost.webview(webviewBody(url, method = "POST"))
        assertEquals(listOf("GET"), methods, "POST clearance pre-check must probe with GET")
    }
}
