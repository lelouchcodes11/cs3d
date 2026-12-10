package com.lagradost.desktop.ui.shell

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AnimatedAvatarsTest {

    /** The picture [id] at time [t], 96 x 96 px, as bytes */
    private fun render(id: String, t: Float): IntArray {
        val bmp = ImageBitmap(96, 96)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bmp), Size(96f, 96f)) { drawAvatarArt(avatarArt.getValue(id), t) }
        return bmp.toPixelMap().buffer
    }

    @Test
    fun everyAvatarHasItsPicture() {
        for (avatar in animatedAvatars) {
            if (avatarArt.containsKey(avatar.id)) continue
            val stream = AnimatedAvatarsTest::class.java.classLoader.getResourceAsStream("avatars/${avatar.id}.webp")
            assertNotNull("Resource avatars/${avatar.id}.webp should exist", stream)
            val codec = org.jetbrains.skia.Codec.makeFromData(org.jetbrains.skia.Data.makeFromBytes(stream.use { it.readBytes() }))
            assertTrue("Avatar ${avatar.id} frameCount should be >= 1", codec.frameCount >= 1)
        }
        for (id in avatarArt.keys) assertNotNull("Drawn avatar $id should be in the picker", animatedAvatar(id))
    }

    @Test
    fun drawnPicturesRenderAtEveryTimeAndLoopWithoutASeam() {
        for (id in avatarArt.keys) {
            val first = render(id, 0f)
            assertTrue("$id should paint something", first.any { it != 0 })
            for (t in listOf(0.7f, 1.1f, 2.5f, 3.9f)) render(id, t)
            val last = render(id, ART_LOOP)
            var off = 0
            for (i in first.indices) for (sh in intArrayOf(0, 8, 16)) if (kotlin.math.abs(((first[i] shr sh) and 0xFF) - ((last[i] shr sh) and 0xFF)) > 10) { off++; break }
            assertTrue("$id: the loop must end where it starts ($off of ${first.size} pixels differ)", off < first.size / 100)
        }
    }

    @Test
    fun defaultAvatarIsDrawn() {
        for (i in 0..7) assertTrue(avatarArt.containsKey(defaultAnimatedAvatar(i).id))
        assertEquals("ninja", defaultAnimatedAvatar(0).id)
    }

    @Test
    fun allGroupsRepresented() {
        val groups = animatedAvatars.map { it.group }.distinct()
        assertEquals(animatedAvatarGroups.sorted(), groups.sorted())
        for (g in animatedAvatarGroups) assertTrue("Group $g should have avatars", animatedAvatars.count { it.group == g } >= 5)
    }

    @Test
    fun clipsLoadAsyncRunsOffCallerThreadDeduplicatesAndBoundsParallelism() = runBlocking {
        val clipIds = animatedAvatars.filter { !avatarArt.containsKey(it.id) }.take(6).map { it.id }
        assertTrue("Expected at least 6 scene clips", clipIds.size == 6)

        // 1. Off-caller-thread decode, cache population, and post-close frame rendering
        Clips.clearCacheForTest()
        val callerThread = Thread.currentThread().name
        val decodeThread = AtomicReference<String?>(null)
        try {
            Clips.onDecodeForTest = { decodeThread.set(Thread.currentThread().name) }
            assertNull(Clips.cached(clipIds[0]))
            val clip = Clips.loadAsync(clipIds[0])
            assertNotNull("Scene clip ${clipIds[0]} should load asynchronously", clip)
            assertTrue(
                "Clips.loadAsync should run off caller thread (caller=$callerThread, decode=${decodeThread.get()})",
                decodeThread.get() != null && decodeThread.get() != callerThread,
            )
            assertSame(clip, Clips.cached(clipIds[0]))
            // Verify the decoded clip still renders cleanly after Codec/Data/Bitmap handles are closed
            Surface.makeRasterN32Premul(64, 64).use { surface ->
                clip!!.draw(surface.canvas, 64f, 0f, 1f)
                clip.draw(surface.canvas, 64f, clip.seconds / 2f, 1f)
            }
        } finally {
            Clips.onDecodeForTest = null
        }

        // 2. Concurrent deduplication
        Clips.clearCacheForTest()
        val dedupCount = AtomicInteger(0)
        try {
            Clips.onDecodeForTest = {
                dedupCount.incrementAndGet()
                Thread.sleep(40)
            }
            val results = (1..8).map { async { Clips.loadAsync(clipIds[1]) } }.awaitAll()
            assertEquals("Concurrent Clips.loadAsync calls for same ID should decode once", 1, dedupCount.get())
            val first = results.first()
            assertNotNull(first)
            for (c in results) assertSame(first, c)
        } finally {
            Clips.onDecodeForTest = null
        }

        // 3. Bounded parallelism (<= 2)
        Clips.clearCacheForTest()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        try {
            Clips.onDecodeForTest = {
                val now = active.incrementAndGet()
                peak.accumulateAndGet(now, ::maxOf)
                try {
                    Thread.sleep(40)
                } finally {
                    active.decrementAndGet()
                }
            }
            val results = clipIds.map { id -> async { Clips.loadAsync(id) } }.awaitAll()
            assertTrue("All 6 scene clips should load", results.all { it != null })
            assertTrue("Clips.loadAsync peak parallelism should be <= 2 (was ${peak.get()})", peak.get() <= 2)
        } finally {
            Clips.onDecodeForTest = null
            Clips.clearCacheForTest()
        }
    }
}
