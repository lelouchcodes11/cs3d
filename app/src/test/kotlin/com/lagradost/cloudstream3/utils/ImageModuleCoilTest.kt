package com.lagradost.cloudstream3.utils

import coil3.Canvas
import coil3.Image
import coil3.memory.MemoryCache
import com.lagradost.desktop.runtime.ContextImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageModuleCoilTest {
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
}
