package com.lagradost.desktop.ui.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Motion
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AnimatedAvatarsTest {

    @get:Rule
    val compose = createComposeRule()

    private var savedPerformance = PerformanceMode.Auto
    private var savedMotionChoice = Motion.Full
    private var savedAnimatedProfiles = true

    @Before
    fun saveAppearance() {
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        savedAnimatedProfiles = Appearance.animatedProfiles
        Appearance.performance = PerformanceMode.Smooth
        Appearance.motionChoice = Motion.Full
        Appearance.animatedProfiles = true
        Clips.maxCacheBytesForTest = null
        Clips.onDecodeForTest = null
        Clips.clearCacheForTest()
    }

    @After
    fun restoreAppearance() {
        Clips.onDecodeForTest = null
        Clips.maxCacheBytesForTest = null
        Clips.clearCacheForTest()
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        Appearance.animatedProfiles = savedAnimatedProfiles
    }

    /** The picture [id] at time [t], 96 x 96 px, as bytes */
    private fun render(id: String, t: Float): IntArray {
        val bmp = ImageBitmap(96, 96)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bmp), Size(96f, 96f)) { drawAvatarArt(avatarArt.getValue(id), t) }
        return bmp.toPixelMap().buffer
    }

    @Test
    fun continuousPreviewsPauseWithinTheLoopAndResumeAfterInput() = runBlocking {
        for (durations in listOf(null, listOf(80, 90))) {
            val waits = mutableListOf<Long>()
            val frames = mutableListOf<Float>()
            var idle = false
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                playAvatarFrames(3f, true, durations, idle = { idle }, pause = { ms ->
                    waits.add(ms)
                    if (waits.size == 3) awaitCancellation()
                    idle = waits.size == 1
                }) { frames.add(it) }
            }
            job.cancelAndJoin()
            assertEquals(if (durations == null) listOf(33L, 2000L, 33L) else listOf(80L, 2000L, 90L), waits)
            assertEquals(2, frames.size)
            if (durations != null) assertEquals(0.08f, frames.last(), 0.0001f)
        }
    }

    @Test
    fun singleFramePicturesScheduleNoRedraws() = runBlocking {
        playAvatarFrames(1f, true, listOf(1000), idle = { false }, pause = { error("timer") }) {
            error("redraw")
        }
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

    @Test
    fun singleFrameDecodeDecodesOnlyFrameZeroUpgradesToFullAndReusesFullClip() {
        val sceneId = animatedAvatars.first { !avatarArt.containsKey(it.id) }.id

        val single = Clips.get(sceneId, firstFrameOnly = true) as? CodecClip
        assertNotNull("Single-frame clip should load", single)
        assertEquals(1, single!!.frames.size)
        assertTrue(single.firstFrameOnly)
        assertFalse(single.isClosed)
        assertEquals(
            single.frames[0].width.toLong() * single.frames[0].height.toLong() * 4L,
            single.estimatedBytes,
        )
        assertSame(single, Clips.cached(sceneId, firstFrameOnly = true))
        assertNull(Clips.cached(sceneId, firstFrameOnly = false))
        assertTrue(Clips.isLoaded(sceneId, firstFrameOnly = true))
        assertFalse(Clips.isLoaded(sceneId, firstFrameOnly = false))

        val full = Clips.get(sceneId, firstFrameOnly = false) as? CodecClip
        assertNotNull("Full clip upgrade should succeed", full)
        assertTrue("Full clip should decode multiple frames", full!!.frames.size > 1)
        assertFalse(full.firstFrameOnly)
        assertFalse(full.isClosed)
        assertTrue("Full clip should track more bytes than single frame", full.estimatedBytes > single.estimatedBytes)
        assertTrue("Replaced unpinned single-frame clip should be closed", single.isClosed)
        assertTrue("Replaced single-frame Skia Image handles should be closed", single.frames.all { it.isClosed })

        val decodeCalls = AtomicInteger(0)
        Clips.onDecodeForTest = { decodeCalls.incrementAndGet() }
        val reusedForStatic = Clips.get(sceneId, firstFrameOnly = true)
        assertSame("Static request should reuse already-cached full clip", full, reusedForStatic)
        assertEquals("Reusing full clip for static request should not re-decode", 0, decodeCalls.get())
    }

    @Test
    fun byteBudgetLruEvictionClosesEvictedClipsAndGuardsLateDraw() {
        val sceneIds = animatedAvatars.filter { !avatarArt.containsKey(it.id) }.take(3).map { it.id }
        assertEquals(3, sceneIds.size)

        val clip0 = Clips.get(sceneIds[0], firstFrameOnly = true) as CodecClip
        val clip1 = Clips.get(sceneIds[1], firstFrameOnly = true) as CodecClip
        val budget = clip0.estimatedBytes + clip1.estimatedBytes
        Clips.maxCacheBytesForTest = budget

        // Access clip0 so clip1 becomes the least-recently-used entry
        assertSame(clip0, Clips.cached(sceneIds[0], firstFrameOnly = true))

        val clip2 = Clips.get(sceneIds[2], firstFrameOnly = true) as CodecClip
        assertFalse(clip0.isClosed)
        assertFalse(clip2.isClosed)
        assertTrue("LRU clip1 should be evicted and closed", clip1.isClosed)
        assertTrue("Evicted clip1 Skia Images should be closed", clip1.frames.all { it.isClosed })
        assertNull(Clips.cached(sceneIds[1], firstFrameOnly = true))
        assertSame(clip0, Clips.cached(sceneIds[0], firstFrameOnly = true))
        assertSame(clip2, Clips.cached(sceneIds[2], firstFrameOnly = true))
        assertTrue(
            "Cached bytes (${Clips.cachedBytesForTest()}) should remain within budget ($budget)",
            Clips.cachedBytesForTest() <= budget,
        )

        // Late draw call on a closed clip must return safely without throwing
        Surface.makeRasterN32Premul(64, 64).use { surface ->
            clip1.draw(surface.canvas, 64f, 0f, 1f)
        }
    }

    @Test
    fun pinnedClipsSkipEvictionAndDeferCloseUntilUnpinned() {
        val sceneIds = animatedAvatars.filter { !avatarArt.containsKey(it.id) }.take(2).map { it.id }
        assertEquals(2, sceneIds.size)

        // 1. Pinned clip survives LRU eviction and closes on unpin
        val clip0 = Clips.get(sceneIds[0], firstFrameOnly = true) as CodecClip
        Clips.maxCacheBytesForTest = clip0.estimatedBytes
        assertTrue(Clips.pin(clip0))

        val clip1 = Clips.get(sceneIds[1], firstFrameOnly = true) as CodecClip
        assertFalse("Pinned clip0 should not be closed while pinned", clip0.isClosed)
        assertSame(clip0, Clips.cached(sceneIds[0], firstFrameOnly = true))
        assertSame(clip1, Clips.cached(sceneIds[1], firstFrameOnly = true))
        assertFalse(clip1.isClosed)

        Clips.unpin(clip0)
        assertTrue("Clip0 should be evicted and closed as soon as unpinned", clip0.isClosed)
        assertNull(Clips.cached(sceneIds[0], firstFrameOnly = true))
        assertSame(clip1, Clips.cached(sceneIds[1], firstFrameOnly = true))
        assertTrue(Clips.cachedBytesForTest() <= clip0.estimatedBytes)

        // 2. Upgrading a pinned single-frame clip defers closing the old clip until unpin
        Clips.maxCacheBytesForTest = null
        Clips.clearCacheForTest()
        val single = Clips.get(sceneIds[0], firstFrameOnly = true) as CodecClip
        assertTrue(Clips.pin(single))

        val full = Clips.get(sceneIds[0], firstFrameOnly = false) as CodecClip
        assertFalse("Upgraded full clip should be open", full.isClosed)
        assertFalse("Pinned replaced single-frame clip must stay open until unpinned", single.isClosed)

        Clips.unpin(single)
        assertTrue("Replaced single-frame clip should close immediately on unpin", single.isClosed)
        assertFalse("Upgraded full clip should remain open", full.isClosed)
    }

    @Test
    fun concurrentStaticAndAnimatedLoadAsyncReturnsFullClipForAnimatedCaller() = runBlocking {
        val sceneId = animatedAvatars.first { !avatarArt.containsKey(it.id) }.id
        Clips.onDecodeForTest = { Thread.sleep(30) }

        val staticDeferred = async { Clips.loadAsync(sceneId, firstFrameOnly = true) }
        val fullDeferred = async { Clips.loadAsync(sceneId, firstFrameOnly = false) }
        val staticResult = staticDeferred.await()
        val fullResult = fullDeferred.await() as? CodecClip

        assertNotNull(staticResult)
        assertNotNull(fullResult)
        assertFalse("Full request must not be satisfied by a single-frame clip", fullResult!!.firstFrameOnly)
        assertTrue("Full request must decode all frames", fullResult.frames.size > 1)
    }

    @Test
    fun maxCacheBytesUsesLowEndAndDefaultBudgets() {
        Clips.maxCacheBytesForTest = null
        Appearance.performance = PerformanceMode.Light
        assertEquals(4L * 1024L * 1024L, Clips.maxCacheBytes())

        Appearance.performance = PerformanceMode.Smooth
        assertEquals(16L * 1024L * 1024L, Clips.maxCacheBytes())
    }

    @Test
    fun animatedAvatarViewDecodesFrameZeroWhenStaticAndUpgradesWhenProfilesMoveEnabled() {
        val sceneId = animatedAvatars.first { !avatarArt.containsKey(it.id) }.id
        Appearance.performance = PerformanceMode.Smooth
        Appearance.motionChoice = Motion.Full
        Appearance.animatedProfiles = false
        assertFalse("profilesMove should be false when animatedProfiles is disabled", Appearance.profilesMove)

        var showAvatar by mutableStateOf(true)
        compose.setContent {
            FluentTheme {
                if (showAvatar) {
                    AnimatedAvatarView(id = sceneId, size = 48.dp, background = Color.Black)
                }
            }
        }

        val deadline1 = System.nanoTime() + 5_000_000_000L
        while (Clips.cached(sceneId, firstFrameOnly = true) == null && System.nanoTime() < deadline1) {
            compose.waitForIdle()
            Thread.sleep(20)
        }
        compose.waitForIdle()

        val staticClip = Clips.cached(sceneId, firstFrameOnly = true) as? CodecClip
        assertNotNull("AnimatedAvatarView should load frame 0 when profilesMove is false", staticClip)
        assertTrue("Static view should decode only frame 0", staticClip!!.firstFrameOnly)
        assertEquals(1, staticClip.frames.size)
        assertNull("Full clip should not be cached while profilesMove is false", Clips.cached(sceneId, firstFrameOnly = false))

        // Enable profilesMove at runtime -> view should upgrade to full animated clip and close replaced static clip
        Appearance.animatedProfiles = true
        assertTrue("profilesMove should be true when animatedProfiles is enabled in Smooth mode", Appearance.profilesMove)

        val deadline2 = System.nanoTime() + 5_000_000_000L
        while (Clips.cached(sceneId, firstFrameOnly = false) == null && System.nanoTime() < deadline2) {
            compose.waitForIdle()
            Thread.sleep(20)
        }
        compose.waitForIdle()

        val fullClip = Clips.cached(sceneId, firstFrameOnly = false) as? CodecClip
        assertNotNull("AnimatedAvatarView should upgrade to full clip when profilesMove turns on", fullClip)
        assertFalse(fullClip!!.firstFrameOnly)
        assertTrue(fullClip.frames.size > 1)
        assertFalse(fullClip.isClosed)
        assertTrue("Old single-frame clip should be closed after DisposableEffect unpins it", staticClip.isClosed)

        // Unmounting the composable unpins the clip so eviction can close it immediately
        Clips.maxCacheBytesForTest = 1L
        showAvatar = false
        compose.waitForIdle()
        assertTrue("Unmounting AnimatedAvatarView should unpin and close over-budget clip", fullClip.isClosed)
    }
}
