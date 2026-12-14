package com.lagradost.desktop.player

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.ui.MpvSurfaceView
import com.lagradost.desktop.runtime.ui.VideoFrameStats
import com.lagradost.desktop.ui.fluent.Appearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackGovernorTest {
    private lateinit var previousPerformance: PerformanceMode
    private var previousActivePlayer: MpvPlayer? = null

    private class FakeMpvPlayer(
        val props: MutableMap<String, String?> = mutableMapOf(),
    ) : MpvPlayer() {
        val setCalls: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
        val setThreads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val getThreads: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun getMpvPropertyString(name: String): String? {
            getThreads.add(Thread.currentThread().name)
            return props[name]
        }

        override fun setMpvProperty(name: String, value: String) {
            setThreads.add(Thread.currentThread().name)
            setCalls.add(name to value)
        }
    }

    @BeforeTest
    fun setUp() {
        previousPerformance = Appearance.performance
        previousActivePlayer = MpvPlayer.active
        MpvPlayer.active = null
        Appearance.performance = PerformanceMode.Full
        PlaybackGovernor.force(0)
        Snapshot.sendApplyNotifications()
    }

    @AfterTest
    fun tearDown() {
        MpvPlayer.active = previousActivePlayer
        PlaybackGovernor.force(0)
        Appearance.performance = previousPerformance
        Snapshot.sendApplyNotifications()
    }

    private fun applyGovernor(governor: PlaybackGovernor) {
        val method = PlaybackGovernor::class.java.getDeclaredMethod("apply", MpvPlayer::class.java)
        method.isAccessible = true
        method.invoke(governor, null)
    }

    private fun createSurface(): MpvSurfaceView = MpvSurfaceView(ContextImpl.create())

    private fun publishWindow(surface: MpvSurfaceView, serial: Int, cpuMs: Double, seconds: Double = 5.0) {
        fun setField(name: String, value: Any) {
            val f = VideoFrameStats::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(surface.stats, value)
        }
        setField("windowCpuMs", cpuMs)
        setField("windowSeconds", seconds)
        setField("windowSerial", serial)
    }

    @Test
    fun smoothAllowedReadIsObservedAndInvalidatedOnLevel1Transition() {
        val surface = createSurface()
        val governor = PlaybackGovernor(surface, isPlaying = { true }, onStep = {}, onStillSlow = {})

        val readObjects = mutableSetOf<Any>()
        val initial = Snapshot.observe(readObserver = { readObjects.add(it) }) {
            surface.smoothAllowed
        }
        assertTrue(initial, "smoothAllowed should default to true")
        assertTrue(readObjects.isNotEmpty(), "reading smoothAllowed must register a Compose snapshot read")

        val invalidated = mutableSetOf<Any>()
        val handle = Snapshot.registerApplyObserver { changed, _ -> invalidated.addAll(changed) }
        try {
            PlaybackGovernor.force(1)
            applyGovernor(governor)
            Snapshot.sendApplyNotifications()

            assertFalse(surface.smoothAllowed, "level 1 must disable smoothAllowed")
            assertEquals(0L, surface.qualityCapPixels, "level 1 must not cap resolution")
            assertTrue(
                readObjects.any { it in invalidated },
                "disabling smoothAllowed must invalidate Compose snapshot observers",
            )
        } finally {
            handle.dispose()
        }
    }

    @Test
    fun backgroundIoWriteInvalidatesSnapshotObserversAndLevel0RestoresSmoothAllowed() = runBlocking {
        val surface = createSurface()
        val governor = PlaybackGovernor(surface, isPlaying = { true }, onStep = {}, onStillSlow = {})

        val readObjects = mutableSetOf<Any>()
        Snapshot.observe(readObserver = { readObjects.add(it) }) {
            surface.smoothAllowed
        }
        assertTrue(readObjects.isNotEmpty())

        val invalidated = mutableSetOf<Any>()
        val handle = Snapshot.registerApplyObserver { changed, _ -> invalidated.addAll(changed) }
        try {
            // PlayerSession invokes governor.check() on Dispatchers.IO
            withContext(Dispatchers.IO) {
                PlaybackGovernor.force(1)
                applyGovernor(governor)
            }
            Snapshot.sendApplyNotifications()

            assertFalse(surface.smoothAllowed, "IO-thread transition to level 1 must disable smoothAllowed")
            assertTrue(
                readObjects.any { it in invalidated },
                "IO-thread write to smoothAllowed must invalidate Compose snapshot observers",
            )

            // Resetting to level 0 must restore smoothAllowed and trigger another invalidation
            invalidated.clear()
            withContext(Dispatchers.IO) {
                PlaybackGovernor.force(0)
                applyGovernor(governor)
            }
            Snapshot.sendApplyNotifications()

            assertTrue(surface.smoothAllowed, "force(0) must re-enable smoothAllowed")
            assertEquals(0L, surface.qualityCapPixels)
            assertTrue(
                readObjects.any { it in invalidated },
                "re-enabling smoothAllowed via force(0) must invalidate Compose snapshot observers",
            )
        } finally {
            handle.dispose()
        }
    }

    @Test
    fun levels2And3KeepSmoothDisabledAndPreservePixelCaps() {
        val surface = createSurface()
        val governor = PlaybackGovernor(surface, isPlaying = { true }, onStep = {}, onStillSlow = {})

        PlaybackGovernor.force(2)
        applyGovernor(governor)
        assertFalse(surface.smoothAllowed)
        assertEquals(1_100_000L, surface.qualityCapPixels)

        PlaybackGovernor.force(3)
        applyGovernor(governor)
        assertFalse(surface.smoothAllowed)
        assertEquals(560_000L, surface.qualityCapPixels)
    }

    @Test
    fun steppingUpFrom0To3SetsEachMpvPropertyAtMostOnceOnSameCore() = runBlocking {
        val surface = createSurface()
        val player = FakeMpvPlayer()
        MpvPlayer.active = player
        val governor = PlaybackGovernor(
            surface = surface,
            isPlaying = { true },
            onStep = {},
            onStillSlow = {},
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )

        PlaybackGovernor.force(0)
        governor.check()
        assertEquals(emptyList(), player.setCalls, "attaching at level 0 must not write default mpv options")

        PlaybackGovernor.force(1)
        governor.check()
        assertEquals(listOf("framedrop" to "decoder+vo"), player.setCalls)

        PlaybackGovernor.force(2)
        governor.check()
        assertEquals(
            listOf("framedrop" to "decoder+vo", "vd-lavc-fast" to "yes"),
            player.setCalls,
            "stepping from 1 to 2 must not rewrite framedrop",
        )

        PlaybackGovernor.force(3)
        governor.check()
        assertEquals(
            listOf(
                "framedrop" to "decoder+vo",
                "vd-lavc-fast" to "yes",
                "vd-lavc-skiploopfilter" to "nonref",
            ),
            player.setCalls,
            "stepping from 2 to 3 must not rewrite framedrop or vd-lavc-fast",
        )
    }

    @Test
    fun steppingDownToLevel0RestoresDefaultsOnlyForModifiedProperties() = runBlocking {
        val surface = createSurface()

        // Level 1 -> 0 (also covers exiting Light mode)
        run {
            val player = FakeMpvPlayer()
            MpvPlayer.active = player
            val governor = PlaybackGovernor(
                surface, { true }, {}, {},
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            Appearance.performance = PerformanceMode.Light
            governor.check()
            assertEquals(listOf("framedrop" to "decoder+vo"), player.setCalls)
            assertFalse(surface.smoothAllowed)

            player.setCalls.clear()
            Appearance.performance = PerformanceMode.Full
            governor.check()
            assertEquals(listOf("framedrop" to "vo"), player.setCalls)
            assertTrue(surface.smoothAllowed)
        }

        // Level 2 -> 0
        run {
            val player = FakeMpvPlayer()
            MpvPlayer.active = player
            val governor = PlaybackGovernor(
                surface, { true }, {}, {},
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            PlaybackGovernor.force(2)
            governor.check()
            assertEquals(listOf("framedrop" to "decoder+vo", "vd-lavc-fast" to "yes"), player.setCalls)

            player.setCalls.clear()
            PlaybackGovernor.force(0)
            governor.check()
            assertEquals(listOf("framedrop" to "vo", "vd-lavc-fast" to "no"), player.setCalls)
        }

        // Level 3 -> 0
        run {
            val player = FakeMpvPlayer()
            MpvPlayer.active = player
            val governor = PlaybackGovernor(
                surface, { true }, {}, {},
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            PlaybackGovernor.force(3)
            governor.check()
            assertEquals(
                listOf("framedrop" to "decoder+vo", "vd-lavc-fast" to "yes", "vd-lavc-skiploopfilter" to "nonref"),
                player.setCalls,
            )

            player.setCalls.clear()
            PlaybackGovernor.force(0)
            governor.check()
            assertEquals(
                listOf("framedrop" to "vo", "vd-lavc-fast" to "no", "vd-lavc-skiploopfilter" to "default"),
                player.setCalls,
            )
        }
    }

    @Test
    fun newCoreAtLevel0MakesZeroMpvCallsAndAtHigherLevelAppliesOnlyActiveProperties() = runBlocking {
        val surface = createSurface()
        val governor = PlaybackGovernor(
            surface, { true }, {}, {},
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val coreA = FakeMpvPlayer()
        MpvPlayer.active = coreA
        PlaybackGovernor.force(0)
        governor.check()
        assertEquals(emptyList(), coreA.setCalls)

        val coreB = FakeMpvPlayer()
        MpvPlayer.active = coreB
        governor.check()
        assertEquals(emptyList(), coreB.setCalls, "attaching a new core at level 0 must make zero setMpvProperty calls")

        PlaybackGovernor.force(2)
        val coreC = FakeMpvPlayer()
        MpvPlayer.active = coreC
        governor.check()
        assertEquals(
            listOf("framedrop" to "decoder+vo", "vd-lavc-fast" to "yes"),
            coreC.setCalls,
            "attaching a new core at level 2 must apply only level 1-2 properties",
        )

        PlaybackGovernor.force(1)
        val coreD = FakeMpvPlayer()
        MpvPlayer.active = coreD
        governor.check()
        assertEquals(
            listOf("framedrop" to "decoder+vo"),
            coreD.setCalls,
            "attaching a new core at level 1 must reset tracked map and apply only framedrop",
        )
    }

    @Test
    fun checkMarshalsUiStateAndCallbacksToMainThreadAndMpvIoToIoThread() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "gov-test-main") }
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "gov-test-io") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val surface = createSurface()
            val player = FakeMpvPlayer(
                mutableMapOf(
                    "frame-drop-count" to "0",
                    "decoder-frame-drop-count" to "0",
                    "container-fps" to "24",
                    "paused-for-cache" to "no",
                ),
            )
            MpvPlayer.active = player

            val isPlayingThreads = Collections.synchronizedList(mutableListOf<String>())
            val onStepThreads = Collections.synchronizedList(mutableListOf<String>())
            val smoothWriteThreads = Collections.synchronizedList(mutableListOf<String>())
            val hudState = mutableStateOf<String?>(null)
            val steps = Collections.synchronizedList(mutableListOf<Int>())

            val readObjects = mutableSetOf<Any>()
            Snapshot.observe(readObserver = { readObjects.add(it) }) {
                surface.smoothAllowed
            }
            val invalidated = Collections.synchronizedSet(mutableSetOf<Any>())
            val applyHandle = Snapshot.registerApplyObserver { changed, _ -> invalidated.addAll(changed) }
            val writeHandle = Snapshot.registerGlobalWriteObserver { written ->
                if (written in readObjects) smoothWriteThreads.add(Thread.currentThread().name)
            }

            try {
                val governor = PlaybackGovernor(
                    surface = surface,
                    isPlaying = {
                        isPlayingThreads.add(Thread.currentThread().name)
                        true
                    },
                    onStep = { step ->
                        onStepThreads.add(Thread.currentThread().name)
                        hudState.value = "step-$step"
                        steps.add(step)
                    },
                    onStillSlow = {},
                    mainDispatcher = mainDispatcher,
                    ioDispatcher = ioDispatcher,
                )

                // Even if check() is invoked from Dispatchers.IO, UI work must stay on mainDispatcher and mpv I/O on ioDispatcher.
                withContext(Dispatchers.IO) {
                    // Window 1: establishes baseline lastDropped
                    publishWindow(surface, serial = 1, cpuMs = 35.0)
                    governor.check()

                    // Window 2: first slow window (heavy CPU: 35 ms > 41.67 ms * 0.70)
                    publishWindow(surface, serial = 2, cpuMs = 35.0)
                    governor.check()

                    // Window 3: second slow window -> triggers step 0 -> 1
                    publishWindow(surface, serial = 3, cpuMs = 35.0)
                    governor.check()
                }
                Snapshot.sendApplyNotifications()

                assertEquals(listOf(1), steps)
                assertEquals("step-1", hudState.value)
                assertFalse(surface.smoothAllowed)
                assertEquals(listOf("framedrop" to "decoder+vo"), player.setCalls)
                assertTrue(readObjects.any { it in invalidated }, "smoothAllowed write must invalidate Compose snapshot observers")

                assertTrue(isPlayingThreads.isNotEmpty())
                assertTrue(isPlayingThreads.all { it.startsWith("gov-test-main") }, "isPlaying threads: $isPlayingThreads")
                assertTrue(onStepThreads.isNotEmpty())
                assertTrue(onStepThreads.all { it.startsWith("gov-test-main") }, "onStep threads: $onStepThreads")
                assertTrue(smoothWriteThreads.isNotEmpty())
                assertTrue(smoothWriteThreads.all { it.startsWith("gov-test-main") }, "smoothAllowed write threads: $smoothWriteThreads")
                assertTrue(player.getThreads.isNotEmpty())
                assertTrue(player.getThreads.all { it.startsWith("gov-test-io") }, "getMpvPropertyString threads: ${player.getThreads}")
                assertTrue(player.setThreads.isNotEmpty())
                assertTrue(player.setThreads.all { it.startsWith("gov-test-io") }, "setMpvProperty threads: ${player.setThreads}")
            } finally {
                applyHandle.dispose()
                writeHandle.dispose()
            }
        } finally {
            mainExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun nativeGpuCoreStepsDownUpscalerAfterTwoConsecutiveSlowWindowsAndRaisesLevel() = runBlocking {
        val prevUpscaler = Appearance.upscaler
        val prevApi = com.lagradost.desktop.platform.Graphics.api
        val prevFellBack = com.lagradost.desktop.platform.Graphics.fellBack
        val prevNote = com.lagradost.desktop.platform.Graphics.note
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "gov-gpu-main") }
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "gov-gpu-io") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            Appearance.performance = PerformanceMode.Full
            Appearance.upscaler = com.lagradost.desktop.ui.fluent.Upscaler.Anime4kAHq
            PlaybackGovernor.force(0)

            val surface = createSurface()
            val player = FakeMpvPlayer(
                mutableMapOf(
                    "frame-drop-count" to "0",
                    "decoder-frame-drop-count" to "0",
                    "container-fps" to "24",
                    "paused-for-cache" to "no",
                ),
            ).apply { native = true }
            MpvPlayer.active = player

            var nowNs = 1_000_000_000L
            val upscalerSteps = Collections.synchronizedList(mutableListOf<com.lagradost.desktop.ui.fluent.Upscaler>())
            val upscalerStepThreads = Collections.synchronizedList(mutableListOf<String>())
            var stillSlowCalls = 0

            val governor = PlaybackGovernor(
                surface = surface,
                isPlaying = { true },
                onStep = {},
                onStillSlow = { stillSlowCalls++ },
                mainDispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher,
                onUpscalerStep = { mode ->
                    upscalerStepThreads.add(Thread.currentThread().name)
                    upscalerSteps.add(mode)
                },
                clockNs = { nowNs },
            )

            // Helper to run baseline + 2 slow 5s windows (30 dropped frames in 5s at 24fps = 25% > 10%)
            var totalDropped = 0L
            suspend fun triggerSlowPair() {
                // Baseline sample
                player.props["frame-drop-count"] = totalDropped.toString()
                governor.check()

                // First slow window (+5s, +30 drops)
                nowNs += 5_000_000_000L
                totalDropped += 30L
                player.props["frame-drop-count"] = totalDropped.toString()
                governor.check()

                // Second consecutive slow window (+5s, +30 drops) -> triggers step-down
                nowNs += 5_000_000_000L
                totalDropped += 30L
                player.props["frame-drop-count"] = totalDropped.toString()
                governor.check()
            }

            triggerSlowPair()
            assertEquals(listOf(com.lagradost.desktop.ui.fluent.Upscaler.Anime4kA), upscalerSteps)
            assertEquals(1, PlaybackGovernor.level)
            assertTrue(PlaybackGovernor.isOverloaded)
            assertEquals(com.lagradost.desktop.ui.fluent.Upscaler.Anime4kA, PlaybackGovernor.upscalerCap)
            assertEquals(
                com.lagradost.desktop.ui.fluent.Upscaler.Anime4kAHq,
                Appearance.upscaler,
                "Governor step-down must never mutate saved Appearance.upscaler",
            )
            assertTrue(player.setCalls.any { it.first == "glsl-shaders" }, "applyUpscaler must update mpv properties")

            triggerSlowPair()
            assertEquals(
                listOf(
                    com.lagradost.desktop.ui.fluent.Upscaler.Anime4kA,
                    com.lagradost.desktop.ui.fluent.Upscaler.Fsr,
                ),
                upscalerSteps,
            )
            assertEquals(2, PlaybackGovernor.level)

            triggerSlowPair()
            assertEquals(com.lagradost.desktop.ui.fluent.Upscaler.Sharp, PlaybackGovernor.upscalerCap)
            assertEquals(3, PlaybackGovernor.level)

            triggerSlowPair()
            assertEquals(com.lagradost.desktop.ui.fluent.Upscaler.Off, PlaybackGovernor.upscalerCap)
            assertEquals(0, stillSlowCalls, "Native GPU core must not show software-only 'Use the GPU player' dialog")
            assertTrue(upscalerStepThreads.all { it.startsWith("gov-gpu-main") }, "onUpscalerStep must run on mainDispatcher")
            assertTrue(player.setThreads.all { it.startsWith("gov-gpu-io") }, "applyUpscaler/applyMpv must run on ioDispatcher")
        } finally {
            Appearance.upscaler = prevUpscaler
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
            mainExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun nativeGpuCoreSkipsMeasurementWhenPausedOrPausedForCache() = runBlocking {
        val prevUpscaler = Appearance.upscaler
        try {
            Appearance.performance = PerformanceMode.Full
            Appearance.upscaler = com.lagradost.desktop.ui.fluent.Upscaler.Anime4kA
            PlaybackGovernor.force(0)

            val surface = createSurface()
            val player = FakeMpvPlayer(
                mutableMapOf(
                    "frame-drop-count" to "0",
                    "decoder-frame-drop-count" to "0",
                    "container-fps" to "24",
                    "paused-for-cache" to "yes",
                ),
            ).apply { native = true }
            MpvPlayer.active = player

            var nowNs = 1_000_000_000L
            var playing = true
            val steps = mutableListOf<com.lagradost.desktop.ui.fluent.Upscaler>()
            val governor = PlaybackGovernor(
                surface = surface,
                isPlaying = { playing },
                onStep = {},
                onStillSlow = {},
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                onUpscalerStep = { steps.add(it) },
                clockNs = { nowNs },
            )

            // Network stall (paused-for-cache=yes) must not trigger step-down even with high drop counts
            governor.check()
            nowNs += 5_000_000_000L
            player.props["frame-drop-count"] = "50"
            governor.check()
            nowNs += 5_000_000_000L
            player.props["frame-drop-count"] = "100"
            governor.check()
            assertEquals(emptyList(), steps)
            assertEquals(0, PlaybackGovernor.level)
            assertEquals(null, PlaybackGovernor.upscalerCap)

            // Paused playback must also skip evaluation
            player.props["paused-for-cache"] = "no"
            playing = false
            nowNs += 5_000_000_000L
            player.props["frame-drop-count"] = "150"
            governor.check()
            nowNs += 5_000_000_000L
            player.props["frame-drop-count"] = "200"
            governor.check()
            assertEquals(emptyList(), steps)
            assertEquals(0, PlaybackGovernor.level)
        } finally {
            Appearance.upscaler = prevUpscaler
        }
    }

    @Test
    fun safeGraphicsAndFallbackEnforceMinimumGovernorLevel1AndDisableSmoothMotion() = runBlocking {
        val prevApi = com.lagradost.desktop.platform.Graphics.api
        val prevFellBack = com.lagradost.desktop.platform.Graphics.fellBack
        val prevNote = com.lagradost.desktop.platform.Graphics.note
        try {
            Appearance.performance = PerformanceMode.Full
            PlaybackGovernor.force(0)

            for ((api, fellBack) in listOf("SOFTWARE_FAST" to false, "OPENGL" to true)) {
                com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(api, didFallBack = fellBack)
                assertTrue(PlaybackGovernor.level >= 1, "Expected PlaybackGovernor.level >= 1 for $api (fellBack=$fellBack)")
                assertTrue(PlaybackGovernor.isOverloaded)

                val surface = createSurface()
                val player = FakeMpvPlayer()
                MpvPlayer.active = player
                val governor = PlaybackGovernor(
                    surface = surface,
                    isPlaying = { true },
                    onStep = {},
                    onStillSlow = {},
                    mainDispatcher = Dispatchers.Unconfined,
                    ioDispatcher = Dispatchers.Unconfined,
                )

                governor.check()
                assertFalse(surface.smoothAllowed, "Safe graphics must disable surface.smoothAllowed")
                assertEquals(
                    listOf("framedrop" to "decoder+vo", "vd-lavc-fast" to "yes"),
                    player.setCalls,
                    "Safe graphics must apply framedrop=decoder+vo and proactive vd-lavc-fast=yes",
                )
            }

            // Recovering to normal Direct3D returns floor to 0
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            PlaybackGovernor.force(0)
            assertEquals(0, PlaybackGovernor.level)
        } finally {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }

    @Test
    fun restrictedGraphicsFloorsLevelDisablesSmoothAndAppliesProactivePixelCapImmediately() = runBlocking {
        val prevApi = com.lagradost.desktop.platform.Graphics.api
        val prevFellBack = com.lagradost.desktop.platform.Graphics.fellBack
        val prevNote = com.lagradost.desktop.platform.Graphics.note
        try {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
            Appearance.performance = PerformanceMode.Full
            PlaybackGovernor.force(0)

            assertEquals(1, PlaybackGovernor.level, "Graphics.policy.restricted must floor governor level to 1")
            assertTrue(PlaybackGovernor.isOverloaded)

            val surface = createSurface()
            // Proactive surface policy applies immediately upon PlaybackGovernor construction without waiting 10-15s
            val governor = PlaybackGovernor(
                surface = surface,
                isPlaying = { true },
                onStep = {},
                onStillSlow = {},
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            assertFalse(surface.smoothAllowed, "restricted graphics must immediately disable smoothAllowed")
            assertEquals(
                SoftwarePlaybackPolicy.PROACTIVE_QUALITY_CAP_PIXELS,
                surface.qualityCapPixels,
                "restricted graphics must immediately apply proactive pixel cap",
            )

            // When MpvPlayer already applied proactive options before mpv_initialize, governor must not re-write them
            val preconfigured = FakeMpvPlayer().apply {
                initialGovernorMpvOptions = mapOf("framedrop" to "decoder+vo", "vd-lavc-fast" to "yes")
            }
            MpvPlayer.active = preconfigured
            governor.check()
            assertEquals(
                emptyList(),
                preconfigured.setCalls,
                "governor must not rewrite decoder options already set before mpv_initialize",
            )

            // Reactive step-down to level 3 still tightens pixel cap and enables skiploopfilter
            PlaybackGovernor.force(3)
            governor.check()
            assertEquals(SoftwarePlaybackPolicy.LEVEL_3_QUALITY_CAP_PIXELS, surface.qualityCapPixels)
            assertEquals(listOf("vd-lavc-skiploopfilter" to "nonref"), preconfigured.setCalls)
        } finally {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }
}
