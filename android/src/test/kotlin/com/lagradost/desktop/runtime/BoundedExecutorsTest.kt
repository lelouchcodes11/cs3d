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

    @Test
    fun resizeSafelyShrinksAndGrowsWhilePreservingCoreTimeout() {
        val pool = BoundedExecutors.newBoundedPool(
            maxThreads = 16,
            name = "test-resize",
            keepAliveSeconds = 1L,
            queueCapacity = 32,
        )
        try {
            assertEquals(16, pool.corePoolSize)
            assertEquals(16, pool.maximumPoolSize)
            assertTrue(pool.allowsCoreThreadTimeOut())

            // Shrink from 16 -> 6
            BoundedExecutors.resize(pool, 6)
            assertEquals(6, pool.corePoolSize)
            assertEquals(6, pool.maximumPoolSize)
            assertTrue(pool.allowsCoreThreadTimeOut(), "Core thread timeout must remain enabled after shrink")

            // Grow from 6 -> 16
            BoundedExecutors.resize(pool, 16)
            assertEquals(16, pool.corePoolSize)
            assertEquals(16, pool.maximumPoolSize)
            assertTrue(pool.allowsCoreThreadTimeOut(), "Core thread timeout must remain enabled after grow")

            // Invalid size rejected
            assertFailsWith<IllegalArgumentException> {
                BoundedExecutors.resize(pool, 0)
            }

            // Concurrent shrink & grow must never throw IllegalArgumentException
            val errors = AtomicInteger(0)
            val t1 = Thread {
                repeat(200) {
                    runCatching { BoundedExecutors.resize(pool, 2) }.onFailure { errors.incrementAndGet() }
                }
            }
            val t2 = Thread {
                repeat(200) {
                    runCatching { BoundedExecutors.resize(pool, 12) }.onFailure { errors.incrementAndGet() }
                }
            }
            t1.start(); t2.start()
            t1.join(5_000); t2.join(5_000)
            assertEquals(0, errors.get(), "Concurrent resize calls must not fail")
            assertEquals(pool.corePoolSize, pool.maximumPoolSize)
            assertTrue(pool.allowsCoreThreadTimeOut())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun enforcesConfiguredThreadPriority() {
        val pool = BoundedExecutors.newBoundedPool(
            maxThreads = 1,
            name = "test-min-prio",
            keepAliveSeconds = 1L,
            queueCapacity = 4,
            threadPriority = Thread.MIN_PRIORITY,
        )
        try {
            val observedPriority = AtomicInteger(-1)
            val observedName = java.util.concurrent.atomic.AtomicReference<String>()
            val done = CountDownLatch(1)
            pool.execute {
                observedPriority.set(Thread.currentThread().priority)
                observedName.set(Thread.currentThread().name)
                done.countDown()
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(Thread.MIN_PRIORITY, observedPriority.get())
            assertEquals("test-min-prio", observedName.get())
            assertTrue(pool.allowsCoreThreadTimeOut())
        } finally {
            pool.shutdownNow()
        }
    }
}
