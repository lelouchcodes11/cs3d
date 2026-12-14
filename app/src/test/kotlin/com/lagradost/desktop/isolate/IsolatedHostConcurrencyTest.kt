package com.lagradost.desktop.isolate

import com.lagradost.desktop.runtime.web.BrowserRuntimePolicy
import com.lagradost.desktop.runtime.web.WebRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class IsolatedHostConcurrencyTest {
    private val previousPolicyProvider = WebRuntime.policyProvider

    @AfterTest
    fun tearDown() {
        WebRuntime.policyProvider = previousPolicyProvider
    }

    @Test
    fun lowEndModeLimitsHeadlessBrowserGateToOneConcurrentSolve() = runBlocking {
        WebRuntime.policyProvider = { BrowserRuntimePolicy(lowEnd = true) }

        val active = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()

        val job1 = launch(Dispatchers.Default) {
            IsolatedHost.browserGate.withPermit {
                val cur = active.incrementAndGet()
                maxObserved.accumulateAndGet(cur, ::maxOf)
                firstEntered.complete(Unit)
                releaseFirst.await()
                active.decrementAndGet()
            }
        }
        withTimeout(5_000) { firstEntered.await() }

        val job2 = launch(Dispatchers.Default) {
            IsolatedHost.browserGate.withPermit {
                val cur = active.incrementAndGet()
                maxObserved.accumulateAndGet(cur, ::maxOf)
                secondEntered.complete(Unit)
                active.decrementAndGet()
            }
        }

        // Give job2 a moment to queue behind job1; it must not enter while job1 holds the single permit
        kotlinx.coroutines.delay(50)
        assertEquals(1, active.get())
        assertEquals(false, secondEntered.isCompleted)

        releaseFirst.complete(Unit)
        withTimeout(5_000) {
            secondEntered.await()
            job1.join()
            job2.join()
        }
        assertEquals(1, maxObserved.get())
        assertEquals(0, active.get())
    }

    @Test
    fun normalModeAllowsTwoConcurrentHeadlessBrowserSolves() = runBlocking {
        WebRuntime.policyProvider = { BrowserRuntimePolicy(lowEnd = false) }

        val active = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)
        val bothEntered = CompletableDeferred<Unit>()
        val releaseAll = CompletableDeferred<Unit>()

        val jobs = List(2) {
            launch(Dispatchers.Default) {
                IsolatedHost.browserGate.withPermit {
                    val cur = active.incrementAndGet()
                    maxObserved.accumulateAndGet(cur, ::maxOf)
                    if (cur == 2) bothEntered.complete(Unit)
                    releaseAll.await()
                    active.decrementAndGet()
                }
            }
        }

        withTimeout(5_000) { bothEntered.await() }
        assertEquals(2, maxObserved.get())
        releaseAll.complete(Unit)
        withTimeout(5_000) { jobs.forEach { it.join() } }
        assertEquals(0, active.get())
    }
}
