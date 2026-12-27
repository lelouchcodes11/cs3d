package com.lagradost.desktop.player

import java.util.Locale

/**
 * Pure state machine for A–B repeat looping inside the video player:
 * - 1st press sets Point A
 * - 2nd press sets Point B (swapping if B < A; cancelling A if < [minSpanMs] apart)
 * - 3rd press clears the loop
 */
data class AbLoopState(
    val aMs: Long? = null,
    val bMs: Long? = null,
) {
    val hasA: Boolean get() = aMs != null
    val active: Boolean get() = aMs != null && bMs != null

    fun cycle(posMs: Long, minSpanMs: Long = 500L): AbLoopState {
        val clamped = posMs.coerceAtLeast(0L)
        if (aMs == null) return AbLoopState(aMs = clamped)
        if (bMs == null) {
            val lo = minOf(aMs, clamped)
            val hi = maxOf(aMs, clamped)
            return if (hi - lo < minSpanMs) AbLoopState() else AbLoopState(aMs = lo, bMs = hi)
        }
        return AbLoopState()
    }

    fun clear(): AbLoopState = AbLoopState()

    /** Returns `(ab-loop-a, ab-loop-b)` string values suitable for mpv properties. */
    fun mpvValues(): Pair<String, String> =
        if (active) {
            String.format(Locale.ROOT, "%.3f", aMs!! / 1000.0) to
                String.format(Locale.ROOT, "%.3f", bMs!! / 1000.0)
        } else {
            "no" to "no"
        }
}
