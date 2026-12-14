package com.lagradost.cloudstream3.utils

import coil3.Canvas
import coil3.Image
import coil3.memory.MemoryCache
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageModuleCoilTest {
    private fun ensureInit() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-coil-test").toFile()
            dir.deleteOnExit()
            DesktopBootstrap.init(dir)
        }
    }

    private class FakeImage(
        override val size: Long,
        override val width: Int = 100,
        override val height: Int = 100,
        override val shareable: Boolean = true,
    ) : Image {
        override fun draw(canvas: Canvas) = Unit
    }

    @Test
    fun `buildMemoryCache sizes tiers to 64, 160, and 512 MB`() {
        val lowEnd = ImageLoader.buildMemoryCache(
            lightAtStart = true,
            highPerformanceAtStart = false,
        )
        assertEquals(64L * 1024 * 1024, lowEnd.maxSize)

        val normal = ImageLoader.buildMemoryCache(
            lightAtStart = false,
            highPerformanceAtStart = false,
        )
        assertEquals(160L * 1024 * 1024, normal.maxSize)

        val highPerformance = ImageLoader.buildMemoryCache(
            lightAtStart = false,
            highPerformanceAtStart = true,
        )
        assertEquals(512L * 1024 * 1024, highPerformance.maxSize)
    }

    @Test
    fun `buildMemoryCache gives low-end mode priority over high performance`() {
        val cache = ImageLoader.buildMemoryCache(
            lightAtStart = true,
            highPerformanceAtStart = true,
        )
        assertEquals(64L * 1024 * 1024, cache.maxSize)
    }

    @Test
    fun `buildMemoryCache retains entries strongly until LRU eviction`() {
        val cache = ImageLoader.buildMemoryCache(
            lightAtStart = true,
            highPerformanceAtStart = false,
        )
        val entrySize = 30L * 1024 * 1024
        val keyA = MemoryCache.Key("poster-a")
        val keyB = MemoryCache.Key("poster-b")
        val keyC = MemoryCache.Key("poster-c")

        // Insert without retaining external strong references to the FakeImage instances
        cache[keyA] = MemoryCache.Value(FakeImage(size = entrySize))
        assertEquals(entrySize, cache.size)

        System.gc()
        assertNotNull(cache[keyA], "Entry A should remain strongly cached across GC")
        assertEquals(entrySize, cache.size)

        cache[keyB] = MemoryCache.Value(FakeImage(size = entrySize))
        assertEquals(entrySize * 2, cache.size)

        // Touch A so B becomes the least-recently-used entry
        assertNotNull(cache[keyA])

        // Inserting C (30 MB) exceeds the 64 MB cap and evicts LRU entry B from the strong cache
        cache[keyC] = MemoryCache.Value(FakeImage(size = entrySize))
        assertEquals(entrySize * 2, cache.size)

        System.gc()
        assertNotNull(cache[keyA], "Recently accessed entry A should stay in strong cache across GC")
        assertNotNull(cache[keyC], "Newly inserted entry C should stay in strong cache across GC")
        assertNull(cache[keyB], "Evicted LRU entry B should be reclaimed after GC")
        assertEquals(entrySize * 2, cache.size)
    }

    @Test
    fun `buildImageLoader configures non-zero strong memory cache`() {
        val loader = ImageLoader.buildImageLoader(ContextImpl.create())
        try {
            val memoryCache = assertNotNull(loader.memoryCache)
            assertTrue(
                memoryCache.maxSize in setOf(
                    64L * 1024 * 1024,
                    160L * 1024 * 1024,
                    512L * 1024 * 1024,
                ),
                "Unexpected memoryCache.maxSize: ${memoryCache.maxSize}",
            )
            val key = MemoryCache.Key("loader-smoke")
            val entrySize = 1024L
            memoryCache[key] = MemoryCache.Value(FakeImage(size = entrySize))
            assertEquals(entrySize, memoryCache.size)
            assertNotNull(memoryCache[key])
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun `configureMemoryCache shrinks and trims excess entries immediately then restores larger tiers`() {
        val cache = ImageLoader.buildMemoryCache(
            lightAtStart = false,
            highPerformanceAtStart = true,
        )
        assertEquals(ImageLoader.HIGH_PERFORMANCE_MEMORY_CACHE_BYTES, cache.maxSize)

        // Populate 150 MB of cached images (5 x 30 MB)
        val entrySize = 30L * 1024 * 1024
        for (i in 1..5) {
            cache[MemoryCache.Key("poster-$i")] = MemoryCache.Value(FakeImage(size = entrySize))
        }
        assertEquals(entrySize * 5, cache.size)

        // Switching to Light immediately lowers maxSize to 64 MB and trims excess entries
        ImageLoader.configureMemoryCache(cache, light = true, highPerformance = false)
        assertEquals(ImageLoader.LIGHT_MEMORY_CACHE_BYTES, cache.maxSize)
        assertTrue(cache.size <= ImageLoader.LIGHT_MEMORY_CACHE_BYTES, "Expected size <= 64 MB, got ${cache.size}")
        assertEquals(entrySize * 2, cache.size)

        // Light takes priority over highPerformance
        ImageLoader.configureMemoryCache(cache, light = true, highPerformance = true)
        assertEquals(ImageLoader.LIGHT_MEMORY_CACHE_BYTES, cache.maxSize)

        // Switching back to Normal restores 160 MB without restart
        ImageLoader.configureMemoryCache(cache, light = false, highPerformance = false)
        assertEquals(ImageLoader.NORMAL_MEMORY_CACHE_BYTES, cache.maxSize)

        // Switching to High Performance restores 512 MB without restart
        ImageLoader.configureMemoryCache(cache, light = false, highPerformance = true)
        assertEquals(ImageLoader.HIGH_PERFORMANCE_MEMORY_CACHE_BYTES, cache.maxSize)
    }

    @Test
    fun `buildImageLoader sizes disk cache to 150 MB in light mode, 400 MB in normal, and 1536 MB in high performance`() {
        ensureInit()
        val lightLoader = ImageLoader.buildImageLoader(
            context = ContextImpl.create(),
            lightAtStart = true,
            highPerformanceAtStart = false,
            registerActive = false,
        )
        try {
            assertEquals(ImageLoader.LIGHT_DISK_CACHE_BYTES, assertNotNull(lightLoader.diskCache).maxSize)
        } finally {
            lightLoader.shutdown()
        }

        val lightPriorityLoader = ImageLoader.buildImageLoader(
            context = ContextImpl.create(),
            lightAtStart = true,
            highPerformanceAtStart = true,
            registerActive = false,
        )
        try {
            assertEquals(ImageLoader.LIGHT_DISK_CACHE_BYTES, assertNotNull(lightPriorityLoader.diskCache).maxSize)
        } finally {
            lightPriorityLoader.shutdown()
        }

        val normalLoader = ImageLoader.buildImageLoader(
            context = ContextImpl.create(),
            lightAtStart = false,
            highPerformanceAtStart = false,
            registerActive = false,
        )
        try {
            assertEquals(ImageLoader.NORMAL_DISK_CACHE_BYTES, assertNotNull(normalLoader.diskCache).maxSize)
        } finally {
            normalLoader.shutdown()
        }

        val highLoader = ImageLoader.buildImageLoader(
            context = ContextImpl.create(),
            lightAtStart = false,
            highPerformanceAtStart = true,
            registerActive = false,
        )
        try {
            assertEquals(ImageLoader.HIGH_PERFORMANCE_DISK_CACHE_BYTES, assertNotNull(highLoader.diskCache).maxSize)
        } finally {
            highLoader.shutdown()
        }
    }

    @Test
    fun `configureDispatcher applies light, normal, and high performance tiers and honors imagehost override`() {
        ensureInit()
        val dispatcher = okhttp3.Dispatcher()

        ImageLoader.configureDispatcher(dispatcher, light = true, highPerformance = false, perHostOverride = null)
        assertEquals(ImageLoader.LIGHT_MAX_REQUESTS, dispatcher.maxRequests)
        assertEquals(ImageLoader.LIGHT_MAX_REQUESTS_PER_HOST, dispatcher.maxRequestsPerHost)

        // Light takes priority over highPerformance
        ImageLoader.configureDispatcher(dispatcher, light = true, highPerformance = true, perHostOverride = null)
        assertEquals(ImageLoader.LIGHT_MAX_REQUESTS, dispatcher.maxRequests)
        assertEquals(ImageLoader.LIGHT_MAX_REQUESTS_PER_HOST, dispatcher.maxRequestsPerHost)

        ImageLoader.configureDispatcher(dispatcher, light = false, highPerformance = false, perHostOverride = null)
        assertEquals(ImageLoader.NORMAL_MAX_REQUESTS, dispatcher.maxRequests)
        assertEquals(ImageLoader.NORMAL_MAX_REQUESTS_PER_HOST, dispatcher.maxRequestsPerHost)

        ImageLoader.configureDispatcher(dispatcher, light = false, highPerformance = true, perHostOverride = null)
        assertEquals(ImageLoader.HIGH_PERFORMANCE_MAX_REQUESTS, dispatcher.maxRequests)
        assertEquals(ImageLoader.HIGH_PERFORMANCE_MAX_REQUESTS_PER_HOST, dispatcher.maxRequestsPerHost)

        // Explicit per-host override takes precedence
        ImageLoader.configureDispatcher(dispatcher, light = true, highPerformance = false, perHostOverride = 12)
        assertEquals(ImageLoader.LIGHT_MAX_REQUESTS, dispatcher.maxRequests)
        assertEquals(12, dispatcher.maxRequestsPerHost)

        // System property cloudstream.imagehost override is honored by buildCoilOkHttpClient
        val previousProp = System.getProperty("cloudstream.imagehost")
        try {
            System.setProperty("cloudstream.imagehost", "9")
            val client = ImageLoader.buildCoilOkHttpClient(
                context = ContextImpl.create(),
                light = true,
                highPerformance = false,
            )
            assertEquals(ImageLoader.LIGHT_MAX_REQUESTS, client.dispatcher.maxRequests)
            assertEquals(9, client.dispatcher.maxRequestsPerHost)
        } finally {
            if (previousProp == null) {
                System.clearProperty("cloudstream.imagehost")
            } else {
                System.setProperty("cloudstream.imagehost", previousProp)
            }
        }
    }

    @Test
    fun `applyPerformanceMode reconfigures live memory cache, dispatcher, and decoder concurrency in place`() {
        ImageLoader.resetActiveModeForTest()
        val loader = ImageLoader.buildImageLoader(
            context = ContextImpl.create(),
            lightAtStart = false,
            highPerformanceAtStart = true,
            registerActive = true,
        )
        try {
            val cache = assertNotNull(loader.memoryCache)
            val dispatcher = assertNotNull(ImageLoader.activeDispatcher)
            val entrySize = 30L * 1024 * 1024
            for (i in 1..4) {
                cache[MemoryCache.Key("live-$i")] = MemoryCache.Value(FakeImage(size = entrySize))
            }
            assertEquals(entrySize * 4, cache.size)

            ImageLoader.applyPerformanceMode(light = true, highPerformance = false)
            assertEquals(ImageLoader.LIGHT_MEMORY_CACHE_BYTES, cache.maxSize)
            assertTrue(cache.size <= ImageLoader.LIGHT_MEMORY_CACHE_BYTES)
            assertEquals(ImageLoader.LIGHT_MAX_REQUESTS, dispatcher.maxRequests)
            assertEquals(ImageLoader.LIGHT_MAX_REQUESTS_PER_HOST, dispatcher.maxRequestsPerHost)
            assertEquals(
                com.lagradost.desktop.ui.components.ImageQuality.decodeConcurrencyLimit(light = true, highPerformance = false),
                com.lagradost.desktop.ui.components.ImageQuality.currentDecodeConcurrencyLimit,
            )

            ImageLoader.applyPerformanceMode(light = false, highPerformance = false)
            assertEquals(ImageLoader.NORMAL_MEMORY_CACHE_BYTES, cache.maxSize)
            assertEquals(ImageLoader.NORMAL_MAX_REQUESTS, dispatcher.maxRequests)
            assertEquals(ImageLoader.NORMAL_MAX_REQUESTS_PER_HOST, dispatcher.maxRequestsPerHost)
            assertEquals(
                com.lagradost.desktop.ui.components.ImageQuality.decodeConcurrencyLimit(light = false, highPerformance = false),
                com.lagradost.desktop.ui.components.ImageQuality.currentDecodeConcurrencyLimit,
            )

            ImageLoader.applyPerformanceMode(light = false, highPerformance = true)
            assertEquals(ImageLoader.HIGH_PERFORMANCE_MEMORY_CACHE_BYTES, cache.maxSize)
            assertEquals(ImageLoader.HIGH_PERFORMANCE_MAX_REQUESTS, dispatcher.maxRequests)
            assertEquals(ImageLoader.HIGH_PERFORMANCE_MAX_REQUESTS_PER_HOST, dispatcher.maxRequestsPerHost)
            assertEquals(
                com.lagradost.desktop.ui.components.ImageQuality.decodeConcurrencyLimit(light = false, highPerformance = true),
                com.lagradost.desktop.ui.components.ImageQuality.currentDecodeConcurrencyLimit,
            )
        } finally {
            loader.shutdown()
            ImageLoader.resetActiveModeForTest()
        }
    }
}
