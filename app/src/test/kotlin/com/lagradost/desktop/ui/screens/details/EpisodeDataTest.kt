package com.lagradost.desktop.ui.screens.details

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.desktop.tmdb.Tmdb.TmdbEpisode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** The episode list of a title page: season packs are told from episodes, and TMDB fills what an extension left out (only when it is the same season) */
class EpisodeDataTest {
    private fun ep(n: Int, name: String? = null, poster: String? = null, description: String? = null, season: Int? = 1) = ResultEpisode(
        headerName = "", name = name, poster = poster, episode = n, seasonIndex = null, season = season, data = "d$n", apiName = "t", id = n, index = n - 1,
        position = 0, duration = 0, score = null, description = description, isFiller = null, tvType = TvType.TvSeries, parentId = 1, videoWatchState = VideoWatchState.None,
    )

    private fun tm(vararg e: TmdbEpisode) = e.associateBy { it.number }

    private fun t(n: Int, name: String = "Title $n") = TmdbEpisode(n, name, "Synopsis $n", "https://image.tmdb.org/t/p/original/$n.jpg", 8.5, 55)

    @Test
    fun archiveEntriesAreSeasonPacks() {
        assertTrue(isSeasonPack(ep(17, "S01 – When.Life.Gives.You.Tangerines.S01.1080p.NF.WEB-DL.Multi.DDP5.1.H.264-4kHdHub.Com.zip [1080p, 48.46 GB]")))
        assertTrue(isSeasonPack(ep(1, "Show S02 Complete Pack 720p")))
        assertFalse(isSeasonPack(ep(3, "Episode 3")))
        assertFalse(isSeasonPack(ep(4, "The Zip Line")))
        assertFalse(isSeasonPack(ep(5, null)))
    }

    @Test
    fun packNameIsCleanedAndSplit() {
        val (title, meta) = packParts("S01 – When.Life.Gives.You.Tangerines.S01.1080p.NF.WEB-DL.Multi.DDP5.1.HDR-DV.H.265-4kHdHub.Com.zip [1080p, 36.56 GB]")
        assertEquals("1080p NF WEB-DL Multi DDP5.1 HDR-DV H.265", title)
        assertEquals(listOf("1080p", "36.56 GB"), meta)
        assertEquals("1080p NF WEB-DL Multi AAC5.1 AV1", packParts("S01 – Show.S01.1080p.NF.WEB-DL.Multi.AAC5.1.AV1-4kHdHub.Com.zip [1080p, 11.35 GB]").first)
    }

    @Test
    fun missingStillsAndSynopsesAreFilledForTheSameSeason() {
        val sent = listOf(ep(1, "Episode 1"), ep(2, "Episode 2", poster = "https://site/own2.jpg"), ep(3, null))
        val out = withTmdbEpisodes(sent, mapOf(1 to tm(t(1), t(2), t(3))), anime = false)
        assertEquals("Title 1", out[0].name)
        assertEquals("https://image.tmdb.org/t/p/original/1.jpg", out[0].poster)
        assertEquals("Synopsis 1", out[0].description)
        // what the extension sent stays
        assertEquals("https://site/own2.jpg", out[1].poster)
        assertEquals("Synopsis 2", out[1].description)
        assertEquals(55, out[2].runTime)
    }

    @Test
    fun anotherSeasonIsNotTaken() {
        // the extension names its episodes and the names are not TMDB's: its own data stays, nothing is mixed in
        val sent = listOf(ep(1, "Pilot"), ep(2, "Second light"), ep(3, "Home"))
        val out = withTmdbEpisodes(sent, mapOf(1 to tm(t(1, "A"), t(2, "B"), t(3, "C"))), anime = false)
        assertEquals(sent, out)
        // numbers that do not fit
        val few = withTmdbEpisodes(listOf(ep(1), ep(2), ep(30), ep(31), ep(32)), mapOf(1 to tm(t(1), t(2))), anime = false)
        assertNull(few[0].description)
        // an anime without names is never matched by number alone
        assertEquals(listOf(ep(1)), withTmdbEpisodes(listOf(ep(1)), mapOf(1 to tm(t(1))), anime = true))
    }

    @Test
    fun packsAreLeftAlone() {
        val pack = ep(17, "S01 – Show.S01.1080p.zip [1080p, 1 GB]")
        val out = withTmdbEpisodes(listOf(ep(1), pack), mapOf(1 to tm(t(1), t(17))), anime = false)
        assertEquals(pack, out[1])
    }

