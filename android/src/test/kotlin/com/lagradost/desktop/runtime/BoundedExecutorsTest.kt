package com.lagradost.desktop.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BoundedExecutorsTest {
    @Test
    fun enforcesMaxThreadsQueueBoundDaemonAndCoreTimeout() {
        val pool = BoundedExecutors.newBoundedPool(
            maxThreads = 2,
            name = "test-bounded",
            keepAliveSeconds = 1L,
            queueCapacity = 2,
        )
        try {
            assertTrue(pool.allowsCoreThreadTimeOut(), "Core thread timeout must be enabled")
            assertEquals(2, pool.maximumPoolSize)
            assertEquals(2, pool.corePoolSize)

            val started = CountDownLatch(2)
            val release = CountDownLatch(1)
            val completed = CountDownLatch(4)
            val allDaemon = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val active = AtomicInteger(0)

            repeat(4) {
                pool.execute {
                    val cur = active.incrementAndGet()
                    maxActive.accumulateAndGet(cur, ::maxOf)
                    if (Thread.currentThread().isDaemon && Thread.currentThread().name.startsWith("test-bounded-")) {
                        allDaemon.incrementAndGet()
                    }
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    active.decrementAndGet()
                    completed.countDown()
                }
            }

            assertTrue(started.await(5, TimeUnit.SECONDS), "Two worker threads should start immediately")
            assertEquals(2, pool.poolSize)
            assertEquals(2, pool.queue.size)

            // Queue is full (2 running + 2 queued): 5th task must be rejected
            assertFailsWith<RejectedExecutionException> {
                pool.execute { }
            }

            release.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS), "All 4 accepted tasks should complete")
            assertEquals(4, allDaemon.get(), "All tasks should run on named daemon threads")
            assertEquals(2, maxActive.get(), "Active concurrency must not exceed maxThreads")

            // Core threads must exit after keepAliveSeconds (1s)
            val deadline = System.currentTimeMillis() + 5_000L
            while (pool.poolSize > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
            assertEquals(0, pool.poolSize, "Idle worker threads must exit after keep-alive timeout")
        } finally {
            pool.shutdownNow()
        }
    }
}
