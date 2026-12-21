package android.webkit

import android.app.Activity
import android.os.Message
import com.lagradost.desktop.runtime.web.JcefRuntime
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefRequestHandler
import org.cef.misc.BoolRef
import org.cef.network.CefRequest
import org.cef.network.FakeCefRequest
import sun.misc.Unsafe
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JcefWebViewEngineNetworkGuardTest {

    private data class Harness(
        val webView: TrackingWebView,
        val engine: JcefWebViewEngine,
        val browser: CefBrowser,
        val mainFrame: CefFrame,
        val subFrame: CefFrame,
        val requestHandler: CefRequestHandler,
    )

    private class TrackingWebView : WebView(Activity()) {
        val loadedUrls = CopyOnWriteArrayList<String>()
        override fun loadUrl(url: String, additionalHttpHeaders: Map<String, String>?) {
            loadedUrls.add(url)
        }
    }

    private fun createHarness(guard: ((String) -> Boolean)?): Harness {
        val webView = TrackingWebView()
        webView.networkGuard = guard
        val engine = JcefWebViewEngine(webView)

        val stubClient = allocateWithoutConstructor(CefClient::class.java)
        val installHandlers = JcefWebViewEngine::class.java.getDeclaredMethod("installHandlers", CefClient::class.java)
        installHandlers.isAccessible = true
        installHandlers.invoke(engine, stubClient)

        val proxyBrowser = Proxy.newProxyInstance(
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

        val browserField = JcefWebViewEngine::class.java.getDeclaredField("browser")
        browserField.isAccessible = true
        browserField.set(engine, proxyBrowser)

        val reqHandlerField = CefClient::class.java.getDeclaredField("requestHandler_")
        reqHandlerField.isAccessible = true
        val requestHandler = reqHandlerField.get(stubClient) as CefRequestHandler

        return Harness(
            webView = webView,
            engine = engine,
            browser = proxyBrowser,
            mainFrame = frameProxy(isMain = true),
            subFrame = frameProxy(isMain = false),
            requestHandler = requestHandler,
        )
    }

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

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateWithoutConstructor(cls: Class<T>): T {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        val unsafe = f.get(null) as Unsafe
        return unsafe.allocateInstance(cls) as T
    }

    private fun invokeHandlePopup(engine: JcefWebViewEngine, targetUrl: String) {
        val m = JcefWebViewEngine::class.java.getDeclaredMethod("handlePopup", String::class.java)
        m.isAccessible = true
        m.invoke(engine, targetUrl)
    }

    @Test
    fun blocksPrivateAndFileUrlsAndAllowsSafeUrlsInBrowseAndResourceLoad() {
        val h = createHarness(PrivateNetworkGuard::isAllowed)
        val disallowedUrls = listOf(
            "http://127.0.0.1:18080/canary",
            "http://192.168.1.1/canary",
            "file:///etc/hosts",
        )

        for (url in disallowedUrls) {
            val navReq = FakeCefRequest(url = url, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
            assertTrue(
                h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, false),
                "Expected onBeforeBrowse (main frame) to cancel $url",
            )
            assertTrue(
                h.requestHandler.onBeforeBrowse(h.browser, h.subFrame, navReq, false, false),
                "Expected onBeforeBrowse (subframe) to cancel $url",
            )
            assertTrue(
                h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, true),
                "Expected onBeforeBrowse (redirect) to cancel $url",
            )

            val subReq = FakeCefRequest(url = url, resourceType = CefRequest.ResourceType.RT_SUB_RESOURCE)
            val resHandler = h.requestHandler.getResourceRequestHandler(
                h.browser, h.mainFrame, subReq, false, false, "https://example.com", BoolRef(false),
            )
            assertNotNull(resHandler)
            assertTrue(
                resHandler.onBeforeResourceLoad(h.browser, h.mainFrame, subReq),
                "Expected onBeforeResourceLoad to cancel $url",
            )
        }

        // Allowed in onBeforeBrowse
        for (url in listOf("about:blank", "data:text/plain,ok")) {
            val navReq = FakeCefRequest(url = url, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
            assertFalse(
                h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, false),
                "Expected onBeforeBrowse to allow $url",
            )
        }

        // Allowed in onBeforeResourceLoad (including JcefRuntime.BRIDGE_ORIGIN)
        for (url in listOf(
            "about:blank",
            "data:text/plain,ok",
            JcefRuntime.BRIDGE_ORIGIN,
            "${JcefRuntime.BRIDGE_ORIGIN}/1/Android/ping",
        )) {
            val subReq = FakeCefRequest(url = url, resourceType = CefRequest.ResourceType.RT_XHR)
            val resHandler = h.requestHandler.getResourceRequestHandler(
                h.browser, h.mainFrame, subReq, false, false, "https://example.com", BoolRef(false),
            )
            assertNotNull(resHandler)
            assertFalse(
                resHandler.onBeforeResourceLoad(h.browser, h.mainFrame, subReq),
                "Expected onBeforeResourceLoad to allow $url",
            )
        }

        // Prefix-spoofed bridge origin must still be checked and blocked
        val spoofedBridge = "${JcefRuntime.BRIDGE_ORIGIN}.localhost/pwn"
        val spoofReq = FakeCefRequest(url = spoofedBridge, resourceType = CefRequest.ResourceType.RT_XHR)
        val spoofResHandler = h.requestHandler.getResourceRequestHandler(
            h.browser, h.mainFrame, spoofReq, false, false, "https://example.com", BoolRef(false),
        )
        assertNotNull(spoofResHandler)
        assertTrue(
            spoofResHandler.onBeforeResourceLoad(h.browser, h.mainFrame, spoofReq),
            "Expected spoofed bridge origin $spoofedBridge to be blocked",
        )
    }

    @Test
    fun programmaticLoadCannotBypassNetworkGuard() {
        val h = createHarness(PrivateNetworkGuard::isAllowed)
        val blockedUrl = "http://127.0.0.1:18080/canary"

        // Mark URL as programmatic just like JcefWebViewEngine.load() does
        val progField = JcefWebViewEngine::class.java.getDeclaredField("programmatic")
        progField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val programmatic = progField.get(h.engine) as MutableSet<String>
        programmatic.add(blockedUrl)

        val navReq = FakeCefRequest(url = blockedUrl, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
        assertTrue(
            h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, false),
            "Programmatic load must still be blocked by networkGuard",
        )
    }

    @Test
    fun popupRefusesDisallowedUrlBeforeCreateWindowOrLoadUrl() {
        val h = createHarness(PrivateNetworkGuard::isAllowed)
        h.webView.getSettings().setSupportMultipleWindows(true)
        var createWindowCalls = 0
        h.webView.setWebChromeClient(object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                createWindowCalls++
                return true
            }
        })

        for (url in listOf("http://127.0.0.1:18080/canary", "http://192.168.1.1/canary", "file:///etc/hosts")) {
            invokeHandlePopup(h.engine, url)
        }
        assertEquals(0, createWindowCalls, "onCreateWindow must not be invoked for disallowed popup URLs")
        assertTrue(h.webView.loadedUrls.isEmpty(), "loadUrl must not be invoked for disallowed popup URLs")

        invokeHandlePopup(h.engine, "data:text/plain,ok")
        assertEquals(1, createWindowCalls, "onCreateWindow should be invoked for allowed popup URL")
    }

    @Test
    fun sandboxPopupIsForwardedOnlyForAllowedTargets() {
        val h = createHarness(PrivateNetworkGuard::isAllowed)
        val delivered = mutableListOf<String>()
        h.webView.popupHandler = { url, _ -> delivered.add(url) }
        h.webView.getSettings().setSupportMultipleWindows(true)
        invokeHandlePopup(h.engine, "http://127.0.0.1/private")
        invokeHandlePopup(h.engine, "data:text/plain,allowed")
        assertEquals(listOf("data:text/plain,allowed"), delivered)
        assertTrue(h.webView.loadedUrls.isEmpty())
    }

    @Test
    fun throwingNetworkGuardFailsClosed() {
        val h = createHarness { throw IllegalStateException("boom") }

        val navReq = FakeCefRequest(url = "https://example.com", resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
        assertTrue(h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, false))

        // about:blank remains allowed in onBeforeBrowse even if custom guard throws
        val blankReq = FakeCefRequest(url = "about:blank", resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
        assertFalse(h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, blankReq, false, false))

        val subReq = FakeCefRequest(url = "https://example.com/app.js", resourceType = CefRequest.ResourceType.RT_SCRIPT)
        val resHandler = h.requestHandler.getResourceRequestHandler(
            h.browser, h.mainFrame, subReq, false, false, "https://example.com", BoolRef(false),
        )
        assertNotNull(resHandler)
        assertTrue(resHandler.onBeforeResourceLoad(h.browser, h.mainFrame, subReq))

        // Bridge origin remains allowed in onBeforeResourceLoad even if custom guard throws
        val bridgeReq = FakeCefRequest(url = JcefRuntime.BRIDGE_ORIGIN, resourceType = CefRequest.ResourceType.RT_XHR)
        assertFalse(resHandler.onBeforeResourceLoad(h.browser, h.mainFrame, bridgeReq))

        // Popup fails closed
        invokeHandlePopup(h.engine, "https://example.com")
        assertTrue(h.webView.loadedUrls.isEmpty())
    }

    @Test
    fun unguardedWebViewPreservesExistingBehavior() {
        val h = createHarness(null)
        val localUrl = "http://127.0.0.1:18080/canary"

        val navReq = FakeCefRequest(url = localUrl, resourceType = CefRequest.ResourceType.RT_MAIN_FRAME)
        assertFalse(h.requestHandler.onBeforeBrowse(h.browser, h.mainFrame, navReq, false, false))

        val subReq = FakeCefRequest(url = localUrl, resourceType = CefRequest.ResourceType.RT_SUB_RESOURCE)
        val resHandler = h.requestHandler.getResourceRequestHandler(
            h.browser, h.mainFrame, subReq, false, false, "https://example.com", BoolRef(false),
        )
        assertNotNull(resHandler)
        assertFalse(resHandler.onBeforeResourceLoad(h.browser, h.mainFrame, subReq))
    }
}
