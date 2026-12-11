package android.webkit

import android.app.Activity
import com.lagradost.desktop.runtime.web.HeadlessBrowser
import com.lagradost.desktop.runtime.web.JcefHeadless
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.runtime.web.WebViewUrlKey
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefCallback
import org.cef.handler.CefRequestHandler
import org.cef.misc.BoolRef
import org.cef.misc.IntRef
import org.cef.network.CefRequest
import org.cef.network.FakeCefRequest
import sun.misc.Unsafe
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewPendingMapCanonicalizationTest {

    private data class UrlCase(val label: String, val rawUrl: String, val canonicalUrl: String)

    private val canonicalCases = listOf(
        UrlCase("bare origin", "https://example.com", "https://example.com/"),
        UrlCase("mixed-case host + default port", "HTTPS://Example.COM:443", "https://example.com/"),
        UrlCase("http default port", "http://Example.COM:80/watch", "http://example.com/watch"),
        UrlCase("fragment", "https://example.com/page#section", "https://example.com/page"),
        UrlCase("dot segments + fragment", "https://example.com/a/../b#frag", "https://example.com/b"),
        UrlCase("non-ASCII Punycode host", "https://bücher.example:443/a/../b#s", "https://xn--bcher-kva.example/b"),
    )

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateWithoutConstructor(cls: Class<T>): T {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        val unsafe = f.get(null) as Unsafe
        return unsafe.allocateInstance(cls) as T
    }

    private fun defaultReturn(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Double::class.javaPrimitiveType -> 0.0
        Float::class.javaPrimitiveType -> 0f
        Short::class.javaPrimitiveType -> 0.toShort()
        Byte::class.javaPrimitiveType -> 0.toByte()
        Char::class.javaPrimitiveType -> 0.toChar()
        else -> null
    }

    private fun browserProxy(): CefBrowser = Proxy.newProxyInstance(
        CefBrowser::class.java.classLoader,
        arrayOf(CefBrowser::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ProxyCefBrowser"
            else -> defaultReturn(method.returnType)
        }
    } as CefBrowser

    private fun frameProxy(isMain: Boolean): CefFrame = Proxy.newProxyInstance(
        CefFrame::class.java.classLoader,
        arrayOf(CefFrame::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "isMain" -> isMain
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ProxyCefFrame(main=$isMain)"
            else -> defaultReturn(method.returnType)
        }
    } as CefFrame

    private data class JcefHarness(
        val webView: WebView,
        val engine: JcefWebViewEngine,
        val browser: CefBrowser,
        val mainFrame: CefFrame,
        val requestHandler: CefRequestHandler,
        val overrideCalls: AtomicInteger,
    )

    private fun createJcefHarness(guard: ((String) -> Boolean)? = null): JcefHarness {
        val overrideCalls = AtomicInteger(0)
        val webView = WebView(Activity())
        webView.networkGuard = guard
        webView.setWebViewClient(object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                overrideCalls.incrementAndGet()
                return true
            }
        })
        val engine = JcefWebViewEngine(webView)
        val stubClient = allocateWithoutConstructor(CefClient::class.java)
        val installHandlers = JcefWebViewEngine::class.java.getDeclaredMethod("installHandlers", CefClient::class.java)
        installHandlers.isAccessible = true
        installHandlers.invoke(engine, stubClient)

        val proxyBrowser = browserProxy()
        val browserField = JcefWebViewEngine::class.java.getDeclaredField("browser")
        browserField.isAccessible = true
        browserField.set(engine, proxyBrowser)

        val createdField = JcefWebViewEngine::class.java.getDeclaredField("created")
        createdField.isAccessible = true
        createdField.setBoolean(engine, true)

        val reqHandlerField = CefClient::class.java.getDeclaredField("requestHandler_")
        reqHandlerField.isAccessible = true
        val requestHandler = reqHandlerField.get(stubClient) as CefRequestHandler

        return JcefHarness(
            webView = webView,
            engine = engine,
            browser = proxyBrowser,
            mainFrame = frameProxy(isMain = true),
            requestHandler = requestHandler,
            overrideCalls = overrideCalls,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getPrivateField(target: Any, name: String): T {
        val f = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(target) as T
    }

    @Test
    fun jcefWebViewMatchesCanonicalizedProgrammaticHeadersAndDataAcrossCases() {
        val h = createJcefHarness()

        for (c in canonicalCases) {
            // 1. load() with custom headers + Referer
            h.engine.load(
                c.rawUrl,
                mapOf("Referer" to "https://ref.example/", "X-Custom" to c.label),
                null,
            )

            // Programmatic navigation skips shouldOverrideUrlLoading
            val navReq = FakeCefRequest(url = c.canonicalUrl, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
            assertFalse(
                h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, false),
                "Expected programmatic load to bypass shouldOverrideUrlLoading for ${c.label}",
            )
            assertEquals(0, h.overrideCalls.get(), "shouldOverrideUrlLoading must not run for ${c.label}")

            // Resource load attaches headers & Referer and consumes entry
            val resHandler = assertNotNull(
                h.requestHandler.getResourceRequestHandler(
                    h.browser, h.mainFrame, navReq, true, false, null, BoolRef(false),
                ),
            )
            assertFalse(resHandler.onBeforeResourceLoad(h.browser, h.mainFrame, navReq))
            assertEquals("https://ref.example/", navReq.referrerURL, "Missing Referer for ${c.label}")
            assertEquals(c.label, navReq.getHeaderByName("X-Custom"), "Missing X-Custom header for ${c.label}")

            // 2. loadDataAt() serves inline HTML locally when Chromium canonicalizes baseUrl
            val html = "<html><body>${c.label}</body></html>"
            h.engine.loadDataAt(c.rawUrl, html, "text/html", "utf-8")

            val dataReq = FakeCefRequest(url = c.canonicalUrl, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
            assertFalse(h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, dataReq, false, false))
            val dataRrh = assertNotNull(
                h.requestHandler.getResourceRequestHandler(
                    h.browser, h.mainFrame, dataReq, true, false, null, BoolRef(false),
                ),
            )
            val dataRh = assertNotNull(
                dataRrh.getResourceHandler(h.browser, h.mainFrame, dataReq),
                "Expected pendingData to serve inline HTML for ${c.label}",
            )
            val buf = ByteArray(256)
            val read = IntRef(0)
            assertTrue(dataRh.readResponse(buf, buf.size, read, null))
            assertEquals(html, String(buf, 0, read.get(), Charsets.UTF_8))

            // Entry was consumed: second lookup returns null
            assertNull(dataRrh.getResourceHandler(h.browser, h.mainFrame, dataReq))
        }

        // Verify all pending maps are clean after consumption
        assertTrue(getPrivateField<MutableSet<String>>(h.engine, "programmatic").isEmpty())
        assertTrue(getPrivateField<ConcurrentHashMap<String, *>>(h.engine, "pendingHeaders").isEmpty())
        assertTrue(getPrivateField<ConcurrentHashMap<String, *>>(h.engine, "pendingData").isEmpty())
    }

    @Test
    fun jcefWebViewStoresCanonicalizedPostKeyAndClearsAllPendingMapsOnDestroy() {
        val h = createJcefHarness()
        val payload = "a=1&b=2".toByteArray(Charsets.UTF_8)

        for (c in canonicalCases) {
            h.engine.load(c.rawUrl, mapOf("X-Test" to "1"), payload)
            val pendingPost = getPrivateField<ConcurrentHashMap<String, ByteArray>>(h.engine, "pendingPost")
            assertTrue(
                pendingPost.containsKey(c.canonicalUrl),
                "Expected pendingPost to store canonical key ${c.canonicalUrl} for ${c.label}",
            )
        }

        h.engine.loadDataAt("https://Example.COM:443", "<p>hi</p>", "text/html", "utf-8")
        h.engine.destroy()

        assertTrue(getPrivateField<MutableSet<String>>(h.engine, "programmatic").isEmpty())
        assertTrue(getPrivateField<ConcurrentHashMap<String, *>>(h.engine, "pendingHeaders").isEmpty())
        assertTrue(getPrivateField<ConcurrentHashMap<String, *>>(h.engine, "pendingPost").isEmpty())
        assertTrue(getPrivateField<ConcurrentHashMap<String, *>>(h.engine, "pendingData").isEmpty())
    }

    @Test
    fun jcefWebViewNetworkGuardStillRunsBeforeCanonicalizedProgrammaticBypass() {
        val h = createJcefHarness(PrivateNetworkGuard::isAllowed)
        h.engine.load("http://127.0.0.1:80/secret#frag", emptyMap(), null)

        val navReq = FakeCefRequest(url = "http://127.0.0.1/secret", resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
        assertTrue(
            h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, false),
            "PrivateNetworkGuard must block before programmatic bypass",
        )
    }

    @Test
    fun jcefHeadlessMatchesCanonicalizedHeadersAndClearsOnDestroy() {
        val proxyBrowser = browserProxy()
        val mainFrame = frameProxy(isMain = true)
        val pendingHeaders = ConcurrentHashMap<String, Map<String, String>>()
        val observedHeaders = ArrayList<Map<String, String>>()

        val requestHandler = JcefHeadless.createRequestHandler(
            expectedBrowser = { proxyBrowser },
            pendingHeaders = pendingHeaders,
            onRequest = { req ->
                observedHeaders.add(req.headers)
                HeadlessBrowser.Decision.CONTINUE
            },
        )

        for (c in canonicalCases) {
            pendingHeaders[WebViewUrlKey.canonicalize(c.rawUrl)] = mapOf(
                "Referer" to "https://origin.example/",
                "X-Headless" to c.label,
            )
            val req = FakeCefRequest(url = c.canonicalUrl)
            val rrh = assertNotNull(
                requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, req, true, false, null, null),
            )
            assertFalse(rrh.onBeforeResourceLoad(proxyBrowser, mainFrame, req))
            assertEquals("https://origin.example/", req.referrerURL, "Missing Referer for ${c.label}")
            assertEquals(c.label, req.getHeaderByName("X-Headless"), "Missing X-Headless for ${c.label}")
            assertEquals(c.label, observedHeaders.last()["X-Headless"])
            assertEquals("https://origin.example/", observedHeaders.last()["Referer"])
        }
        assertTrue(pendingHeaders.isEmpty(), "All pendingHeaders entries should be consumed")

        // Verify JcefHeadless.load() inserts canonicalized keys and destroy() clears them
        val headless = allocateWithoutConstructor(JcefHeadless::class.java)
        val headlessPending = ConcurrentHashMap<String, Map<String, String>>()
        val pendingField = JcefHeadless::class.java.getDeclaredField("pendingHeaders")
        pendingField.isAccessible = true
        pendingField.set(headless, headlessPending)
        val createdField = JcefHeadless::class.java.getDeclaredField("created")
        createdField.isAccessible = true
        createdField.set(headless, java.util.concurrent.CompletableFuture<CefBrowser>())

        headless.load("HTTPS://Example.COM:443/a/../b#frag", mapOf("X-A" to "1"))
        assertTrue(headlessPending.containsKey("https://example.com/b"))

        headless.destroy()
        assertTrue(headlessPending.isEmpty(), "destroy() must clear JcefHeadless.pendingHeaders")
    }

    @Test
    fun webView2EngineMatchesCanonicalizedKeysAndClearsOnDestroy() {
        val engine = allocateWithoutConstructor(WebView2Engine::class.java)
        val progSet = ConcurrentHashMap.newKeySet<String>()
        val dataMap = ConcurrentHashMap<String, Triple<String, String, String>>()
        WebView2Engine::class.java.getDeclaredField("programmatic").apply {
            isAccessible = true
            set(engine, progSet)
        }
        WebView2Engine::class.java.getDeclaredField("pendingData").apply {
            isAccessible = true
            set(engine, dataMap)
        }

        for (c in canonicalCases) {
            engine.recordProgrammatic(c.rawUrl)
            assertTrue(
                engine.consumeProgrammatic(c.canonicalUrl),
                "Expected WebView2Engine programmatic match for ${c.label}",
            )
            assertFalse(engine.consumeProgrammatic(c.canonicalUrl))

            engine.recordPendingData(c.rawUrl, "<b>${c.label}</b>", "text/html", "utf-8")
            val served = assertNotNull(
                engine.consumePendingData(c.canonicalUrl),
                "Expected WebView2Engine pendingData match for ${c.label}",
            )
            assertEquals("<b>${c.label}</b>", served.first)
            assertNull(engine.consumePendingData(c.canonicalUrl))
        }

        // Verify destroy() clears both pending maps
        engine.recordProgrammatic("https://example.com")
        engine.recordPendingData("https://example.com", "<p>x</p>", "text/html", "utf-8")
        assertFalse(progSet.isEmpty())
        assertFalse(dataMap.isEmpty())

        // Keep rt null so close() fails fast after programmatic.clear() and pendingData.clear()
        // without starting a Windows WebView2 STA thread on Linux.
        runCatching { engine.destroy() }
        assertTrue(progSet.isEmpty(), "destroy() must clear WebView2Engine.programmatic")
        assertTrue(dataMap.isEmpty(), "destroy() must clear WebView2Engine.pendingData")
    }
}
