package android.webkit

import android.app.Activity
import android.content.ContextWrapper
import com.lagradost.desktop.runtime.web.JcefRuntime
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.runtime.web.wv2.WebView2Runtime
import com.lagradost.desktop.runtime.web.wv2.Wv2Browser
import com.sun.jna.Pointer
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefCallback
import org.cef.handler.CefDisplayHandler
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefRequestHandler
import org.cef.misc.BoolRef
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefRequest
import org.cef.network.FakeCefPostData
import org.cef.network.FakeCefRequest
import org.cef.network.FakeCefResponse
import org.json.JSONObject
import sun.misc.Unsafe
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewHelpersAndParityTest {

    private val previousPostForTest = WebView2Runtime.postForTest
    private val previousRemoteFactory = RemoteBrowsers.factory

    @AfterTest
    fun tearDown() {
        WebView2Runtime.postForTest = previousPostForTest
        RemoteBrowsers.factory = previousRemoteFactory
    }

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

    private fun browserProxy(
        identifier: Int = 7,
        urlProvider: () -> String? = { null },
        onLoadUrl: (String) -> Unit = {},
        devToolsClientProvider: () -> Any? = { null },
        onClose: () -> Unit = {},
    ): CefBrowser = Proxy.newProxyInstance(
        CefBrowser::class.java.classLoader,
        arrayOf(CefBrowser::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getIdentifier" -> identifier
            "getURL" -> urlProvider()
            "loadURL" -> {
                onLoadUrl(args?.get(0) as String)
                null
            }
            "getDevToolsClient" -> devToolsClientProvider()
            "close" -> {
                onClose()
                null
            }
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ProxyCefBrowser($identifier)"
            else -> defaultReturn(method.returnType)
        }
    } as CefBrowser

    private fun frameProxy(isMain: Boolean, url: String? = null): CefFrame = Proxy.newProxyInstance(
        CefFrame::class.java.classLoader,
        arrayOf(CefFrame::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "isMain" -> isMain
            "getURL" -> url
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ProxyCefFrame(main=$isMain, url=$url)"
            else -> defaultReturn(method.returnType)
        }
    } as CefFrame

    private class InlineBridgeTarget {
        @JavascriptInterface
        fun ping(arg: String): String = "pong:$arg"
    }

    // ------------------------------------------------------------------ Requirement 1: payload decoding & loadDataWithBaseURL

    @Test
    fun loadDataWithBaseUrlPreservesEncodingAndDecodesBase64AndUnknownCharsetsWithoutCrashing() {
        val html = "<h1>hello-world</h1>"
        val base64Html = Base64.getEncoder().encodeToString(html.toByteArray(Charsets.UTF_8))
        val mimeBase64 = base64Html.chunked(8).joinToString("\r\n")

        // Direct payload decoder checks
        val decodedBase64 = WebViewDataPayload.decode(mimeBase64, "text/html", "base64")
        assertEquals(html, String(decodedBase64.bytes, Charsets.UTF_8))
        assertNull(decodedBase64.charsetName)
        assertEquals("text/html", decodedBase64.contentType)
        assertFalse(decodedBase64.contentType.contains("charset=base64", ignoreCase = true))

        val decodedUtf8 = WebViewDataPayload.decode(html, "text/html", "utf-8")
        assertEquals(html, String(decodedUtf8.bytes, Charsets.UTF_8))
        assertEquals("UTF-8", decodedUtf8.charsetName)
        assertEquals("text/html; charset=UTF-8", decodedUtf8.contentType)

        val decodedInvalid = WebViewDataPayload.decode(html, "text/html", "not-a-real-charset")
        assertEquals(html, String(decodedInvalid.bytes, Charsets.UTF_8))
        assertEquals("UTF-8", decodedInvalid.charsetName)
        assertEquals("text/html; charset=UTF-8", decodedInvalid.contentType)

        // WebView.loadDataWithBaseURL with null, non-HTTP, and HTTP(S) base URLs via RemoteEngine
        val sentOps = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        RemoteBrowsers.factory = object : RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser = object : RemoteBrowser {
                override fun op(op: String, args: JSONObject) {
                    sentOps.add(op to args)
                }
                override fun evaluate(script: String, callback: (String?) -> Unit) = callback("null")
            }
        }
        val view = WebView(ContextWrapper(null))
        try {
            // Null base URL + base64 must NOT double-encode
            view.loadDataWithBaseURL(null, mimeBase64, "text/html", "base64", null)
            // Non-HTTP base URL + base64 must NOT double-encode
            view.loadDataWithBaseURL("file:///tmp/page.html", mimeBase64, "text/html", "base64", null)
            // Null base URL + utf-8 and invalid charset must not throw
            view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            view.loadDataWithBaseURL("about:blank", html, "text/html", "bogus-charset", null)
            // HTTP(S) base URLs route to loadDataAt preserving encoding
            view.loadDataWithBaseURL("https://example.com/p", mimeBase64, "text/html", "base64", null)
            view.loadDataWithBaseURL("http://example.com/q", html, "text/html", "bogus-charset", null)

            val loads = sentOps.filter { it.first == "load" }.map { it.second.getString("url") }
            assertEquals(4, loads.size)
            assertEquals("data:text/html;base64,$base64Html", loads[0])
            assertEquals("data:text/html;base64,$base64Html", loads[1])
            assertEquals(html, String(InlineHtmlPage.parse(loads[0])!!.bytes, Charsets.UTF_8))
            assertEquals(html, String(InlineHtmlPage.parse(loads[1])!!.bytes, Charsets.UTF_8))
            assertEquals(html, String(InlineHtmlPage.parse(loads[2])!!.bytes, Charsets.UTF_8))
            assertEquals(html, String(InlineHtmlPage.parse(loads[3])!!.bytes, Charsets.UTF_8))

            val loadDatas = sentOps.filter { it.first == "loadData" }.map { it.second }
            assertEquals(2, loadDatas.size)
            assertEquals("base64", loadDatas[0].getString("encoding"))
            assertEquals("bogus-charset", loadDatas[1].getString("encoding"))
        } finally {
            view.destroy()
        }

        // Verify JcefWebViewEngine serves HTTP(S) pendingData with base64 and invalid charset cleanly
        val jcefView = WebView(Activity())
        val engine = JcefWebViewEngine(jcefView)
        val stubClient = allocateWithoutConstructor(CefClient::class.java)
        JcefWebViewEngine::class.java.getDeclaredMethod("installHandlers", CefClient::class.java).apply {
            isAccessible = true
            invoke(engine, stubClient)
        }
        val proxyBrowser = browserProxy()
        JcefWebViewEngine::class.java.getDeclaredField("browser").apply { isAccessible = true; set(engine, proxyBrowser) }
        JcefWebViewEngine::class.java.getDeclaredField("created").apply { isAccessible = true; setBoolean(engine, true) }
        val requestHandler = CefClient::class.java.getDeclaredField("requestHandler_").apply { isAccessible = true }.get(stubClient) as CefRequestHandler
        val mainFrame = frameProxy(isMain = true)

        for ((url, payload, enc, expectNoBase64Charset) in listOf(
            Quad("https://example.com/b64", mimeBase64, "base64", true),
            Quad("https://example.com/u8", html, "utf-8", false),
            Quad("https://example.com/bad", html, "invalid-charset", false),
        )) {
            engine.loadDataAt(url, payload, "text/html", enc)
            val req = FakeCefRequest(url = url, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
            val rrh = assertNotNull(requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, req, true, false, null, BoolRef(false)))
            val rh = assertNotNull(rrh.getResourceHandler(proxyBrowser, mainFrame, req))
            val resp = FakeCefResponse()
            rh.getResponseHeaders(resp, IntRef(0), StringRef())
            assertEquals(200, resp.status)
            if (expectNoBase64Charset) {
                assertEquals("text/html", resp.getHeaderByName("Content-Type"))
            } else {
                assertEquals("text/html; charset=UTF-8", resp.getHeaderByName("Content-Type"))
            }
            val buf = ByteArray(256)
            val read = IntRef(0)
            assertTrue(rh.readResponse(buf, buf.size, read, null))
            assertEquals(html, String(buf, 0, read.get(), Charsets.UTF_8))
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    // ------------------------------------------------------------------ Requirement 2: JCEF null DevTools & concurrent destroy

    @Test
    fun jcefHandlesNullDevToolsClientAndConcurrentDestroyWithoutThrowing() {
        val view = WebView(Activity())
        val engine = JcefWebViewEngine(view)
        val closeCalls = AtomicInteger(0)
        val proxyBrowser = browserProxy(
            devToolsClientProvider = { null },
            onClose = { closeCalls.incrementAndGet() },
        )
        JcefWebViewEngine::class.java.getDeclaredField("browser").apply { isAccessible = true; set(engine, proxyBrowser) }
        JcefWebViewEngine::class.java.getDeclaredField("created").apply { isAccessible = true; setBoolean(engine, true) }

        // Null devToolsClient returns null cleanly without throwing
        assertNull(engine.devTools(proxyBrowser, "Emulation.setUserAgentOverride", JSONObject().put("userAgent", "test")))

        // Mismatched browser instance is skipped cleanly
        val otherBrowser = browserProxy(identifier = 99)
        assertNull(engine.devTools(otherBrowser, "Emulation.setUserAgentOverride"))

        // Concurrent applyUserAgent + destroy calls never throw and close at most once
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val failures = CopyOnWriteArrayList<Throwable>()
        repeat(4) { i ->
            pool.execute {
                try {
                    start.await()
                    engine.applyUserAgent("CustomUA/$i")
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                try {
                    start.await()
                    engine.destroy()
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()

        // Wait for serialized teardown task to finish
        val flushLatch = CountDownLatch(1)
        engine.runSerialized { flushLatch.countDown() }
        assertTrue(flushLatch.await(5, TimeUnit.SECONDS))

        assertTrue(failures.isEmpty(), "Concurrent applyUserAgent/destroy must not throw: $failures")
        assertEquals(1, closeCalls.get(), "Browser close must run at most once across concurrent destroy() calls")
        assertNull(engine.devTools(proxyBrowser, "Emulation.setUserAgentOverride"))
    }

    // ------------------------------------------------------------------ Requirement 3: JCEF inline HTML origin, bridge, URL restore, guard

    @Test
    fun jcefServesInlineHtmlOnSyntheticOriginHandlesBridgeRestoresDataUrlAndBlocksPrivateNetwork() {
        val loadedByBrowser = AtomicReference<String?>()
        val startedUrls = CopyOnWriteArrayList<String?>()
        val historyUrls = CopyOnWriteArrayList<String?>()
        val view = WebView(Activity())
        view.networkGuard = PrivateNetworkGuard::isAllowed
        view.setWebViewClient(object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                startedUrls.add(url)
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                historyUrls.add(url)
            }
        })

        val engine = JcefWebViewEngine(view)
        val stubClient = allocateWithoutConstructor(CefClient::class.java)
        JcefWebViewEngine::class.java.getDeclaredMethod("installHandlers", CefClient::class.java).apply {
            isAccessible = true
            invoke(engine, stubClient)
        }
        val proxyBrowser = browserProxy(
            identifier = 42,
            urlProvider = { loadedByBrowser.get() },
            onLoadUrl = { loadedByBrowser.set(it) },
        )
        JcefWebViewEngine::class.java.getDeclaredField("browser").apply { isAccessible = true; set(engine, proxyBrowser) }
        JcefWebViewEngine::class.java.getDeclaredField("created").apply { isAccessible = true; setBoolean(engine, true) }

        val requestHandler = CefClient::class.java.getDeclaredField("requestHandler_").apply { isAccessible = true }.get(stubClient) as CefRequestHandler
        val loadHandler = CefClient::class.java.getDeclaredField("loadHandler_").apply { isAccessible = true }.get(stubClient) as CefLoadHandler
        val displayHandler = CefClient::class.java.getDeclaredField("displayHandler_").apply { isAccessible = true }.get(stubClient) as CefDisplayHandler

        engine.addJavascriptInterface(InlineBridgeTarget(), "Android")
        val bridgeScript = assertNotNull(JsBridge.script(42, mapOf("Android" to InlineBridgeTarget()), InlineHtmlPage.HOST_SUFFIX))
        assertTrue(bridgeScript.contains(InlineHtmlPage.HOST_SUFFIX))
        assertTrue(bridgeScript.contains("/__cs_bridge"))

        val html = "<html><body><script>Android.ping('ok')</script></body></html>"
        val dataUrl = "data:text/html;charset=utf-8;base64," + Base64.getEncoder().encodeToString(html.toByteArray(Charsets.UTF_8))
        engine.load(dataUrl, emptyMap(), null)

        val syntheticUrl = assertNotNull(loadedByBrowser.get())
        assertTrue(syntheticUrl.startsWith("https://"))
        assertTrue(syntheticUrl.endsWith("${InlineHtmlPage.HOST_SUFFIX}/document"))
        val syntheticOrigin = syntheticUrl.removeSuffix("/document")

        val mainFrame = frameProxy(isMain = true, url = syntheticUrl)

        // 1. Active inline document is allowed by networkGuard and served with decoded HTML
        val docReq = FakeCefRequest(url = syntheticUrl, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
        assertFalse(requestHandler.onBeforeBrowse(proxyBrowser, mainFrame, docReq, false, false))
        val docRrh = assertNotNull(requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, docReq, true, false, null, BoolRef(false)))
        assertFalse(docRrh.onBeforeResourceLoad(proxyBrowser, mainFrame, docReq))
        val docRh = assertNotNull(docRrh.getResourceHandler(proxyBrowser, mainFrame, docReq))
        val docBuf = ByteArray(512)
        val docRead = IntRef(0)
        assertTrue(docRh.readResponse(docBuf, docBuf.size, docRead, null))
        assertEquals(html, String(docBuf, 0, docRead.get(), Charsets.UTF_8))

        // 2. Callbacks and currentUrl() restore original data: URL
        loadHandler.onLoadStart(proxyBrowser, mainFrame, CefRequest.TransitionType.TT_EXPLICIT)
        displayHandler.onAddressChange(proxyBrowser, mainFrame, syntheticUrl)
        assertEquals(dataUrl, engine.currentUrl())

        val uiDrain = CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post { uiDrain.countDown() }
        assertTrue(uiDrain.await(5, TimeUnit.SECONDS))
        assertEquals(listOf<String?>(dataUrl), startedUrls.toList())
        assertEquals(listOf<String?>(dataUrl), historyUrls.toList())

        // 3. Inline bridge request is allowed and invokes @JavascriptInterface
        val bridgeUrl = "$syntheticOrigin/__cs_bridge/42/Android/ping"
        val bridgeReq = FakeCefRequest(
            url = bridgeUrl,
            method = "POST",
            resourceType = CefRequest.ResourceType.RT_XHR,
            postDataValue = FakeCefPostData("""["jcef"]"""),
        )
        val bridgeRrh = assertNotNull(requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, bridgeReq, false, false, syntheticOrigin, BoolRef(false)))
        assertFalse(bridgeRrh.onBeforeResourceLoad(proxyBrowser, mainFrame, bridgeReq))
        val bridgeRh = assertNotNull(bridgeRrh.getResourceHandler(proxyBrowser, mainFrame, bridgeReq))
        val bridgeLatch = CountDownLatch(1)
        val cb = object : CefCallback {
            override fun Continue() { bridgeLatch.countDown() }
            override fun cancel() { bridgeLatch.countDown() }
        }
        assertTrue(bridgeRh.processRequest(bridgeReq, cb))
        assertTrue(bridgeLatch.await(5, TimeUnit.SECONDS))
        val out = ByteArray(256)
        val outRead = IntRef(0)
        assertTrue(bridgeRh.readResponse(out, out.size, outRead, null))
        assertEquals("pong:jcef", JSONObject(String(out, 0, outRead.get(), Charsets.UTF_8)).getString("v"))

        // 4. Private addresses, wrong browserId bridge, and spoofed inline origins remain blocked fail-closed
        for (blocked in listOf(
            "http://127.0.0.1:8080/secret",
            "http://192.168.1.1/admin",
            "$syntheticOrigin/__cs_bridge/99/Android/ping",
            "https://other${InlineHtmlPage.HOST_SUFFIX}/document",
            "${JcefRuntime.BRIDGE_ORIGIN}.localhost/pwn",
        )) {
            val req = FakeCefRequest(url = blocked, resourceType = CefRequest.ResourceType.RT_XHR)
            val rrh = assertNotNull(requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, req, false, false, syntheticOrigin, BoolRef(false)))
            assertTrue(rrh.onBeforeResourceLoad(proxyBrowser, mainFrame, req), "Expected networkGuard to block $blocked")
        }
    }

    // ------------------------------------------------------------------ Requirement 5: console override detection & late attachment

    @Test
    fun webView2AndRemoteEngineDetectBothConsoleOverloadsAndAttachOnLateWebChromeClient() {
        val defaultChrome = WebChromeClient()
        val oneArgChrome = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
        }
        val threeArgChrome = object : WebChromeClient() {
            @Deprecated("")
            override fun onConsoleMessage(message: String?, lineNumber: Int, sourceID: String?) {}
        }

        assertFalse(WebChromeClientCompat.overridesConsoleMessage(null))
        assertFalse(WebChromeClientCompat.overridesConsoleMessage(defaultChrome))
        assertTrue(WebChromeClientCompat.overridesConsoleMessage(oneArgChrome))
        assertTrue(WebChromeClientCompat.overridesConsoleMessage(threeArgChrome))

        // RemoteEngine reports console=true for both 1-arg and 3-arg overrides
        val clientFlags = CopyOnWriteArrayList<Boolean>()
        RemoteBrowsers.factory = object : RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser = object : RemoteBrowser {
                override fun op(op: String, args: JSONObject) {
                    if (op == "client") clientFlags.add(args.getBoolean("console"))
                }
                override fun evaluate(script: String, callback: (String?) -> Unit) = callback("null")
            }
        }
        val remoteView = WebView(ContextWrapper(null))
        try {
            remoteView.setWebChromeClient(defaultChrome)
            remoteView.setWebChromeClient(threeArgChrome)
            remoteView.setWebChromeClient(oneArgChrome)
            assertEquals(listOf(false, false, true, true), clientFlags)
        } finally {
            remoteView.destroy()
        }

        // WebView2Engine attaches console listener once per core when setWebChromeClient runs after setup(core)
        WebView2Runtime.postForTest = { it() }
        val wv2View = WebView(ContextWrapper(null))
        val engine = allocateWithoutConstructor(WebView2Engine::class.java)
        WebView2Engine::class.java.getDeclaredField("view").apply { isAccessible = true; set(engine, wv2View) }
        Wv2Browser::class.java.getDeclaredField("rt").apply { isAccessible = true; set(engine, WebView2Runtime) }

        val attachedCores = CopyOnWriteArrayList<Pointer>()
        engine.consoleListenerInstallerForTest = { core -> attachedCores.add(core) }

        val core1 = Pointer(0x1001L)
        engine.attachPointersForTest(controller = null, core = core1, core2 = null, state = Wv2Browser.State.READY, acquireUser = false)

        // Simulate setup(core) running before any chrome client is attached
        engine.ensureConsoleListener(core1)
        assertTrue(attachedCores.isEmpty())

        // Late attachment of 3-arg WebChromeClient triggers listenToConsole once
        wv2View.chromeClient = threeArgChrome
        engine.clientChanged()
        assertEquals(listOf(core1), attachedCores)

        // Subsequent clientChanged on same core does NOT attach a duplicate listener
        wv2View.chromeClient = oneArgChrome
        engine.clientChanged()
        assertEquals(listOf(core1), attachedCores)

        // New core after reopen attaches once for the new core
        val core2 = Pointer(0x2002L)
        engine.attachPointersForTest(controller = null, core = core2, core2 = null, state = Wv2Browser.State.READY, acquireUser = false)
        engine.clientChanged()
        assertEquals(listOf(core1, core2), attachedCores)
    }
}
