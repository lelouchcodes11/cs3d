package com.lagradost.desktop.ui.screens.details

import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import kotlin.random.Random

/**
 * Pure selection helpers for "Shuffle" (episode picker on a series page) and
 * "Surprise me" (random title picker on the Library page).
 */
internal object EpisodeShuffle {

    /**
     * Picks a random episode from [episodes], preferring unwatched episodes first.
     * Falls back to the full list if every episode is already watched, and avoids repeating
     * [lastPickedId] whenever at least two candidates remain.
     */
    fun pickEpisode(
        episodes: List<ResultEpisode>,
        isWatched: (ResultEpisode) -> Boolean,
        lastPickedId: Int? = null,
        random: Random = Random.Default,
    ): ResultEpisode? {
        if (episodes.isEmpty()) return null
        val unwatched = episodes.filterNot(isWatched)
        val pool = if (unwatched.isNotEmpty()) unwatched else episodes
        return pickItem(pool, { it.id }, lastPickedId, random)
    }

    /** Picks a random title from [items], avoiding [lastPickedUrl] when possible. */
    fun pickTitle(
        items: List<SearchResponse>,
        lastPickedUrl: String? = null,
        random: Random = Random.Default,
    ): SearchResponse? = pickItem(items, { it.url }, lastPickedUrl, random)

    internal fun <T> pickItem(
        items: List<T>,
        keyOf: (T) -> Any?,
        lastPickedKey: Any? = null,
        random: Random = Random.Default,
    ): T? {
        if (items.isEmpty()) return null
        val candidates = if (items.size > 1 && lastPickedKey != null) {
            items.filterNot { keyOf(it) == lastPickedKey }.ifEmpty { items }
        } else {
            items
        }
        return candidates[random.nextInt(candidates.size)]
    }
}
