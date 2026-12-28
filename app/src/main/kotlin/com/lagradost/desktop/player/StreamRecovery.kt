package com.lagradost.desktop.player

/**
 * Pure decision policy for mid-stream recovery:
 * 1. Re-extracting fresh links when short-lived CDN tokens expire mid-playback.
 * 2. Advancing seamlessly to the next episode if a stream breaks in its final seconds.
 */
object StreamRecovery {
    /** Short-lived CDN URLs often expire in 5-10 minutes; refresh them instead of failing mid-episode. */
    const val STALE_LINK_AGE_MS = 5L * 60_000L
    /** When no backup mirrors remain, allow refreshing links even sooner after a mid-stream drop. */
    const val LAST_MIRROR_STALE_AGE_MS = 2L * 60_000L
    /** Minimum interval between automatic stale-link reloads to avoid reload loops. */
    const val STALE_RELOAD_COOLDOWN_MS = 3L * 60_000L

    /** Final window of an episode where a stream error should roll into the next episode. */
    const val NEAR_END_REMAINING_MS = 25_000L
    const val NEAR_END_MIN_DURATION_MS = 120_000L
    const val NEAR_END_PERCENT = 97L

    fun shouldReloadExpiredLinks(
        hasPicture: Boolean,
        released: Boolean,
        playingTorrent: Boolean,
        isLocalFile: Boolean,
        linksRequestedAtMs: Long,
        lastStaleReloadAtMs: Long,
        nowMs: Long,
        hasBackupMirror: Boolean,
    ): Boolean {
        if (!hasPicture || released || playingTorrent || isLocalFile || linksRequestedAtMs <= 0L) return false
        if (lastStaleReloadAtMs > 0L && nowMs - lastStaleReloadAtMs < STALE_RELOAD_COOLDOWN_MS) return false
        val threshold = if (hasBackupMirror) STALE_LINK_AGE_MS else LAST_MIRROR_STALE_AGE_MS
        return nowMs - linksRequestedAtMs >= threshold
    }

    fun shouldAdvanceNearEndError(
        hasPicture: Boolean,
        isLive: Boolean,
        autoplayNext: Boolean,
        hasNextEpisode: Boolean,
        positionMs: Long,
        durationMs: Long,
    ): Boolean {
        if (!hasPicture || isLive || !autoplayNext || !hasNextEpisode) return false
        if (durationMs < NEAR_END_MIN_DURATION_MS || positionMs <= 0L) return false
        val remaining = durationMs - positionMs
        val pct = positionMs * 100L / durationMs
        return remaining <= NEAR_END_REMAINING_MS || pct >= NEAR_END_PERCENT
    }
}
