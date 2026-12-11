package com.lagradost.desktop.isolate

import android.os.Looper
import android.webkit.RemoteBrowsers
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Cross-platform unit tests for RemoteBrowserHost data: URI validation and WorkerBrowser load error forwarding. */
class RemoteBrowserValidationTest {
    private val peers = mutableListOf<RpcPeer>()
    private val previousFactory = RemoteBrowsers.factory

    private fun connect(serve: suspend (RpcPeer.Incoming) -> JsonNode?): RpcPeer {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, 1 shl 16)
        val toCaller = PipedOutputStream()
        val callerIn = PipedInputStream(toCaller, 1 shl 16)
        val caller = RpcPeer("caller", callerIn, toServer) { null }
        val server = RpcPeer("server", serverIn, toCaller, serve = serve)
        peers += caller
        peers += server
        caller.start()
        server.start()
        return caller
    }

    @AfterTest
    fun tearDown() {
        RemoteBrowsers.factory = previousFactory
        peers.forEach { it.close("test over") }
        peers.clear()
    }

    @Test
    fun validateLoadAllowsBoundedDataUrisAndWebAddresses() {
        assertTrue(RemoteBrowserHost.validateLoad("data:text/html,<p>hello</p>", hasPost = false))
        assertTrue(RemoteBrowserHost.validateLoad("DATA:text/html;charset=utf-8;base64,PGI+aGk8L2I+", hasPost = false))
        val exactMax = "data:text/html," + "a".repeat(4_000_000 - "data:text/html,".length)
        assertEquals(4_000_000, exactMax.length)
        assertTrue(RemoteBrowserHost.validateLoad(exactMax, hasPost = false))

        assertFalse(RemoteBrowserHost.validateLoad("https://8.8.8.8/", hasPost = false))
        assertFalse(RemoteBrowserHost.validateLoad("http://93.184.216.34/page", hasPost = true))
        assertFalse(RemoteBrowserHost.validateLoad("about:blank", hasPost = false))
    }

    @Test
    fun validateLoadRejectsOversizedDataUrisPostPayloadsAndNonWebSchemes() {
        val oversized = "data:text/html," + "a".repeat(4_000_000)
        val oversizedErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateLoad(oversized, hasPost = false)
        }
        assertEquals("too much data", oversizedErr.message)

        val postErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateLoad("data:text/html,<p>hi</p>", hasPost = true)
        }
        assertEquals("post is not allowed for data URIs", postErr.message)

        val fileErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateLoad("file:///C:/Windows/win.ini", hasPost = false)
        }
        assertEquals("not a web address", fileErr.message)

        val jsErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateLoad("javascript:alert(1)", hasPost = false)
        }
        assertEquals("not a web address", jsErr.message)

        val longHttpErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateLoad("https://8.8.8.8/" + "a".repeat(8_000), hasPost = false)
        }
        assertEquals("not a web address", longHttpErr.message)

        val localErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateLoad("http://127.0.0.1/", hasPost = false)
        }
        assertEquals("that address is not allowed", localErr.message)
    }

    @Test
    fun hostReturnsNullForDataUris() {
        assertNull(RemoteBrowserHost.host("data:text/html,<p>hello</p>"))
        assertNull(RemoteBrowserHost.host("data:text/html;charset=utf-8;base64,PGI+aGk8L2I+"))
        assertEquals("example.com", RemoteBrowserHost.host("https://Example.com/path"))
    }

    @Test
    fun validateClearStorageRequiresTheCurrentPublicOrigin() {
        assertEquals(
            "https://8.8.8.8",
            RemoteBrowserHost.validateClearStorage("https://8.8.8.8", "https://8.8.8.8/watch/1"),
        )
        assertEquals("https://8.8.8.8", RemoteBrowserHost.validateClearStorage(null, "https://8.8.8.8/watch/1"))
        assertNull(RemoteBrowserHost.validateClearStorage(null, null))

        val crossOriginErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateClearStorage("https://93.184.216.34", "https://8.8.8.8/watch/1")
        }
        assertEquals("origin does not match current page", crossOriginErr.message)

        assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateClearStorage("https://8.8.8.8:8443", "https://8.8.8.8/watch/1")
        }

        val noCurrentPageErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateClearStorage("https://8.8.8.8", null)
        }
        assertEquals("origin does not match current page", noCurrentPageErr.message)

        val privateOriginErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateClearStorage("http://127.0.0.1", "http://127.0.0.1/")
        }
        assertEquals("that address is not allowed", privateOriginErr.message)

        val privateCurrentErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateClearStorage(null, "http://127.0.0.1/")
        }
        assertEquals("the page is on an address that is not allowed", privateCurrentErr.message)

        val blankOriginErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateClearStorage("about:blank", "https://8.8.8.8/")
        }
        assertEquals("not a web address", blankOriginErr.message)

        val fileOriginErr = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateClearStorage("file:///etc/passwd", "https://8.8.8.8/")
        }
        assertEquals("not a web address", fileOriginErr.message)
    }

    @Test
    fun workerBrowserForwardsLoadAndLoadDataFailuresToOnReceivedError() {
        val acceptedLoads = mutableListOf<String>()
        val peer = connect { incoming ->
            val b = incoming.body
            when (b.get("op")?.asText()) {
                "open" -> mapper.createObjectNode().put("ok", true)
                "client", "settings", "destroy" -> null
                "load" -> {
                    val url = b.get("url")?.asText().orEmpty()
                    RemoteBrowserHost.validateLoad(url, b.hasNonNull("post"))
                    acceptedLoads += url
                    null
                }
                "loadData" -> {
                    val base = b.get("base")?.asText().orEmpty()
                    require(base.startsWith("https://") || base.startsWith("http://") || base == "about:blank") { "not a web address" }
                    throw IllegalArgumentException("simulated loadData rejection")
                }
                else -> null
            }
        }

        RemoteBrowsers.factory = WorkerBrowser(rpc = { peer }, extension = { "test-extension" })
        val view = WebView(android.content.ContextWrapper(null))
        try {
            // 1. loadData and loadDataWithBaseURL(null, ...) encode to data: URIs that pass validateLoad
            view.loadData("<h1>inline</h1>", "text/html", "utf-8")
            view.loadDataWithBaseURL(null, "<h1>null-base</h1>", "text/html", "utf-8", null)

            // 2. Rejected file:// URL triggers onReceivedError on the main thread
            var latch = CountDownLatch(1)
            val receivedReq = AtomicReference<WebResourceRequest?>()
            val receivedErr = AtomicReference<WebResourceError?>()
            val onMainThread = AtomicReference<Boolean?>()

            view.setWebViewClient(object : WebViewClient() {
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    receivedReq.set(request)
                    receivedErr.set(error)
                    onMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                    latch.countDown()
                }
            })

            view.loadUrl("file:///C:/Windows/win.ini")
            assertTrue(latch.await(10, TimeUnit.SECONDS), "file:// failure must invoke onReceivedError")
            assertEquals(true, onMainThread.get(), "onReceivedError must run on main thread")
            assertEquals("file:///C:/Windows/win.ini", receivedReq.get()?.url?.toString())
            assertEquals("GET", receivedReq.get()?.method)
            assertEquals(true, receivedReq.get()?.isForMainFrame)
            assertEquals(WebViewClient.ERROR_UNKNOWN, receivedErr.get()?.getErrorCode())
            assertTrue(receivedErr.get()?.getDescription().toString().contains("not a web address"))

            // 3. Rejected oversized data: URI triggers onReceivedError
            latch = CountDownLatch(1)
            receivedReq.set(null)
            receivedErr.set(null)
            view.loadUrl("data:text/html," + "a".repeat(4_000_000))
            assertTrue(latch.await(10, TimeUnit.SECONDS), "oversized data: URI must invoke onReceivedError")
            assertEquals("GET", receivedReq.get()?.method)
            assertEquals(true, receivedReq.get()?.isForMainFrame)
            assertTrue(receivedErr.get()?.getDescription().toString().contains("too much data"))

            // 4. Rejected POST to data: URI triggers onReceivedError with method=POST
            latch = CountDownLatch(1)
            receivedReq.set(null)
            receivedErr.set(null)
            view.postUrl("data:text/html,<p>hi</p>", "a=1".toByteArray())
            assertTrue(latch.await(10, TimeUnit.SECONDS), "POST to data: URI must invoke onReceivedError")
            assertEquals("POST", receivedReq.get()?.method)
            assertEquals(true, receivedReq.get()?.isForMainFrame)
            assertTrue(receivedErr.get()?.getDescription().toString().contains("post is not allowed for data URIs"))

            // 5. Rejected loadData RPC triggers onReceivedError with the base URL
            latch = CountDownLatch(1)
            receivedReq.set(null)
            receivedErr.set(null)
            view.loadDataWithBaseURL("https://8.8.8.8/", "<p>hi</p>", "text/html", "utf-8", null)
            assertTrue(latch.await(10, TimeUnit.SECONDS), "failed loadData RPC must invoke onReceivedError")
            assertEquals("https://8.8.8.8/", receivedReq.get()?.url?.toString())
            assertEquals(true, receivedReq.get()?.isForMainFrame)
            assertNotNull(receivedErr.get())
            assertTrue(receivedErr.get()?.getDescription().toString().contains("simulated loadData rejection"))

            // Verify the two inline data: URI loads earlier were accepted
            assertEquals(2, acceptedLoads.size)
            assertTrue(acceptedLoads.all { it.startsWith("data:text/html;charset=utf-8;base64,") })
        } finally {
            view.destroy()
        }
    }

    @Test
    fun validateFindQueryEnforcesLengthBound() {
        RemoteBrowserHost.validateFindQuery("")
        RemoteBrowserHost.validateFindQuery("a".repeat(RemoteBrowserHost.MAX_FIND_QUERY))
        val err = assertFailsWith<IllegalArgumentException> {
            RemoteBrowserHost.validateFindQuery("a".repeat(RemoteBrowserHost.MAX_FIND_QUERY + 1))
        }
        assertEquals("find query too long", err.message)
    }

    @Test
    fun workerBrowserForwardsFindAndServiceWorkerInterception() {
        val findOps = java.util.concurrent.CopyOnWriteArrayList<Pair<String, JsonNode>>()
        val swFlagSeen = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val pageId = AtomicReference<String?>()
        val peer = connect { incoming ->
            val b = incoming.body
            when (b.get("op")?.asText()) {
                "open" -> {
                    pageId.set(b.get("id")?.asText())
                    mapper.createObjectNode().put("ok", true)
                }
                "client" -> {
                    swFlagSeen.add(b.get("serviceWorker")?.asBoolean() == true)
                    null
                }
                "find", "findNext", "clearMatches" -> {
                    findOps.add(b.get("op").asText() to b)
                    null
                }
                else -> null
            }
        }

        val workerBrowser = WorkerBrowser(rpc = { peer }, extension = { "test-extension" })
        RemoteBrowsers.factory = workerBrowser
        val view = WebView(android.content.ContextWrapper(null))
        try {
            val id = assertNotNull(pageId.get())
            val findLatch = CountDownLatch(1)
            val findResult = AtomicReference<Triple<Int, Int, Boolean>?>()
            val onMainThread = AtomicReference<Boolean?>()

            view.setFindListener { active, count, done ->
                onMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                findResult.set(Triple(active, count, done))
                findLatch.countDown()
            }

            view.findAllAsync("stream")
            view.findNext(true)
            view.clearMatches()

            // Deliver findResult through WorkerBrowser.event
            workerBrowser.event(
                mapper.createObjectNode()
                    .put("id", id)
                    .put("event", "findResult")
                    .set("data", mapper.createObjectNode().put("active", 1).put("count", 3)),
            )
            assertTrue(findLatch.await(5, TimeUnit.SECONDS), "findResult must invoke FindListener")
            assertEquals(true, onMainThread.get())
            assertEquals(Triple(1, 3, true), findResult.get())

            // Register ServiceWorkerClient and verify intercept round-trip via WorkerBrowser.event
            android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(object : android.webkit.ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): android.webkit.WebResourceResponse? {
                    return android.webkit.WebResourceResponse(
                        "application/json",
                        "utf-8",
                        java.io.ByteArrayInputStream("""{"ok":true}""".toByteArray()),
                    )
                }
            })
            val interceptReply = workerBrowser.event(
                mapper.createObjectNode()
                    .put("id", id)
                    .put("event", "intercept")
                    .set("data", mapper.createObjectNode().put("url", "https://example.com/api").put("method", "GET")),
            )
            assertNotNull(interceptReply)
            assertEquals("application/json", interceptReply.get("mime").asText())
            assertEquals("""{"ok":true}""", String(java.util.Base64.getDecoder().decode(interceptReply.get("body").asText())))

            // Wait briefly for async op queue to flush find/client ops
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && (findOps.size < 3 || !swFlagSeen.contains(true))) {
                Thread.sleep(25)
            }
            assertEquals(listOf("find", "findNext", "clearMatches"), findOps.map { it.first })
            assertEquals("stream", findOps[0].second.get("text").asText())
            assertTrue(swFlagSeen.contains(true), "ServiceWorkerClient registration must send serviceWorker=true")
        } finally {
            android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(null)
            view.destroy()
        }
    }
}
