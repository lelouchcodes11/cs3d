package com.lagradost.desktop.isolate

import android.webkit.WebView
import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.screens.settings.setPerformanceMode
import kotlinx.coroutines.delay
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
    private lateinit var previousPerformance: PerformanceMode

    @BeforeTest
    fun setUp() {
        previousPerformance = Appearance.performance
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
        Appearance.performance = previousPerformance
        com.lagradost.cloudstream3.utils.ImageLoader.resetActiveModeForTest()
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
        val wvClosedEvent = kotlinx.coroutines.CompletableDeferred<Unit>()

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
                    "wvEvent" -> {
                        if (req.body.path("event").asText() == "closed") wvClosedEvent.complete(Unit)
                        null
                    }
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
            // closeFor() queues an async "closed" wvEvent RPC on wvhost-r1; wait until the worker receives it AND the host clears activeCallCount().
            kotlinx.coroutines.withTimeout(2_000L) { wvClosedEvent.await() }
            val closeDeadline = System.nanoTime() + 2_000_000_000L
            while ((IsolatedHost.rpcOrNull()?.activeCallCount() ?: 0) > 0 && System.nanoTime() < closeDeadline) {
                delay(5)
            }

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

    @Test
    fun resourceBudgetSelectsLowEndVsNormalFromAppearanceLightAndBuildsExpectedFlagsAndLimits() {
        Appearance.performance = PerformanceMode.Light
        assertTrue(Appearance.light)
        val lowEndBudget = IsolatedHost.currentBudget()
        assertEquals(WorkerResourceBudget.lowEnd, lowEndBudget)
        assertEquals(768L * 1024 * 1024, lowEndBudget.jobMemoryLimitBytes)
        assertEquals(60_000L, lowEndBudget.idleTimeoutMs)
        assertEquals(15_000L, lowEndBudget.playbackIdleTimeoutMs)
        assertEquals(2, lowEndBudget.maxReloadConcurrency)
        assertFalse(lowEndBudget.allowPrewarm)
        assertFalse(lowEndBudget.allowCdsTraining)

        Appearance.performance = PerformanceMode.Full
        assertFalse(Appearance.light)
        val normalBudget = IsolatedHost.currentBudget()
        assertEquals(WorkerResourceBudget.PROFILE_NORMAL, normalBudget.profileKey)
        assertEquals(1_536L * 1024 * 1024, normalBudget.jobMemoryLimitBytes)
        assertEquals(300_000L, normalBudget.idleTimeoutMs)
        assertEquals(60_000L, normalBudget.playbackIdleTimeoutMs)
        assertEquals(Runtime.getRuntime().availableProcessors().coerceIn(2, 6), normalBudget.maxReloadConcurrency)
        assertTrue(normalBudget.allowPrewarm)
        assertTrue(normalBudget.allowCdsTraining)

        // Core-count scaling bounds for normal profile
        assertEquals(2, WorkerResourceBudget.normal(availableProcessors = 1).maxReloadConcurrency)
        assertEquals(2, WorkerResourceBudget.normal(availableProcessors = 2).maxReloadConcurrency)
        assertEquals(4, WorkerResourceBudget.normal(availableProcessors = 4).maxReloadConcurrency)
        assertEquals(6, WorkerResourceBudget.normal(availableProcessors = 6).maxReloadConcurrency)
        assertEquals(6, WorkerResourceBudget.normal(availableProcessors = 16).maxReloadConcurrency)

        val dataDir = File(tempDir, "worker")
        val tmpDir = File(dataDir, "tmp")
        val nativeDir = File(tempDir, "native")
        val javaHome = File(tempDir, "jre")
        val classpath = listOf(File(tempDir, "app.jar").absolutePath)

        val lowEndOpts = IsolatedHost.buildWorkerJvmOptions(
            dataDir = dataDir,
            tmpDir = tmpDir,
            nativeDir = nativeDir,
            javaHome = javaHome,
            classpath = classpath,
            budget = lowEndBudget,
            extraJvmArgs = "-Xmx512m,-XX:+PrintFlagsFinal",
        )
        assertTrue(lowEndOpts.containsAll(listOf("-Xms16m", "-Xmx384m", "-XX:MaxMetaspaceSize=192m", "-Xss1m", "-XX:+UseSerialGC", "-XX:MaxHeapFreeRatio=20", "-XX:MinHeapFreeRatio=5")))
        // -Dcloudstream.workerjvm overrides must appear AFTER profile flags so they win
        assertTrue(lowEndOpts.indexOf("-Xmx512m") > lowEndOpts.indexOf("-Xmx384m"), "workerjvm override must follow profile flags")
        assertTrue(lowEndOpts.indexOf("-XX:+PrintFlagsFinal") < lowEndOpts.indexOf("-cp"), "workerjvm override must precede -cp")

        val normalOpts = IsolatedHost.buildWorkerJvmOptions(
            dataDir = dataDir,
            tmpDir = tmpDir,
            nativeDir = nativeDir,
            javaHome = javaHome,
            classpath = classpath,
            budget = normalBudget,
            extraJvmArgs = null,
        )
        assertTrue(normalOpts.containsAll(listOf("-Xms64m", "-Xmx768m", "-XX:MaxMetaspaceSize=384m", "-Xss2m", "-XX:+UseSerialGC", "-XX:MaxHeapFreeRatio=30", "-XX:MinHeapFreeRatio=10")))
    }

    @Test
    fun runtimePerformanceModeTransitionsUpdateIdleTimeoutsImmediatelyAndRespectPropertyOverrides() {
        val prevIdle = System.getProperty("cloudstream.worker.idleMs")
        val prevPlayback = System.getProperty("cloudstream.worker.playbackIdleMs")
        try {
            System.clearProperty("cloudstream.worker.idleMs")
            System.clearProperty("cloudstream.worker.playbackIdleMs")

            setPerformanceMode(PerformanceMode.Full)
            IsolatedHost.onPerformanceModeChanged(Appearance.light)
            assertEquals(300_000L, IsolatedHost.idleTimeoutMs)
            assertEquals(60_000L, IsolatedHost.playbackIdleTimeoutMs)

            // Transition Full -> Light updates idle timeouts immediately
            setPerformanceMode(PerformanceMode.Light)
            assertEquals(60_000L, IsolatedHost.idleTimeoutMs)
            assertEquals(15_000L, IsolatedHost.playbackIdleTimeoutMs)

            val playing = AtomicBoolean(false)
            IsolatedHost.isDirectPlaybackActive = { playing.get() }
            IsolatedHost.isInterceptedPlaybackActive = { false }
            assertEquals(60_000L, IsolatedHost.effectiveIdleTimeoutMs())
            playing.set(true)
            assertEquals(15_000L, IsolatedHost.effectiveIdleTimeoutMs())

            // Transition Light -> Smooth restores normal idle timeouts immediately
            setPerformanceMode(PerformanceMode.Smooth)
            assertEquals(300_000L, IsolatedHost.idleTimeoutMs)
            assertEquals(60_000L, IsolatedHost.playbackIdleTimeoutMs)
            assertEquals(60_000L, IsolatedHost.effectiveIdleTimeoutMs())

            // System property overrides take precedence over low-end budget defaults
            System.setProperty("cloudstream.worker.idleMs", "42000")
            System.setProperty("cloudstream.worker.playbackIdleMs", "7000")
            setPerformanceMode(PerformanceMode.Light)
            assertEquals(42_000L, IsolatedHost.idleTimeoutMs)
            assertEquals(7_000L, IsolatedHost.playbackIdleTimeoutMs)
        } finally {
            if (prevIdle != null) System.setProperty("cloudstream.worker.idleMs", prevIdle) else System.clearProperty("cloudstream.worker.idleMs")
            if (prevPlayback != null) System.setProperty("cloudstream.worker.playbackIdleMs", prevPlayback) else System.clearProperty("cloudstream.worker.playbackIdleMs")
        }
    }

    @Test
    fun lowEndReloadConcurrencyCapsConcurrentLoadPluginCallsToTwo(): Unit = runBlocking {
        val now = AtomicLong(1_000_000L)
        val inFlightReloads = AtomicInteger(0)
        val peakReloadConcurrency = AtomicInteger(0)
        val workerPeers = CopyOnWriteArrayList<RpcPeer>()
        val isReloadPhase = AtomicBoolean(false)

        IsolatedHost.clock = { now.get() }
        IsolatedHost.idleCheckIntervalMs = 0L
        IsolatedHost.budgetProvider = { WorkerResourceBudget.lowEnd }
        IsolatedHost.applyResourceBudget(WorkerResourceBudget.lowEnd)

        IsolatedHost.startWorkerOverride = {
            val (hostPeer, workerPeer) = createPipePair { req ->
                when (req.op) {
                    "loadPlugin" -> {
                        if (isReloadPhase.get()) {
                            val current = inFlightReloads.incrementAndGet()
                            peakReloadConcurrency.updateAndGet { max -> if (current > max) current else max }
                            delay(60L)
                            inFlightReloads.decrementAndGet()
                        }
                        mapper.createObjectNode()
                            .put("loaded", true)
                            .put("hasSettings", false)
                            .also { n ->
                                n.set<com.fasterxml.jackson.databind.JsonNode>("providers", mapper.createArrayNode())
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
            // Register 6 plugins in the worker
            val specs = (1..6).map { i ->
                IsolatedHost.Spec("/tmp/test-reload-$i.cs3", "TestReload$i", "https://example.invalid/$i.cs3")
            }
            for (spec in specs) {
                IsolatedHost.loadPlugin(spec)
            }

            // Evict worker after 61s (> 60s low-end browsing idle TTL)
            now.addAndGet(61_000L)
            assertTrue(IsolatedHost.maybeEvictIdle(), "low-end browsing idle timeout (60s) must evict idle worker")

            // Trigger restart & reload of all 6 plugins under low-end concurrency cap (max 2)
            isReloadPhase.set(true)
            val triggerSpec = IsolatedHost.Spec("/tmp/test-reload-7.cs3", "TestReload7", "https://example.invalid/7.cs3")
            IsolatedHost.loadPlugin(triggerSpec)

            assertTrue(peakReloadConcurrency.get() in 1..2, "low-end reload concurrency must be capped at 2, got ${peakReloadConcurrency.get()}")
        } finally {
            workerPeers.forEach { runCatching { it.close("test done") } }
        }
    }
}
