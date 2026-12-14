package com.lagradost.desktop.platform

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ImageLoader
import com.lagradost.desktop.iptv.Channels
import com.lagradost.desktop.iptv.Guide
import com.lagradost.desktop.isolate.IsolatedHost
import com.lagradost.desktop.stremio.StremioClient
import com.lagradost.desktop.tmdb.Tmdb
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.screens.home.HomeLayout
import com.lagradost.desktop.ui.screens.player.OverlayPool
import com.lagradost.desktop.ui.shell.ProfileIconLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Reclaims off-heap native Skia bitmaps, GPU/CPU resource caches, browse caches, idle HTTP sockets,
 * and idle overlay windows when the app is minimized or entering video playback.
 */
object DesktopMemoryTrim {
    private const val TAG = "DesktopMemoryTrim"
    internal const val MINIMIZE_GRACE_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var pendingMinimizeJob: Job? = null

    /** Schedules a full background memory trim [MINIMIZE_GRACE_MS] after minimize; cancels immediately on restore. */
    fun onWindowMinimized(minimized: Boolean, graceMs: Long = MINIMIZE_GRACE_MS) {
        synchronized(lock) {
            pendingMinimizeJob?.cancel()
            pendingMinimizeJob = null
            if (!minimized) return
            pendingMinimizeJob = scope.launch {
                if (graceMs > 0L) delay(graceMs)
                if (com.lagradost.desktop.DesktopLifecycle.windowMinimized) {
                    trimForMinimized()
                }
            }
        }
    }

    /** Trims heavy browse/UI caches when entering video playback so libmpv has maximum RAM headroom. */
    fun onEnterPlayer() {
        scope.launch {
            trimForPlayback()
        }
    }

    internal fun trimForMinimized() {
        val coilFreed = runCatching { ImageLoader.trimMemory(keepRatio = 0.0) }.getOrDefault(0L)
        runCatching { com.lagradost.desktop.ui.shell.PageHostCache.trim() }
        runCatching { ProfileIconLoader.clearCache() }
        runCatching { com.lagradost.desktop.ui.shell.Clips.trimUnpinned() }
        runCatching { com.lagradost.desktop.ui.screens.explore.ExploreClient.trimCache(keep = 0) }
        runCatching { OverlayPool.trimIdle() }
        runCatching { Tmdb.trimCache(keep = 12) }
        runCatching { StremioClient.trimCache(keep = 0) }
        runCatching { HomeLayout.trimMixedCache(maxEntries = 2) }
        runCatching { Channels.trimExpired() }
        runCatching { Guide.trimTo(keep = 1) }
        runCatching { org.jetbrains.skia.Graphics.purgeAllCaches() }
        runCatching { app.baseClient.connectionPool.evictAll() }
        runCatching { IsolatedHost.maybeEvictIdle() }
        // Non-blocking concurrent cycle under -XX:+ExplicitGCInvokesConcurrent so unused pages return to Windows sooner.
        runCatching { System.gc() }
        Log.i(TAG, "minimized memory trim completed (coilFreed=${coilFreed / (1024 * 1024)} MiB)")
    }

    internal fun trimForPlayback() {
        val keepRatio = if (Appearance.light) 0.0 else 0.25
        val coilFreed = runCatching { ImageLoader.trimMemory(keepRatio = keepRatio) }.getOrDefault(0L)
        runCatching { com.lagradost.desktop.ui.shell.PageHostCache.trim() }
        runCatching { ProfileIconLoader.clearCache() }
        runCatching { com.lagradost.desktop.ui.shell.Clips.trimUnpinned() }
        runCatching { com.lagradost.desktop.ui.screens.explore.ExploreClient.trimCache(keep = 8) }
        runCatching { Tmdb.trimCache(keep = 24) }
        runCatching { StremioClient.trimCache(keep = 16) }
        runCatching { HomeLayout.trimMixedCache(maxEntries = 4) }
        runCatching { Guide.trimTo(keep = 1) }
        runCatching { org.jetbrains.skia.Graphics.purgeResourceCache() }
        Log.i(TAG, "playback memory trim completed (coilFreed=${coilFreed / (1024 * 1024)} MiB)")
    }
}
