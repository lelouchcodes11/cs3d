package com.lagradost.desktop.runtime.web

import android.webkit.RemoteBrowser
import android.webkit.RemoteEngine
import android.webkit.WebView
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CookieTombstoneAndGateTest {
    private var prevActiveApis: (() -> Set<String>?)? = null
    private var prevApisOfHost: ((String) -> Set<String>)? = null
    private var prevOnClear: (() -> Unit)? = null

    @BeforeTest
    fun setUp() {
        com.lagradost.desktop.runtime.AndroidRuntime.init(java.nio.file.Files.createTempDirectory("cookie-tombstone-test").toFile())
        if (com.lagradost.desktop.runtime.AndroidRuntime.applicationContext == null) {
            com.lagradost.desktop.runtime.AndroidRuntime.startApplication(android.app.Application())
        }
        prevActiveApis = CloudflareGate.activeApis
        prevApisOfHost = CloudflareGate.apisOfHost
        prevOnClear = CloudflareGate.onClearRetryCooldowns
        CloudflareGate.onClearRetryCooldowns = null
        CloudflareGate.clearRetryCooldowns()
        WebCookies.removeAll()
        WebCookies.resetTombstonesForTesting()
    }

    @AfterTest
    fun tearDown() {
        CloudflareGate.onClearRetryCooldowns = null
        CloudflareGate.clearRetryCooldowns()
        prevActiveApis?.let { CloudflareGate.activeApis = it }
        prevApisOfHost?.let { CloudflareGate.apisOfHost = it }
        CloudflareGate.onClearRetryCooldowns = prevOnClear
        WebCookies.removeAll()
        WebCookies.resetTombstonesForTesting()
    }

    @Test
    fun allowsSolvingPolicyIsIndependentOfInUseHost() {
        val host = "background-ext.example.com"
        CloudflareGate.apisOfHost = { if (it == host) setOf("BackgroundExt") else emptySet() }
        CloudflareGate.activeApis = { setOf("OtherExt") }

        assertTrue(CloudflareGate.allowsSolvingPolicy(host), "Policy should allow solving even when extension is not active")
        assertFalse(CloudflareGate.inUseHost(host), "Background extension should not be in use")
        assertFalse(CloudflareGate.allowsSolving(host), "Full allowsSolving must require inUseHost")

        CloudflareGate.markFailed(host)
        assertFalse(CloudflareGate.allowsSolvingPolicy(host), "Failed host must be blocked by policy")

        val hookCalls = AtomicInteger(0)
        CloudflareGate.onClearRetryCooldowns = { hookCalls.incrementAndGet() }
        CloudflareGate.clearRetryCooldowns()

        assertEquals(1, hookCalls.get(), "clearRetryCooldowns must invoke onClearRetryCooldowns hook")
        assertTrue(CloudflareGate.allowsSolvingPolicy(host), "Policy should allow solving again after clearRetryCooldowns")

        CloudflareGate.activeApis = { setOf("BackgroundExt") }
        assertTrue(CloudflareGate.allowsSolving(host), "Full allowsSolving should succeed once extension is active")
    }

    @Test
    fun cancelSolvesThenClearRetryCooldownsIgnoresSubsequentMarkFailed() {
        val host = "reload-race.example.com"
        val cancelCalls = AtomicInteger(0)
        val solve = CloudflareGate.beginSolve(host) { cancelCalls.incrementAndGet() }
        try {
            CloudflareGate.cancelSolves()
            assertEquals(1, cancelCalls.get(), "cancelSolves must invoke solve.cancel()")
            assertTrue(solve.cancelled, "cancelSolves must mark solve.cancelled before invoking cancel()")

            CloudflareGate.clearRetryCooldowns()
            assertTrue(CloudflareGate.allowsSolvingPolicy(host))

            // Stale solve unwinds asynchronously and reports failure
            CloudflareGate.markFailed(solve)
            assertFalse(CloudflareGate.recentlyFailed(host), "Cancelled solve from older epoch must not write failedHosts")
            assertTrue(CloudflareGate.allowsSolvingPolicy(host), "Host must remain solvable after Home Reload")
        } finally {
            CloudflareGate.endSolve(solve)
        }
    }

    @Test
    fun clearRetryCooldownsBlocksStaleEpochMarkFailedWithoutCancel() {
        val host = "epoch-race.example.com"
        val solve = CloudflareGate.beginSolve(host) {}
        try {
            CloudflareGate.clearRetryCooldowns()
            assertFalse(solve.cancelled)

            CloudflareGate.markFailed(solve)
            assertFalse(CloudflareGate.recentlyFailed(host), "Solve from older clearEpoch must not write failedHosts")
            assertTrue(CloudflareGate.allowsSolvingPolicy(host))
        } finally {
            CloudflareGate.endSolve(solve)
        }
    }

    @Test
    fun cancelSolvesKeepsCancelCooldownWithoutEscalatingToFailedHosts() {
        val host = "stop-chip.example.com"
        val solve = CloudflareGate.beginSolve(host) {}
        try {
            CloudflareGate.cancelSolves()
            assertTrue(solve.cancelled)
            assertFalse(CloudflareGate.allowsSolvingPolicy(host), "2-minute cancel cooldown must block immediate retries")
            assertFalse(CloudflareGate.recentlyFailed(host), "cancelSolves alone must not write failedHosts")

            // Unwinding solve reports failure after Stop was clicked
            CloudflareGate.markFailed(solve)
            assertFalse(CloudflareGate.recentlyFailed(host), "Cancelled solve must not escalate to 10-minute failedHosts lockout")
            assertFalse(CloudflareGate.allowsSolvingPolicy(host), "2-minute cancel cooldown must still remain in effect")
        } finally {
            CloudflareGate.endSolve(solve)
        }
    }

    @Test
    fun uncancelledCurrentEpochSolveStillRecordsFailedCooldown() {
        val host = "unattended-timeout.example.com"
        val solve = CloudflareGate.beginSolve(host) {}
        try {
            assertFalse(solve.cancelled)
            CloudflareGate.markFailed(solve)
            assertTrue(CloudflareGate.recentlyFailed(host), "Genuine failure from current epoch must record failedHosts")
            assertFalse(CloudflareGate.allowsSolvingPolicy(host))
        } finally {
            CloudflareGate.endSolve(solve)
        }
    }

    @Test
    fun expiredCookieTombstonesAreTrackedBoundedAndClearedOnNewLiveCookie() {
        val host = "auth.example.com"
        WebCookies.put(WebCookie("sid", "abc", ".example.com", "/", System.currentTimeMillis() + 60_000))
        assertEquals(0, WebCookies.tombstonesForHost(host).size)

        // Expire cookie -> creates tombstone
        WebCookies.put(WebCookie("sid", "", ".example.com", "/", 0L))
        val tombs = WebCookies.tombstonesForHost(host)
        assertEquals(1, tombs.size)
        assertEquals("sid", tombs.first().name)
        assertEquals(0L, tombs.first().expires)

        // Setting a fresh cookie with same key removes the tombstone
        WebCookies.put(WebCookie("sid", "def", ".example.com", "/", System.currentTimeMillis() + 60_000))
        assertEquals(0, WebCookies.tombstonesForHost(host).size)
    }

    @Test
    fun bulkClearGenerationIsConsumedOncePerHost() {
        WebCookies.put(WebCookie("a", "1", "site-a.example.com", "/", null))
        WebCookies.put(WebCookie("b", "2", "site-b.example.com", "/", System.currentTimeMillis() + 60_000))

        assertNull(WebCookies.takeBulkClearForHost("site-a.example.com"))

        WebCookies.removeSessionCookies()
        assertEquals("session", WebCookies.takeBulkClearForHost("site-a.example.com"))
        assertNull(WebCookies.takeBulkClearForHost("site-a.example.com"), "Bulk clear should only be emitted once per host")
        assertEquals("session", WebCookies.takeBulkClearForHost("site-b.example.com"))

        WebCookies.removeAll()
        assertEquals("all", WebCookies.takeBulkClearForHost("site-a.example.com"))
        assertNull(WebCookies.takeBulkClearForHost("site-a.example.com"))
    }

    @Test
    fun remoteEngineCookiesForEmitsBulkClearTombstonesBeforeLiveCookiesForHostOnly() {
        val dummyRemote = object : RemoteBrowser {
            override fun op(op: String, args: JSONObject) {}
            override fun evaluate(script: String, callback: (String?) -> Unit) { callback("null") }
        }
        val prevFactory = android.webkit.RemoteBrowsers.factory
        android.webkit.RemoteBrowsers.factory = object : android.webkit.RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser = dummyRemote
        }
        try {
            val view = WebView(com.lagradost.desktop.runtime.AndroidRuntime.context)
            val engine = view.engine as RemoteEngine

            WebCookies.removeAll()
            WebCookies.put(WebCookie("expired_tok", "", ".target.example.com", "/", 0L))
            WebCookies.put(WebCookie("live_tok", "val123", ".target.example.com", "/", System.currentTimeMillis() + 60_000))
            WebCookies.put(WebCookie("other_tok", "secret", ".other.example.com", "/", System.currentTimeMillis() + 60_000))

            val arr = engine.cookiesFor("https://app.target.example.com/home")
            assertEquals(3, arr.length(), "Expected bulk-clear + expired tombstone + live cookie")

            val first = arr.getJSONObject(0)
            assertEquals("all", first.getString("clear"))
            assertEquals("app.target.example.com", first.getString("domain"))

            val second = arr.getJSONObject(1)
            assertEquals("expired_tok", second.getString("name"))
            assertEquals(0L, second.getLong("expires"))

            val third = arr.getJSONObject(2)
            assertEquals("live_tok", third.getString("name"))
            assertEquals("val123", third.getString("value"))
        } finally {
            android.webkit.RemoteBrowsers.factory = prevFactory
        }
    }

    @Test
    fun remoteEngineLoadDataAtForwardsCookiesWithSameSiteAndFinishedReconcilesWithoutTombstones() {
        val ops = mutableListOf<Pair<String, JSONObject>>()
        val dummyRemote = object : RemoteBrowser {
            override fun op(op: String, args: JSONObject) { ops += op to args }
            override fun evaluate(script: String, callback: (String?) -> Unit) { callback("null") }
        }
        val prevFactory = android.webkit.RemoteBrowsers.factory
        android.webkit.RemoteBrowsers.factory = object : android.webkit.RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser = dummyRemote
        }
        try {
            val view = WebView(com.lagradost.desktop.runtime.AndroidRuntime.context)
            val engine = view.engine as RemoteEngine
            val future = System.currentTimeMillis() + 3_600_000L

            WebCookies.put(WebCookie("embed_sess", "s1", ".embed.example.com", "/", future, secure = true, httpOnly = true, sameSite = "NONE"))
            WebCookies.put(WebCookie("cf_clearance", "stale-pass", ".embed.example.com", "/", future))
            WebCookies.put(WebCookie("unrelated", "keep", "other.example.org", "/", future))
            WebCookies.resetTombstonesForTesting()

            // 1. loadDataAt must include cookiesFor(baseUrl) with sameSite
            engine.loadDataAt("https://player.embed.example.com/frame", "<p>hi</p>", "text/html", "utf-8")
            val loadDataOp = ops.last { it.first == "loadData" }.second
            val sentCookies = loadDataOp.getJSONArray("cookies")
            assertEquals(2, sentCookies.length())
            val sentByName = (0 until sentCookies.length()).associate {
                val o = sentCookies.getJSONObject(it)
                o.getString("name") to o
            }
            assertEquals("NONE", sentByName["embed_sess"]?.getString("sameSite"))
            assertEquals("stale-pass", sentByName["cf_clearance"]?.getString("value"))

            // 2. event("finished") with hosts reconciles cookies: evicts host-deleted cf_clearance, preserves SameSite, and emits NO tombstones
            val finishedPayload = JSONObject()
                .put("url", "https://player.embed.example.com/frame")
                .put("hosts", org.json.JSONArray().put("player.embed.example.com"))
                .put(
                    "cookies",
                    org.json.JSONArray().put(
                        JSONObject()
                            .put("name", "embed_sess")
                            .put("value", "s2")
                            .put("domain", ".embed.example.com")
                            .put("path", "/")
                            .put("expires", future)
                            .put("secure", true)
                            .put("httpOnly", true)
                            .put("sameSite", "NONE"),
                    ),
                )
            engine.event("finished", finishedPayload)

            val remaining = WebCookies.all().associateBy { it.name }
            assertFalse("cf_clearance" in remaining, "Host-deleted cf_clearance must be evicted on finished")
            assertEquals("s2", remaining["embed_sess"]?.value)
            assertEquals("NONE", remaining["embed_sess"]?.sameSite)
            assertEquals("keep", remaining["unrelated"]?.value)

            // Subsequent cookiesFor must not emit a spurious tombstone for cf_clearance
            assertTrue(WebCookies.tombstonesForHost("player.embed.example.com").isEmpty())
            val nextArr = engine.cookiesFor("https://player.embed.example.com/frame")
            assertEquals(1, nextArr.length())
            assertEquals("embed_sess", nextArr.getJSONObject(0).getString("name"))
            assertEquals("NONE", nextArr.getJSONObject(0).getString("sameSite"))
        } finally {
            android.webkit.RemoteBrowsers.factory = prevFactory
        }
    }
}
