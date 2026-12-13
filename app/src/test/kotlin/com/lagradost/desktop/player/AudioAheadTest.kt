package com.lagradost.desktop.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AudioAheadTest {
    @Test
    fun buildsBoundedMpvOptionsForLowEndMode() {
        val opts = AudioAhead.buildMpvOptions(
            from = 12.5,
            seconds = 60.0,
            policy = PlaybackResourceBudget.LOW_END,
            speedOverride = null,
            aid = "2",
            inheritedProperties = mapOf("user-agent" to "TestAgent/1.0"),
            af = "lavfi=[test]",
        ).toMap()

        assertEquals("no", opts["config"])
        assertEquals("no", opts["load-scripts"])
        assertEquals("no", opts["osc"])
        assertEquals("no", opts["cache"])
        assertEquals("1MiB", opts["demuxer-max-back-bytes"])
        assertEquals("2", opts["demuxer-readahead-secs"])
        assertEquals("8MiB", opts["demuxer-max-bytes"])
        assertEquals("30", opts["speed"])
        assertEquals("12.500", opts["start"])
        assertEquals("60.000", opts["length"])
        assertEquals("2", opts["aid"])
        assertEquals("TestAgent/1.0", opts["user-agent"])
        assertEquals("lavfi=[test]", opts["af"])
    }

    @Test
    fun buildsBoundedMpvOptionsForStandardModeAndHonorsSpeedOverride() {
        val standard = AudioAhead.buildMpvOptions(
            from = 0.0,
            seconds = 150.0,
            policy = PlaybackResourceBudget.STANDARD,
            speedOverride = null,
        ).toMap()

        assertEquals("no", standard["load-scripts"])
        assertEquals("no", standard["osc"])
        assertEquals("no", standard["cache"])
        assertEquals("1MiB", standard["demuxer-max-back-bytes"])
        assertEquals("5", standard["demuxer-readahead-secs"])
        assertEquals("16MiB", standard["demuxer-max-bytes"])
        assertEquals("100", standard["speed"])
        assertEquals("150.000", standard["length"])

        val overridden = AudioAhead.buildMpvOptions(
            from = 0.0,
            seconds = 60.0,
            policy = PlaybackResourceBudget.LOW_END,
            speedOverride = "45",
        ).toMap()
        assertEquals("45", overridden["speed"])
    }

    @Test
    fun dedicatedExecutorUsesSingleMinPriorityDaemonThreadWithCoreTimeout() {
        val exec = AudioAhead.executor
        assertEquals(1, exec.corePoolSize)
        assertEquals(1, exec.maximumPoolSize)
        assertTrue(exec.allowsCoreThreadTimeOut())

        val prio = AtomicInteger(-1)
        val name = AtomicReference<String>()
        val isDaemon = AtomicReference<Boolean>()
        val latch = CountDownLatch(1)
        exec.execute {
            val t = Thread.currentThread()
            prio.set(t.priority)
            name.set(t.name)
            isDaemon.set(t.isDaemon)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(Thread.MIN_PRIORITY, prio.get())
        assertEquals("AudioAhead", name.get())
        assertEquals(true, isDaemon.get())
    }
}
