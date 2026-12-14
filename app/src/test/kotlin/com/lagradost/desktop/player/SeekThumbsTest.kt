package com.lagradost.desktop.player

import androidx.compose.ui.graphics.ImageBitmap
import com.lagradost.desktop.runtime.AndroidRuntime
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.awt.EventQueue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SeekThumbsTest {
    private var prevDataDir: File? = null
    private var tempDir: File? = null

    @Before
    fun setUp() {
        prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        if (!AndroidRuntime.isInitialized) {
            tempDir = Files.createTempDirectory("seekthumbs-test").toFile()
            AndroidRuntime.init(tempDir!!)
        }
    }

    @After
    fun tearDown() {
        prevDataDir?.let { AndroidRuntime.init(it) }
        tempDir?.deleteRecursively()
    }

    private fun source() = SeekThumbs.Source(
        url = "https://example.invalid/video.mp4",
        userAgent = null,
        referer = null,
        headers = emptyMap(),
    )

    @Test
    fun limitedPreloadingReducesLongVideoGridAndKeepsShortVideoCoverage() {
        val normal = SeekThumbs(source(), 3_600_000L, limited = false)
        val limited = SeekThumbs(source(), 3_600_000L, limited = true)
        assertEquals(72, normal.count)
        assertEquals(320, normal.previewWidth)
        assertEquals(48, limited.count)
        assertEquals(256, limited.previewWidth)
        assertEquals(20, SeekThumbs(source(), 120_000L, limited = true).count)
        val last = ImageBitmap(32, 18)
        limited.publishFrame(limited.count - 1, last)
        assertEquals(last, limited.frameAt(1f))
        limited.close()
        limited.publishFrame(0, last)
        assertNull(limited.frameAt(0f))
    }

    @Test
    fun publishFrameDispatchesReadyIncrementThroughUiDispatcher() {
        val queued = CopyOnWriteArrayList<Runnable>()
        val thumbs = SeekThumbs(
            source = source(),
            durationMs = 120_000L,
            dispatchUi = { queued.add(it) },
        )

        val bgReadyAfterPublish = AtomicInteger(-1)
        val latch = CountDownLatch(1)
        Thread {
            thumbs.publishFrame(0, ImageBitmap(32, 18))
            bgReadyAfterPublish.set(thumbs.ready)
            latch.countDown()
        }.start()

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(0, bgReadyAfterPublish.get(), "ready must not be mutated synchronously on the background thread")
        assertEquals(1, queued.size, "publishFrame should enqueue a UI-thread ready update")
        assertEquals(0, thumbs.ready)

        queued.forEach { it.run() }
        assertEquals(1, thumbs.ready)
        assertNotNull(thumbs.frameAt(0f))
    }

    @Test
    fun queuedReadyCallbackIsSkippedAfterClose() {
        val queued = CopyOnWriteArrayList<Runnable>()
        val thumbs = SeekThumbs(
            source = source(),
            durationMs = 120_000L,
            dispatchUi = { queued.add(it) },
        )

        thumbs.publishFrame(0, ImageBitmap(32, 18))
        assertEquals(1, queued.size)
        assertEquals(0, thumbs.ready)

        thumbs.close()
        queued.forEach { it.run() }

        assertEquals(0, thumbs.ready, "ready++ queued before close() must be skipped")
        assertNull(thumbs.frameAt(0f))
    }

    @Test
    fun defaultDispatcherUpdatesReadyOnEdt() {
        val ranOnEdt = AtomicBoolean(false)
        val thumbs = SeekThumbs(
            source = source(),
            durationMs = 120_000L,
        )

        val publishDone = CountDownLatch(1)
        Thread {
            thumbs.publishFrame(0, ImageBitmap(32, 18))
            publishDone.countDown()
        }.start()
        assertTrue(publishDone.await(5, TimeUnit.SECONDS))

        val edtFlush = CountDownLatch(1)
        EventQueue.invokeLater {
            ranOnEdt.set(EventQueue.isDispatchThread() && thumbs.ready == 1)
            edtFlush.countDown()
        }
        assertTrue(edtFlush.await(5, TimeUnit.SECONDS))
        assertTrue(ranOnEdt.get(), "Default SeekThumbs dispatcher should increment ready on the AWT EDT")
        thumbs.close()
    }

    @Test
    fun decodeFrameSingleDecodesLetterboxedJpegWithSkiaAndDetectsBars() {
        // Encode a 160x90 JPEG with 20px black bars top/bottom and a bright center region
        val bitmap = org.jetbrains.skia.Bitmap().apply {
            allocN32Pixels(160, 90)
        }
        val canvas = org.jetbrains.skia.Canvas(bitmap)
        val black = org.jetbrains.skia.Paint().apply { color = 0xFF000000.toInt() }
        val bright = org.jetbrains.skia.Paint().apply { color = 0xFFE0E0E0.toInt() }
        try {
            canvas.drawRect(org.jetbrains.skia.Rect.makeXYWH(0f, 0f, 160f, 90f), black)
            canvas.drawRect(org.jetbrains.skia.Rect.makeXYWH(0f, 20f, 160f, 50f), bright)
        } finally {
            black.close()
            bright.close()
            canvas.close()
        }
        val jpegBytes = org.jetbrains.skia.Image.makeFromBitmap(bitmap).use { img ->
            img.encodeToData(org.jetbrains.skia.EncodedImageFormat.JPEG, 90)!!.bytes
        }
        bitmap.close()

        val thumbs = SeekThumbs(
            source = source(),
            durationMs = 120_000L,
            dispatchUi = { it.run() },
        )
        val decoded = thumbs.decodeFrame(jpegBytes)
        assertEquals(160, decoded.width)
        assertEquals(90, decoded.height)
        assertEquals(160 to 90, thumbs.frameSize())
        val content = thumbs.content()
        assertNotNull(content, "Letterboxed JPEG must report cropped content bounds")
        assertTrue(content[1] in 16..24, "Expected top bar around y=20, got ${content[1]}")
        assertTrue(content[3] in 66..74, "Expected bottom bar around y=70, got ${content[3]}")
        thumbs.close()
    }

    @Test
    fun seekThumbsGatingDefersAndPausesWhenGovernorIsOverloaded() {
        assertTrue(
            com.lagradost.desktop.ui.screens.player.PlayerSession.shouldAllowSeekThumbsStart(
                seekPreviewsOn = true,
                lowEndActive = false,
                governorLevel = 0,
                released = false,
            ),
        )
        assertTrue(
            !com.lagradost.desktop.ui.screens.player.PlayerSession.shouldAllowSeekThumbsStart(
                seekPreviewsOn = true,
                lowEndActive = false,
                governorLevel = 1,
                released = false,
            ),
            "Overloaded governor must defer starting SeekThumbs",
        )
        assertTrue(
            !com.lagradost.desktop.ui.screens.player.PlayerSession.shouldPauseSeekThumbs(
                isPlaying = true,
                bufferHeadroomMs = 20_000L,
                governorLevel = 0,
            ),
        )
        assertTrue(
            com.lagradost.desktop.ui.screens.player.PlayerSession.shouldPauseSeekThumbs(
                isPlaying = true,
                bufferHeadroomMs = 20_000L,
                governorLevel = 1,
            ),
            "Overloaded governor must pause active SeekThumbs",
        )
        assertTrue(
            !com.lagradost.desktop.ui.screens.player.PlayerSession.shouldAllowSeekThumbsStart(
                seekPreviewsOn = true,
                lowEndActive = false,
                governorLevel = 0,
                released = false,
                graphicsRestricted = true,
            ),
            "Restricted graphics must block starting SeekThumbs even if governorLevel is 0",
        )
    }

    @Test
    fun seekThumbsStartIsBlockedWheneverGraphicsPolicyIsRestricted() {
        val prevApi = com.lagradost.desktop.platform.Graphics.api
        val prevFellBack = com.lagradost.desktop.platform.Graphics.fellBack
        val prevNote = com.lagradost.desktop.platform.Graphics.note
        try {
            // Explicit graphicsRestricted = true blocks even if seekPreviewsOn=true and lowEndActive=false
            assertTrue(
                !com.lagradost.desktop.ui.screens.player.PlayerSession.shouldAllowSeekThumbsStart(
                    seekPreviewsOn = true,
                    lowEndActive = false,
                    governorLevel = 0,
                    released = false,
                    graphicsRestricted = true,
                ),
                "Restricted graphics must block SeekThumbs start",
            )

            // Default argument reads Graphics.policy.restricted
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
            assertTrue(
                !com.lagradost.desktop.ui.screens.player.PlayerSession.shouldAllowSeekThumbsStart(
                    seekPreviewsOn = true,
                    lowEndActive = false,
                    governorLevel = 0,
                    released = false,
                ),
                "Software renderer must block SeekThumbs start via Graphics.policy.restricted",
            )

            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("OPENGL", didFallBack = true)
            assertTrue(
                !com.lagradost.desktop.ui.screens.player.PlayerSession.shouldAllowSeekThumbsStart(
                    seekPreviewsOn = true,
                    lowEndActive = false,
                    governorLevel = 0,
                    released = false,
                ),
                "Automatic Direct3D fallback must block SeekThumbs start via Graphics.policy.restricted",
            )

            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            assertTrue(
                com.lagradost.desktop.ui.screens.player.PlayerSession.shouldAllowSeekThumbsStart(
                    seekPreviewsOn = true,
                    lowEndActive = false,
                    governorLevel = 0,
                    released = false,
                ),
                "Normal Direct3D must allow SeekThumbs start when other gates pass",
            )
        } finally {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }
}