    @Test
    fun playStartsAtTheLowestEpisodeWhateverTheSortOrder() {
        val newestFirst = listOf(ep(3), ep(2), ep(1))
        assertEquals(1, firstToPlay(newestFirst)?.episode)
        // a season pack in front is no episode to play
        val pack = ep(0, "S01 – Show.S01.1080p.zip [1080p, 1 GB]")
        assertEquals(2, firstToPlay(listOf(pack, ep(3), ep(2)))?.episode)
        assertEquals(pack, firstToPlay(listOf(pack)))
        assertNull(firstToPlay(emptyList()))
    }

    @Test
    fun spoilersOpenUpToTheFurthestEpisodeReachedInAnyOrder() {
        val watched = { n: Int -> ep(n).copy(videoWatchState = VideoWatchState.Watched) }
        // newest first: episodes 1 and 2 seen; 3 and 4 stay covered (by position in the list every one was open)
        assertEquals(setOf(1, 2), openEpisodeIds(listOf(ep(4), ep(3), watched(2), watched(1))))
        assertEquals(setOf(1, 2), openEpisodeIds(listOf(watched(1), watched(2), ep(3), ep(4))))
        // nothing begun: the first one only
        assertEquals(setOf(1), openEpisodeIds(listOf(ep(3), ep(2), ep(1))))
        // one started further on opens the ones before it
        assertEquals(setOf(1, 2, 3), openEpisodeIds(listOf(ep(1), ep(2), ep(3).copy(position = 10, duration = 100), ep(4))))
    }

    @Test
    fun missingTmdbSeasonsPrioritizesSelectedSeasonAndCapsAtTwelve() {
        val fiveSeasons = listOf(
            ep(1, season = 4),
            ep(1, season = 2),
            ep(1, season = 5),
            ep(1, season = 1),
            ep(1, season = 3),
        )
        // selected season comes first; remaining stay sorted ascending
        assertEquals(listOf(3, 1, 2, 4, 5), missingTmdbSeasons(fiveSeasons, selectedSeason = 3))
        assertEquals(listOf(1, 2, 3, 4, 5), missingTmdbSeasons(fiveSeasons, selectedSeason = null))
        // selected season not missing is not added
        assertEquals(listOf(1, 2, 3, 4, 5), missingTmdbSeasons(fiveSeasons, selectedSeason = 99))

        // seasons with complete metadata and season packs are excluded
        val complete = ep(1, name = "Pilot", poster = "https://site/1.jpg", description = "Desc", season = 2)
        val pack = ep(2, name = "S06 – Show.S06.1080p.zip [1080p, 10 GB]", season = 6)
        assertEquals(listOf(3, 1), missingTmdbSeasons(listOf(ep(1, season = 1), complete, ep(1, season = 3), pack), selectedSeason = 3))
        assertEquals(listOf(1, 3), missingTmdbSeasons(listOf(ep(1, season = 1), complete, ep(1, season = 3), pack), selectedSeason = 2))

        // selected season beyond the 12-season cap is still kept at the front
        val fifteenSeasons = (1..15).map { s -> ep(1, season = s) }
        assertEquals(listOf(14, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), missingTmdbSeasons(fifteenSeasons, selectedSeason = 14))
        assertEquals((1..12).toList(), missingTmdbSeasons(fifteenSeasons, selectedSeason = null))
    }

    @Test
    fun loadTmdbSeasonsCapsConcurrencyAtFour() = runBlocking(Dispatchers.Default) {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val seasons = (1..12).toList()

        val result = loadTmdbSeasons(
            seasons = seasons,
            fetch = { s ->
                val cur = active.incrementAndGet()
                maxActive.accumulateAndGet(cur, ::maxOf)
                try {
                    delay(30)
                    tm(t(s))
                } finally {
                    active.decrementAndGet()
                }
            },
            onUpdate = {},
        )

        assertEquals(seasons.toSet(), result.keys)
        assertTrue(maxActive.get() <= 4, "Expected max concurrency <= 4, got ${maxActive.get()}")
        assertTrue(maxActive.get() >= 2, "Expected concurrent execution (> 1), got ${maxActive.get()}")
    }

    @Test
    fun loadTmdbSeasonsEmitsProgressiveMonotonicSnapshots() = runBlocking(Dispatchers.Default) {
        val delaysMs = mapOf(1 to 90L, 2 to 30L, 3 to 60L, 4 to 10L)
        val snapshots = ArrayList<Map<Int, Map<Int, TmdbEpisode>>>()

        val finalMap = loadTmdbSeasons(
            seasons = listOf(1, 2, 3, 4),
            fetch = { s ->
                delay(delaysMs.getValue(s))
                tm(t(s))
            },
            onUpdate = { snapshot ->
                snapshots.add(snapshot)
            },
        )

        assertEquals(listOf(1, 2, 3, 4), snapshots.map { it.size })
        for (i in 1 until snapshots.size) {
            assertTrue(snapshots[i].keys.containsAll(snapshots[i - 1].keys), "Snapshots must grow monotonically")
        }
        assertEquals(setOf(1, 2, 3, 4), finalMap.keys)
        assertEquals(finalMap, snapshots.last())
    }

