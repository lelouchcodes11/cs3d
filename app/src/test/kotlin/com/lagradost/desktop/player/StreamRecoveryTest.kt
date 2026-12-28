package com.lagradost.desktop.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRecoveryTest {

    @Test
    fun reloadsExpiredLinksAfterFiveMinutesWithMirrorsOrTwoMinutesWithout() {
        val t0 = 1_000_000L
        // 4 min old with backup mirrors -> try backup mirror first
        assertFalse(
            StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = true,
                released = false,
                playingTorrent = false,
                isLocalFile = false,
                linksRequestedAtMs = t0,
                lastStaleReloadAtMs = 0L,
                nowMs = t0 + 4 * 60_000L,
                hasBackupMirror = true,
            ),
        )
        // 5 min old with backup mirrors -> refresh expired CDN token
        assertTrue(
            StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = true,
                released = false,
                playingTorrent = false,
                isLocalFile = false,
                linksRequestedAtMs = t0,
                lastStaleReloadAtMs = 0L,
                nowMs = t0 + 5 * 60_000L,
                hasBackupMirror = true,
            ),
        )
        // 2 min old with no backup mirrors left -> refresh instead of giving up
        assertTrue(
            StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = true,
                released = false,
                playingTorrent = false,
                isLocalFile = false,
                linksRequestedAtMs = t0,
                lastStaleReloadAtMs = 0L,
                nowMs = t0 + 2 * 60_000L,
                hasBackupMirror = false,
            ),
        )
    }

    @Test
    fun respectsCooldownTorrentLocalAndPrePictureGuards() {
        val t0 = 1_000_000L
        val t10m = t0 + 10 * 60_000L
        assertFalse(
            StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = false, released = false, playingTorrent = false, isLocalFile = false,
                linksRequestedAtMs = t0, lastStaleReloadAtMs = 0L, nowMs = t10m, hasBackupMirror = false,
            ),
        )
        assertFalse(
            StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = true, released = false, playingTorrent = true, isLocalFile = false,
                linksRequestedAtMs = t0, lastStaleReloadAtMs = 0L, nowMs = t10m, hasBackupMirror = false,
            ),
        )
        assertFalse(
            StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = true, released = false, playingTorrent = false, isLocalFile = true,
                linksRequestedAtMs = t0, lastStaleReloadAtMs = 0L, nowMs = t10m, hasBackupMirror = false,
            ),
        )
        // Within 3-minute cooldown of previous stale reload
        assertFalse(
            StreamRecovery.shouldReloadExpiredLinks(
                hasPicture = true, released = false, playingTorrent = false, isLocalFile = false,
                linksRequestedAtMs = t0, lastStaleReloadAtMs = t10m - 60_000L, nowMs = t10m, hasBackupMirror = false,
            ),
        )
    }

    @Test
    fun nearEndErrorAdvancesNextEpisodeOnlyInFinalSecondsOfRealEpisode() {
        val epDur = 24 * 60_000L // 24 min
        // 15 seconds remaining -> advance
        assertTrue(
            StreamRecovery.shouldAdvanceNearEndError(
                hasPicture = true, isLive = false, autoplayNext = true, hasNextEpisode = true,
                positionMs = epDur - 15_000L, durationMs = epDur,
            ),
        )
        // Mid-episode -> do NOT skip ahead
        assertFalse(
            StreamRecovery.shouldAdvanceNearEndError(
                hasPicture = true, isLive = false, autoplayNext = true, hasNextEpisode = true,
                positionMs = epDur / 2, durationMs = epDur,
            ),
        )
        // Live stream / autoplay off / no next episode / short clip -> do NOT advance
        assertFalse(
            StreamRecovery.shouldAdvanceNearEndError(
                hasPicture = true, isLive = true, autoplayNext = true, hasNextEpisode = true,
                positionMs = epDur - 5_000L, durationMs = epDur,
            ),
        )
        assertFalse(
            StreamRecovery.shouldAdvanceNearEndError(
                hasPicture = true, isLive = false, autoplayNext = false, hasNextEpisode = true,
                positionMs = epDur - 5_000L, durationMs = epDur,
            ),
        )
        assertFalse(
            StreamRecovery.shouldAdvanceNearEndError(
                hasPicture = true, isLive = false, autoplayNext = true, hasNextEpisode = false,
                positionMs = epDur - 5_000L, durationMs = epDur,
            ),
        )
        assertFalse(
            StreamRecovery.shouldAdvanceNearEndError(
                hasPicture = true, isLive = false, autoplayNext = true, hasNextEpisode = true,
                positionMs = 55_000L, durationMs = 60_000L,
            ),
        )
    }
}
