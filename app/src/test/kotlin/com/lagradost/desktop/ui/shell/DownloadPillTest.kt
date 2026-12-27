package com.lagradost.desktop.ui.shell

import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.DownloadType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadPillTest {
    @Test
    fun idleStateIsHidden() {
        val tracker = DownloadPillTracker()
        val state = tracker.snapshot()
        assertFalse(state.visible)
        assertEquals(0, state.activeCount)
        assertEquals(0, state.pausedCount)
        assertNull(state.fraction)
        assertEquals("", state.compactLabel())
    }

    @Test
    fun aggregatesActiveDownloadsWeightedByTotalBytes() {
        val tracker = DownloadPillTracker()
        tracker.onStatus(1, DownloadType.IsDownloading)
        tracker.onStatus(2, DownloadType.IsPending)
        tracker.onProgress(1, 50_000L, 100_000L)
        val state = tracker.onProgress(2, 100_000L, 300_000L)

        assertTrue(state.visible)
        assertEquals(2, state.activeCount)
        assertEquals(0, state.pausedCount)
        // (50k + 100k) / (100k + 300k) = 150k / 400k = 37.5% -> 37%
        assertEquals(37, state.percent)
        assertEquals("2 · 37%", state.compactLabel())
    }

    @Test
    fun pausedDownloadsStayVisibleUntilClearedOrDeleted() {
        val tracker = DownloadPillTracker()
        tracker.onStatus(10, DownloadType.IsDownloading)
        tracker.onProgress(10, 40L, 100L)
        val paused = tracker.onStatus(10, DownloadType.IsPaused)

        assertTrue(paused.visible)
        assertEquals(0, paused.activeCount)
        assertEquals(1, paused.pausedCount)
        assertEquals("1", paused.compactLabel())

        val done = tracker.onStatus(10, DownloadType.IsDone)
        assertFalse(done.visible)
    }

    @Test
    fun seedIgnoresCompletedAndFailedEntriesAndDeleteRemovesEntry() {
        val tracker = DownloadPillTracker()
        val seeded = tracker.seed(
            mapOf(
                1 to DownloadType.IsDone,
                2 to DownloadType.IsFailed,
                3 to DownloadType.IsDownloading,
            ),
        )
        assertTrue(seeded.visible)
        assertEquals(1, seeded.activeCount)
        assertEquals("1", seeded.compactLabel())

        val afterDelete = tracker.onDelete(3)
        assertFalse(afterDelete.visible)
    }

    @Test
    fun visualChangeDetectionCoalescesSubPercentProgressUpdates() {
        val a = DownloadPillState(activeCount = 1, pausedCount = 0, fraction = 0.421f)
        val b = DownloadPillState(activeCount = 1, pausedCount = 0, fraction = 0.429f)
        val c = DownloadPillState(activeCount = 1, pausedCount = 0, fraction = 0.431f)
        assertFalse(b.hasVisualChangeFrom(a))
        assertTrue(c.hasVisualChangeFrom(a))
    }
}
