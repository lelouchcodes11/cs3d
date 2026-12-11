package com.lagradost.desktop.runtime.web

import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefCallback
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefPostDataElement
import org.cef.network.FakeCefPostData
import org.cef.network.FakeCefRequest
import org.cef.network.FakeCefResponse
import org.cef.network.MutableFakeCefPostData
import org.cef.network.MutableFakeCefPostDataElement
import java.lang.reflect.Proxy
import java.util.Vector
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadlessBrowserPostAndRespondTest {
    @Test
    fun jcefBuildLoadRequestPopulatesPostMethodHeadersAndCefPostData() {
        val payload = """{"query":"{ viewer { id } }"}""".toByteArray(Charsets.UTF_8)
        val req = JcefHeadless.buildLoadRequest(
            url = "https://api.example.test/graphql",
            headers = mapOf("Content-Type" to "application/json", "X-Token" to "abc"),
            method = "POST",
            postData = payload,
            requestFactory = { FakeCefRequest() },
            postDataFactory = { MutableFakeCefPostData() },
            elementFactory = { MutableFakeCefPostDataElement() },
        )

        assertEquals("https://api.example.test/graphql", req.url)
        assertEquals("POST", req.method)
        assertEquals("application/json", req.getHeaderByName("Content-Type"))
        assertEquals("abc", req.getHeaderByName("X-Token"))
        val pd = assertNotNull(req.postData)
        val elements = Vector<CefPostDataElement>()
        pd.getElements(elements)
        assertEquals(1, elements.size)
        val readBuf = ByteArray(elements[0].bytesCount)
        elements[0].getBytes(readBuf.size, readBuf)
        assertContentEquals(payload, readBuf)
    }

    @Test
    fun jcefBuildLoadRequestDefaultsContentTypeForPostWhenMissing() {
        val req = JcefHeadless.buildLoadRequest(
            url = "https://api.example.test/submit",
            headers = emptyMap(),
            method = "POST",
            postData = "a=1&b=2".toByteArray(Charsets.UTF_8),
            requestFactory = { FakeCefRequest() },
            postDataFactory = { MutableFakeCefPostData() },
            elementFactory = { MutableFakeCefPostDataElement() },
        )

        assertEquals("POST", req.method)
        assertEquals("application/x-www-form-urlencoded", req.getHeaderByName("Content-Type"))
        assertNotNull(req.postData)
    }

    @Test
    fun jcefRequestHandlerInjectsRespondDecisionViaGetResourceHandler() {
        val responseBody = """{"ok":true,"source":"okhttp-doh"}""".toByteArray(Charsets.UTF_8)
        val capturedRequest = AtomicReference<HeadlessBrowser.Request?>()
        val requestHandler = JcefHeadless.createRequestHandler(
            expectedBrowser = { null },
            pendingHeaders = ConcurrentHashMap(),
            onRequest = { r ->
                capturedRequest.set(r)
                HeadlessBrowser.Decision.Respond(
                    status = 201,
                    reason = "Created",
                    headers = mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "X-Proxied" to "yes",
                    ),
                    body = responseBody,
                )
            },
        )
        val cefReq = FakeCefRequest(
            url = "https://doh.example.test/api",
            method = "POST",
            postDataValue = FakeCefPostData("""{"hello":"world"}"""),
        )
        val rrh = assertNotNull(requestHandler.getResourceRequestHandler(null, null, cefReq, false, false, null, null))

        // Respond must NOT cancel the request in onBeforeResourceLoad so CEF proceeds to getResourceHandler
        assertFalse(rrh.onBeforeResourceLoad(null, null, cefReq))
        assertEquals("POST", capturedRequest.get()?.method)
        assertEquals("""{"hello":"world"}""", capturedRequest.get()?.body?.toString(Charsets.UTF_8))

        val rh = assertNotNull(rrh.getResourceHandler(null, null, cefReq))
        val continued = AtomicBoolean(false)
        assertTrue(rh.processRequest(cefReq, object : CefCallback {
            override fun Continue() { continued.set(true) }
            override fun cancel() {}
        }))
        assertTrue(continued.get())

        val cefResp = FakeCefResponse()
        val lengthRef = IntRef(-1)
        rh.getResponseHeaders(cefResp, lengthRef, StringRef())
        assertEquals(201, cefResp.status)
        assertEquals("Created", cefResp.statusText)
        assertEquals("application/json", cefResp.mimeType)
        assertEquals("yes", cefResp.headersMap["X-Proxied"])
        assertEquals(responseBody.size, lengthRef.get())

        val out = ByteArray(responseBody.size + 16)
        val readRef = IntRef(0)
        assertTrue(rh.readResponse(out, out.size, readRef, null))
        assertEquals(responseBody.size, readRef.get())
        assertContentEquals(responseBody, out.copyOf(readRef.get()))
        assertFalse(rh.readResponse(out, out.size, readRef, null))
        assertEquals(0, readRef.get())
    }

    @Test
    fun jcefRequestHandlerReturnsNullResourceHandlerForContinueDecision() {
        val requestHandler = JcefHeadless.createRequestHandler(
            expectedBrowser = { null },
            pendingHeaders = ConcurrentHashMap(),
            onRequest = { HeadlessBrowser.Decision.Continue },
        )
        val cefReq = FakeCefRequest(url = "https://normal.example.test/")
        val rrh = assertNotNull(requestHandler.getResourceRequestHandler(null, null, cefReq, true, false, null, null))
        assertFalse(rrh.onBeforeResourceLoad(null, null, cefReq))
        assertNull(rrh.getResourceHandler(null, null, cefReq))
    }

    @Test
    fun jcefLoadHandlerCapturesMainFrameHttpStatusCodes() {
        val browserProxy = Proxy.newProxyInstance(
            CefBrowser::class.java.classLoader,
            arrayOf(CefBrowser::class.java),
        ) { _, _, _ -> null } as CefBrowser

        fun fakeFrame(url: String, isMain: Boolean): CefFrame = Proxy.newProxyInstance(
            CefFrame::class.java.classLoader,
            arrayOf(CefFrame::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isMain" -> isMain
                "getURL" -> url
                else -> null
            }
        } as CefFrame

        val lastStatus = AtomicInteger(0)
        val finishedUrls = mutableListOf<String>()
        val loadHandler = JcefHeadless.createLoadHandler(
            expectedBrowser = { browserProxy },
            onStatusCode = { lastStatus.set(it) },
            onPageFinished = { finishedUrls += it },
        )

        loadHandler.onLoadEnd(browserProxy, fakeFrame("https://site.example.test/missing", true), 404)
        assertEquals(404, lastStatus.get())
        assertEquals(listOf("https://site.example.test/missing"), finishedUrls)

        // Sub-frame status must not overwrite main-frame status
        loadHandler.onLoadEnd(browserProxy, fakeFrame("https://site.example.test/ad", false), 200)
        assertEquals(404, lastStatus.get())

        // Main-frame 500 overwrites status
        loadHandler.onLoadEnd(browserProxy, fakeFrame("https://site.example.test/err", true), 500)
        assertEquals(500, lastStatus.get())
    }

    @Test
    fun wv2EvaluateRequestSupportsRespondDecision() {
        val req = HeadlessBrowser.Request(
            url = "https://doh.example.test/data",
            method = "GET",
            headers = emptyMap(),
            isMainFrame = false,
            isNavigation = false,
            resourceType = "Fetch",
        )
        val expected = HeadlessBrowser.Decision.Respond(
            status = 200,
            reason = "OK",
            headers = mapOf("Content-Type" to "text/plain"),
            body = "hello".toByteArray(),
        )
        val actual = Wv2Headless.evaluateRequest(req) { expected }
        assertTrue(actual is HeadlessBrowser.Decision.Respond)
        assertEquals(200, actual.status)
        assertContentEquals("hello".toByteArray(), actual.body)
    }
}
