package com.lagradost.desktop.runtime.ui

import android.content.ContextWrapper
import java.awt.EventQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvSurfaceViewTest {

    private fun flushEdt() {
        EventQueue.invokeAndWait {}
    }

    private fun awaitFrameVersion(view: MpvSurfaceView, minVersion: Int, timeoutMs: Long = 5_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            flushEdt()
            if (view.frameVersion.intValue >= minVersion) return
            Thread.sleep(5)
        }
        flushEdt()
        assertTrue(view.frameVersion.intValue >= minVersion, "expected frameVersion >= $minVersion, got ${view.frameVersion.intValue}")
    }

    @Test
    fun clearFrameClosesRecentAndDrainsFreeBuffersWithoutPooling() {
        val view = MpvSurfaceView(ContextWrapper(null))
        try {
            val renderedCount = AtomicInteger(0)
            view.setRenderSize(64, 64)
            view.renderer = VideoFrameRenderer { _, _, _, _ ->
                renderedCount.incrementAndGet()
                true
            }

            awaitFrameVersion(view, 1)
            assertNotNull(view.frame, "first frame should be published")
            assertEquals(1, view.recentFrameCount)

            // Render a second frame so the first frame's buffer is returned to freeBuffers
            val v1 = view.frameVersion.intValue
            view.requestRender()
            awaitFrameVersion(view, v1 + 1)
            assertEquals(1, view.recentFrameCount)
            assertTrue(view.freeBufferCount >= 1, "replacing a frame should pool its buffer before clearFrame")

            val v2 = view.frameVersion.intValue
            view.clearFrame()
            awaitFrameVersion(view, v2 + 1)
            assertNull(view.frame, "clearFrame should clear current frame")
            assertEquals(0, view.recentFrameCount, "clearFrame should clear recent frames")
            assertEquals(0, view.freeBufferCount, "clearFrame should drain freeBuffers instead of pooling")

            // Surface remains usable after clearFrame (e.g. PlayerSession.releaseForReload)
            assertFalse(view.isDisposed)
            val v3 = view.frameVersion.intValue
            view.requestRender()
            awaitFrameVersion(view, v3 + 1)
            assertNotNull(view.frame, "surface should publish frames again after clearFrame")
        } finally {
            view.dispose()
            assertTrue(view.awaitExecutorTermination(5_000))
            flushEdt()
        }
    }

    @Test
    fun disposeIsIdempotentStopsRenderExecutorAndIgnoresLateRequests() {
        val view = MpvSurfaceView(ContextWrapper(null))
        val renderCalls = AtomicInteger(0)
        val offScreenRendered = CountDownLatch(1)

        view.setRenderSize(64, 64)
        view.offScreen = true
        view.renderer = VideoFrameRenderer { _, _, _, _ ->
            renderCalls.incrementAndGet()
            if (view.offScreen) offScreenRendered.countDown()
            true
        }

        assertTrue(offScreenRendered.await(5, TimeUnit.SECONDS), "off-screen frame should allocate offScreenBuffer")
        view.offScreen = false
        val vBefore = view.frameVersion.intValue
        view.requestRender()
        awaitFrameVersion(view, vBefore + 1)
        assertNotNull(view.frame)

        view.dispose()
        // Calling dispose() a second time must be a safe no-op
        view.dispose()

        assertTrue(view.isDisposed)
        assertTrue(view.isExecutorShutdown, "dispose() must shut down VideoSurface-Render executor")
        assertTrue(view.awaitExecutorTermination(5_000), "VideoSurface-Render executor must terminate promptly")
        flushEdt()

        assertNull(view.renderer, "dispose() must clear renderer")
        assertNull(view.frame, "dispose() must clear frame")
        assertEquals(0, view.recentFrameCount, "dispose() must clear recent frames")
        assertEquals(0, view.freeBufferCount, "dispose() must drain freeBuffers")

        val callsBefore = renderCalls.get()
        // Late calls after dispose() must not throw RejectedExecutionException or invoke renderer
        view.requestRender()
        view.setRenderSize(128, 128)
        flushEdt()
        assertEquals(callsBefore, renderCalls.get(), "disposed surface must ignore render requests")
    }

    @Test
    fun disposeDuringInFlightRenderClosesLateFrameWithoutLeaking() {
        val view = MpvSurfaceView(ContextWrapper(null))
        val renderEntered = CountDownLatch(1)
        val allowRenderFinish = CountDownLatch(1)

        view.setRenderSize(64, 64)
        view.renderer = VideoFrameRenderer { _, _, _, _ ->
            renderEntered.countDown()
            assertTrue(allowRenderFinish.await(10, TimeUnit.SECONDS), "test should unblock in-flight render")
            true
        }

        assertTrue(renderEntered.await(5, TimeUnit.SECONDS), "render thread should enter renderFrame")

        // Dispose while renderFrame is actively running on VideoSurface-Render
        view.dispose()
        assertTrue(view.isDisposed)
        assertTrue(view.isExecutorShutdown)

        allowRenderFinish.countDown()
        assertTrue(view.awaitExecutorTermination(5_000), "executor should terminate after in-flight render exits")
        flushEdt()

        assertNull(view.frame, "late frame from in-flight render must not be published after dispose")
        assertEquals(0, view.recentFrameCount, "late frame must not be added to recent after dispose")
        assertEquals(0, view.freeBufferCount, "late frame buffer must be closed, not returned to freeBuffers")
    }

    @Test
    fun freeBufferLimitTracksSmoothMotionAndDrainsWhenDisabled() {
        val view = MpvSurfaceView(ContextWrapper(null))
        try {
            view.setRenderSize(64, 64)
            var renderLatch = CountDownLatch(0)
            view.renderer = VideoFrameRenderer { _, _, _, _ ->
                renderLatch.countDown()
                true
            }

            // Wait for initial render triggered by setting renderer
            awaitFrameVersion(view, 1)

            fun renderBatchWhileEdtBlocked(count: Int) {
                val edtEntered = CountDownLatch(1)
                val releaseEdt = CountDownLatch(1)
                EventQueue.invokeLater {
                    edtEntered.countDown()
                    releaseEdt.await(10, TimeUnit.SECONDS)
                }
                assertTrue(edtEntered.await(5, TimeUnit.SECONDS), "EDT blocker should start")
                try {
                    repeat(count) {
                        renderLatch = CountDownLatch(1)
                        view.requestRender()
                        assertTrue(renderLatch.await(5, TimeUnit.SECONDS), "frame $it should render while EDT is blocked")
                    }
                } finally {
                    releaseEdt.countDown()
                }
                flushEdt()
            }

            // smoothMotion = false: freeBufferCount must stay at most 1 even when many frames are released in a burst
            view.smoothMotion = false
            renderBatchWhileEdtBlocked(6)
            assertEquals(1, view.recentFrameCount)
            assertTrue(view.freeBufferCount <= 1, "expected freeBufferCount <= 1 when smoothMotion=false, got ${view.freeBufferCount}")

            // smoothMotion = true: freeBufferCount can grow up to 4
            view.smoothMotion = true
            renderBatchWhileEdtBlocked(7)
            assertEquals(3, view.recentFrameCount)
            assertEquals(4, view.freeBufferCount, "expected freeBufferCount == 4 when smoothMotion=true")

            // Turning smoothMotion off must drain excess free buffers down to 1 and trim recent to 1
            view.smoothMotion = false
            assertTrue(view.freeBufferCount <= 1, "disabling smoothMotion must immediately drain freeBuffers to <= 1, got ${view.freeBufferCount}")
            flushEdt()
            assertEquals(1, view.recentFrameCount, "disabling smoothMotion must trim recent frames to 1")
            assertEquals(1, view.freeBufferCount, "disabling smoothMotion must keep at most 1 free buffer after EDT trim")
        } finally {
            view.dispose()
            assertTrue(view.awaitExecutorTermination(5_000))
            flushEdt()
        }
    }
}
