package com.lagradost.desktop.runtime.web

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivateNetworkGuardTest {
    @Test
    fun hostAllowedFailsClosedWhenLookupPoolQueueIsFull() {
        val prevPool = PrivateNetworkGuard.lookups
        val prevResolver = PrivateNetworkGuard.testResolver
        val smallPool = PrivateNetworkGuard.newLookupPool(maxThreads = 1, queueCapacity = 1)
        PrivateNetworkGuard.lookups = smallPool
        PrivateNetworkGuard.testResolver = { arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            // Occupy the single worker thread and fill the 1-slot queue
            smallPool.execute {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val queued = smallPool.submit {
                release.await(5, TimeUnit.SECONDS)
            }
            assertEquals(1, smallPool.queue.size)

            // Calling hostAllowed on EDT must hit the fail-closed rejection handler immediately and return false
            val result = AtomicBoolean(true)
            var elapsedMs = 0L
            SwingUtilities.invokeAndWait {
                val start = System.nanoTime()
                result.set(PrivateNetworkGuard.hostAllowed("overflow-test.example.com"))
                elapsedMs = (System.nanoTime() - start) / 1_000_000L
            }
            assertFalse(result.get(), "hostAllowed must fail closed (false) when lookup pool queue is full")
            assertTrue(elapsedMs < 400L, "Fail-closed rejection should return immediately without waiting UI_WAIT_MS (took ${elapsedMs}ms)")

            // Release blocked tasks and verify subsequent lookup for the same host succeeds (no leaked pending entry)
            release.countDown()
            queued.get(5, TimeUnit.SECONDS) // The worker has now freed the only queue slot.
            val retryResult = AtomicBoolean(false)
            SwingUtilities.invokeAndWait {
                retryResult.set(PrivateNetworkGuard.hostAllowed("overflow-test.example.com"))
            }
            assertTrue(retryResult.get(), "Subsequent lookup after queue drains must succeed (no leaked pending future)")
        } finally {
            release.countDown()
            PrivateNetworkGuard.lookups = prevPool
            PrivateNetworkGuard.testResolver = prevResolver
            smallPool.shutdownNow()
        }
    }
}
