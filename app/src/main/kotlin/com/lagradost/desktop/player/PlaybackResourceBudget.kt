package com.lagradost.desktop.player

import com.lagradost.desktop.ui.fluent.Appearance

/**
 * Pure playback resource budget policy for HLS/DASH proxies, proxy thread pools,
 * auxiliary libmpv readers ([AudioAhead]), and subtitle sync.
 *
 * Aligns memory and concurrency limits with Low-end PC mode ([Appearance.light]) and optional
 * runtime governor pressure ([PlaybackGovernor.level] > 0).
 */
object PlaybackResourceBudget {
    data class HlsBudget(
        val maxIncomingBytes: Int,
        val maxFirstSegments: Int,
        val maxFirstSegmentsTotalBytes: Long,
        val serverThreads: Int,
        val hedgeThreads: Int,
        val fetchThreads: Int,
        val sideThreads: Int,
    ) {
        val totalThreads: Int
            get() = serverThreads + hedgeThreads + fetchThreads + sideThreads
    }

    data class DashBudget(
        val aheadCount: Int,
        val aheadLimit: Int,
        val aheadMaxBytes: Long,
        val aheadBudgetBytes: Long,
        val serverThreads: Int,
        val aheadThreads: Int,
    ) {
        val totalThreads: Int
            get() = serverThreads + aheadThreads
    }

    data class AudioAheadBudget(
        val demuxerMaxBytes: String,
        val demuxerMaxBackBytes: String,
        val demuxerReadaheadSecs: String,
    )

    data class SubtitleSyncBudget(
        val aheadSeconds: Double,
        val aheadSpeed: Int,
    )

    data class Policy(
        val lowEnd: Boolean,
        val hls: HlsBudget,
        val dash: DashBudget,
        val audioAhead: AudioAheadBudget,
        val subtitleSync: SubtitleSyncBudget,
    ) {
        val totalProxyThreads: Int
            get() = hls.totalThreads + dash.totalThreads
    }

    val STANDARD = Policy(
        lowEnd = false,
        hls = HlsBudget(
            maxIncomingBytes = 16 * 1024 * 1024,
            maxFirstSegments = 16,
            maxFirstSegmentsTotalBytes = 64L * 1024 * 1024,
            serverThreads = 16,
            hedgeThreads = 16,
            fetchThreads = 8,
            sideThreads = 8,
        ),
        dash = DashBudget(
            aheadCount = 3,
            aheadLimit = 10,
            aheadMaxBytes = 8L * 1024 * 1024,
            aheadBudgetBytes = 48L * 1024 * 1024,
            serverThreads = 16,
            aheadThreads = 6,
        ),
        audioAhead = AudioAheadBudget(
            demuxerMaxBytes = "16MiB",
            demuxerMaxBackBytes = "1MiB",
            demuxerReadaheadSecs = "5",
        ),
        subtitleSync = SubtitleSyncBudget(
            aheadSeconds = 150.0,
            aheadSpeed = 100,
        ),
    )

    val LOW_END = Policy(
        lowEnd = true,
        hls = HlsBudget(
            maxIncomingBytes = 4 * 1024 * 1024,
            maxFirstSegments = 4,
            maxFirstSegmentsTotalBytes = 16L * 1024 * 1024,
            serverThreads = 6,
            hedgeThreads = 4,
            fetchThreads = 4,
            sideThreads = 4,
        ),
        dash = DashBudget(
            aheadCount = 1,
            aheadLimit = 4,
            aheadMaxBytes = 4L * 1024 * 1024,
            aheadBudgetBytes = 12L * 1024 * 1024,
            serverThreads = 6,
            aheadThreads = 2,
        ),
        audioAhead = AudioAheadBudget(
            demuxerMaxBytes = "8MiB",
            demuxerMaxBackBytes = "1MiB",
            demuxerReadaheadSecs = "2",
        ),
        subtitleSync = SubtitleSyncBudget(
            aheadSeconds = 60.0,
            aheadSpeed = 30,
        ),
    )

    fun resolve(
        light: Boolean = Appearance.light,
        governorLevel: Int = 0,
    ): Policy = if (light || governorLevel > 0) LOW_END else STANDARD

    fun current(includeGovernorPressure: Boolean = false): Policy =
        resolve(
            light = Appearance.light,
            governorLevel = if (includeGovernorPressure) PlaybackGovernor.level else 0,
        )
}
