package com.lagradost.desktop.ui.screens.search

import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.player.SubtitleGrouping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchDedupeAndSubtitleGroupingTest {

    private data class FakeCard(
        override val name: String,
        override val url: String,
        override val apiName: String,
        override var type: TvType? = TvType.TvSeries,
        override var posterUrl: String? = "https://img.example/poster.jpg",
        override var posterHeaders: Map<String, String>? = null,
        override var id: Int? = null,
        override var quality: SearchQuality? = null,
        override var score: Score? = null,
    ) : SearchResponse

    @Test
    fun canonicalTitleStripsDecorativeTagsButKeepsSequelNumbers() {
        assertEquals("one piece", SearchDedupe.canonicalTitleKey("One Piece (Dub)"))
        assertEquals("one piece", SearchDedupe.canonicalTitleKey("One Piece [1080p] (2024)"))
        assertEquals("one piece", SearchDedupe.canonicalTitleKey("ONE PIECE - Sub"))
        assertEquals("dune part two", SearchDedupe.canonicalTitleKey("Dune: Part Two (2024)"))
        assertEquals("dune", SearchDedupe.canonicalTitleKey("Dune (2021)"))
    }

    @Test
    fun deduplicateMergesSameTitleAcrossExtensionsAndPromotesPoster() {
        val merged = listOf(
            FakeCard("One Piece", "https://a/1", "ExtA", TvType.Anime, posterUrl = null),
            FakeCard("One Piece (Sub)", "https://b/1", "ExtB", TvType.Anime, posterUrl = "https://img/op.jpg"),
            FakeCard("One Piece [HD]", "https://c/1", "ExtC", TvType.TvSeries, posterUrl = "https://img/op2.jpg"),
            FakeCard("One Piece", "https://m/1", "ExtMovie", TvType.AnimeMovie, posterUrl = "https://img/movie.jpg"),
        )
        val grouped = SearchDedupe.deduplicate(merged)
        assertEquals(2, grouped.size)

        val series = grouped[0]
        assertEquals(3, series.sourceCount)
        assertEquals("https://img/op.jpg", series.primary.posterUrl)
        assertEquals(listOf("ExtA", "ExtB", "ExtC"), series.sources.map { it.apiName })

        val movie = grouped[1]
        assertEquals(1, movie.sourceCount)
        assertEquals("ExtMovie", movie.primary.apiName)
    }

    @Test
    fun subtitleGroupingKeepsPreferredAndSelectedAtTopAndFoldsOtherLanguages() {
        val groups = listOf(
            "Spanish" to 1,
            "French" to 2,
            "English (CC)" to 3,
            "German" to 4,
            "Japanese" to 5,
            "Italian" to 6,
            "Portuguese" to 7,
            "Arabic" to 8,
        )
        val result = SubtitleGrouping.partition(
            groups = groups,
            selectedGroupName = "Japanese",
            preferredLangTags = listOf("en", "ar"),
        )
        assertEquals(listOf("English (CC)", "Japanese", "Arabic"), result.primary.map { it.first })
        assertEquals(listOf("Spanish", "French", "German", "Italian", "Portuguese"), result.other.map { it.first })
    }

    @Test
    fun subtitleGroupingDoesNotFoldSmallListsOrWhenNothingMatches() {
        val small = listOf("English" to 1, "Spanish" to 2, "French" to 3)
        val resSmall = SubtitleGrouping.partition(small, null, listOf("en"))
        assertEquals(3, resSmall.primary.size)
        assertTrue(resSmall.other.isEmpty())

        val unmatched = listOf("Klingon" to 1, "Elvish" to 2, "Dothraki" to 3, "Valyrian" to 4, "Huttese" to 5)
        val resUnmatched = SubtitleGrouping.partition(unmatched, null, listOf("en"))
        assertEquals(5, resUnmatched.primary.size)
        assertTrue(resUnmatched.other.isEmpty())
    }
}
