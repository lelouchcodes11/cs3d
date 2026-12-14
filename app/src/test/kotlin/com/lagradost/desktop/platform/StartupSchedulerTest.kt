package com.lagradost.desktop.platform

import com.lagradost.desktop.platform.StartupTaskExecutor.Priority
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StartupSchedulerTest {

    @Test
    fun capsConcurrencyAtTwoWorkers() {
        val executor = StartupTaskExecutor(maxWorkers = 2, name = "test-startup-cap")
        try {
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val done = CountDownLatch(8)
            for (i in 0 until 8) {
                executor.submit(Priority.NON_CRITICAL, "task-$i") {
                    val now = active.incrementAndGet()
                    peak.accumulateAndGet(now, ::maxOf)
                    try {
                        Thread.sleep(25)
                    } finally {
                        active.decrementAndGet()
                        done.countDown()
                    }
                }
            }
            assertTrue(done.await(5, TimeUnit.SECONDS), "All tasks should finish")
            assertTrue(peak.get() <= 2, "Peak concurrency ${peak.get()} exceeded 2-worker cap")
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun runsCriticalTasksAheadOfNonCriticalTasks() {
        val executor = StartupTaskExecutor(maxWorkers = 1, name = "test-startup-order")
        try {
            val gate = CountDownLatch(1)
            val blockerStarted = CountDownLatch(1)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val done = CountDownLatch(4)

            // Occupy the single worker so subsequent submissions queue in the PriorityBlockingQueue
            executor.submit(Priority.CRITICAL_LEAF, "blocker") {
                blockerStarted.countDown()
                gate.await(5, TimeUnit.SECONDS)
            }
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))

            executor.submit(Priority.NON_CRITICAL, "windows-protocols") {
                order += "windows-protocols"
                done.countDown()
            }
            executor.submit(Priority.NON_CRITICAL, "app-icon") {
                order += "app-icon"
                done.countDown()
            }
            executor.submit(Priority.CRITICAL_ENGINE, "desktop-engine-start") {
                order += "desktop-engine-start"
                done.countDown()
            }
            executor.submit(Priority.CRITICAL_LEAF, "resource-index") {
                order += "resource-index"
                done.countDown()
            }

            gate.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "Queued tasks should complete")
            assertEquals(
                listOf("resource-index", "desktop-engine-start", "windows-protocols", "app-icon"),
                order,
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun completesProviderTrustStoreResourceIndexAndEngineWithoutDeadlockOnTwoWorkers() {
        val executor = StartupTaskExecutor(maxWorkers = 2, name = "test-startup-dag")
        try {
            val providerReady = executor.submitFuture(Priority.CRITICAL_LEAF, "bouncycastle-provider") {
                Thread.sleep(20)
                "BC"
            }
            val trustStoreReady = executor.submitFuture(Priority.CRITICAL_LEAF, "trust-store-init") {
                Thread.sleep(20)
                "TM"
            }
            val resourceIndexReady = executor.submitFuture(Priority.CRITICAL_LEAF, "resource-index") {
                Thread.sleep(20)
                "RES"
            }
            val uiWarmup = executor.submitFuture(Priority.CRITICAL_LEAF, "ui-warmup") {
                Thread.sleep(15)
                "UI"
            }
            val nonCritical = executor.submitFuture(Priority.NON_CRITICAL, "windows-protocols") {
                "PROTO"
            }
            val engineReady = CompletableFuture<String>()
            executor.submit(Priority.CRITICAL_ENGINE, "desktop-engine-start") {
                val p = providerReady.join()
                val t = trustStoreReady.join()
                val r = resourceIndexReady.join()
                engineReady.complete("$p:$t:$r")
            }

            assertEquals("BC:TM:RES", engineReady.get(5, TimeUnit.SECONDS))
            assertEquals("UI", uiWarmup.get(5, TimeUnit.SECONDS))
            assertEquals("PROTO", nonCritical.get(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }
}