    @Test
    fun loadTmdbSeasonsIsolatesPerSeasonErrors() = runBlocking(Dispatchers.Default) {
        val snapshots = ArrayList<Map<Int, Map<Int, TmdbEpisode>>>()

        val result = loadTmdbSeasons(
            seasons = listOf(1, 2, 3, 4),
            fetch = { s ->
                delay(15)
                when (s) {
                    2 -> throw IllegalStateException("simulated network failure")
                    3 -> null
                    else -> tm(t(s))
                }
            },
            onUpdate = { snapshots.add(it) },
        )

        assertEquals(setOf(1, 4), result.keys)
        assertEquals(2, snapshots.size)
        assertEquals(setOf(1, 4), snapshots.last().keys)
    }

    @Test
    fun loadTmdbSeasonsPropagatesCancellationAndCancelsInFlight() = runBlocking(Dispatchers.Default) {
        val started = AtomicInteger(0)
        val cancelled = AtomicInteger(0)
        val fourStarted = CompletableDeferred<Unit>()
        var caughtCancellation = false
        val updatesAfterCancel = AtomicInteger(0)
        val isCancelled = AtomicBoolean(false)

        val job = launch {
            try {
                loadTmdbSeasons(
                    seasons = (1..6).toList(),
                    fetch = {
                        if (started.incrementAndGet() >= 4) fourStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (e: CancellationException) {
                            cancelled.incrementAndGet()
                            throw e
                        }
                    },
                    onUpdate = {
                        if (isCancelled.get()) updatesAfterCancel.incrementAndGet()
                    },
                )
            } catch (e: CancellationException) {
                caughtCancellation = true
                throw e
            }
        }

        fourStarted.await()
        isCancelled.set(true)
        job.cancelAndJoin()

        assertTrue(caughtCancellation, "Expected loadTmdbSeasons to propagate CancellationException")
        assertEquals(started.get(), cancelled.get(), "Expected all started season fetches to be cancelled")
        assertEquals(0, updatesAfterCancel.get(), "Expected no snapshots emitted after cancellation")
    }

    @Test
    fun loadTmdbSeasonsBenchmarkIsFasterAndEmitsFirstSeasonEarlierThanSequential() = runBlocking(Dispatchers.Default) {
        val seasons = (1..12).toList()
        val perSeasonDelayMs = 50L
        val simulatedFetch: suspend (Int) -> Map<Int, TmdbEpisode> = { s ->
            delay(perSeasonDelayMs)
            tm(t(s))
        }

        // Before: sequential mapNotNull publishing once after all 12 seasons complete
        val seqStartNs = System.nanoTime()
        val seqResult = seasons.mapNotNull { s -> simulatedFetch(s).let { s to it } }.toMap()
        val seqTotalMs = (System.nanoTime() - seqStartNs) / 1_000_000L
        val seqFirstMs = seqTotalMs

        // After: bounded concurrent loading (Semaphore(4)) with progressive snapshots
        val parStartNs = System.nanoTime()
        var parFirstMs = -1L
        val parResult = loadTmdbSeasons(
            seasons = seasons,
            concurrency = 4,
            fetch = simulatedFetch,
            onUpdate = { snapshot ->
                if (parFirstMs < 0 && snapshot.isNotEmpty()) {
                    parFirstMs = (System.nanoTime() - parStartNs) / 1_000_000L
                }
            },
        )
        val parTotalMs = (System.nanoTime() - parStartNs) / 1_000_000L

        println("TMDB 12-season benchmark: sequential total=${seqTotalMs}ms first=${seqFirstMs}ms | concurrent(4) total=${parTotalMs}ms first=${parFirstMs}ms")

        assertEquals(seqResult.keys, parResult.keys)
        assertTrue(parFirstMs >= 0, "Expected at least one progressive snapshot")
        assertTrue(parTotalMs < seqTotalMs / 2, "Expected concurrent total (${parTotalMs}ms) < half of sequential (${seqTotalMs}ms)")
        assertTrue(parFirstMs < seqFirstMs / 4, "Expected first season available (${parFirstMs}ms) < quarter of sequential (${seqFirstMs}ms)")
    }
}
