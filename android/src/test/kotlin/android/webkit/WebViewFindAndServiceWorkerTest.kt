package android.webkit

import android.app.Activity
import android.content.ContextWrapper
import android.os.Looper
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefRequestHandler
import org.cef.misc.BoolRef
import org.cef.network.CefRequest
import org.cef.network.FakeCefRequest
import org.json.JSONObject
import sun.misc.Unsafe
import java.io.ByteArrayInputStream
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewFindAndServiceWorkerTest {
    private val previousFactory = RemoteBrowsers.factory

    @AfterTest
    fun tearDown() {
        RemoteBrowsers.factory = previousFactory
        ServiceWorkerController.getInstance().setServiceWorkerClient(null)
    }

    @Test
    fun webViewFindScriptEscapesUntrustedInputAndParsesResults() {
        val malicious = """foo"); alert('xss'); //</script>\n"bar"""
        val script = WebViewFind.findScript(malicious)
        assertTrue(script.contains(JSONObject.quote(malicious)))
        assertFalse(script.contains("""("foo"); alert"""))

        assertEquals(0 to 0, WebViewFind.parseResult(null))
        assertEquals(0 to 0, WebViewFind.parseResult("null"))
        assertEquals(0 to 0, WebViewFind.parseResult("not-json"))
        assertEquals(2 to 5, WebViewFind.parseResult("""{"active":2,"count":5}"""))
        assertEquals(1 to 3, WebViewFind.parseResult(JSONObject.quote("""{"active":1,"count":3}""")))
        assertEquals(0 to 0, WebViewFind.parseResult("""{"active":4,"count":0}"""))
        assertEquals(2 to 3, WebViewFind.parseResult("""{"active":99,"count":3}"""))
    }

    @Test
    fun remoteEngineForwardsFindOpsAndDeliversFindResultOnMainThread() {
        val recordedOps = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val capturedId = AtomicReference<String?>()
        RemoteBrowsers.factory = object : RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser {
                capturedId.set(id)
                return object : RemoteBrowser {
                    override fun op(op: String, args: JSONObject) {
                        recordedOps.add(op to JSONObject(args.toString()))
                    }

                    override fun evaluate(script: String, callback: (String?) -> Unit) {
                        callback("null")
                    }
                }
            }
        }

        val view = WebView(ContextWrapper(null))
        try {
            val id = assertNotNull(capturedId.get())
            val results = CopyOnWriteArrayList<Triple<Int, Int, Boolean>>()
            val onMainThread = AtomicBoolean(false)
            val latch = CountDownLatch(3)

            view.setFindListener { active, count, done ->
                onMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                results.add(Triple(active, count, done))
                latch.countDown()
            }

            view.findAllAsync("hello")
            view.findAllAsync("x".repeat(WebViewFind.MAX_QUERY_LENGTH + 250))
            view.findNext(true)
            view.findNext(false)
            view.clearMatches()
            view.findAllAsync("")

            val findOps = recordedOps.filter { it.first == "find" }
            assertEquals(2, findOps.size)
            assertEquals("hello", findOps[0].second.getString("text"))
            assertEquals(WebViewFind.MAX_QUERY_LENGTH, findOps[1].second.getString("text").length)

            val nextOps = recordedOps.filter { it.first == "findNext" }
            assertEquals(listOf(true, false), nextOps.map { it.second.getBoolean("forward") })

            val clearOps = recordedOps.filter { it.first == "clearMatches" }
            assertEquals(2, clearOps.size)

            RemoteBrowsers.deliver(id, "findResult", JSONObject().put("active", 0).put("count", 4))
            RemoteBrowsers.deliver(id, "findResult", JSONObject().put("active", 1).put("count", 4))
            RemoteBrowsers.deliver(id, "findResult", JSONObject().put("active", 0).put("count", 0))

            assertTrue(latch.await(5, TimeUnit.SECONDS), "FindListener results should arrive")
            assertTrue(onMainThread.get(), "FindListener must run on main thread")
            assertEquals(
                listOf(Triple(0, 4, true), Triple(1, 4, true), Triple(0, 0, true)),
                results.toList(),
            )
        } finally {
            view.destroy()
        }
    }

    @Test
    fun remoteEngineSendsServiceWorkerFlagAndFallsBackOnIntercept() {
        val clientFlags = CopyOnWriteArrayList<JSONObject>()
        val capturedId = AtomicReference<String?>()
        RemoteBrowsers.factory = object : RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser {
                capturedId.set(id)
                return object : RemoteBrowser {
                    override fun op(op: String, args: JSONObject) {
                        if (op == "client") clientFlags.add(JSONObject(args.toString()))
                    }

                    override fun evaluate(script: String, callback: (String?) -> Unit) {
                        callback("null")
                    }
                }
            }
        }

        val view = WebView(ContextWrapper(null))
        try {
            val id = assertNotNull(capturedId.get())
            assertFalse(clientFlags.last().getBoolean("serviceWorker"))

            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    return if (request.url.toString().contains("/sw-hit")) {
                        WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            200,
                            "OK",
                            mapOf("X-Source" to "sw"),
                            ByteArrayInputStream("from-sw".toByteArray()),
                        )
                    } else null
                }
            })
            assertTrue(clientFlags.last().getBoolean("serviceWorker"))

            val swReply = RemoteBrowsers.deliver(
                id,
                "intercept",
                JSONObject().put("url", "https://example.com/sw-hit").put("method", "GET"),
            )
            assertNotNull(swReply)
            assertEquals("from-sw", String(Base64.getDecoder().decode(swReply.getString("body"))))
            assertEquals("sw", swReply.getJSONObject("headers").getString("X-Source"))

            // WebViewClient takes precedence over ServiceWorkerClient when it returns a response
            view.setWebViewClient(object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    return if (request?.url?.toString()?.contains("/sw-hit") == true) {
                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream("from-client".toByteArray()))
                    } else null
                }
            })
            val clientReply = RemoteBrowsers.deliver(
                id,
                "intercept",
                JSONObject().put("url", "https://example.com/sw-hit").put("method", "GET"),
            )
            assertNotNull(clientReply)
            assertEquals("from-client", String(Base64.getDecoder().decode(clientReply.getString("body"))))

            ServiceWorkerController.getInstance().setServiceWorkerClient(null)
            assertFalse(clientFlags.last().getBoolean("serviceWorker"))
        } finally {
            view.destroy()
        }
    }

    @Test
    fun remoteEngineSurvivesGcUntilDestroyedOrClosedByHost() {
        val capturedId = AtomicReference<String?>()
        val finished = CountDownLatch(1)
        RemoteBrowsers.factory = object : RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser {
                capturedId.set(id)
                return object : RemoteBrowser {
                    override fun op(op: String, args: JSONObject) {}
                    override fun evaluate(script: String, callback: (String?) -> Unit) = callback("null")
                }
            }
        }

        fun openUnreferencedView() {
            val view = WebView(ContextWrapper(null))
            view.setWebViewClient(object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    finished.countDown()
                }
            })
            view.loadData("<html><body>ok</body></html>", "text/html", "utf-8")
        }

        openUnreferencedView()
        val id = assertNotNull(capturedId.get())
        try {
            repeat(5) {
                System.gc()
                Thread.sleep(20)
            }
            RemoteBrowsers.deliver(id, "finished", JSONObject().put("url", "data:text/html,ok"))
            assertTrue(finished.await(5, TimeUnit.SECONDS), "onPageFinished must still be delivered after GC while page is open")

            RemoteBrowsers.deliver(id, "closed", JSONObject())
            assertFalse(RemoteBrowsers.engines.containsKey(id), "host closed event must release the engine entry")
        } finally {
            RemoteBrowsers.engines.remove(id)
        }
    }

    @Test
    fun jcefEngineConsultsServiceWorkerClientAndRespectsNetworkGuard() {
        val view = WebView(Activity())
        view.networkGuard = { url -> !url.contains("127.0.0.1") }
        val engine = JcefWebViewEngine(view)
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
        val mainFrame = Proxy.newProxyInstance(
            CefFrame::class.java.classLoader,
            arrayOf(CefFrame::class.java),
        ) { _, method, _ -> if (method.name == "isMain") true else defaultReturn(method.returnType) } as CefFrame

        ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                return if (request.url.toString().contains("/ntv.m3u8")) {
                    WebResourceResponse("application/vnd.apple.mpegurl", "utf-8", ByteArrayInputStream("#EXTM3U".toByteArray()))
                } else null
            }
        })

        // Private network URL is blocked before reaching ServiceWorkerClient
        val blockedReq = FakeCefRequest(url = "http://127.0.0.1/ntv.m3u8", method = "GET", resourceType = CefRequest.ResourceType.RT_XHR)
        val blockedRrh = assertNotNull(requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, blockedReq, false, false, null, BoolRef(false)))
        assertTrue(blockedRrh.onBeforeResourceLoad(proxyBrowser, mainFrame, blockedReq))

        // Public URL is allowed and intercepted by ServiceWorkerClient
        val allowedReq = FakeCefRequest(url = "https://cdn.example.com/ntv.m3u8", method = "GET", resourceType = CefRequest.ResourceType.RT_XHR)
        val allowedRrh = assertNotNull(requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, allowedReq, false, false, null, BoolRef(false)))
        assertFalse(allowedRrh.onBeforeResourceLoad(proxyBrowser, mainFrame, allowedReq))
        val rh = allowedRrh.getResourceHandler(proxyBrowser, mainFrame, allowedReq)
        assertNotNull(rh)

        // Non-matching URL returns null
        val missReq = FakeCefRequest(url = "https://cdn.example.com/other.js", method = "GET", resourceType = CefRequest.ResourceType.RT_SCRIPT)
        val missRrh = assertNotNull(requestHandler.getResourceRequestHandler(proxyBrowser, mainFrame, missReq, false, false, null, BoolRef(false)))
        assertNull(missRrh.getResourceHandler(proxyBrowser, mainFrame, missReq))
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
}
