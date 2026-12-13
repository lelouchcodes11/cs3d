package com.lagradost.desktop.isolate

import android.webkit.WebView
import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IsolatedHostOptimizationTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("isohost-opt", "").also {
            it.delete()
            it.mkdirs()
            it.deleteOnExit()
        }
        if (!AndroidRuntime.isInitialized || ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
        }
        IsolatedHost.resetIdleStateForTest()
        tempDir = File.createTempFile("isohost-test", "").also {
            it.delete()
            it.mkdirs()
        }
    }

    @AfterTest
    fun tearDown() {
        RemoteBrowserHost.closeFor(null)
        IsolatedHost.resetIdleStateForTest()
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    @Test
    fun settingsCheckHandlesHashCollisionsAndInvalidationDuringSend() = runBlocking {
        var now = 0L
        val sync = IsolatedHost.SettingsSync { now }
        var value = "Aa"
        var snapshots = 0
        val received = mutableListOf<String>()
        suspend fun check() = sync.sync({
            snapshots++
            mapper.createObjectNode().apply { putObject("store").put("theme", value) }
        }) { delta ->
            received += delta.path("store").path("theme").asText()
            if (value == "BB") sync.invalidate()
        }
        check()
        check()
        assertEquals(1, snapshots)
        now += 2_000_000_000L
        check()
        assertEquals(listOf("Aa"), received)
        // Aa and BB have identical Java String hashes, including when embedded in the same JSON.
        value = "BB"
        now += 2_000_000_000L
        check()
        value = "changed while sending"
        check()
        assertEquals(listOf("Aa", "BB", value), received)
    }

    @Test
    fun nativeStagingSkipsUnchangedFilesAndRecopiesChangedOrMissingFiles() {
        val nativeDir = File(tempDir, "native")
        val openCounts = LinkedHashMap<String, AtomicInteger>()
        var payloadA = "jna-binary-v1".toByteArray()
        var payloadB = "skiko-binary-v1".toByteArray()
        var sigA = "jar:${payloadA.size}:111:1000"
        var sigB = "jar:${payloadB.size}:222:1000"

        fun sources() = listOf(
            IsolatedHost.NativeSource("jnidispatch.dll", payloadA.size.toLong(), sigA) {
                openCounts.getOrPut("jnidispatch.dll") { AtomicInteger() }.incrementAndGet()
                ByteArrayInputStream(payloadA)
            },
            IsolatedHost.NativeSource("skiko-windows-x64.dll", payloadB.size.toLong(), sigB) {
                openCounts.getOrPut("skiko-windows-x64.dll") { AtomicInteger() }.incrementAndGet()
                ByteArrayInputStream(payloadB)
            },
        )

        // First launch: both files are staged
        val firstCopied = IsolatedHost.stageNativeSources(nativeDir, sources())
        assertEquals(setOf("jnidispatch.dll", "skiko-windows-x64.dll"), firstCopied)
        assertEquals(1, openCounts["jnidispatch.dll"]?.get())
        assertEquals(1, openCounts["skiko-windows-x64.dll"]?.get())

        // Second launch with unchanged metadata: zero files copied, zero streams opened
        val secondCopied = IsolatedHost.stageNativeSources(nativeDir, sources())
        assertTrue(secondCopied.isEmpty(), "unchanged native files must not be copied again")
        assertEquals(1, openCounts["jnidispatch.dll"]?.get(), "unchanged file stream must not be opened")
        assertEquals(1, openCounts["skiko-windows-x64.dll"]?.get(), "unchanged file stream must not be opened")

        // Delete one staged file: only that file is re-copied
        assertTrue(File(nativeDir, "skiko-windows-x64.dll").delete())
        val afterDelete = IsolatedHost.stageNativeSources(nativeDir, sources())
        assertEquals(setOf("skiko-windows-x64.dll"), afterDelete)
        assertEquals(1, openCounts["jnidispatch.dll"]?.get())
        assertEquals(2, openCounts["skiko-windows-x64.dll"]?.get())

        // Update signature (same length, different CRC): re-copies updated file only
        payloadA = "jna-binary-v2".toByteArray()
        sigA = "jar:${payloadA.size}:999:2000"
        val afterUpdate = IsolatedHost.stageNativeSources(nativeDir, sources())
        assertEquals(setOf("jnidispatch.dll"), afterUpdate)
        assertEquals("jna-binary-v2", File(nativeDir, "jnidispatch.dll").readText())
        assertEquals(2, openCounts["jnidispatch.dll"]?.get())
        assertEquals(2, openCounts["skiko-windows-x64.dll"]?.get())
    }

    @Test
    fun aclDeduplicationGroupsAppOwnedLibraryJarsAndFallsBackOnBrokenInheritance() {
        val javaHome = File(tempDir, "jre").also { it.mkdirs() }
        val appLib = File(tempDir, "install/lib").also { it.mkdirs() }
        val externalDir = File(tempDir, "external").also { it.mkdirs() }

        val appJars = (1..20).map { i -> File(appLib, "dep-$i.jar").also { it.writeText("jar$i") } }
        val externalJar = File(externalDir, "ext.jar").also { it.writeText("ext") }
        val classpath = appJars.map { it.absolutePath } + externalJar.absolutePath

        val granted = LinkedHashSet<File>()
        val hasAccessCalls = ArrayList<File>()
        val grantCalls = ArrayList<File>()

        // Simulate NTFS inheritance: granting a directory grants read access to its children
        fun simHasAccess(f: File, write: Boolean): Boolean {
            hasAccessCalls += f
            val c = f.canonicalFile
            return granted.any { g -> c == g || c.toPath().startsWith(g.toPath()) }
        }

        fun simGrant(f: File, write: Boolean): Boolean {
            grantCalls += f
            granted += f.canonicalFile
            return true
        }

        IsolatedHost.ensureReadableAccess(
            javaHome = javaHome,
            classpath = classpath,
            appOwnedRoots = setOf(javaHome.canonicalFile, File(tempDir, "install").canonicalFile),
            hasAccess = ::simHasAccess,
            grant = ::simGrant,
            onWarn = {},
        )

        // Expected: javaHome + appLib dir + 1 sentinel JAR + externalJar = 4 hasAccess calls (not 22!)
        assertEquals(4, hasAccessCalls.size, "should check javaHome, appLib dir, 1 sentinel JAR, and externalJar; got $hasAccessCalls")
        assertTrue(appLib.canonicalFile in granted, "appLib directory should be granted read access")
        assertFalse(externalDir.canonicalFile in granted, "external directory outside app-owned roots must not be granted directory-wide")
        assertTrue(externalJar.canonicalFile in granted, "external JAR should be granted individually")

        // Now simulate broken ACL inheritance: dir is granted, but sentinel hasAccess returns false -> falls back to per-JAR
        val brokenHasAccessCalls = ArrayList<File>()
        val brokenGrantCalls = ArrayList<File>()
        val directGrants = LinkedHashSet<File>()
        IsolatedHost.ensureReadableAccess(
            javaHome = javaHome,
            classpath = appJars.take(4).map { it.absolutePath },
            appOwnedRoots = setOf(javaHome.canonicalFile, File(tempDir, "install").canonicalFile),
            hasAccess = { f, _ ->
                brokenHasAccessCalls += f
                f.canonicalFile in directGrants
            },
            grant = { f, _ ->
                brokenGrantCalls += f
                directGrants += f.canonicalFile
                true
            },
            onWarn = {},
        )
        assertTrue(
            appJars.take(4).all { it.canonicalFile in directGrants },
            "when sentinel lacks inherited access, every JAR in the directory must be granted individually",
        )
    }

    private fun createPipePair(workerServe: suspend (RpcPeer.Incoming) -> com.fasterxml.jackson.databind.JsonNode?): Pair<RpcPeer, RpcPeer> {
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        val workerPeer = RpcPeer("test-worker", hostToWorkerIn, workerToHostOut, serve = workerServe)
        val hostPeer = RpcPeer("test-host", workerToHostIn, hostToWorkerOut) { null }
        workerPeer.start()
        hostPeer.start()
        return hostPeer to workerPeer
    }

    @Test
    fun idleEvictionRespectsAllActiveGatesUsesShorterPlaybackTimeoutAndRecoversTransparently(): Unit = runBlocking {
        val now = AtomicLong(1_000_000L)
        val playing = AtomicBoolean(false)
        val interceptedPlayback = AtomicBoolean(false)
        val starts = AtomicInteger(0)
        val reloadedPaths = CopyOnWriteArrayList<String>()
        val workerPeers = CopyOnWriteArrayList<RpcPeer>()

        IsolatedHost.clock = { now.get() }
        IsolatedHost.idleTimeoutMs = 300_000L
        IsolatedHost.playbackIdleTimeoutMs = 60_000L
        IsolatedHost.idleCheckIntervalMs = 0L // drive maybeEvictIdle() deterministically
        IsolatedHost.isDirectPlaybackActive = { playing.get() && !interceptedPlayback.get() }
        IsolatedHost.isInterceptedPlaybackActive = { interceptedPlayback.get() }

        IsolatedHost.startWorkerOverride = {
            starts.incrementAndGet()
            val (hostPeer, workerPeer) = createPipePair { req ->
                when (req.op) {
                    "loadPlugin" -> {
                        val path = req.body.get("path").asText()
                        reloadedPaths += path
                        mapper.createObjectNode()
                            .put("loaded", true)
                            .put("hasSettings", false)
                            .also { n ->
                                n.set<com.fasterxml.jackson.databind.JsonNode>(
                                    "providers",
                                    mapper.createArrayNode().add(
                                        mapper.createObjectNode()
                                            .put("name", "TestProvider")
                                            .put("mainUrl", "https://example.invalid")
                                            .put("lang", "en")
                                            .put("hasMainPage", false)
                                            .put("hasQuickSearch", false)
                                            .put("usesWebView", false)
                                            .put("instantLinkLoading", false)
                                            .put("hasChromecastSupport", false)
                                            .put("hasDownloadSupport", false)
                                            .put("vpn", "None")
                                            .put("providerType", "DirectProvider")
                                            .put("hasInterceptor", false)
                                            .put("hasVerifier", false)
                                            .put("canBeOverridden", true)
                                            .also { p ->
                                                p.set<com.fasterxml.jackson.databind.JsonNode>("types", mapper.createArrayNode().add("Movie"))
                                                p.set<com.fasterxml.jackson.databind.JsonNode>("syncNames", mapper.createArrayNode())
                                                p.set<com.fasterxml.jackson.databind.JsonNode>("mainPage", mapper.createArrayNode())
                                            },
                                    ),
                                )
                                n.set<com.fasterxml.jackson.databind.JsonNode>("extractors", mapper.createArrayNode())
                            }
                    }
                    "search" -> mapper.createObjectNode()
                        .put("hasNext", false)
                        .also { n -> n.set<com.fasterxml.jackson.databind.JsonNode>("items", mapper.createArrayNode()) }
                    else -> null
                }
            }
            workerPeers += workerPeer
            hostPeer
        }

        try {
            val spec = IsolatedHost.Spec("/tmp/test-evict.cs3", "TestEvict", "https://example.invalid/test.cs3")
            val loaded = IsolatedHost.loadPlugin(spec) as IsolatedHost.Loaded.Providers
            assertEquals(1, starts.get())
            assertEquals(1, loaded.providers.size)
            val remoteApi = RemoteMainAPI(loaded.providers.first())

            // Advance past general idle timeout (300s) and verify each gate blocks eviction
            now.addAndGet(400_000L)

            IsolatedHost.onInterceptorOpened(42L)
            assertFalse(IsolatedHost.isIdleEligible(), "active interceptor stream must block eviction")
            assertFalse(IsolatedHost.maybeEvictIdle())
            IsolatedHost.onInterceptorClosed(42L)

            IsolatedHost.onVerifierStarted("ver-1")
            assertFalse(IsolatedHost.isIdleEligible(), "active verifier job must block eviction")
            assertFalse(IsolatedHost.maybeEvictIdle())
            IsolatedHost.onVerifierStopped("ver-1")

            IsolatedHost.beginPrepare()
            assertFalse(IsolatedHost.isIdleEligible(), "active prepareUpdate must block eviction")
            assertFalse(IsolatedHost.maybeEvictIdle())
            IsolatedHost.endPrepare()

            val fakeView = WebView(AndroidRuntime.context)
            val fakeDialog = CheckDialog(AndroidRuntime.context, "Test", { null })
            RemoteBrowserHost.registerPageForTest("r1", spec.path, fakeView, fakeDialog)
            assertFalse(IsolatedHost.isIdleEligible(), "active RemoteBrowserHost page must block eviction")
            assertFalse(IsolatedHost.maybeEvictIdle())
            RemoteBrowserHost.closeFor(spec.path)

            // Active RemoteInterceptor playback session must block eviction past both 65s and 400s even when
            // activeInterceptorStreams is empty (buffered playback or paused playback between HTTP requests).
            interceptedPlayback.set(true)
            playing.set(true)
            now.addAndGet(65_000L)
            assertEquals(300_000L, IsolatedHost.effectiveIdleTimeoutMs(), "intercepted playback must not select shorter direct-playback timeout")
            assertFalse(IsolatedHost.isIdleEligible(), "active RemoteInterceptor playback session must block eviction at 65s")
            assertFalse(IsolatedHost.maybeEvictIdle(), "should not evict at 65s during buffered intercepted playback")

            now.addAndGet(400_000L)
            assertFalse(IsolatedHost.isIdleEligible(), "active RemoteInterceptor playback session must block eviction past 400s")
            assertFalse(IsolatedHost.maybeEvictIdle(), "should not evict past 400s during active intercepted playback")

            // Paused intercepted playback must also keep the worker alive.
            playing.set(false)
            assertFalse(IsolatedHost.isIdleEligible(), "paused RemoteInterceptor playback session must block eviction")
            assertFalse(IsolatedHost.maybeEvictIdle(), "should not evict when intercepted playback is paused")

            // Ending intercepted playback touches activity and restores normal idle/direct-playback eviction.
            interceptedPlayback.set(false)
            IsolatedHost.touchActivity()
            assertTrue(IsolatedHost.isIdleEligible(), "worker must become idle-eligible once intercepted playback ends")

            // During direct playback, 65s (> 60s playback timeout, < 300s general timeout) must evict
            playing.set(false)
            now.addAndGet(65_000L)
            assertFalse(IsolatedHost.maybeEvictIdle(), "should not evict before 300s when not playing")

            playing.set(true)
            assertEquals(60_000L, IsolatedHost.effectiveIdleTimeoutMs(), "direct playback must select shorter playback timeout")
            assertTrue(IsolatedHost.maybeEvictIdle(), "should evict after 65s during direct playback")
            assertEquals(null, IsolatedHost.rpcOrNull(), "evicted worker peer must be cleared")

            // Transparent recovery: subsequent RemoteMainAPI.search() restarts worker and reloads spec
            val searchResult = remoteApi.search("hello", 1)
            assertNotNull(searchResult, "RemoteMainAPI call after idle eviction must succeed seamlessly")
            assertEquals(2, starts.get(), "worker must be restarted transparently")
            assertEquals(2, reloadedPaths.count { it == spec.path }, "loaded spec must be reloaded after eviction")
            assertNotNull(IsolatedHost.rpcOrNull(), "restarted worker peer must be active")
        } finally {
            workerPeers.forEach { runCatching { it.close("test done") } }
        }
    }
}
