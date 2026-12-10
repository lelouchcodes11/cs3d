package com.lagradost.desktop.player

import androidx.compose.runtime.snapshots.Snapshot
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.ui.MpvSurfaceView
import com.lagradost.desktop.ui.fluent.Appearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackGovernorTest {
    private lateinit var previousPerformance: PerformanceMode

    @BeforeTest
    fun setUp() {
        previousPerformance = Appearance.performance
        Appearance.performance = PerformanceMode.Full
        PlaybackGovernor.force(0)
        Snapshot.sendApplyNotifications()
    }

    @AfterTest
    fun tearDown() {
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
}
