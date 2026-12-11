package com.lagradost.desktop.ui.screens.downloads

import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.ui.fluent.FluentTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadsLifecyclePolicyTest {
    @get:Rule
    val compose = createComposeRule()

    private val testEpisodeId = 987_654

    @Before
    fun setup() {
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
        VideoDownloadManager.downloadStatus.remove(testEpisodeId)
    }

    @After
    fun tearDown() {
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
        VideoDownloadManager.downloadStatus.remove(testEpisodeId)
    }

    private fun testEpisode(): DownloadObjects.DownloadEpisodeCached = DownloadObjects.DownloadEpisodeCached(
        name = "Test Episode",
        poster = null,
        episode = 1,
        season = 1,
        parentId = 100,
        score = null,
        description = null,
        cacheTime = 0L,
        id = testEpisodeId,
    )

    @Test
    fun rememberLiveBuffersProgressWhileInactiveAndFlushesLatestOnResume() {
        VideoDownloadManager.downloadStatus[testEpisodeId] = VideoDownloadManager.DownloadType.IsDownloading
        var latestLive: Live? = null

        compose.setContent {
            FluentTheme {
                latestLive = rememberLive(listOf(testEpisode()))
            }
        }
        compose.waitForIdle()
        assertEquals(0L, latestLive?.done)
        assertEquals(listOf(testEpisodeId), latestLive?.running)

        // Window loses focus -> timersActive becomes false
        DesktopLifecycle.windowFocus(false)
        compose.waitForIdle()

        // Emit rapid worker-thread progress events while hidden: must buffer without pushing UI updates
        VideoDownloadManager.downloadProgressEvent.invoke(Triple(testEpisodeId, 100L, 1_000L))
        VideoDownloadManager.downloadProgressEvent.invoke(Triple(testEpisodeId, 400L, 1_000L))
        VideoDownloadManager.downloadProgressEvent.invoke(Triple(testEpisodeId, 750L, 1_000L))
        EventQueue.invokeAndWait { }
        compose.waitForIdle()

        assertEquals(
            0L,
            latestLive?.done,
            "Progress events must stay buffered while timersActive is false",
        )

        // Regain focus -> latest buffered progress (750 / 1000) flushes once
        DesktopLifecycle.windowFocus(true)
        compose.waitForIdle()

        assertEquals(750L, latestLive?.done, "Latest buffered progress should flush when window becomes active")
        assertEquals(1_000L, latestLive?.total)
        assertEquals(0.75f, latestLive?.fraction)
    }

    @Test
    fun rememberLiveUpdatesImmediatelyFromDownloadStatusEventWhenActive() {
        VideoDownloadManager.downloadStatus[testEpisodeId] = VideoDownloadManager.DownloadType.IsDownloading
        var latestLive: Live? = null

        compose.setContent {
            FluentTheme {
                latestLive = rememberLive(listOf(testEpisode()))
            }
        }
        compose.waitForIdle()
        assertFalse(latestLive?.paused ?: true)

        // Transition to paused via downloadStatusEvent while active
        VideoDownloadManager.downloadStatus[testEpisodeId] = VideoDownloadManager.DownloadType.IsPaused
        VideoDownloadManager.downloadStatusEvent.invoke(testEpisodeId to VideoDownloadManager.DownloadType.IsPaused)
        EventQueue.invokeAndWait { }
        compose.waitForIdle()

        assertTrue(latestLive.paused, "Pause state should update immediately from downloadStatusEvent")

        // Transition back to downloading via downloadStatusEvent
        VideoDownloadManager.downloadStatus[testEpisodeId] = VideoDownloadManager.DownloadType.IsDownloading
        VideoDownloadManager.downloadStatusEvent.invoke(testEpisodeId to VideoDownloadManager.DownloadType.IsDownloading)
        EventQueue.invokeAndWait { }
        compose.waitForIdle()

        assertFalse(latestLive.paused, "Resume state should update immediately from downloadStatusEvent")
    }
}
