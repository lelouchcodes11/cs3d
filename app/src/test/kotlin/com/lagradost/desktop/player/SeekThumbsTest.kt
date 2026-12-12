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
}
