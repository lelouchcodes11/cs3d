package com.lagradost.desktop.ui.shell

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ProfileIconsTest {

    @Test
    fun catalogContainsAllIcons() {
        assertEquals(359, ProfileIconCatalog.all.size)
        assertEquals(29, ProfileIconCatalog.categories.size)
    }

    @Test
    fun defaultIconIsOneOfTheClassics() {
        val defaultIcon = ProfileIconCatalog.defaultFor(0)
        assertEquals("the_classics_scarlet_chilleez", defaultIcon.id)
        assertEquals("Scarlet Chilleez", defaultIcon.name)
        assertEquals("The Classics", defaultIcon.category)
    }

    @Test
    fun coolDefaultsAreAvailableAndLoadable() {
        assertTrue(ProfileIconCatalog.coolDefaults.isNotEmpty())
        for (icon in ProfileIconCatalog.coolDefaults) {
            val bmp = ProfileIconLoader.load(icon.id)
            assertNotNull("Cool default icon ${icon.id} should load successfully", bmp)
        }
    }

    @Test
    fun everyCatalogIconHasValidWebpResource() {
        for (icon in ProfileIconCatalog.all) {
            val stream = ProfileIconsTest::class.java.classLoader.getResourceAsStream("profile_icons/${icon.id}.webp")
            assertNotNull("Resource profile_icons/${icon.id}.webp must exist", stream)
            val bytes = stream.use { it.readBytes() }
            assertTrue("Icon ${icon.id} should not be empty", bytes.isNotEmpty())
        }
    }

    @Test
    fun loadAsyncRunsOffCallerThreadAndPopulatesCache() = runBlocking {
        val iconId = ProfileIconCatalog.all.first().id
        ProfileIconLoader.clearCacheForTest()
        val callerThread = Thread.currentThread().name
        val decodeThread = AtomicReference<String?>(null)
        try {
            ProfileIconLoader.onDecodeForTest = {
                decodeThread.set(Thread.currentThread().name)
            }
            assertNull(ProfileIconLoader.cached(iconId))
            val bmp = ProfileIconLoader.loadAsync(iconId)
            assertNotNull("Icon $iconId should load asynchronously", bmp)
            assertNotNull("Decode hook should have run", decodeThread.get())
            assertTrue(
                "loadAsync should decode off caller thread (caller=$callerThread, decode=${decodeThread.get()})",
                decodeThread.get() != callerThread,
            )
            assertSame("cached() should return the decoded bitmap synchronously", bmp, ProfileIconLoader.cached(iconId))
        } finally {
            ProfileIconLoader.onDecodeForTest = null
        }
    }

    @Test
    fun loadAsyncDeduplicatesConcurrentRequests() = runBlocking {
        val iconId = ProfileIconCatalog.all[1].id
        ProfileIconLoader.clearCacheForTest()
        val decodeCount = AtomicInteger(0)
        try {
            ProfileIconLoader.onDecodeForTest = {
                decodeCount.incrementAndGet()
                Thread.sleep(40)
            }
            val results = (1..10).map { async { ProfileIconLoader.loadAsync(iconId) } }.awaitAll()
            assertEquals("Concurrent requests for the same icon should decode once", 1, decodeCount.get())
            val first = results.first()
            assertNotNull(first)
            for (bmp in results) {
                assertSame("All concurrent callers should receive the same bitmap instance", first, bmp)
            }
        } finally {
            ProfileIconLoader.onDecodeForTest = null
        }
    }

    @Test
    fun loadAsyncRespectsBoundedParallelism() = runBlocking {
        val ids = ProfileIconCatalog.all.take(16).map { it.id }
        ProfileIconLoader.clearCacheForTest()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val decoded = AtomicInteger(0)
        try {
            ProfileIconLoader.onDecodeForTest = {
                val now = active.incrementAndGet()
                peak.accumulateAndGet(now, ::maxOf)
                decoded.incrementAndGet()
                try {
                    Thread.sleep(30)
                } finally {
                    active.decrementAndGet()
                }
            }
            val results = ids.map { id -> async { ProfileIconLoader.loadAsync(id) } }.awaitAll()
            assertEquals(ids.size, decoded.get())
            assertTrue("All icons should decode successfully", results.all { it != null })
            assertTrue("Peak parallelism should be bounded to <= 4 (was ${peak.get()})", peak.get() <= 4)
        } finally {
            ProfileIconLoader.onDecodeForTest = null
        }
    }

    @Test
    fun loadAsyncCachesMissingIcons() = runBlocking {
        val missingId = "nonexistent_icon_for_test_12345"
        ProfileIconLoader.clearCacheForTest()
        val decodeCount = AtomicInteger(0)
        try {
            ProfileIconLoader.onDecodeForTest = { decodeCount.incrementAndGet() }
            assertNull(ProfileIconLoader.loadAsync(missingId))
            assertTrue(ProfileIconLoader.isMissing(missingId))
            assertNull(ProfileIconLoader.loadAsync(missingId))
            assertEquals("Missing icon should only attempt decoding once", 1, decodeCount.get())
        } finally {
            ProfileIconLoader.onDecodeForTest = null
        }
    }

    @Test
    fun loadAsyncCancellationDoesNotBreakSharedWaiter() = runBlocking {
        val iconId = ProfileIconCatalog.all[2].id
        ProfileIconLoader.clearCacheForTest()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            ProfileIconLoader.onDecodeForTest = {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val waiterA = async(Dispatchers.Default) { ProfileIconLoader.loadAsync(iconId) }
            val waiterB = async(Dispatchers.Default) { ProfileIconLoader.loadAsync(iconId) }
            assertTrue("Decode should start", started.await(5, TimeUnit.SECONDS))
            delay(15)
            waiterA.cancel()
            release.countDown()
            val resultB = waiterB.await()
            assertNotNull("Second waiter should still receive decoded bitmap after first cancels", resultB)
            assertSame(resultB, ProfileIconLoader.cached(iconId))
        } finally {
            release.countDown()
            ProfileIconLoader.onDecodeForTest = null
        }
    }
}
