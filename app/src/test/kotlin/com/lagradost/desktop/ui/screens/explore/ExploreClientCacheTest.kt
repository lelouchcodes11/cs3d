package com.lagradost.desktop.ui.screens.explore

import com.lagradost.cloudstream3.TvType
import com.lagradost.desktop.tmdb.TmdbCard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExploreClientCacheTest {
    private var tempDir: File? = null

    @AfterTest
    fun tearDown() {
        ExploreClient.clearCacheForTest()
        ExploreClient.Disk.dirOverride = null
        tempDir?.deleteRecursively()
        tempDir = null
    }

    private fun card(name: String) = TmdbCard(
        name = name,
        url = "anilist:$name",
        type = TvType.Anime,
        posterUrl = "https://example.invalid/$name.jpg",
        year = 2025,
        genres = listOf("Action"),
        score = null,
        isMovie = false,
    )

    @Test
    fun concurrentCachedCallsCoalesceIntoSingleLoad() = runBlocking {
        ExploreClient.clearCacheForTest()
        val calls = AtomicInteger(0)
        val release = CompletableDeferred<Unit>()
        val first = async {
            ExploreClient.cached("test/coalesce") {
                calls.incrementAndGet()
                release.await()
                listOf(card("One"))
            }
        }
        val second = async {
            ExploreClient.cached("test/coalesce") {
                calls.incrementAndGet()
                release.await()
                listOf(card("Two"))
            }
        }
        delay(50)
        release.complete(Unit)
        assertEquals("One", first.await().single().name)
        assertEquals("One", second.await().single().name)
        assertEquals(1, calls.get())
    }

    @Test
    fun diskCacheServesColdStartWithoutNetworkAndRefreshesWhenStale() = runBlocking {
        val dir = Files.createTempDirectory("cs3d-explore-cache-test").toFile()
        tempDir = dir
        ExploreClient.Disk.dirOverride = dir
        ExploreClient.clearCacheForTest()

        val fetches = AtomicInteger(0)
        val key = "al/TRENDING_DESC/null/null/1"

        // First cold fetch writes to disk
        val first = ExploreClient.cachedJsonList(
            key = key,
            parse = { body -> listOf(card(body)) },
            fetch = {
                fetches.incrementAndGet()
                "InitialAnime"
            },
        )
        assertEquals("InitialAnime", first.single().name)
        assertEquals(1, fetches.get())

        // Simulate app restart (clear in-memory cache): fresh disk cache returns immediately with 0 network calls
        ExploreClient.clearCacheForTest()
        val fromDisk = ExploreClient.cachedJsonList(
            key = key,
            parse = { body -> listOf(card(body)) },
            fetch = {
                fetches.incrementAndGet()
                "ShouldNotBeCalled"
            },
        )
        assertEquals("InitialAnime", fromDisk.single().name)
        assertEquals(1, fetches.get())

        // Age the disk file past 12 hours -> stale-while-revalidate returns cached list immediately and refreshes in background
        ExploreClient.clearCacheForTest()
        val cachedFile = dir.listFiles { f -> f.name.endsWith(".json") }!!.single()
        assertTrue(cachedFile.setLastModified(System.currentTimeMillis() - 15L * 3_600_000L))
        val refreshed = CompletableDeferred<Unit>()
        val stale = ExploreClient.cachedJsonList(
            key = key,
            parse = { body -> listOf(card(body)) },
            fetch = {
                fetches.incrementAndGet()
                refreshed.complete(Unit)
                "FreshAnime"
            },
        )
        assertEquals("InitialAnime", stale.single().name)
        refreshed.await()
        // Wait briefly for background cache + disk write to complete
        val deadline = System.currentTimeMillis() + 3_000L
        while (cachedFile.readText() != "FreshAnime" && System.currentTimeMillis() < deadline) {
            delay(20)
        }
        assertEquals(2, fetches.get())
        assertEquals("FreshAnime", cachedFile.readText())
    }
}
