package com.lagradost.desktop.ui.screens.explore

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.tmdb.TmdbCard
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertSame
import org.junit.Rule
import org.junit.Test

class CompactExploreTest {
    @get:Rule val compose = createComposeRule()

    private fun card(name: String, year: Int?, score: Int?) =
        TmdbCard(name, name, TvType.Movie, null, year, emptyList(), Score.from(score, 100))

    @Test
    fun sortIsStableWithUnknownValuesLastAndLeavesTheCachedListAlone() {
        val cards = listOf(card("A", null, null), card("B", 2023, 85), card("C", 2025, 84), card("D", 2025, 85))
        assertEquals(listOf("B", "D", "C", "A"), ExploreSort.Rating.applyTo(cards).map { it.name })
        assertEquals(listOf("C", "D", "B", "A"), ExploreSort.Year.applyTo(cards).map { it.name })
        assertSame(cards, ExploreSort.Default.applyTo(cards))
        assertEquals(listOf("A", "B", "C", "D"), cards.map { it.name })
    }

    @Test
    fun changingSortAndWidthReusesThePageAndSelectingACachedCollectionSkipsTheLoader() {
        val loads = AtomicInteger()
        val rows = listOf(
            ExploreRow("First", null) {
                loads.incrementAndGet()
                listOf(card("Old", 1980, null), card("New", 2020, null))
            },
            ExploreRow("Second", null, peek = { listOf(card("Cached", null, null)) }) {
                loads.incrementAndGet()
                emptyList()
            },
        )
        val filters = ExploreFilters()
        val width = mutableStateOf(720.dp)
        val page = AtomicReference<CompactPage>()
        compose.setContent {
            val current = rememberCompactPage(filters, rows, width.value)
            SideEffect { page.set(current) }
        }
        compose.waitUntil(5_000) { page.get()?.cards?.firstOrNull()?.name == "Old" }
        assertEquals(1, page.get().columns)
        compose.runOnIdle {
            filters.sort = ExploreSort.Year
            width.value = 1080.dp
        }
        compose.waitForIdle()
        assertEquals(2, page.get().columns)
        assertEquals("New", page.get().cards?.first()?.name)
        compose.runOnIdle { filters.collection = "Second" }
        compose.waitForIdle()
        assertEquals("Cached", page.get().cards?.single()?.name)
        assertEquals(1, loads.get())
    }
}
