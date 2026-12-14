package com.lagradost.desktop.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StartupReadinessTest {
    @Test
    fun visibleHomeCanRevealWhileUnrelatedPluginsKeepLoading() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val local = CompletableDeferred<Unit>()
        val online = CompletableDeferred<Unit>()
        val stages = mutableListOf<String>()
        kotlinx.coroutines.withTimeout(2_000) {
            awaitStartupReadiness(
                isSafeMode = false,
                isSetupNow = { false },
                setupFlow = MutableStateFlow(false),
                localPluginsReady = local,
                onlinePluginsReady = online,
                warmingFlow = MutableStateFlow(false),
                homeReady = ready,
                maxMs = 20_000,
                onStage = {
                    stages.add(it)
                    ready.complete(Unit)
                },
            )
        }
        assertEquals(listOf("Loading extensions"), stages)
        assertTrue(local.isActive && online.isActive)
    }

    @Test
    fun completesImmediatelyWithoutFixedSleepFloorsWhenSignalsAreReady() = runBlocking {
        val local = CompletableDeferred(Unit)
        val online = CompletableDeferred(Unit)
        val warming = MutableStateFlow(false)
        val stages = mutableListOf<String>()

        val started = System.currentTimeMillis()
        awaitStartupReadiness(
            isSafeMode = false,
            isSetupNow = { false },
            setupFlow = kotlinx.coroutines.flow.flow { error("Already ready, no setup watcher needed") },
            localPluginsReady = local,
            onlinePluginsReady = online,
            warmingFlow = warming,
            onStage = { stages += it },
        )
        val elapsed = System.currentTimeMillis() - started

        assertTrue(elapsed < 150, "Expected immediate completion without fixed delays, took $elapsed ms")
        assertTrue(stages.isEmpty(), "No waiting stages should be reported when already ready")
    }

    @Test
    fun reactsImmediatelyToLocalOnlineAndWarmingSignals() = runBlocking {
        val local = CompletableDeferred<Unit>()
        val online = CompletableDeferred<Unit>()
        val warming = MutableStateFlow(true)
        val setup = MutableStateFlow(false)
        val stages = mutableListOf<String>()

        val driver = launch {
            delay(25)
            local.complete(Unit)
            delay(25)
            online.complete(Unit)
            delay(25)
            warming.value = false
        }

        val started = System.currentTimeMillis()
        awaitStartupReadiness(
            isSafeMode = false,
            isSetupNow = { false },
            setupFlow = setup,
            localPluginsReady = local,
            onlinePluginsReady = online,
            warmingFlow = warming,
            onStage = { stages += it },
        )
        driver.join()
        val elapsed = System.currentTimeMillis() - started

        assertEquals(listOf("Loading extensions", "Updating extensions", "Getting ready"), stages)
        assertTrue(elapsed < 500, "Should complete promptly after signals fire, took $elapsed ms")
    }

    @Test
    fun shortCircuitsImmediatelyWhenSetupRouteBecomesActive() = runBlocking {
        val local = CompletableDeferred<Unit>()
        val online = CompletableDeferred<Unit>()
        val warming = MutableStateFlow(false)
        val setup = MutableStateFlow(false)

        val driver = launch {
            delay(30)
            setup.value = true
        }

        val started = System.currentTimeMillis()
        awaitStartupReadiness(
            isSafeMode = false,
            isSetupNow = { setup.value },
            setupFlow = setup,
            localPluginsReady = local,
            onlinePluginsReady = online,
            warmingFlow = warming,
            maxMs = 3_000L,
        )
        driver.join()
        val elapsed = System.currentTimeMillis() - started

        assertTrue(elapsed < 300, "Setup route must cancel pending readiness waits immediately, took $elapsed ms")
    }

    @Test
    fun respectsOnlineWaitAndMaxSafetyCaps() = runBlocking {
        val local = CompletableDeferred(Unit)
        val online = CompletableDeferred<Unit>() // never completes
        val warming = MutableStateFlow(false)
        val setup = MutableStateFlow(false)

        val started = System.currentTimeMillis()
        awaitStartupReadiness(
            isSafeMode = false,
            isSetupNow = { false },
            setupFlow = setup,
            localPluginsReady = local,
            onlinePluginsReady = online,
            warmingFlow = warming,
            maxMs = 500L,
            onlineWaitMs = 80L,
        )
        val elapsed = System.currentTimeMillis() - started

        assertTrue(elapsed in 60L..450L, "Expected onlineWaitMs cap (~80 ms) to bound wait, took $elapsed ms")
    }

    @Test
    fun waitsForEngineReadyBeforePluginAndWarmingChecks() = runBlocking {
        val engine = CompletableDeferred<Unit>()
        val local = CompletableDeferred<Unit>()
        val online = CompletableDeferred(Unit)
        val warming = MutableStateFlow(false)
        val setup = MutableStateFlow(false)
        val stages = mutableListOf<String>()

        val driver = launch {
            delay(40)
            engine.complete(Unit)
            delay(30)
            local.complete(Unit)
        }

        val started = System.currentTimeMillis()
        awaitStartupReadiness(
            isSafeMode = false,
            isSetupNow = { false },
            setupFlow = setup,
            localPluginsReady = local,
            onlinePluginsReady = online,
            warmingFlow = warming,
            engineReady = engine,
            onStage = { stages += it },
        )
        driver.join()
        val elapsed = System.currentTimeMillis() - started

        assertEquals(listOf("Starting", "Loading extensions"), stages)
        assertTrue(elapsed >= 60L, "Expected awaitStartupReadiness to wait for engineReady and localPluginsReady, took $elapsed ms")
    }

    @Test
    fun awaitRevealedCompletesPromptlyAndHonorsTimeoutFallback() = runBlocking {
        val immediate = CompletableDeferred(Unit)
        val t0 = System.currentTimeMillis()
        Startup.awaitRevealed(timeoutMs = 500L, signal = immediate)
        assertTrue(System.currentTimeMillis() - t0 < 100L, "Completed signal must return immediately")

        val never = CompletableDeferred<Unit>()
        val t1 = System.currentTimeMillis()
        Startup.awaitRevealed(timeoutMs = 80L, signal = never)
        val elapsed = System.currentTimeMillis() - t1
        assertTrue(elapsed in 60L..400L, "Incomplete signal must fall back after bounded timeout (~80 ms), took $elapsed ms")
    }
}
