package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.runtime.web.WebRuntime
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BrowserFetchFastFailTest {
    private val originalFactory = BrowserFetch.pageHandleFactory
    private val originalBrowserFetchUsesWv2 = BrowserFetch.usesWebView2Provider
    private val originalOwns = RemoteBrowserHost.owns
    private val originalRemoteHostUsesWv2 = RemoteBrowserHost.usesWebView2Provider

    @BeforeTest
    fun setUp() {
        CloudflareGate.clearRetryCooldowns()
    }

    @AfterTest
    fun tearDown() {
        BrowserFetch.pageHandleFactory = originalFactory
        BrowserFetch.usesWebView2Provider = originalBrowserFetchUsesWv2
        RemoteBrowserHost.owns = originalOwns
        RemoteBrowserHost.usesWebView2Provider = originalRemoteHostUsesWv2
        CloudflareGate.clearRetryCooldowns()
    }

    @Test
    fun loadPageFailsFastUnderOneSecondWhenEvaluateReportsInitError() = runBlocking {
        val destroyLatch = CountDownLatch(1)
        BrowserFetch.pageHandleFactory = { _ ->
            object : BrowserFetch.PageHandle {
                @Volatile override var destroyed = false
                override fun load(url: String, headers: Map<String, String>) {}
                override fun evaluate(script: String, callback: ((String) -> Unit)?) {
                    callback?.invoke("null")
                }
                override fun evaluate(script: String, callback: ((String) -> Unit)?, onError: ((String) -> Unit)?) {
                    onError?.invoke("no WebView2 environment")
                }
                override fun destroy() {
                    destroyed = true
                    destroyLatch.countDown()
                }
            }
        }

        // Literal public IP avoids external DNS dependency in isolated CI sandboxes
        val host = "93.184.216.34"
        val started = System.nanoTime()
        val page = BrowserFetch.loadPage(
            url = "https://$host/",
            host = host,
            timeoutMs = 25_000L,
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertEquals(403, page.code)
        assertTrue(elapsedMs < 1_000L, "Expected fast failure under 1000 ms, took ${elapsedMs} ms")
        val notice = CloudflareGate.activeNotice
        assertNotNull(notice, "Init failure notice must be published")
        assertEquals(host, notice.host)
        assertEquals(CloudflareGate.browserInitFailureReason(), notice.reason)
        assertEquals(CloudflareGate.Phase.FAILED, CloudflareGate.phaseOf(host))
        assertTrue(destroyLatch.await(2, TimeUnit.SECONDS), "Failed handle must be closed in finally")
    }

    @Test
    fun loadPageFailsImmediatelyWhenLoadSetsFailedReason() = runBlocking {
        BrowserFetch.pageHandleFactory = { _ ->
            object : BrowserFetch.PageHandle {
                @Volatile override var destroyed = false
                @Volatile override var failedReason: String? = null
                override fun load(url: String, headers: Map<String, String>) {
                    failedReason = "WebView2 loader missing"
                }
                override fun evaluate(script: String, callback: ((String) -> Unit)?) {
                    error("evaluate must not be polled once load failed")
                }
                override fun destroy() {
                    destroyed = true
                }
            }
        }

        val host = "93.184.216.34"
        val started = System.nanoTime()
        val page = BrowserFetch.loadPage(
            url = "https://$host/",
            host = host,
            timeoutMs = 25_000L,
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertEquals(403, page.code)
        assertTrue(elapsedMs < 500L, "Expected immediate failure under 500 ms, took ${elapsedMs} ms")
        assertEquals(CloudflareGate.browserInitFailureReason(), CloudflareGate.activeNotice?.reason)
    }

    @Test
    fun loadPagePublishesJcefInitFailedWhenJcefIsActiveAndWebView2InitFailedWhenWebView2IsActive() = runBlocking {
        BrowserFetch.pageHandleFactory = { _ ->
            object : BrowserFetch.PageHandle {
                @Volatile override var destroyed = false
                @Volatile override var failedReason: String? = "Chromium init failed"
                override fun load(url: String, headers: Map<String, String>) {}
                override fun evaluate(script: String, callback: ((String) -> Unit)?) {}
                override fun destroy() { destroyed = true }
            }
        }

        val host = "93.184.216.34"

        BrowserFetch.usesWebView2Provider = { false }
        CloudflareGate.clearRetryCooldowns()
        assertEquals(403, BrowserFetch.loadPage("https://$host/", host, 5_000L).code)
        assertEquals(CloudflareGate.NoticeReason.JCEF_INIT_FAILED, CloudflareGate.activeNotice?.reason)
        assertEquals("Chromium init failed", CloudflareGate.activeNotice?.detail)

        BrowserFetch.usesWebView2Provider = { true }
        CloudflareGate.clearRetryCooldowns()
        assertEquals(403, BrowserFetch.loadPage("https://$host/", host, 5_000L).code)
        assertEquals(CloudflareGate.NoticeReason.WEBVIEW2_INIT_FAILED, CloudflareGate.activeNotice?.reason)
    }

    @Test
    fun remoteBrowserHostOpenAllowsJcefWithNetworkGuardAndNoFileAccess() = runBlocking {
        if (WebRuntime.usesWebView2) return@runBlocking
        RemoteBrowserHost.owns = { it == "/plugins/TestExt.cs3" }
        var createdView: android.webkit.WebView? = null
        val previousFactory = RemoteBrowserHost.viewFactory
        RemoteBrowserHost.viewFactory = {
            android.webkit.WebView(android.content.ContextWrapper(null)).also { createdView = it }
        }
        try {
            val req = mapper.createObjectNode()
                .put("id", "r1")
                .put("op", "open")
                .put("path", "/plugins/TestExt.cs3")

            val res = RemoteBrowserHost.serve(req)
            assertNotNull(res)
            assertTrue(res.get("ok").asBoolean(), "RemoteBrowserHost.open must succeed on JCEF when WebView2 is unavailable")

            val view = assertNotNull(createdView)
            assertFalse(view.getSettings().getAllowFileAccess(), "Remote WebView must disable file access")
            val guard = assertNotNull(view.networkGuard, "Remote WebView must attach PrivateNetworkGuard")
            assertFalse(guard("http://127.0.0.1:8080/secret"), "PrivateNetworkGuard must block loopback addresses")
            assertFalse(guard("file:///etc/passwd"), "PrivateNetworkGuard must block file:// URLs")
            assertEquals(null, CloudflareGate.activeNotice, "No failure notice should be published when creation succeeds")
        } finally {
            RemoteBrowserHost.closeFor(null)
            RemoteBrowserHost.viewFactory = previousFactory
        }
    }

    @Test
    fun remoteBrowserHostOpenPublishesFailureNoticeOnlyWhenBrowserCreationFails() = runBlocking {
        RemoteBrowserHost.owns = { it == "/plugins/TestExt.cs3" }
        val previousFactory = RemoteBrowserHost.viewFactory
        RemoteBrowserHost.viewFactory = { error("simulated browser creation failure") }
        try {
            val req = mapper.createObjectNode()
                .put("id", "r2")
                .put("op", "open")
                .put("path", "/plugins/TestExt.cs3")

            val res = RemoteBrowserHost.serve(req)
            assertNotNull(res)
            assertFalse(res.get("ok").asBoolean())

            val notice = CloudflareGate.activeNotice
            assertNotNull(notice, "Failure notice must be published when browser creation fails")
            assertEquals(CloudflareGate.browserInitFailureReason(), notice.reason)
            assertEquals(CloudflareGate.Phase.FAILED, CloudflareGate.phaseOf(notice.host))

            // Explicitly verify JCEF vs WebView2 distinction
            RemoteBrowserHost.usesWebView2Provider = { false }
            CloudflareGate.clearRetryCooldowns()
            val jcefRes = RemoteBrowserHost.serve(mapper.createObjectNode().put("id", "r3").put("op", "open").put("path", "/plugins/TestExt.cs3"))
            assertNotNull(jcefRes)
            assertFalse(jcefRes.get("ok").asBoolean())
            assertEquals(CloudflareGate.NoticeReason.JCEF_INIT_FAILED, CloudflareGate.activeNotice?.reason)

            RemoteBrowserHost.usesWebView2Provider = { true }
            CloudflareGate.clearRetryCooldowns()
            val wv2Res = RemoteBrowserHost.serve(mapper.createObjectNode().put("id", "r4").put("op", "open").put("path", "/plugins/TestExt.cs3"))
            assertNotNull(wv2Res)
            assertFalse(wv2Res.get("ok").asBoolean())
            assertEquals(CloudflareGate.NoticeReason.WEBVIEW2_INIT_FAILED, CloudflareGate.activeNotice?.reason)
        } finally {
            RemoteBrowserHost.closeFor(null)
            RemoteBrowserHost.viewFactory = previousFactory
        }
    }
}
