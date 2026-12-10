package com.lagradost.desktop.platform

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultiInstanceProbeTest {

    @Test
    fun probesRunConcurrentlyOnDispatchersIo() {
        val ports = (52527..52536).toList() // 10 ports
        val probed = AtomicInteger(0)
        val startNs = System.nanoTime()

        val anyRunning = MultiInstance.probePortsConcurrently(ports) {
            probed.incrementAndGet()
            Thread.sleep(150)
            false
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertFalse(anyRunning)
        assertEquals(10, probed.get())
        assertTrue(
            elapsedMs < 900,
            "10 x 150ms probes should run concurrently (<900ms), not sequentially (1500ms); took ${elapsedMs}ms",
        )
    }

    @Test
    fun returnsTrueWhenAnyPortResponds() {
        val ports = listOf(52525, 52527, 52528, 52529)
        val found = MultiInstance.probePortsConcurrently(ports) { port ->
            Thread.sleep(50)
            port == 52528
        }
        assertTrue(found)
    }

    @Test
    fun emptyPortListReturnsFalse() {
        assertFalse(MultiInstance.probePortsConcurrently(emptyList()) { true })
    }
}
