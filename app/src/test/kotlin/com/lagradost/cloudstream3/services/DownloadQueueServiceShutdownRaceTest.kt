package com.lagradost.cloudstream3.services

import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.Services
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DownloadQueueServiceShutdownRaceTest {

    private fun ensureBootstrapped() {
        val freshDir = if (AndroidRuntime.isInitialized) {
            null
        } else {
            File.createTempFile("download-queue-race", "").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
        }
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
        }
    }

    private fun dummyWrapper(id: Int): DownloadObjects.DownloadQueueWrapper {
        val episode = ResultEpisode(
            headerName = "Test Show",
            name = "Episode $id",
            poster = null,
            episode = 1,
            seasonIndex = 1,
            season = 1,
            data = "https://example.invalid/episode/$id",
            apiName = "NonExistentTestProvider",
            id = id,
            index = 0,
            position = 0L,
            duration = 0L,
            score = null,
            description = null,
            isFiller = null,
            tvType = TvType.TvSeries,
            parentId = id + 100_000,
            videoWatchState = VideoWatchState.None,
        )
        return DownloadObjects.DownloadQueueItem(
            episode = episode,
            isMovie = false,
            resultName = "Test Show",
            resultType = TvType.TvSeries,
            resultPoster = null,
            apiName = "NonExistentTestProvider",
            resultId = id + 100_000,
            resultUrl = "https://example.invalid/show/$id",
            links = emptyList(),
            subs = emptyList(),
        ).toWrapper()
    }

    private fun drainMainLooper() {
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { latch.countDown() }
        assertTrue(latch.await(5, TimeUnit.SECONDS), "Main looper did not drain in time")
    }

    private fun waitForCondition(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    private fun setPluginLoadedFlag(fieldName: String, value: Boolean) {
        val field = PluginManager::class.java.getDeclaredField(fieldName)
        field.isAccessible = true
        field.setBoolean(PluginManager, value)
    }

    private inline fun withCleanDownloadState(block: () -> Unit) {
        ensureBootstrapped()
        val prevActive = DownloadQueueService.activeInstance.get()
        val prevLastError = MainActivity.lastError
        val prevLocalPlugins = PluginManager.loadedLocalPlugins
        val prevOnlinePlugins = PluginManager.loadedOnlinePlugins
        try {
            Services.stop(DownloadQueueService.getIntent(AndroidRuntime.context))
            drainMainLooper()
            DownloadQueueManager.removeAllFromQueue()
            DownloadQueueService.activeInstance.set(null)
            MainActivity.lastError = null
            setPluginLoadedFlag("loadedLocalPlugins", true)
            setPluginLoadedFlag("loadedOnlinePlugins", true)
            block()
        } finally {
            DownloadQueueManager.removeAllFromQueue()
            Services.stop(DownloadQueueService.getIntent(AndroidRuntime.context))
            drainMainLooper()
            waitForCondition(timeoutMs = 3_000) {
                !Services.isRunning(DownloadQueueService::class.java) && !DownloadQueueService.isRunning
            }
            DownloadQueueService.activeInstance.set(prevActive)
            MainActivity.lastError = prevLastError
            setPluginLoadedFlag("loadedLocalPlugins", prevLocalPlugins)
            setPluginLoadedFlag("loadedOnlinePlugins", prevOnlinePlugins)
        }
    }

    @Test
    fun restartsServiceWhenItemQueuedDuringShutdownWindow() = withCleanDownloadState {
        val context = AndroidRuntime.context
        val itemId = 987_001
        val wrapper = dummyWrapper(itemId)
        val leftPendingLatch = CountDownLatch(1)
        val statusListener: (Pair<Int, VideoDownloadManager.DownloadType>) -> Unit = { (id, status) ->
            if (id == itemId && status != VideoDownloadManager.DownloadType.IsPending) {
                leftPendingLatch.countDown()
            }
        }
        VideoDownloadManager.downloadStatusEvent += statusListener
        try {
            // Simulate the shutdown window: queueJob has already exited and stopSelf() removed the
            // service from Services, but onDestroy() has not yet run on the main thread so
            // activeInstance still points to the dying instance.
            val dyingService = DownloadQueueService().apply { attach(context) }
            DownloadQueueService.activeInstance.set(dyingService)
            assertTrue(DownloadQueueService.isRunning)
            assertFalse(Services.isRunning(DownloadQueueService::class.java))

            // Queue a new download during the shutdown window. startQueueService() returns early
            // because DownloadQueueService.isRunning is still true.
            DownloadQueueManager.addToQueue(wrapper)
            assertTrue(DownloadQueueManager.queue.value.any { it.id == itemId })
            assertEquals(VideoDownloadManager.DownloadType.IsPending, VideoDownloadManager.downloadStatus[itemId])
            assertFalse(Services.isRunning(DownloadQueueService::class.java))

            // Now onDestroy() runs on the main thread; it must clear activeInstance, see the
            // remaining queued item, and restart DownloadQueueService so the item leaves IsPending.
            dyingService.onDestroy()

            assertTrue(
                leftPendingLatch.await(10, TimeUnit.SECONDS),
                "Queued item stayed stuck in IsPending after dying service onDestroy()"
            )
            assertTrue(
                waitForCondition(timeoutMs = 3_000) {
                    !DownloadQueueManager.queue.value.any { it.id == itemId } &&
                        VideoDownloadManager.downloadStatus[itemId] != VideoDownloadManager.DownloadType.IsPending
                },
                "Restarted service should have popped the queued item and updated downloadStatus out of IsPending"
            )
            assertFalse(
                DownloadQueueManager.queue.value.any { it.id == itemId },
                "Restarted service should have popped the queued item"
            )
            assertNotEquals(
                VideoDownloadManager.DownloadType.IsPending,
                VideoDownloadManager.downloadStatus[itemId],
                "Item status should have transitioned out of IsPending"
            )
        } finally {
            VideoDownloadManager.downloadStatusEvent -= statusListener
            VideoDownloadManager.downloadStatus.remove(itemId)
        }
    }

    @Test
    fun staleInstanceOnDestroyDoesNotClearNewerActiveInstance() = withCleanDownloadState {
        val context = AndroidRuntime.context
        val oldService = DownloadQueueService().apply { attach(context) }
        val newService = DownloadQueueService().apply { attach(context) }

        DownloadQueueService.activeInstance.set(newService)
        oldService.onDestroy()

        assertSame(
            newService,
            DownloadQueueService.activeInstance.get(),
            "Destroying an older instance must not clear a newer activeInstance"
        )
        assertTrue(DownloadQueueService.isRunning)
    }

    @Test
    fun onDestroyDoesNotRestartWhenLastErrorIsSet() = withCleanDownloadState {
        val context = AndroidRuntime.context
        val itemId = 987_002
        val wrapper = dummyWrapper(itemId)
        try {
            val dyingService = DownloadQueueService().apply { attach(context) }
            DownloadQueueService.activeInstance.set(dyingService)

            DownloadQueueManager.addToQueue(wrapper)
            assertTrue(DownloadQueueManager.queue.value.any { it.id == itemId })

            MainActivity.lastError = "Simulated crash in safe mode"
            dyingService.onDestroy()
            drainMainLooper()
            Thread.sleep(100)
            drainMainLooper()

            assertFalse(DownloadQueueService.isRunning, "Service must not restart when lastError is set")
            assertFalse(Services.isRunning(DownloadQueueService::class.java))
            assertTrue(DownloadQueueManager.queue.value.any { it.id == itemId })
        } finally {
            VideoDownloadManager.downloadStatus.remove(itemId)
        }
    }

    @Test
    fun onDestroyDoesNotRestartAfterOnTimeout() = withCleanDownloadState {
        val context = AndroidRuntime.context
        val itemId = 987_003
        val wrapper = dummyWrapper(itemId)
        try {
            val dyingService = DownloadQueueService().apply { attach(context) }
            DownloadQueueService.activeInstance.set(dyingService)

            DownloadQueueManager.addToQueue(wrapper)
            assertTrue(DownloadQueueManager.queue.value.any { it.id == itemId })

            dyingService.onTimeout(0)
            dyingService.onDestroy()
            drainMainLooper()
            Thread.sleep(100)
            drainMainLooper()

            assertFalse(DownloadQueueService.isRunning, "Service must not restart after onTimeout()")
            assertFalse(Services.isRunning(DownloadQueueService::class.java))
            assertTrue(DownloadQueueManager.queue.value.any { it.id == itemId })
        } finally {
            VideoDownloadManager.downloadStatus.remove(itemId)
        }
    }
}
