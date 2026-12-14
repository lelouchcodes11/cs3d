package com.lagradost.desktop.ui.screens.explore

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.tmdb.TmdbCard
import com.lagradost.desktop.ui.fluent.FluentTheme
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExploreOffMainDispatchTest {
    @get:Rule
    val compose = createComposeRule()

    private fun sampleCard(name: String) = TmdbCard(
        name = name,
        url = "tmdb://$name",
        type = TvType.Movie,
        posterUrl = null,
        year = 2026,
        genres = emptyList(),
        score = null,
        backdrop = "https://example.invalid/$name.jpg",
        overview = "Overview",
    )

    @Test
    fun switchingRowsReusesCacheAndDiscardsPreviousResults() {
        val cached = listOf(sampleCard("Cached"))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val selected = androidx.compose.runtime.mutableStateOf(ExploreRow("A", null, peek = { cached }) {
            calls.incrementAndGet()
            emptyList()
        })
        val displayed = AtomicReference<List<TmdbCard>?>()
        compose.setContent {
            val cards = rememberExploreCards(selected.value)
            androidx.compose.runtime.SideEffect { displayed.set(cards) }
        }
        compose.runOnIdle {
            kotlin.test.assertSame(cached, displayed.get())
            kotlin.test.assertEquals(0, calls.get())
            selected.value = ExploreRow("B", null) { listOf(sampleCard("B")) }
        }
        compose.waitUntil(5_000) { displayed.get()?.firstOrNull()?.name == "B" }
        val pending = kotlinx.coroutines.CompletableDeferred<List<TmdbCard>>()
        compose.runOnIdle { selected.value = ExploreRow("C", null) { pending.await() } }
        compose.runOnIdle {
            kotlin.test.assertNull(displayed.get())
            pending.complete(listOf(sampleCard("C")))
        }
        compose.waitUntil(5_000) { displayed.get()?.firstOrNull()?.name == "C" }
    }

    @Test
    fun exploreHeroAndShelfLoadOffCompositionThread() {
        val compositionThread = AtomicReference<String>()
        val heroThread = AtomicReference<String>()
        val shelfThread = AtomicReference<String>()
        val heroLatch = CountDownLatch(1)
        val shelfLatch = CountDownLatch(1)

        val heroRow = ExploreRow("Hero", null) {
            heroThread.set(Thread.currentThread().name)
            heroLatch.countDown()
            listOf(sampleCard("HeroItem"))
        }
        val shelfRow = ExploreRow("Shelf", null) {
            shelfThread.set(Thread.currentThread().name)
            shelfLatch.countDown()
            listOf(sampleCard("ShelfItem"))
        }

        compose.setContent {
            compositionThread.compareAndSet(null, Thread.currentThread().name)
            FluentTheme {
                ExploreHero(heroRow)
                ExploreShelf(shelfRow, 140.dp)
            }
        }
        compose.waitForIdle()

        assertTrue(heroLatch.await(5, TimeUnit.SECONDS), "expected ExploreHero to load row")
        assertTrue(shelfLatch.await(5, TimeUnit.SECONDS), "expected ExploreShelf to load row")

        val uiThread = compositionThread.get()
        assertNotNull(uiThread)
        assertNotNull(heroThread.get())
        assertNotNull(shelfThread.get())
        assertNotEquals(uiThread, heroThread.get(), "ExploreHero load must not run on composition thread")
        assertNotEquals(uiThread, shelfThread.get(), "ExploreShelf load must not run on composition thread")
        assertTrue(heroThread.get()!!.contains("DefaultDispatcher-worker"), "expected Dispatchers.IO worker, got ${heroThread.get()}")
        assertTrue(shelfThread.get()!!.contains("DefaultDispatcher-worker"), "expected Dispatchers.IO worker, got ${shelfThread.get()}")
    }
}
