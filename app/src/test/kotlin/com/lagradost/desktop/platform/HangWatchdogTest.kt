package com.lagradost.desktop.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HangWatchdogTest {

    @Test
    fun sub8sJankSamplesCachedEdtWithoutDuplicateProbesOrFullDump() {
        var now = 10_000L
        val postedProbes = mutableListOf<() -> Unit>()
        val sampledThreads = mutableListOf<Thread?>()
        val jankLogs = mutableListOf<Triple<Long, String, String>>()
        val hangDumps = mutableListOf<Long>()

        val monitor = HangWatchdog.WatchdogMonitor(
            jankThresholdMs = 700L,
            hangThresholdMs = 8_000L,
            idleIntervalMs = 500L,
            overdueIntervalMs = 200L,
            clock = { now },
            postProbe = { postedProbes += it },
            sampleEdtStack = { t ->
                sampledThreads += t
                "frame@${now}"
            },
            onLogJank = { dur, first, last -> jankLogs += Triple(dur, first, last) },
            onDumpHang = { stuck -> hangDumps += stuck },
        )

        // Initial responsive tick caches EDT thread
        val firstSleep = monitor.prepareTick()
        assertEquals(500L, firstSleep, "Responsive standard tick should use 500 ms idle interval")
        assertEquals(1, postedProbes.size)
        val edtThread = Thread.currentThread()
        postedProbes.removeAt(0).invoke() // EDT responds
        now += 500L
        monitor.onAfterSleep(10_000L, now)
        assertEquals(edtThread, monitor.edt)
        assertTrue(sampledThreads.isEmpty())
        assertTrue(hangDumps.isEmpty())

        // EDT stalls: post probe at t=10_500, do NOT answer it
        val stallStart = now
        assertEquals(500L, monitor.prepareTick())
        assertEquals(1, postedProbes.size)
        now += 500L // t=11_000 (stuck=500 < 700)
        monitor.onAfterSleep(stallStart, now)
        assertTrue(sampledThreads.isEmpty(), "Should not sample below jank threshold")

        // Next tick: probe is still pending -> no duplicate probe, tightens to 200 ms
        assertEquals(200L, monitor.prepareTick(), "Overdue probe should tighten poll interval to 200 ms")
        assertEquals(1, postedProbes.size, "Must not enqueue duplicate probe while previous probe is pending")
        val before2 = now
        now += 200L // t=11_200 (stuck=700 >= 700)
        monitor.onAfterSleep(before2, now)
        assertEquals(1, sampledThreads.size, "Should sample cached EDT stack once jank threshold is reached")
        assertEquals(edtThread, sampledThreads.single(), "Should inspect cached EDT thread directly")
        assertTrue(hangDumps.isEmpty(), "Must not call full thread dump under 8 seconds")

        // Another jank tick at stuck=900 ms
        assertEquals(200L, monitor.prepareTick())
        assertEquals(1, postedProbes.size)
        val before3 = now
        now += 200L // t=11_400
        monitor.onAfterSleep(before3, now)
        assertEquals(2, sampledThreads.size)
        assertTrue(hangDumps.isEmpty())

        // EDT recovers and answers the single pending probe
        now += 100L // t=11_500
        postedProbes.removeAt(0).invoke()
        monitor.onAfterSleep(now - 200L, now)
        assertEquals(1, jankLogs.size, "Recovery should log the completed jank interval")
        assertEquals(1_000L, jankLogs.single().first)
        assertEquals("frame@11200", jankLogs.single().second)
        assertEquals("frame@11400", jankLogs.single().third)
        assertTrue(hangDumps.isEmpty())

        // Back to idle interval after recovery
        assertEquals(500L, monitor.prepareTick())
        assertEquals(1, postedProbes.size)
    }

    @Test
    fun writesOneShotFullDumpPastEightSecondsAndRespectsLowEndAndJankOverride() {
        var now = 20_000L
        val postedProbes = mutableListOf<() -> Unit>()
        val hangDumps = mutableListOf<Long>()

        val lowEndMonitor = HangWatchdog.WatchdogMonitor(
            jankThresholdMs = 700L,
            hangThresholdMs = 8_000L,
            idleIntervalMs = StartupPolicy.LOW_END_WATCHDOG_IDLE_MS,
            overdueIntervalMs = StartupPolicy.WATCHDOG_OVERDUE_MS,
            clock = { now },
            postProbe = { postedProbes += it },
            sampleEdtStack = { "edt-frame" },
            onLogJank = { _, _, _ -> },
            onDumpHang = { hangDumps += it },
        )

        assertEquals(1_000L, lowEndMonitor.prepareTick(), "Low-end idle interval should be 1000 ms")
        // Advance past 8000 ms in 200 ms increments (avoiding the 5000 ms sleep-jump threshold)
        for (i in 0 until 45) {
            val before = now
            now += 200L
            lowEndMonitor.onAfterSleep(before, now)
            if (i < 44) {
                assertEquals(200L, lowEndMonitor.prepareTick())
            }
        }
        assertEquals(1, hangDumps.size, "Full thread dump must fire exactly once past 8 seconds")
        assertTrue(hangDumps.single() > 8_000L)
        assertEquals(1, postedProbes.size, "No duplicate probes should be queued during long hang")

        // Verify -Dcloudstream.jank=<ms> override lowers polling interval appropriately
        val customJankMonitor = HangWatchdog.WatchdogMonitor(
            jankThresholdMs = 150L,
            idleIntervalMs = StartupPolicy.LOW_END_WATCHDOG_IDLE_MS,
            overdueIntervalMs = StartupPolicy.WATCHDOG_OVERDUE_MS,
            clock = { now },
            postProbe = {},
            sampleEdtStack = { "" },
            onLogJank = { _, _, _ -> },
            onDumpHang = {},
        )
        assertEquals(150L, customJankMonitor.effectiveIdleIntervalMs)
        assertEquals(150L, customJankMonitor.effectiveOverdueIntervalMs)
    }

    @Test
    fun sleepJumpResetsStateWithoutFalseJankOrDump() {
        var now = 1_000L
        var jankCount = 0
        var dumpCount = 0
        val monitor = HangWatchdog.WatchdogMonitor(
            clock = { now },
            postProbe = {},
            sampleEdtStack = { "frame" },
            onLogJank = { _, _, _ -> jankCount++ },
            onDumpHang = { dumpCount++ },
        )

        monitor.prepareTick()
        val before = now
        now += 60_000L // OS slept for 60 seconds
        monitor.onAfterSleep(before, now)
        assertEquals(0, jankCount, "Sleep jump must not record jank")
        assertEquals(0, dumpCount, "Sleep jump must not trigger hang dump")
        assertFalse(monitor.prepareTick() == 0L)
    }
}
