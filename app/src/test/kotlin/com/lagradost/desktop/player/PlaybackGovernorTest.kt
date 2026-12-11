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
}
