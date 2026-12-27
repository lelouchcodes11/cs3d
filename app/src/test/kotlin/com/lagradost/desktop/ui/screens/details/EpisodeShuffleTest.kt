package com.lagradost.desktop.ui.screens.details

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EpisodeShuffleTest {
    private fun ep(id: Int, watched: Boolean = false) = ResultEpisode(
        headerName = "Show",
        name = "Episode $id",
        poster = null,
        episode = id,
        seasonIndex = 1,
        season = 1,
        data = "data-$id",
        apiName = "Test",
        id = id,
        index = id - 1,
        position = 0L,
        duration = 1_000L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.TvSeries,
        parentId = 1,
        videoWatchState = if (watched) VideoWatchState.Watched else VideoWatchState.None,
    )

    @Test
    fun emptyListReturnsNull() {
        assertNull(EpisodeShuffle.pickEpisode(emptyList(), { false }))
        assertNull(EpisodeShuffle.pickItem(emptyList<String>(), { it }))
    }

    @Test
    fun prefersUnwatchedEpisodesOverWatched() {
        val episodes = listOf(ep(1, watched = true), ep(2, watched = false), ep(3, watched = true))
        repeat(10) {
            val picked = EpisodeShuffle.pickEpisode(
                episodes,
                isWatched = { it.videoWatchState == VideoWatchState.Watched },
                random = Random(it),
            )
            assertNotNull(picked)
            assertEquals(2, picked.id)
        }
    }

    @Test
    fun fallsBackToAllEpisodesWhenAllAreWatched() {
        val episodes = listOf(ep(1, watched = true), ep(2, watched = true))
        val picked = EpisodeShuffle.pickEpisode(
            episodes,
            isWatched = { it.videoWatchState == VideoWatchState.Watched },
            lastPickedId = 1,
            random = Random(42),
        )
        assertNotNull(picked)
        assertEquals(2, picked.id)
    }

    @Test
    fun avoidsRepeatingLastPickedItemWhenMultipleCandidatesExist() {
        val items = listOf("a", "b")
        repeat(20) { seed ->
            val picked = EpisodeShuffle.pickItem(items, { it }, lastPickedKey = "a", random = Random(seed))
            assertNotEquals("a", picked)
            assertEquals("b", picked)
        }
    }
}
