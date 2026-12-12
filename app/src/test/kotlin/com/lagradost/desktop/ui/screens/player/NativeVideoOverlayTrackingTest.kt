package com.lagradost.desktop.ui.screens.player

import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.platform.WinProbe
import com.lagradost.desktop.platform.WindowsTouch
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Panel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeVideoOverlayTrackingTest {
    @Test
    fun videoCanvasHandleTracksPeerLifetimeAndReuse() {
        EventQueue.invokeAndWait {
            val frame = Frame()
            try {
                val canvas = Canvas()
                var next = 70L
                val handles = VideoCanvasHandles { next++ }
                handles.watch(canvas)
                assertEquals(0L, handles.handle(canvas))
                frame.add(canvas)
                frame.addNotify()
                assertEquals(70L, handles.handle(canvas))
                assertTrue(70L in handles)
                frame.remove(canvas)
                assertFalse(70L in handles)
                frame.add(canvas)
                assertEquals(71L, handles.handle(canvas))
                frame.dispose()
                assertFalse(71L in handles)
            } finally {
                frame.dispose()
            }
        }
    }

    @Test
    fun prewarmedOverlayExpiresAndCheckoutCancelsPendingHide() {
        val pool = IdleOverlay<Frame>(idleMs = 50, warmMs = 30)
        val expired = CountDownLatch(1)
        val playing = Frame()
        val unused = Frame()
        try {
            EventQueue.invokeAndWait {
                playing.setSize(64, 64)
                playing.isVisible = true
                pool.keep(playing, warming = true)
                assertTrue(pool.take() === playing)
                assertFalse(playing.isVisible)
                playing.isVisible = true

                unused.addWindowListener(object : java.awt.event.WindowAdapter() {
                    override fun windowClosed(e: java.awt.event.WindowEvent) { expired.countDown() }
                })
                unused.setSize(64, 64)
                unused.isVisible = true
                pool.keep(unused, warming = true)
            }
            assertTrue(expired.await(5, TimeUnit.SECONDS))
            EventQueue.invokeAndWait {
                assertFalse(pool.occupied)
                assertFalse(unused.isDisplayable)
                assertTrue(playing.isVisible, "a stale timer hid the active controls")
            }
        } finally {
            EventQueue.invokeAndWait {
                pool.take()?.dispose()
                unused.dispose()
                playing.dispose()
            }
        }
    }

    @Test
    fun overlayOwnerPausedStateTracksVisibilityAndIconification() {
        assertTrue(isOverlayOwnerPaused(null))
        EventQueue.invokeAndWait {
            val frame = Frame()
            try {
                assertTrue(isOverlayOwnerPaused(frame), "hidden frame must pause overlay sync")
                frame.setSize(200, 150)
                frame.isVisible = true
                assertFalse(isOverlayOwnerPaused(frame), "showing normal frame must not be paused")
                frame.extendedState = Frame.ICONIFIED
                assertTrue(isOverlayOwnerPaused(frame), "iconified frame must pause overlay sync")
                frame.extendedState = Frame.NORMAL
                assertFalse(isOverlayOwnerPaused(frame), "restored frame must resume overlay sync")
            } finally {
                frame.dispose()
            }
        }
    }

    @Test
    fun recursiveContainerWatcherTracksNestedAdditionsAndRemovesAllListenersOnDetach() {
        val root = Panel()
        val existingChild = Panel()
        root.add(existingChild)
        val additions = AtomicInteger(0)
        val watcher = RecursiveContainerWatcher(root) { additions.incrementAndGet() }

        watcher.attach()
        assertEquals(1, root.containerListeners.size)
        assertEquals(1, existingChild.containerListeners.size)

        // Adding a leaf inside an existing nested container triggers callback
        existingChild.add(Canvas())
        assertEquals(1, additions.get())

        // Adding a new nested container dynamically attaches watcher to it
        val dynamicChild = Panel()
        existingChild.add(dynamicChild)
        assertEquals(2, additions.get())
        assertEquals(1, dynamicChild.containerListeners.size)

        // Adding a canvas inside the dynamically added container also triggers callback
        dynamicChild.add(Canvas())
        assertEquals(3, additions.get())

        // Removing the dynamic subtree detaches its listener
        existingChild.remove(dynamicChild)
        assertEquals(0, dynamicChild.containerListeners.size)

        // Detaching watcher removes every remaining listener without leaks
        watcher.detach()
        assertEquals(0, root.containerListeners.size)
        assertEquals(0, existingChild.containerListeners.size)
    }

    @Test
    fun nativeVideoWorkerExecutesOffEdt() {
        val latch = CountDownLatch(1)
        val onEdt = AtomicBoolean(true)
        val threadName = AtomicReference<String>("")
        EventQueue.invokeAndWait {
            NativeVideo.runOffEdt {
                onEdt.set(EventQueue.isDispatchThread())
                threadName.set(Thread.currentThread().name)
                latch.countDown()
            }
        }
        assertTrue(latch.await(3, TimeUnit.SECONDS), "off-EDT worker must execute task")
        assertFalse(onEdt.get(), "Win32 worker task must never run on the AWT EDT")
        assertEquals("native-video-win32", threadName.get())
    }

    @Test
    fun win32HelpersAreSafeNoOpsOnNonWindows() {
        if (DesktopPlatform.isWindows) return
        EventQueue.invokeAndWait {
            val frame = Frame()
            try {
                frame.setSize(100, 100)
                frame.addNotify()
                assertEquals(0L, WinProbe.handleOf(frame))
                assertFalse(WinProbe.raise(1234L))
                assertFalse(WindowsTouch.install(frame))
                WindowsTouch.installAsync(frame)
                NativeVideo.fitChildren()
                NativeVideo.fitChildrenAsync()
            } finally {
                frame.dispose()
            }
        }
    }

    @Test
    fun playerFocusRecoverySkipsWhenUnfocusedMinimizedOrModalOpen() {
        assertFalse(isMainWindowActive(null))
        assertTrue(
            shouldRestorePlayerFocus(
                mainWindowActive = true,
                rootFocused = false,
                hasModalDialog = false,
                typing = false,
                delayEditing = false,
                overlayTextActive = false,
            ),
        )
        assertFalse(
            shouldRestorePlayerFocus(
                mainWindowActive = false,
                rootFocused = false,
                hasModalDialog = false,
                typing = false,
                delayEditing = false,
                overlayTextActive = false,
            ),
            "must skip focus restoration when main window is unfocused or minimized",
        )
        assertFalse(
            shouldRestorePlayerFocus(
                mainWindowActive = true,
                rootFocused = true,
                hasModalDialog = false,
                typing = false,
                delayEditing = false,
                overlayTextActive = false,
            ),
        )
        assertFalse(
            shouldRestorePlayerFocus(
                mainWindowActive = true,
                rootFocused = false,
                hasModalDialog = true,
                typing = false,
                delayEditing = false,
                overlayTextActive = false,
            ),
        )
        assertFalse(
            shouldRestorePlayerFocus(
                mainWindowActive = true,
                rootFocused = false,
                hasModalDialog = false,
                typing = true,
                delayEditing = false,
                overlayTextActive = false,
            ),
        )
        assertFalse(
            shouldRestorePlayerFocus(
                mainWindowActive = true,
                rootFocused = false,
                hasModalDialog = false,
                typing = false,
                delayEditing = true,
                overlayTextActive = false,
            ),
        )
        assertFalse(
            shouldRestorePlayerFocus(
                mainWindowActive = true,
                rootFocused = false,
                hasModalDialog = false,
                typing = false,
                delayEditing = false,
                overlayTextActive = true,
            ),
        )
        assertFalse(
            shouldRestorePlayerFocus(
                mainWindowActive = true,
                rootFocused = false,
                hasModalDialog = false,
                typing = false,
                delayEditing = false,
                overlayTextActive = false,
                isReleased = true,
            ),
        )
    }
}
