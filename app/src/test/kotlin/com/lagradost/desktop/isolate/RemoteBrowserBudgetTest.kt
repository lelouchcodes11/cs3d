package com.lagradost.desktop.isolate

import android.webkit.WebView
import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.BrowserRuntimePolicy
import com.lagradost.desktop.runtime.web.WebRuntime
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteBrowserBudgetTest {
    private val previousPolicyProvider = WebRuntime.policyProvider
    private val previousOwns = RemoteBrowserHost.owns
    private val previousViewFactory = RemoteBrowserHost.viewFactory

    @AfterTest
    fun tearDown() {
        RemoteBrowserHost.closeFor(null)
        WebRuntime.policyProvider = previousPolicyProvider
        RemoteBrowserHost.owns = previousOwns
        RemoteBrowserHost.viewFactory = previousViewFactory
    }

    @Test
    fun lowEndPolicyEnforcesMaxPagesAndMaxPerExtension() = runBlocking {
        WebRuntime.policyProvider = { BrowserRuntimePolicy(lowEnd = true) }
        RemoteBrowserHost.owns = { true }
        RemoteBrowserHost.viewFactory = { WebView(ContextImpl.create()) }

        assertEquals(4, RemoteBrowserHost.maxPages())
        assertEquals(2, RemoteBrowserHost.maxPerExtension())
        assertEquals(60_000L, RemoteBrowserHost.pageIdleMs())
        assertEquals(15_000L, RemoteBrowserHost.sweepIntervalMs())

        suspend fun openPage(id: String, path: String): Boolean {
            val req = mapper.createObjectNode().put("id", id).put("op", "open").put("path", path)
            return RemoteBrowserHost.serve(req)?.get("ok")?.asBoolean() == true
        }

        // Extension A can open at most 2 pages in low-end mode
        assertTrue(openPage("r1", "/ext/a.cs3"))
        assertTrue(openPage("r2", "/ext/a.cs3"))
        assertFalse(openPage("r3", "/ext/a.cs3"))

        // Extension B can open 2 more pages, reaching the global MAX_PAGES = 4 cap
        assertTrue(openPage("r4", "/ext/b.cs3"))
        assertTrue(openPage("r5", "/ext/b.cs3"))
        assertEquals(4, RemoteBrowserHost.activePageCount())

        // Extension C is blocked by the global MAX_PAGES = 4 cap
        assertFalse(openPage("r6", "/ext/c.cs3"))
    }

    @Test
    fun lowEndSweepEvictsHiddenPagesAfter60SecondsButKeepsOpenCheckDialogsAlive() {
        val lowEnd = BrowserRuntimePolicy(lowEnd = true)
        val normal = BrowserRuntimePolicy(lowEnd = false)
        val base = 1_000_000L

        val hiddenView = WebView(ContextImpl.create())
        val dialogView = WebView(ContextImpl.create())
        val dialog = CheckDialog(ContextImpl.create(), "TestExt", { "https://example.com" })

        RemoteBrowserHost.registerPageForTest("r10", "/ext/a.cs3", hiddenView, dialog = null, lastUse = base)
        RemoteBrowserHost.registerPageForTest("r11", "/ext/a.cs3", dialogView, dialog = dialog, lastUse = base)
        assertEquals(2, RemoteBrowserHost.activePageCount())

        // Normal mode does not evict at 61s
        assertEquals(0, RemoteBrowserHost.sweepIdleAt(now = base + 61_000L, policy = normal))
        assertEquals(2, RemoteBrowserHost.activePageCount())

        // Low-end mode does not evict at 60s, evicts hidden page at 60.001s, keeps CheckDialog alive
        assertEquals(0, RemoteBrowserHost.sweepIdleAt(now = base + 60_000L, policy = lowEnd))
        assertEquals(2, RemoteBrowserHost.activePageCount())

        assertEquals(1, RemoteBrowserHost.sweepIdleAt(now = base + 60_001L, policy = lowEnd))
        assertEquals(1, RemoteBrowserHost.activePageCount())

        // Even after 10 minutes, the open CheckDialog page is never evicted
        assertEquals(0, RemoteBrowserHost.sweepIdleAt(now = base + 600_000L, policy = lowEnd))
        assertEquals(1, RemoteBrowserHost.activePageCount())
    }
}
