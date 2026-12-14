package com.lagradost.desktop.player

import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.fluent.Appearance
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackResourceBudgetTest {
    private val prevPerformance = Appearance.performance

    @AfterTest
    fun tearDown() {
        Appearance.performance = prevPerformance
        HlsProxy.syncResourceBudget()
        DashProxy.syncResourceBudget()
    }

    @Test
    fun resolvesExactStandardBudgets() {
        val policy = PlaybackResourceBudget.resolve(light = false, governorLevel = 0)
        assertFalse(policy.lowEnd)
        assertEquals(PlaybackResourceBudget.STANDARD, policy)

        // HLS
        assertEquals(16 * 1024 * 1024, policy.hls.maxIncomingBytes)
        assertEquals(16, policy.hls.maxFirstSegments)
        assertEquals(64L * 1024 * 1024, policy.hls.maxFirstSegmentsTotalBytes)
        assertEquals(16, policy.hls.serverThreads)
        assertEquals(16, policy.hls.hedgeThreads)
        assertEquals(8, policy.hls.fetchThreads)
        assertEquals(8, policy.hls.sideThreads)
        assertEquals(48, policy.hls.totalThreads)

        // DASH
        assertEquals(3, policy.dash.aheadCount)
        assertEquals(10, policy.dash.aheadLimit)
        assertEquals(8L * 1024 * 1024, policy.dash.aheadMaxBytes)
        assertEquals(48L * 1024 * 1024, policy.dash.aheadBudgetBytes)
        assertEquals(16, policy.dash.serverThreads)
        assertEquals(6, policy.dash.aheadThreads)
        assertEquals(22, policy.dash.totalThreads)

        assertEquals(70, policy.totalProxyThreads)

        // AudioAhead
        assertEquals("16MiB", policy.audioAhead.demuxerMaxBytes)
        assertEquals("1MiB", policy.audioAhead.demuxerMaxBackBytes)
        assertEquals("5", policy.audioAhead.demuxerReadaheadSecs)

        // SubtitleSync
        assertEquals(150.0, policy.subtitleSync.aheadSeconds)
        assertEquals(100, policy.subtitleSync.aheadSpeed)
    }

    @Test
    fun resolvesExactLowEndBudgetsForLightModeAndGovernorPressure() {
        for (policy in listOf(
            PlaybackResourceBudget.resolve(light = true, governorLevel = 0),
            PlaybackResourceBudget.resolve(light = false, governorLevel = 1),
            PlaybackResourceBudget.resolve(light = true, governorLevel = 2),
        )) {
            assertTrue(policy.lowEnd)
            assertEquals(PlaybackResourceBudget.LOW_END, policy)

            // HLS
            assertEquals(4 * 1024 * 1024, policy.hls.maxIncomingBytes)
            assertEquals(4, policy.hls.maxFirstSegments)
            assertEquals(16L * 1024 * 1024, policy.hls.maxFirstSegmentsTotalBytes)
            assertEquals(6, policy.hls.serverThreads)
            assertEquals(4, policy.hls.hedgeThreads)
            assertEquals(4, policy.hls.fetchThreads)
            assertEquals(4, policy.hls.sideThreads)
            assertEquals(18, policy.hls.totalThreads)

            // DASH
            assertEquals(1, policy.dash.aheadCount)
            assertEquals(4, policy.dash.aheadLimit)
            assertEquals(4L * 1024 * 1024, policy.dash.aheadMaxBytes)
            assertEquals(12L * 1024 * 1024, policy.dash.aheadBudgetBytes)
            assertEquals(6, policy.dash.serverThreads)
            assertEquals(2, policy.dash.aheadThreads)
            assertEquals(8, policy.dash.totalThreads)

            assertEquals(26, policy.totalProxyThreads)

            // AudioAhead
            assertEquals("8MiB", policy.audioAhead.demuxerMaxBytes)
            assertEquals("1MiB", policy.audioAhead.demuxerMaxBackBytes)
            assertEquals("2", policy.audioAhead.demuxerReadaheadSecs)

            // SubtitleSync
            assertEquals(60.0, policy.subtitleSync.aheadSeconds)
            assertEquals(30, policy.subtitleSync.aheadSpeed)
        }
    }

    @Test
    fun proxySyncScalesBudgetsAndThreadPoolsBetweenStandardAndLowEnd() {
        HlsProxy.warmUp()
        DashProxy.warmUp()

        Appearance.performance = PerformanceMode.Light
        assertTrue(Appearance.light)
        HlsProxy.syncResourceBudget()
        DashProxy.syncResourceBudget()

        assertEquals(4 * 1024 * 1024, HlsProxy.maxIncomingBytes)
        assertEquals(4, HlsProxy.maxFirstSegments)
        assertEquals(16L * 1024 * 1024, HlsProxy.maxFirstSegmentsTotalBytes)
        assertEquals(
            mapOf("HlsProxy" to 6, "HlsProxy-hedge" to 4, "HlsProxy-fetch" to 4, "HlsProxy-side" to 4),
            HlsProxy.poolMaxSizes(),
        )

        assertEquals(1, DashProxy.aheadCount)
        assertEquals(4, DashProxy.aheadLimit)
        assertEquals(4L * 1024 * 1024, DashProxy.aheadMaxBytes)
        assertEquals(12L * 1024 * 1024, DashProxy.aheadBudgetBytes)
        assertEquals(
            mapOf("DashProxy" to 6, "DashAhead" to 2),
            DashProxy.poolMaxSizes(),
        )
        assertEquals(26, HlsProxy.poolMaxSizes().values.sum() + DashProxy.poolMaxSizes().values.sum())

        // Toggling back to Smooth restores standard budgets and 70 proxy threads
        Appearance.performance = PerformanceMode.Smooth
        assertFalse(Appearance.light)
        HlsProxy.syncResourceBudget()
        DashProxy.syncResourceBudget()

        assertEquals(16 * 1024 * 1024, HlsProxy.maxIncomingBytes)
        assertEquals(16, HlsProxy.maxFirstSegments)
        assertEquals(64L * 1024 * 1024, HlsProxy.maxFirstSegmentsTotalBytes)
        assertEquals(
            mapOf("HlsProxy" to 16, "HlsProxy-hedge" to 16, "HlsProxy-fetch" to 8, "HlsProxy-side" to 8),
            HlsProxy.poolMaxSizes(),
        )

        assertEquals(3, DashProxy.aheadCount)
        assertEquals(10, DashProxy.aheadLimit)
        assertEquals(8L * 1024 * 1024, DashProxy.aheadMaxBytes)
        assertEquals(48L * 1024 * 1024, DashProxy.aheadBudgetBytes)
        assertEquals(
            mapOf("DashProxy" to 16, "DashAhead" to 6),
            DashProxy.poolMaxSizes(),
        )
        assertEquals(70, HlsProxy.poolMaxSizes().values.sum() + DashProxy.poolMaxSizes().values.sum())
    }
}
