package com.lagradost.cloudstream3.plugins

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Desktop: keeps plugin loading from starving the first screen. Loading converts and links every extension, and
 * started all at once (16+ threads) it took the CPU from the UI thread while the window was still being built.
 */
object PluginLoadGate {
    /**
     * Plugins that are loaded at the same time. CPU-heavy DEX conversion is capped separately in [com.lagradost.desktop.dex.DexCache],
     * so cached or network-bound plugin loads do not stall behind 3 slow extensions.
     */
    val limit = Semaphore(Runtime.getRuntime().availableProcessors().coerceIn(4, 8))

    /** Completed once the first frame is on screen */
    val firstFrame = CompletableDeferred<Unit>()

    /** Waits for the first frame, but never longer than [maxMs] */
    suspend fun awaitFirstFrame(maxMs: Long = 6_000) {
        withTimeoutOrNull(maxMs) { firstFrame.await() }
    }
}
