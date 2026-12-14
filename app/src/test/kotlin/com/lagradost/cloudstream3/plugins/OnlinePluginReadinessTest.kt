package com.lagradost.cloudstream3.plugins

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.InternalAPI
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(InternalAPI::class)
class OnlinePluginReadinessTest {

    private fun ensureBootstrapped() {
        val freshDir = if (AndroidRuntime.isInitialized) {
            null
        } else {
            File.createTempFile("online-plugin-readiness", "").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
        }
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
        }
    }

    private fun withCleanOnlinePluginState(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        ensureBootstrapped()
        val prevLoaded = PluginManager.loadedOnlinePlugins
        val prevReady = PluginManager.onlinePluginsReady
        val prevPlugins = getKey<Array<PluginData>>(PLUGINS_KEY)
        try {
            removeKey(PLUGINS_KEY)
            PluginManager.setOnlineReadinessForTest(loaded = false)
            block()
        } finally {
            if (prevPlugins != null) {
                setKey(PLUGINS_KEY, prevPlugins)
            } else {
                removeKey(PLUGINS_KEY)
            }
            PluginManager.setOnlineReadinessForTest(loaded = prevLoaded, ready = prevReady)
        }
    }

    @Test
    fun loadAllOnlinePluginsSignalsReadinessAndFiresAfterPluginsLoadedEvent() = withCleanOnlinePluginState {
        val events = Collections.synchronizedList(mutableListOf<Boolean>())
        val listener: (Boolean) -> Unit = { forceReload -> events.add(forceReload) }
        afterPluginsLoadedEvent += listener
        try {
            assertFalse(PluginManager.loadedOnlinePlugins)
            assertFalse(PluginManager.onlinePluginsReady.isCompleted)

            PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(DesktopBootstrap.activity)

            assertTrue(PluginManager.loadedOnlinePlugins, "loadedOnlinePlugins should be true after loadAllOnlinePlugins")
            assertTrue(PluginManager.onlinePluginsReady.isCompleted, "onlinePluginsReady should complete after loadAllOnlinePlugins")
            assertEquals(listOf(false), events.toList(), "afterPluginsLoadedEvent should be invoked once with false")
        } finally {
            afterPluginsLoadedEvent -= listener
        }
    }

    @Test
    fun updateAllOnlinePluginsAndLoadThemSignalsReadinessBeforeBackgroundDelay() = withCleanOnlinePluginState {
        val events = Collections.synchronizedList(mutableListOf<Boolean>())
        val notified = CompletableDeferred<Unit>()
        val listener: (Boolean) -> Unit = { forceReload ->
            events.add(forceReload)
            notified.complete(Unit)
        }
        afterPluginsLoadedEvent += listener
        val updateJob = launch(Dispatchers.Default) {
            PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_updateAllOnlinePluginsAndLoadThem(DesktopBootstrap.activity)
        }
        try {
            val started = System.currentTimeMillis()
            withTimeout(1_500L) {
                PluginManager.onlinePluginsReady.await()
                // Readiness is signalled just before listener dispatch on the loader thread.
                // Wait for both under the same startup deadline before checking the event list.
                notified.await()
            }
            val elapsed = System.currentTimeMillis() - started

            assertTrue(
                elapsed < 1_500L,
                "onlinePluginsReady should complete before the 4,000 ms background update delay, took $elapsed ms"
            )
            assertTrue(PluginManager.loadedOnlinePlugins, "loadedOnlinePlugins should be true before background updates")
            assertTrue(updateJob.isActive, "Background update job should still be waiting on its 4,000 ms delay")
            assertEquals(
                listOf(false),
                events.toList(),
                "afterPluginsLoadedEvent should fire once after initial load without duplicate invocation"
            )
        } finally {
            updateJob.cancel()
            updateJob.join()
            afterPluginsLoadedEvent -= listener
        }
    }

    @Test
    fun loadAllOnlinePluginsSignalsReadinessWhenAnExtensionFailsToLoad() = withCleanOnlinePluginState {
        val badFile = File.createTempFile("corrupt-online-plugin", ".cs3").apply {
            writeText("not-a-valid-cs3-archive")
            deleteOnExit()
        }
        val events = Collections.synchronizedList(mutableListOf<Boolean>())
        val listener: (Boolean) -> Unit = { forceReload -> events.add(forceReload) }
        afterPluginsLoadedEvent += listener
        try {
            setKey(
                PLUGINS_KEY,
                arrayOf(
                    PluginData(
                        internalName = "CorruptTestPlugin",
                        url = null,
                        isOnline = true,
                        filePath = badFile.absolutePath,
                        version = 1,
                    )
                )
            )

            PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(DesktopBootstrap.activity)

            assertTrue(PluginManager.loadedOnlinePlugins, "loadedOnlinePlugins should still be true when a plugin fails to load")
            assertTrue(PluginManager.onlinePluginsReady.isCompleted, "onlinePluginsReady should still complete when a plugin fails to load")
            assertEquals(listOf(false), events.toList())
        } finally {
            afterPluginsLoadedEvent -= listener
            badFile.delete()
        }
    }

    @Test
    fun loadAllOnlinePluginsDoesNotSignalReadinessWhenCancelled() = withCleanOnlinePluginState {
        val dummyFile = File.createTempFile("cancel-online-plugin", ".cs3").apply {
            writeText("dummy")
            deleteOnExit()
        }
        val events = Collections.synchronizedList(mutableListOf<Boolean>())
        val listener: (Boolean) -> Unit = { forceReload -> events.add(forceReload) }
        afterPluginsLoadedEvent += listener
        var acquiredPermits = 0
        try {
            setKey(
                PLUGINS_KEY,
                arrayOf(
                    PluginData(
                        internalName = "CancelledTestPlugin",
                        url = null,
                        isOnline = true,
                        filePath = dummyFile.absolutePath,
                        version = 1,
                    )
                )
            )

            // Hold all PluginLoadGate permits so loadPlugin suspends deterministically without touching disk/network.
            while (PluginLoadGate.limit.tryAcquire()) {
                acquiredPermits++
            }
            assertTrue(acquiredPermits > 0, "Expected to acquire PluginLoadGate permits")

            val job = launch(Dispatchers.Default) {
                PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(DesktopBootstrap.activity)
            }
            delay(50)
            job.cancel()
            job.join()

            assertTrue(job.isCancelled, "loadAllOnlinePlugins job should be cancelled")
            assertFalse(PluginManager.loadedOnlinePlugins, "Cancelled load must not mark loadedOnlinePlugins = true")
            assertFalse(PluginManager.onlinePluginsReady.isCompleted, "Cancelled load must not complete onlinePluginsReady")
            assertTrue(events.isEmpty(), "Cancelled load must not invoke afterPluginsLoadedEvent")
        } finally {
            repeat(acquiredPermits) { PluginLoadGate.limit.release() }
            afterPluginsLoadedEvent -= listener
            dummyFile.delete()
        }
    }

    @Test
    fun loadAllOnlinePluginsRethrowsCancellationWithoutMarkingReady() = withCleanOnlinePluginState {
        val events = Collections.synchronizedList(mutableListOf<Boolean>())
        val listener: (Boolean) -> Unit = { forceReload -> events.add(forceReload) }
        afterPluginsLoadedEvent += listener
        try {
            val job = launch {
                cancel()
                assertFailsWith<CancellationException> {
                    PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(DesktopBootstrap.activity)
                }
            }
            job.join()

            assertFalse(PluginManager.loadedOnlinePlugins, "Pre-cancelled load must not mark loadedOnlinePlugins = true")
            assertFalse(PluginManager.onlinePluginsReady.isCompleted, "Pre-cancelled load must not complete onlinePluginsReady")
            assertTrue(events.isEmpty(), "Pre-cancelled load must not invoke afterPluginsLoadedEvent")
        } finally {
            afterPluginsLoadedEvent -= listener
        }
    }
}
