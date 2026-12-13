package com.lagradost.desktop.runtime.web

import com.lagradost.desktop.runtime.web.wv2.Com
import com.lagradost.desktop.runtime.web.wv2.WebView2Runtime
import com.lagradost.desktop.runtime.web.wv2.Wv2Browser
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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

    private interface QueryFn : Callback {
        fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int
    }

    private interface RefFn : Callback {
        fun invoke(self: Pointer?): Int
    }

    private interface GetPtrFn : Callback {
        fun invoke(self: Pointer?, out: Pointer?): Int
    }

    private interface StreamReadFn : Callback {
        fun invoke(self: Pointer?, pv: Pointer?, cb: Int, pcbRead: Pointer?): Int
    }

    private interface StreamSeekFn : Callback {
        fun invoke(self: Pointer?, dlibMove: Long, dwOrigin: Int, plibNewPosition: Pointer?): Int
    }

    private class FakeComObject(slotCount: Int) {
        private val keepAlive = mutableListOf<Any>()
        private val vtable = Memory(slotCount.toLong() * Native.POINTER_SIZE)
        private val obj = Memory(Native.POINTER_SIZE.toLong())
        val pointer: Pointer get() = obj
        val addRefCount = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)

        init {
            vtable.clear()
            setSlot(0, object : QueryFn {
                override fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int = Com.E_NOINTERFACE
            })
            setSlot(1, object : RefFn {
                override fun invoke(self: Pointer?): Int = addRefCount.incrementAndGet()
            })
            setSlot(2, object : RefFn {
                override fun invoke(self: Pointer?): Int = releaseCount.incrementAndGet()
            })
            obj.setPointer(0, vtable)
        }

        fun setSlot(index: Int, callback: Callback) {
            keepAlive.add(callback)
            vtable.setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(callback))
        }
    }

    @Test
    fun wv2ReadRequestBodyReadsPostPayloadWithinLimitRewindsAndReleasesStream() {
        val payload = """{"action":"extract","id":42}""".toByteArray(Charsets.UTF_8)
        var pos = 0
        val seekCalls = mutableListOf<Pair<Long, Int>>()

        val fakeStream = FakeComObject(6)
        fakeStream.setSlot(3, object : StreamReadFn {
            override fun invoke(self: Pointer?, pv: Pointer?, cb: Int, pcbRead: Pointer?): Int {
                val remaining = payload.size - pos
                if (remaining <= 0) {
                    pcbRead?.setInt(0, 0)
                    return 1 // S_FALSE
                }
                val n = minOf(cb, remaining)
                pv?.write(0, payload, pos, n)
                pos += n
                pcbRead?.setInt(0, n)
                return if (pos >= payload.size) 1 else Com.S_OK
            }
        })
        fakeStream.setSlot(5, object : StreamSeekFn {
            override fun invoke(self: Pointer?, dlibMove: Long, dwOrigin: Int, plibNewPosition: Pointer?): Int {
                seekCalls.add(dlibMove to dwOrigin)
                if (dwOrigin == 0 && dlibMove == 0L) pos = 0
                return Com.S_OK
            }
        })

        val fakeRequest = FakeComObject(8)
        fakeRequest.setSlot(7, object : GetPtrFn {
            override fun invoke(self: Pointer?, out: Pointer?): Int {
                out?.setPointer(0, fakeStream.pointer)
                return Com.S_OK
            }
        })

        val body = Wv2Headless.readRequestBody(fakeRequest.pointer)
        assertNotNull(body)
        assertContentEquals(payload, body)
        assertEquals(listOf(0L to 0), seekCalls, "IStream must be rewound to 0 via STREAM_SEEK_SET")
        assertEquals(0, pos, "Stream position must be rewound for Continue")
        assertEquals(1, fakeStream.releaseCount.get(), "COM IStream must be released in finally")
    }

    @Test
    fun wv2ReadRequestBodyReturnsNullAbove1MiBWhileStillRewindingAndReleasingStream() {
        val oversized = ByteArray(Wv2Headless.MAX_REQUEST_BODY_BYTES + 128) { 0x41 }
        var pos = 0
        val seekCount = AtomicInteger(0)

        val fakeStream = FakeComObject(6)
        fakeStream.setSlot(3, object : StreamReadFn {
            override fun invoke(self: Pointer?, pv: Pointer?, cb: Int, pcbRead: Pointer?): Int {
                val remaining = oversized.size - pos
                if (remaining <= 0) {
                    pcbRead?.setInt(0, 0)
                    return 1
                }
                val n = minOf(cb, remaining)
                pv?.write(0, oversized, pos, n)
                pos += n
                pcbRead?.setInt(0, n)
                return if (pos >= oversized.size) 1 else Com.S_OK
            }
        })
        fakeStream.setSlot(5, object : StreamSeekFn {
            override fun invoke(self: Pointer?, dlibMove: Long, dwOrigin: Int, plibNewPosition: Pointer?): Int {
                seekCount.incrementAndGet()
                if (dwOrigin == 0 && dlibMove == 0L) pos = 0
                return Com.S_OK
            }
        })

        val fakeRequest = FakeComObject(8)
        fakeRequest.setSlot(7, object : GetPtrFn {
            override fun invoke(self: Pointer?, out: Pointer?): Int {
                out?.setPointer(0, fakeStream.pointer)
                return Com.S_OK
            }
        })

        val body = Wv2Headless.readRequestBody(fakeRequest.pointer)
        assertNull(body, "POST bodies larger than 1 MiB must be rejected")
        assertEquals(1, seekCount.get(), "Oversized stream must still be rewound")
        assertEquals(0, pos)
        assertEquals(1, fakeStream.releaseCount.get(), "Oversized stream must still be released")
    }

    @Test
    fun wv2BrowserAndJcefPreserveRepeatedSetCookieHeadersWithCommaBearingExpires() {
        val cookie1 = "cf_clearance=tok1==; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Path=/; HttpOnly"
        val cookie2 = "session_id=abc=def==; Expires=Thu, 22 Oct 2026 07:28:00 GMT; Path=/; Secure"
        val headerPairs = listOf(
            "Content-Type" to "text/html; charset=utf-8",
            "Set-Cookie" to cookie1,
            "Set-Cookie" to cookie2,
        )
        val respond = HeadlessBrowser.Decision.Respond(
            status = 200,
            reason = "OK",
            headerList = headerPairs,
            body = "<html>ok</html>".toByteArray(Charsets.UTF_8),
        )

        // Verify Wv2Browser formats each header pair as its own CRLF line
        val formatted = Wv2Browser.formatResponseHeaders(respond.headerList)
        assertEquals(
            "Content-Type: text/html; charset=utf-8\r\nSet-Cookie: $cookie1\r\nSet-Cookie: $cookie2",
            formatted,
        )

        // Verify JcefHeadless applies each header via setHeaderByName(name, value, false)
        val cefResp = FakeCefResponse()
        val lengthRef = IntRef(-1)
        JcefHeadless.applyResponseHeaders(respond, cefResp, lengthRef)
        assertEquals(200, cefResp.status)
        assertEquals("text/html", cefResp.mimeType)
        assertEquals(
            listOf(
                Triple("Content-Type", "text/html; charset=utf-8", false),
                Triple("Set-Cookie", cookie1, false),
                Triple("Set-Cookie", cookie2, false),
            ),
            cefResp.setHeaderByNameCalls,
        )
    }

    @Test
    fun jcefRespondAsyncDoesNotBlockOnBeforeResourceLoadAndCompletesViaCefCallback() {
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "test-jcef-async").apply { isDaemon = true } }
        try {
            val callerThread = Thread.currentThread()
            val proxyRanOnThread = AtomicReference<Thread?>()
            val proxyStarted = CountDownLatch(1)
            val allowProxyToFinish = CountDownLatch(1)
            val callbackContinued = CountDownLatch(1)
            val callbackCancelled = AtomicBoolean(false)

            val cookie1 = "a=1; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Path=/"
            val cookie2 = "b=2; Expires=Thu, 22 Oct 2026 07:28:00 GMT; Path=/"

            val requestHandler = JcefHeadless.createRequestHandler(
                expectedBrowser = { null },
                pendingHeaders = ConcurrentHashMap(),
                onRequest = {
                    HeadlessBrowser.Decision.RespondAsync {
                        proxyRanOnThread.set(Thread.currentThread())
                        proxyStarted.countDown()
                        allowProxyToFinish.await(5, TimeUnit.SECONDS)
                        HeadlessBrowser.Decision.Respond(
                            status = 200,
                            reason = "OK",
                            headerList = listOf(
                                "Content-Type" to "application/json",
                                "Set-Cookie" to cookie1,
                                "Set-Cookie" to cookie2,
                            ),
                            body = """{"async":true}""".toByteArray(Charsets.UTF_8),
                        )
                    }
                },
                asyncExecutor = worker,
            )

            val cefReq = FakeCefRequest(url = "https://async.example.test/api")
            val rrh = assertNotNull(requestHandler.getResourceRequestHandler(null, null, cefReq, false, false, null, null))

            // onBeforeResourceLoad returns false immediately without executing RespondAsync
            assertFalse(rrh.onBeforeResourceLoad(null, null, cefReq))
            assertEquals(1L, proxyStarted.count, "RespondAsync must not execute during onBeforeResourceLoad")

            val rh = assertNotNull(rrh.getResourceHandler(null, null, cefReq))
            // processRequest returns true immediately without blocking callerThread
            assertTrue(
                rh.processRequest(
                    cefReq,
                    object : CefCallback {
                        override fun Continue() {
                            callbackContinued.countDown()
                        }

                        override fun cancel() {
                            callbackCancelled.set(true)
                        }
                    },
                )
            )
            assertTrue(proxyStarted.await(5, TimeUnit.SECONDS), "Proxy must start on async executor")
            assertNotEquals(callerThread, proxyRanOnThread.get(), "Proxy must run off the CEF IO calling thread")
            assertEquals(1L, callbackContinued.count, "CefCallback.Continue must wait for proxy completion")

            allowProxyToFinish.countDown()
            assertTrue(callbackContinued.await(5, TimeUnit.SECONDS), "CefCallback.Continue must be called on completion")
            assertFalse(callbackCancelled.get())

            val cefResp = FakeCefResponse()
            val lengthRef = IntRef(-1)
            rh.getResponseHeaders(cefResp, lengthRef, StringRef())
            assertEquals(200, cefResp.status)
            assertEquals(
                listOf(cookie1, cookie2),
                cefResp.setHeaderByNameCalls.filter { it.first == "Set-Cookie" && !it.third }.map { it.second },
            )
            val out = ByteArray(64)
            val readRef = IntRef(0)
            assertTrue(rh.readResponse(out, out.size, readRef, null))
            assertEquals("""{"async":true}""", String(out, 0, readRef.get(), Charsets.UTF_8))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun jcefRespondAsyncCancelAbortsInFlightWork() {
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "test-jcef-cancel").apply { isDaemon = true } }
        try {
            val proxyStarted = CountDownLatch(1)
            val cancelObserved = CountDownLatch(1)
            val callbackContinued = AtomicBoolean(false)

            val requestHandler = JcefHeadless.createRequestHandler(
                expectedBrowser = { null },
                pendingHeaders = ConcurrentHashMap(),
                onRequest = {
                    HeadlessBrowser.Decision.RespondAsync { cancelToken ->
                        cancelToken.onCancel { cancelObserved.countDown() }
                        proxyStarted.countDown()
                        cancelObserved.await(5, TimeUnit.SECONDS)
                        HeadlessBrowser.Decision.Block
                    }
                },
                asyncExecutor = worker,
            )

            val cefReq = FakeCefRequest(url = "https://slow.example.test/video")
            val rrh = assertNotNull(requestHandler.getResourceRequestHandler(null, null, cefReq, false, false, null, null))
            assertFalse(rrh.onBeforeResourceLoad(null, null, cefReq))
            val rh = assertNotNull(rrh.getResourceHandler(null, null, cefReq))

            assertTrue(
                rh.processRequest(
                    cefReq,
                    object : CefCallback {
                        override fun Continue() { callbackContinued.set(true) }
                        override fun cancel() {}
                    },
                )
            )
            assertTrue(proxyStarted.await(5, TimeUnit.SECONDS))
            rh.cancel()
            assertTrue(cancelObserved.await(5, TimeUnit.SECONDS), "CefResourceHandler.cancel() must trigger CancelToken")
            assertFalse(callbackContinued.get(), "Cancelled async handler must never call CefCallback.Continue()")
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun wv2EvaluateRequestExecutesRespondAsync() {
        val req = HeadlessBrowser.Request(
            url = "https://doh.example.test/async",
            method = "POST",
            headers = emptyMap(),
            isMainFrame = false,
            isNavigation = false,
            resourceType = "Fetch",
            body = "payload".toByteArray(),
        )
        val actual = Wv2Headless.evaluateRequest(req) {
            HeadlessBrowser.Decision.RespondAsync {
                HeadlessBrowser.Decision.Respond(
                    status = 200,
                    reason = "OK",
                    headerList = listOf("Set-Cookie" to "a=1", "Set-Cookie" to "b=2"),
                    body = "done".toByteArray(),
                )
            }
        }
        assertTrue(actual is HeadlessBrowser.Decision.Respond)
        assertEquals(listOf("Set-Cookie" to "a=1", "Set-Cookie" to "b=2"), actual.headerList)
        assertContentEquals("done".toByteArray(), actual.body)
    }

    @Test
    fun wv2DispatchDeferredRequestFailsClosedWith403AndReleasesDeferralOnRejection() {
        val wv2 = Wv2Headless(
            userAgent = null,
            onRequest = { HeadlessBrowser.Decision.Continue },
            onPageFinished = null,
        )
        try {
            val responses = mutableListOf<Triple<Int, String, ByteArray?>>()
            wv2.respondForTest = { _, status, reason, _, body ->
                responses.add(Triple(status, reason, body))
            }

            val completeCount = AtomicInteger(0)
            val fakeDeferral = FakeComObject(4)
            fakeDeferral.setSlot(3, object : RefFn {
                override fun invoke(self: Pointer?): Int {
                    completeCount.incrementAndGet()
                    return Com.S_OK
                }
            })
            val fakeArgs = FakeComObject(8)
            val req = HeadlessBrowser.Request(
                url = "http://127.0.0.1:8080/internal",
                method = "GET",
                headers = emptyMap(),
                isMainFrame = false,
                isNavigation = false,
                resourceType = "XHR",
            )

            wv2.dispatchDeferredRequest(
                a = fakeArgs.pointer,
                r = req,
                deferral = fakeDeferral.pointer,
                executor = Executor { throw RejectedExecutionException("pool saturated") },
            )

            assertEquals(1, responses.size, "Rejected request must fail closed via respond()")
            assertEquals(403, responses.single().first)
            assertEquals("Blocked", responses.single().second)
            assertNull(responses.single().third)
            assertEquals(1, completeCount.get(), "Deferral must be completed on rejection")
            assertEquals(1, fakeDeferral.releaseCount.get(), "Deferral COM reference must be released on rejection")
            assertEquals(1, fakeArgs.addRefCount.get(), "Event args must be AddRef'd before dispatch")
            assertEquals(1, fakeArgs.releaseCount.get(), "Event args COM reference must be released on rejection")
        } finally {
            WebView2Runtime.unregister(wv2)
        }
    }

    @Test
    fun wv2DispatchDeferredRequestReleasesComRefsEvenIfBlockRespondThrows() {
        val wv2 = Wv2Headless(
            userAgent = null,
            onRequest = { HeadlessBrowser.Decision.Continue },
            onPageFinished = null,
        )
        try {
            wv2.respondForTest = { _, _, _, _, _ ->
                throw IllegalStateException("WebView2 closing")
            }

            val completeCount = AtomicInteger(0)
            val fakeDeferral = FakeComObject(4)
            fakeDeferral.setSlot(3, object : RefFn {
                override fun invoke(self: Pointer?): Int {
                    completeCount.incrementAndGet()
                    return Com.S_OK
                }
            })
            val fakeArgs = FakeComObject(8)
            val req = HeadlessBrowser.Request(
                url = "https://blocked.example.test/resource",
                method = "GET",
                headers = emptyMap(),
                isMainFrame = false,
                isNavigation = false,
                resourceType = "Fetch",
            )

            assertFailsWith<IllegalStateException> {
                wv2.dispatchDeferredRequest(
                    a = fakeArgs.pointer,
                    r = req,
                    deferral = fakeDeferral.pointer,
                    executor = Executor { throw RejectedExecutionException("pool saturated") },
                )
            }

            assertEquals(1, completeCount.get(), "Deferral must still complete in finally when respond throws")
            assertEquals(1, fakeDeferral.releaseCount.get(), "Deferral must still release in finally when respond throws")
            assertEquals(1, fakeArgs.addRefCount.get())
            assertEquals(1, fakeArgs.releaseCount.get(), "Event args must still release in finally when respond throws")
        } finally {
            WebView2Runtime.unregister(wv2)
        }
    }
}
