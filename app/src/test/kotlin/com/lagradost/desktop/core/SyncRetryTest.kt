package com.lagradost.desktop.core

import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.ui.SyncWatchType
import com.lagradost.desktop.core.SyncRetry.Op
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SyncRetryTest {
    private fun status(type: SyncWatchType, watched: Int?, max: Int? = null) = SyncAPI.SyncStatus(type, null, watched, maxEpisodes = max)

    @Test fun watchedEpisodesOnlyGoUp() {
        assertEquals(7, SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 7), status(SyncWatchType.WATCHING, 5))?.watchedEpisodes)
        // the user (or another device) is already further: nothing is sent back
        assertNull(SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 7), status(SyncWatchType.WATCHING, 9)))
    }

    @Test fun watchedEpisodesNeverPassTheTitlesCount() {
        // S2 E1 counted over all seasons (13) on a tracker entry of one 12-episode season
        assertEquals(12, SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 13), status(SyncWatchType.WATCHING, 5, max = 12))?.watchedEpisodes)
        assertNull(SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 13), status(SyncWatchType.WATCHING, 12, max = 12)))
        // the count from the title's details when the tracker does not give one; 0 means not known
        assertEquals(10, SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 14, total = 10), status(SyncWatchType.WATCHING, 5))?.watchedEpisodes)
        assertEquals(14, SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 14), status(SyncWatchType.WATCHING, 5, max = 0))?.watchedEpisodes)
    }

    @Test fun watchedEpisodesLeaveUnlistedTitlesAlone() {
        assertNull(SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 3), status(SyncWatchType.NONE, 0)))
        val added = SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 3, includeUnlisted = true), status(SyncWatchType.NONE, 0))
        assertEquals(SyncWatchType.WATCHING, added?.status)
        assertEquals(3, added?.watchedEpisodes)
    }

    @Test fun startedMovesListedTitlesOnly() {
        assertEquals(SyncWatchType.WATCHING, SyncRetry.change(Op("a", "1", SyncRetry.STARTED), status(SyncWatchType.PLANTOWATCH, 0))?.status)
        assertNull(SyncRetry.change(Op("a", "1", SyncRetry.STARTED), status(SyncWatchType.NONE, 0)))
        assertNull(SyncRetry.change(Op("a", "1", SyncRetry.STARTED), status(SyncWatchType.COMPLETED, 12)))
    }

    @Test fun anEntryOfTheSeasonBeingPlayedGetsTheEpisodeOfTheSeason() {
        // S2 E1 (13 over all seasons) on the tracker entry of season 2 alone, 12 episodes like season 2 on the page: episode 1, not 12
        val s2e1 = Op("a", "1", SyncRetry.MAX_EPISODE, 13, seasonEpisode = 1, seasonLength = 12)
        assertEquals(1, SyncRetry.change(s2e1, status(SyncWatchType.WATCHING, 0, max = 12))?.watchedEpisodes)
        assertNull(SyncRetry.change(s2e1.copy(kind = SyncRetry.FINISHED), status(SyncWatchType.WATCHING, 0, max = 12)))
        // S2 E12 (24) completes it
        val done = SyncRetry.change(Op("a", "1", SyncRetry.FINISHED, 24, seasonEpisode = 12, seasonLength = 12), status(SyncWatchType.WATCHING, 11, max = 12))
        assertEquals(SyncWatchType.COMPLETED, done?.status)
        // an entry of another length (season 1 of 13 episodes while season 2 has 12): the old cut stands
        assertEquals(13, SyncRetry.change(Op("a", "1", SyncRetry.MAX_EPISODE, 14, seasonEpisode = 2, seasonLength = 12), status(SyncWatchType.WATCHING, 5, max = 13))?.watchedEpisodes)
    }

    @Test fun filmsOnSimklAreNeverWatchingAndAreCompletedWhenFinished() {
        val film = Op("simkl", "1", SyncRetry.STARTED, movie = true)
        assertNull(SyncRetry.change(film, status(SyncWatchType.PLANTOWATCH, 0)))
        // another tracker takes Watching for a film
        assertEquals(SyncWatchType.WATCHING, SyncRetry.change(film.copy(prefix = "anilist"), status(SyncWatchType.PLANTOWATCH, 0))?.status)
        // Simkl gives a film no episode count: finishing it completes it all the same
        val finished = SyncRetry.change(film.copy(kind = SyncRetry.FINISHED, episode = 1), status(SyncWatchType.PLANTOWATCH, 0, max = 0))
        assertEquals(SyncWatchType.COMPLETED, finished?.status)
        assertNull(SyncRetry.change(Op("simkl", "1", SyncRetry.FINISHED, 1), status(SyncWatchType.WATCHING, 0, max = 0)))
    }

    @Test fun finishedNeedsTheLastEpisode() {
        assertNull(SyncRetry.change(Op("a", "1", SyncRetry.FINISHED, 11, total = 12), status(SyncWatchType.WATCHING, 10)))
        val done = SyncRetry.change(Op("a", "1", SyncRetry.FINISHED, 12, total = 12), status(SyncWatchType.WATCHING, 11))
        assertEquals(SyncWatchType.COMPLETED, done?.status)
        assertEquals(12, done?.watchedEpisodes)
    }
}
