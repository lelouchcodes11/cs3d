package com.lagradost.desktop.runtime.web

import android.webkit.CookieManager
import com.lagradost.desktop.runtime.AndroidRuntime
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.misc.BoolRef
import org.cef.network.FakeCefRequest
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JcefCookieThreadTest {
    private var prevBackend: WebCookies.BrowserBackend? = null

    @BeforeTest
    fun setUp() {
        AndroidRuntime.init(Files.createTempDirectory("jcef-cookie-thread-test").toFile())
        prevBackend = WebCookies.backend
        WebCookies.backend = null
        WebCookies.removeAll()
    }

    @AfterTest
    fun tearDown() {
        WebCookies.backend = prevBackend
        WebCookies.removeAll()
    }

    @Test fun nativeInterceptionNeverWaitsForItsOwnCookieThread() {
        assertTrue(JcefRuntime.canWaitForCookieRead)
        JcefRuntime.inNativeCookieCallback {
            assertFalse(JcefRuntime.canWaitForCookieRead)
            JcefRuntime.inNativeCookieCallback { assertFalse(JcefRuntime.canWaitForCookieRead) }
            assertFalse(JcefRuntime.canWaitForCookieRead)
        }
        assertTrue(JcefRuntime.canWaitForCookieRead)
    }

    @Test fun throwingExtensionDoesNotLeakTheNativeCallbackMarker() {
        assertFailsWith<IllegalStateException> {
            JcefRuntime.inNativeCookieCallback { error("synthetic extension failure") }
        }
        assertTrue(JcefRuntime.canWaitForCookieRead)
    }

    @Test fun jcefHeadlessRequestHandlerGuardsCookieReadsWithoutDeadlocking() {
        val url = "https://cf.example.invalid/watch"
        WebCookies.put(WebCookie("cf_clearance", "pass-123", ".cf.example.invalid", "/", System.currentTimeMillis() + 60_000))
        // Simulate JCEF's BrowserBackend whose readCookies cannot answer while the IO thread is blocked inside onBeforeResourceLoad
        WebCookies.backend = object : WebCookies.BrowserBackend {
            override fun push(cookie: WebCookie) {}
            override fun delete(cookie: WebCookie) {}
            override fun deleteAll() {}
            override fun canWaitForCookies(): Boolean = JcefRuntime.canWaitForCookieRead
            override fun readCookies(complete: (List<WebCookie>?) -> Unit) {
                // Deliberately never completes to prove we do not wait 1200ms when canWaitForCookies() == false
            }
        }

        val browser = Proxy.newProxyInstance(
            CefBrowser::class.java.classLoader,
            arrayOf(CefBrowser::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ProxyCefBrowser"
                else -> null
            }
        } as CefBrowser
        val frame = Proxy.newProxyInstance(
            CefFrame::class.java.classLoader,
            arrayOf(CefFrame::class.java),
        ) { _, method, _ ->
            if (method.name == "isMain") true else null
        } as CefFrame
        val req = FakeCefRequest(url = url, method = "GET")

        val sawCanWait = AtomicBoolean(true)
        val readCookie = AtomicReference<String?>()
        val handler = JcefHeadless.createRequestHandler(
            expectedBrowser = { browser },
            pendingHeaders = ConcurrentHashMap(),
        ) {
            sawCanWait.set(JcefRuntime.canWaitForCookieRead)
            readCookie.set(CookieManager.getInstance().getCookie(url))
            HeadlessBrowser.Decision.CONTINUE
        }

        val resourceHandler = handler.getResourceRequestHandler(browser, frame, req, true, false, null, BoolRef(false))
        assertNotNull(resourceHandler)

        val t0 = System.nanoTime()
        val blocked = resourceHandler.onBeforeResourceLoad(browser, frame, req)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertFalse(blocked)
        assertFalse(sawCanWait.get(), "JcefRuntime.canWaitForCookieRead must be false inside onBeforeResourceLoad")
        assertEquals("cf_clearance=pass-123", readCookie.get(), "Cached cookie header must be returned immediately")
        assertTrue(elapsedMs < 500L, "CookieManager.getCookie must not stall for 1200ms (took ${elapsedMs}ms)")
        assertTrue(JcefRuntime.canWaitForCookieRead, "Callback marker must be restored after onBeforeResourceLoad")
    }

    @Test fun syncInitialCookiesPreservesPersistentChromiumStoreUnlessEmptyOrChanged() {
        val future = System.currentTimeMillis() + 3_600_000L
        val keep = WebCookie("embed_samesite", "tok1", ".embed.example.invalid", "/", future, secure = true, httpOnly = true, sameSite = "NONE")
        val added = WebCookie("new_cookie", "tok2", "embed.example.invalid", "/", future)
        val staleInChromium = WebCookie("deleted_cookie", "old", "embed.example.invalid", "/", future)

        // 1. Non-empty jar: unchanged cookie is NOT wiped or re-pushed (preserving Chromium's SameSite=None)
        var deleteAllCalls = 0
        val deleted = mutableListOf<WebCookie>()
        val pushed = mutableListOf<WebCookie>()
        JcefRuntime.syncInitialCookies(
            jarCookies = listOf(keep, added),
            browserCookies = listOf(keep.copy(sameSite = null), staleInChromium),
            deleteAll = { deleteAllCalls++ },
            deleteOne = { deleted.add(it) },
            pushOne = { pushed.add(it) },
        )
        assertEquals(0, deleteAllCalls, "Non-empty jar must not wipe Chromium's persistent cookie store")
        assertEquals(listOf(staleInChromium), deleted, "Only cookies removed from WebCookies should be deleted")
        assertEquals(listOf(added), pushed, "Only missing or changed cookies should be pushed")

        // 2. Empty jar: wipes Chromium's persistent cookie store
        deleteAllCalls = 0
        deleted.clear()
        pushed.clear()
        JcefRuntime.syncInitialCookies(
            jarCookies = emptyList(),
            browserCookies = listOf(keep.copy(sameSite = null)),
            deleteAll = { deleteAllCalls++ },
            deleteOne = { deleted.add(it) },
            pushOne = { pushed.add(it) },
        )
        assertEquals(1, deleteAllCalls, "Empty jar must wipe Chromium's cookie store")
        assertTrue(pushed.isEmpty())
    }
}
