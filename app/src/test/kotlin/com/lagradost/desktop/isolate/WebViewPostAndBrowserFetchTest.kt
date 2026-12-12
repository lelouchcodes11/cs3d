package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.net.CloudflarePass
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.web.HeadlessBrowser
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewPostAndBrowserFetchTest {
    private var server: HttpServer? = null
    private var prevRemote: WebViewResolver.Remote? = null
    private lateinit var prevBrowserFactory: (
        userAgent: String?,
        onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
        onPageFinished: (String) -> Unit,
    ) -> WebViewResolver.BrowserHandle
    private lateinit var prevPageHandleFactory: (onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision) -> BrowserFetch.PageHandle

    @BeforeTest
    fun setUp() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || com.lagradost.desktop.runtime.ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("wv-bf-test", "").also { it.delete(); it.mkdirs() }
            DesktopBootstrap.init(dir)
        }
        prevRemote = WebViewResolver.remote
        prevBrowserFactory = WebViewResolver.browserFactory
        prevPageHandleFactory = BrowserFetch.pageHandleFactory
        CloudflareGate.clearRetryCooldowns()
    }

    @AfterTest
    fun tearDown() {
        WebViewResolver.remote = prevRemote
        WebViewResolver.browserFactory = prevBrowserFactory
        BrowserFetch.pageHandleFactory = prevPageHandleFactory
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        PrivateNetworkGuard.testResolver = null
        CloudflareGate.clearRetryCooldowns()
        server?.stop(0)
        server = null
    }

    // --- Requirement 1: ExtensionWorker.RemoteBrowser.toRequest handles POST, PUT, PATCH ---

    @Test
    fun remoteBrowserToRequestReconstructsPostPutPatchWithoutThrowing() {
        val dummyPeer = { error("not called") }
        val remote = ExtensionWorker.RemoteBrowser(dummyPeer)

        for (method in listOf("POST", "PUT", "PATCH")) {
            val noBodyNode = mapper.createObjectNode()
                .put("url", "https://api.example.test/$method")
                .put("method", method)
            noBodyNode.set<com.fasterxml.jackson.databind.JsonNode>("headers", mapper.createObjectNode().put("Content-Type", "application/json"))

            val reqNoBody = remote.toRequest(noBodyNode)
            assertEquals(method, reqNoBody.method)
            assertNotNull(reqNoBody.body, "$method without body bytes must still have non-null RequestBody")
            assertEquals(0L, reqNoBody.body!!.contentLength())

            val payload = """{"op":"$method"}"""
            val withBodyNode = mapper.createObjectNode()
                .put("url", "https://api.example.test/$method/with-body")
                .put("method", method)
                .put("body", Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8)))
                .put("contentType", "application/json; charset=utf-8")
            val reqWithBody = remote.toRequest(withBodyNode)
            assertEquals(method, reqWithBody.method)
            val buf = Buffer()
            reqWithBody.body!!.writeTo(buf)
            assertEquals(payload, buf.readUtf8())
        }
    }

    @Test
    fun remoteBrowserResolveDeliversPostPutPatchToCallbackAndFinalAndForwardsInitialBodyAndUseOkhttp() = runBlocking {
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        val receivedWebviewReq = AtomicReference<com.fasterxml.jackson.databind.JsonNode?>()
        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { req ->
            when (req.op) {
                "webview" -> {
                    receivedWebviewReq.set(req.body)
                    for (m in listOf("POST", "PUT", "PATCH")) {
                        val ev = mapper.createObjectNode()
                            .put("url", "https://api.example.test/event/$m")
                            .put("method", m)
                        ev.set<com.fasterxml.jackson.databind.JsonNode>("headers", mapper.createObjectNode().put("X-M", m))
                        req.emit("request", ev)
                    }
                    val finalNode = mapper.createObjectNode()
                        .put("url", "https://api.example.test/final/stream")
                        .put("method", "POST")
                        .put("body", Base64.getEncoder().encodeToString("k=v".toByteArray(Charsets.UTF_8)))
                        .put("contentType", "application/x-www-form-urlencoded")
                    finalNode.set<com.fasterxml.jackson.databind.JsonNode>("headers", mapper.createObjectNode())
                    mapper.createObjectNode().also { n ->
                        n.set<com.fasterxml.jackson.databind.JsonNode>("final", finalNode)
                        n.set<com.fasterxml.jackson.databind.JsonNode>("cookies", mapper.createArrayNode())
                    }
                }
                else -> null
            }
        }
        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut) { null }
        hostPeer.start()
        workerPeer.start()
        try {
            val remote = ExtensionWorker.RemoteBrowser { workerPeer }
            val resolver = WebViewResolver(
                interceptUrl = Regex("/final/stream"),
                additionalUrls = listOf(Regex("/event/")),
                useOkhttp = false,
                timeout = 5_000L,
            )
            val initBody = """{"id":42}"""
            val initReq = Request.Builder()
                .url("https://api.example.test/start")
                .post(initBody.toRequestBody("application/json".toMediaType()))
                .build()

            val callbackMethods = mutableListOf<String>()
            val (finalReq, extra) = remote.resolve(resolver, initReq) { r ->
                callbackMethods += r.method
                false
            }

            // Verify worker forwarded useOkhttp, method, body, contentType
            val sent = assertNotNull(receivedWebviewReq.get())
            assertEquals(false, sent.get("useOkhttp").asBoolean())
            assertEquals("POST", sent.get("method").asText())
            assertTrue(sent.get("contentType").asText().startsWith("application/json"))
            assertEquals(initBody, String(Base64.getDecoder().decode(sent.get("body").asText()), Charsets.UTF_8))

            // Verify host helper reconstructs initial POST request and enforces 1 MiB cap
            val reconstructedInit = IsolatedHost.buildWebviewInitialRequest(sent, "https://api.example.test/start")
            assertEquals("POST", reconstructedInit.method)
            val initBuf = Buffer()
            reconstructedInit.body!!.writeTo(initBuf)
            assertEquals(initBody, initBuf.readUtf8())

            val oversizedNode = mapper.createObjectNode()
                .put("method", "POST")
                .put("body", Base64.getEncoder().encodeToString(ByteArray(1_048_577)))
            assertFailsWith<IllegalArgumentException> {
                IsolatedHost.buildWebviewInitialRequest(oversizedNode, "https://api.example.test/start")
            }

            // Verify POST, PUT, PATCH delivered to requestCallBack and final without dropping
            assertEquals(listOf("POST", "PUT", "PATCH"), callbackMethods)
            assertEquals(3, extra.size)
            assertNotNull(finalReq)
            assertEquals("POST", finalReq.method)
            val finalBuf = Buffer()
            finalReq.body!!.writeTo(finalBuf)
            assertEquals("k=v", finalBuf.readUtf8())
        } finally {
            hostPeer.close("done")
            workerPeer.close("done")
        }
    }

    // --- Requirement 5: WebViewResolver useOkhttp with CloudflarePass.publicClient() ---

    @Test
    fun webViewResolverWithPublicClientBlocksPrivateDnsAndRedirectsAndStripsCrossHostAuth() = runBlocking {
        val secretHits = AtomicInteger(0)
        val crossHostCookie = AtomicReference<String?>()
        val crossHostAuth = AtomicReference<String?>()
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/secret") { ex ->
            secretHits.incrementAndGet()
            val body = "secret".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.createContext("/redirect-private") { ex ->
            ex.responseHeaders.add("Location", "http://10.0.0.1:${http.address.port}/secret")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        http.createContext("/redirect-public") { ex ->
            ex.responseHeaders.add("Location", "http://target-public.test:${http.address.port}/target")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        http.createContext("/target") { ex ->
            crossHostCookie.set(ex.requestHeaders.getFirst("Cookie"))
            crossHostAuth.set(ex.requestHeaders.getFirst("Authorization"))
            val body = "ok-target".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.start()
        server = http

        val dohDns = Dns { hostname ->
            when (hostname) {
                "origin-public.test", "target-public.test" -> listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
                "rfc1918-rebind.example" -> listOf(InetAddress.getByAddress(hostname, byteArrayOf(192.toByte(), 168.toByte(), 1, 10)))
                else -> Dns.SYSTEM.lookup(hostname)
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("origin-public.test", "target-public.test")
        val guardedClient = CloudflarePass.buildPublicClient(OkHttpClient.Builder().dns(dohDns).followRedirects(true).build())

        val decisions = LinkedHashMap<String, HeadlessBrowser.Decision>()
        WebViewResolver.browserFactory = { _, onRequest, _ ->
            object : WebViewResolver.BrowserHandle {
                override fun load(url: String, headers: Map<String, String>) {
                    decisions["rfc1918"] = onRequest(
                        HeadlessBrowser.Request("http://rfc1918-rebind.example:${http.address.port}/secret", "GET", emptyMap(), false, false, "Fetch")
                    )
                    decisions["redirect-private"] = onRequest(
                        HeadlessBrowser.Request("http://origin-public.test:${http.address.port}/redirect-private", "GET", emptyMap(), false, false, "Fetch")
                    )
                    decisions["redirect-public"] = onRequest(
                        HeadlessBrowser.Request(
                            "http://origin-public.test:${http.address.port}/redirect-public",
                            "GET",
                            mapOf("Cookie" to "sid=secret", "Authorization" to "Bearer secret-tok"),
                            false,
                            false,
                            "Fetch",
                        )
                    )
                    onRequest(HeadlessBrowser.Request("http://origin-public.test:${http.address.port}/done.m3u8", "GET", emptyMap(), false, false, "Fetch"))
                }
                override fun evaluate(script: String, callback: ((String) -> Unit)?) {}
                override fun destroy() {}
            }
        }

        val resolver = WebViewResolver(
            interceptUrl = Regex("\\.m3u8"),
            useOkhttp = true,
            timeout = 2_000L,
        )
        resolver.urlGuard = PrivateNetworkGuard::isAllowed
        resolver.okHttpClientProvider = { guardedClient }
        resolver.resolveUsingWebView("http://origin-public.test:${http.address.port}/start")

        assertEquals(HeadlessBrowser.Decision.Block, decisions["rfc1918"], "RFC 1918 DNS target must fail closed synchronously")
        val redirectPrivate = decisions["redirect-private"]
        assertTrue(redirectPrivate is HeadlessBrowser.Decision.RespondAsync, "useOkhttp must defer proxy via RespondAsync")
        assertEquals(
            HeadlessBrowser.Decision.Block,
            redirectPrivate.execute(HeadlessBrowser.Decision.CancelToken()),
            "3xx redirect to RFC 1918 must fail closed under RespondAsync",
        )
        val okAsync = decisions["redirect-public"]
        assertTrue(okAsync is HeadlessBrowser.Decision.RespondAsync, "Safe public redirect must defer via RespondAsync")
        val okResp = okAsync.execute(HeadlessBrowser.Decision.CancelToken())
        assertTrue(okResp is HeadlessBrowser.Decision.Respond, "Safe public redirect must succeed")
        assertEquals(200, okResp.status)
        assertEquals("ok-target", okResp.body.toString(Charsets.UTF_8))
        assertNull(crossHostCookie.get(), "Cookie must be stripped on cross-host redirect")
        assertNull(crossHostAuth.get(), "Authorization must be stripped on cross-host redirect")
        assertEquals(0, secretHits.get(), "Private endpoint must never be reached")
    }

    // --- Requirements 6, 7, 8: BrowserFetchInterceptor POST, BrowserFetch redirects & real HTTP status ---

    @Test
    fun browserFetchInterceptorBuildsPostPayloadWithContentTypeAndRejectsOversizedBody() {
        val body = """{"query":"{ search(q: \"test\") { id } }"}"""
        val req = Request.Builder()
            .url("https://cf.example.test/graphql")
            .header("Authorization", "Bearer tok-1")
            .header("Cookie", "cf_clearance=never-send")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val payload = assertNotNull(BrowserFetchInterceptor.buildFetchPayload(req))
        assertEquals("POST", payload.get("method").asText())
        assertEquals("https://cf.example.test/graphql", payload.get("url").asText())
        assertEquals(body, payload.get("body").asText())
        val headers = payload.get("headers")
        assertEquals("application/json; charset=utf-8", headers.get("Content-Type").asText())
        assertEquals("Bearer tok-1", headers.get("Authorization").asText())
        assertNull(headers.get("Cookie"), "Cookie must never be forwarded")

        // Oversized POST body (> 1 MiB) is rejected
        val hugeReq = Request.Builder()
            .url("https://cf.example.test/upload")
            .post(ByteArray(1_048_577).toRequestBody("application/octet-stream".toMediaType()))
            .build()
        assertNull(BrowserFetchInterceptor.buildFetchPayload(hugeReq))

        // Unsupported method (DELETE) is skipped
        val deleteReq = Request.Builder().url("https://cf.example.test/item").delete().build()
        assertNull(BrowserFetchInterceptor.buildFetchPayload(deleteReq))
    }

    @Test
    fun browserFetchSanitizesContentTypeAndBuildsPostFollowRedirectScript() {
        val sanitized = BrowserFetch.sanitizeHeaders(
            mapOf(
                "Content-Type" to "application/json; charset=utf-8",
                "X-CSRF-Token" to "csrf-1",
            )
        )
        assertEquals("application/json; charset=utf-8", sanitized["Content-Type"])

        val invalidCt = BrowserFetch.sanitizeHeaders(
            mapOf(
                "Content-Type" to "not-a-valid-media-type",
                "X-API-Key" to "ok",
            )
        )
        assertFalse(invalidCt.containsKey("Content-Type"))
        assertEquals("ok", invalidCt["X-API-Key"])

        val script = BrowserFetch.buildInPageFetchScript(
            url = "https://cf.example.test/graphql",
            pageOrigin = "https://cf.example.test",
            headers = sanitized,
            method = "POST",
            body = """{"a":1}""",
        )
        assertTrue(script.contains("method:\"POST\""))
        assertTrue(script.contains("redirect:'follow'"))
        assertFalse(script.contains("redirect:'error'"))
        assertTrue(script.contains("body:\"{\\\"a\\\":1}\""))
        assertTrue(script.contains("\"Content-Type\":\"application/json; charset=utf-8\""))
        assertTrue(script.contains("u:r.url||''"))
    }

    @Test
    fun browserFetchInOpenPageFollowsSafeRedirectPreservingSessionAndBlocksPrivateRedirect() = runBlocking {
        val host = "cf-redir.example.test"
        PrivateNetworkGuard.testAllowedHosts = setOf(host)

        val safeHandle = object : BrowserFetch.PageHandle {
            override var destroyed: Boolean = false
            override fun evaluate(script: String, callback: ((String) -> Unit)?) {
                when {
                    script.contains("window.__bf[i]=null") -> callback?.invoke("\"f1\"")
                    script.contains("JSON.stringify") -> {
                        val json = mapper.writeValueAsString(
                            mapOf(
                                "s" to 200,
                                "t" to "application/json",
                                "b" to """{"redirected":true}""",
                                "u" to "https://$host/v2/final",
                            )
                        )
                        callback?.invoke(mapper.writeValueAsString(json))
                    }
                    else -> callback?.invoke("null")
                }
            }
            override fun destroy() { destroyed = true }
        }
        val session = BrowserFetch.Session("https://$host", safeHandle)
        BrowserFetch.sessions[host] = session
        try {
            val page = BrowserFetch.inOpenPage(
                session,
                host,
                "https://$host/v1/old",
                method = "POST",
                body = """{"q":"hi"}""",
                headers = mapOf("Content-Type" to "application/json"),
            )
            assertNotNull(page)
            assertEquals(200, page.code)
            assertEquals("""{"redirected":true}""", page.text)
            assertEquals(session, BrowserFetch.sessions[host], "Safe 3xx redirect must preserve cached session")
        } finally {
            BrowserFetch.sessions.remove(host, session)
        }

        // Redirect whose final r.url points to loopback must be blocked (403, empty body)
        val privateHandle = object : BrowserFetch.PageHandle {
            override var destroyed: Boolean = false
            override fun evaluate(script: String, callback: ((String) -> Unit)?) {
                when {
                    script.contains("window.__bf[i]=null") -> callback?.invoke("\"f2\"")
                    script.contains("JSON.stringify") -> {
                        val json = mapper.writeValueAsString(
                            mapOf(
                                "s" to 200,
                                "t" to "text/plain",
                                "b" to "leaked-local-secret",
                                "u" to "http://127.0.0.1:8080/internal",
                            )
                        )
                        callback?.invoke(mapper.writeValueAsString(json))
                    }
                    else -> callback?.invoke("null")
                }
            }
            override fun destroy() { destroyed = true }
        }
        val privateSession = BrowserFetch.Session("https://$host", privateHandle)
        BrowserFetch.sessions[host] = privateSession
        try {
            val blocked = BrowserFetch.inOpenPage(privateSession, host, "https://$host/v1/redirect-to-local")
            assertNotNull(blocked)
            assertEquals(403, blocked.code)
            assertEquals("", blocked.text, "Private redirect response body must never be leaked")
        } finally {
            BrowserFetch.sessions.remove(host, privateSession)
        }
    }

    @Test
    fun browserFetchLoadPageReturnsRealNon200HttpStatusCodes() = runBlocking {
        val host = "status-check.example.test"
        PrivateNetworkGuard.testAllowedHosts = setOf(host)

        for ((status, bodyText) in listOf(404 to "<html>Not Found</html>", 500 to "<html>Internal Error</html>")) {
            BrowserFetch.sessions.remove(host)
            BrowserFetch.pageHandleFactory = { _ ->
                object : BrowserFetch.PageHandle {
                    override var destroyed: Boolean = false
                    override val lastHttpStatusCode: Int = status
                    override fun evaluate(script: String, callback: ((String) -> Unit)?) {
                        if (script.contains("document.readyState")) {
                            val stateJson = """{"r":"complete","c":false,"t":"text/html","n":${bodyText.length}}"""
                            callback?.invoke(mapper.writeValueAsString(stateJson))
                        } else {
                            callback?.invoke(mapper.writeValueAsString(bodyText))
                        }
                    }
                    override fun destroy() { destroyed = true }
                }
            }
            try {
                val page = BrowserFetch.loadPage("https://$host/code-$status", host, timeoutMs = 5_000L)
                assertEquals(status, page.code, "loadPage must return actual HTTP status $status instead of hardcoded 200")
                assertEquals(bodyText, page.text)
            } finally {
                BrowserFetch.sessions.remove(host)?.browser?.destroy()
            }
        }
    }
}
