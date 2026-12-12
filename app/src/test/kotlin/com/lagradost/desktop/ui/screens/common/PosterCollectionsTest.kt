package com.lagradost.desktop.ui.screens.common

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.desktop.ui.fluent.distinctForDisplay
import com.lagradost.desktop.ui.screens.library.Kind
import com.lagradost.desktop.ui.screens.library.LibraryCounts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class PosterCollectionsTest {
    private val api = object : MainAPI() {
        override var mainUrl = "https://example.invalid"
    }

    @Test fun uniqueListsAreReusedAndCollidingConcatenationsStayDistinct() {
        fun card(name: String, url: String, provider: String) =
            api.apply { this.name = provider }.newMovieSearchResponse(name, url)
        val a = card("A", "/ab", "c")
        val b = card("B", "/a", "bc")
        val other = card("Another provider", "/a", "other")
        val same = card("Later copy", "/ab", "c")
        val input = listOf(a, b, other)
        assertSame(input, distinctForDisplay(input) { it.posterKey() })
        assertEquals(input, distinctForDisplay(listOf(a, b, same, other, same)) { it.posterKey() })
    }

    @Test fun countsPreserveAllTabsAndTreatAnimeMoviesAsAnime() {
        val types = listOf(TvType.Movie, TvType.TvSeries, TvType.AnimeMovie, TvType.OVA, TvType.Anime, null)
        val items = types.mapIndexed { i, type ->
            api.newMovieSearchResponse("Title $i", "/$i").also { it.type = type }
        }
        val counts = LibraryCounts(listOf(items.take(3), emptyList(), items.drop(3)))
        assertEquals(listOf(3, 0, 3), counts.perTab(Kind.All))
        assertEquals(listOf(1, 0, 2), counts.perTab(Kind.Anime))
        assertEquals(1, counts.total(Kind.Movies))
        assertEquals(2, counts.total(Kind.Shows))
        assertEquals(6, counts.total(Kind.All))
    }
}
