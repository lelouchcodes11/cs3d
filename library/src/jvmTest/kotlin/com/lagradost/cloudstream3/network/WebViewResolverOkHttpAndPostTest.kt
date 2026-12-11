package com.lagradost.cloudstream3.network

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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WebViewResolverOkHttpAndPostTest {
    private var prevRemote: WebViewResolver.Remote? = null
    private lateinit var prevFactory: (
        userAgent: String?,
        onRequest: (HeadlessBrowser.Request) -> HeadlessBrowser.Decision,
        onPageFinished: (String) -> Unit,
    ) -> WebViewResolver.BrowserHandle
    private lateinit var prevDefaultClient: () -> OkHttpClient
    private var server: HttpServer? = null

    @BeforeTest
    fun setUp() {
        prevRemote = WebViewResolver.remote
        prevFactory = WebViewResolver.browserFactory
        prevDefaultClient = WebViewResolver.defaultOkHttpClientProvider
        WebViewResolver.remote = null
    }

    @AfterTest
    fun tearDown() {
        WebViewResolver.remote = prevRemote
        WebViewResolver.browserFactory = prevFactory
        WebViewResolver.defaultOkHttpClientProvider = prevDefaultClient
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        PrivateNetworkGuard.testResolver = null
        server?.stop(0)
        server = null
    }

    @Test
    fun resolveUsingWebViewForwardsInitialPostMethodContentTypeAndBodyToBrowserHandle() = runBlocking {
        val capturedMethod = AtomicReference<String?>()
        val capturedHeaders = AtomicReference<Map<String, String>?>()
        val capturedBody = AtomicReference<ByteArray?>()

        WebViewResolver.browserFactory = { _, onRequest, _ ->
            object : WebViewResolver.BrowserHandle {
                override fun load(url: String, headers: Map<String, String>) {
                    error("Expected 4-arg load(url, headers, method, postData) for initial POST")
                }

                override fun load(url: String, headers: Map<String, String>, method: String, postData: ByteArray?) {
                    capturedMethod.set(method)
                    capturedHeaders.set(headers)
                    capturedBody.set(postData)
                    onRequest(
                        HeadlessBrowser.Request(
                            url = url,
                            method = method,
                            headers = headers,
                            isMainFrame = true,
                            isNavigation = true,
                            resourceType = "Document",
                            body = postData,
                        )
                    )
                }

                override fun evaluate(script: String, callback: ((String) -> Unit)?) {}
                override fun destroy() {}
            }
        }

        val jsonPayload = """{"episode":12}"""
        val initialRequest = Request.Builder()
            .url("https://provider.example.test/api/extract")
            .header("X-Custom", "yes")
            .post(jsonPayload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val resolver = WebViewResolver(
            interceptUrl = Regex("/api/extract"),
            useOkhttp = false,
            timeout = 2_000L,
        )
        val (matched, _) = resolver.resolveUsingWebView(initialRequest)

        assertEquals("POST", capturedMethod.get())
        assertEquals("yes", capturedHeaders.get()?.get("X-Custom"))
        assertTrue(capturedHeaders.get()?.get("Content-Type")?.startsWith("application/json") == true)
        assertContentEquals(jsonPayload.toByteArray(Charsets.UTF_8), capturedBody.get())

        assertNotNull(matched)
        assertEquals("POST", matched.method)
        assertNotNull(matched.body, "Matched POST request must have a non-null OkHttp RequestBody")
        val buf = Buffer()
        matched.body!!.writeTo(buf)
        assertEquals(jsonPayload, buf.readUtf8())
    }

    @Test
    fun useOkhttpProxiesThroughCustomDohDnsAndSkipsCdnCgiAndRecaptcha() = runBlocking {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val dohHits = AtomicInteger(0)
        http.createContext("/page") { ex ->
            val payload = "<html><body>from-doh-okhttp</body></html>".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.responseHeaders.add("X-Upstream", "doh-ok")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        http.start()
        server = http

        val dohLookupCount = AtomicInteger(0)
        val customDohDns = Dns { hostname ->
            if (hostname == "blocked-by-isp.example") {
                dohLookupCount.incrementAndGet()
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
        }
        val dohClient = OkHttpClient.Builder().dns(customDohDns).build()

        val decisions = LinkedHashMap<String, HeadlessBrowser.Decision>()
        WebViewResolver.browserFactory = { _, onRequest, _ ->
            object : WebViewResolver.BrowserHandle {
                override fun load(url: String, headers: Map<String, String>) {
                    decisions["page"] = onRequest(
                        HeadlessBrowser.Request(url, "GET", headers, true, true, "Document")
                    )
                    decisions["cdn-cgi"] = onRequest(
                        HeadlessBrowser.Request("http://blocked-by-isp.example:${http.address.port}/cdn-cgi/challenge-platform/h/b", "GET", emptyMap(), false, false, "Script")
                    )
                    decisions["recaptcha"] = onRequest(
                        HeadlessBrowser.Request("https://www.google.com/recaptcha/api.js", "GET", emptyMap(), false, false, "Script")
                    )
                    // Trigger match to finish immediately
                    onRequest(
                        HeadlessBrowser.Request("https://stream.example.test/video.m3u8", "GET", emptyMap(), false, false, "Fetch")
                    )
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
        resolver.okHttpClientProvider = { dohClient }

        val (matched, _) = resolver.resolveUsingWebView("http://blocked-by-isp.example:${http.address.port}/page")
        assertNotNull(matched)
        assertTrue(dohLookupCount.get() >= 1, "Custom DoH Dns must be invoked")

        val pageDecision = decisions["page"]
        assertTrue(pageDecision is HeadlessBrowser.Decision.Respond, "Eligible GET with useOkhttp=true must return Decision.Respond")
        assertEquals(200, pageDecision.status)
        assertEquals("doh-ok", pageDecision.headers.entries.firstOrNull { it.key.equals("X-Upstream", ignoreCase = true) }?.value)
        assertEquals("<html><body>from-doh-okhttp</body></html>", pageDecision.body.toString(Charsets.UTF_8))

        assertEquals(HeadlessBrowser.Decision.Continue, decisions["cdn-cgi"], "/cdn-cgi/ must not be proxied via OkHttp")
        assertEquals(HeadlessBrowser.Decision.Continue, decisions["recaptcha"], "recaptcha must not be proxied via OkHttp")
        assertEquals(0, dohHits.get())
    }

    @Test
    fun useOkhttpFailsClosedWhenRedirectTargetsPrivateAddress() = runBlocking {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/start") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${http.address.port}/secret")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        http.createContext("/secret") { ex ->
            val body = "private-secret".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.start()
        server = http

        val dns = Dns { hostname ->
            if (hostname == "public-entry.test") {
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("public-entry.test")
        val client = OkHttpClient.Builder().dns(dns).followRedirects(true).build()

        val capturedDecision = AtomicReference<HeadlessBrowser.Decision?>()
        WebViewResolver.browserFactory = { _, onRequest, _ ->
            object : WebViewResolver.BrowserHandle {
                override fun load(url: String, headers: Map<String, String>) {
                    capturedDecision.set(
                        onRequest(HeadlessBrowser.Request(url, "GET", headers, true, true, "Document"))
                    )
                    onRequest(HeadlessBrowser.Request("https://done.example.test/ok.m3u8", "GET", emptyMap(), false, false, "Fetch"))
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
        resolver.okHttpClientProvider = { client }

        resolver.resolveUsingWebView("http://public-entry.test:${http.address.port}/start")
        assertEquals(HeadlessBrowser.Decision.Block, capturedDecision.get(), "Redirect to loopback must fail closed with Decision.Block")
    }
}
