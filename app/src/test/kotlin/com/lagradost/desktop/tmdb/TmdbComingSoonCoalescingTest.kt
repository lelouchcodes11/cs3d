package com.lagradost.desktop.tmdb

import com.lagradost.cloudstream3.app
import com.lagradost.desktop.notify.ComingSoon
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import com.lagradost.desktop.runtime.AndroidRuntime
import java.io.File
import java.nio.file.Files

class TmdbComingSoonCoalescingTest {
    private val savedApp = app
    private val savedEnabled = Appearance.tmdbEnabled
    private val savedRegion = Appearance.tmdbRegion
    private var savedDataDir: File? = null
    private var tempDataDir: File? = null

    @BeforeTest
    fun setUp() {
        savedDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("tmdb-coming-soon-test").toFile().also {
            AndroidRuntime.init(it)
        }
        Tmdb.clearCacheForTest()
        Appearance.tmdbEnabled = true
        Appearance.tmdbRegion = "US"
    }

    @AfterTest
    fun tearDown() {
        app = savedApp
        Appearance.tmdbEnabled = savedEnabled
        Appearance.tmdbRegion = savedRegion
        Tmdb.clearCacheForTest()
        savedDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir?.deleteRecursively()
        tempDataDir = null
    }

    private fun stubApp(handler: (Interceptor.Chain) -> Response) {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor(handler))
            .build()
        app = Requests(baseClient = client)
    }

    private fun jsonResponse(chain: Interceptor.Chain, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun comingSoonIssuesAtMostFourHttpCallsOnColdCache() = runBlocking {
        val today = LocalDate.now()
        val inRangeDate = today.plusDays(10).toString()
        val outOfRangeDate = today.plusDays(ComingSoon.DAYS_AHEAD + 30).toString()
        val animeDate = today.plusDays(15)

        val requests = CopyOnWriteArrayList<String>()

        fun movieResults(prefix: String, startId: Int): String {
            val arr = JSONArray()
            for (i in 0 until 24) {
                arr.put(
                    JSONObject()
                        .put("id", startId + i)
                        .put("title", "$prefix Movie $i")
                        .put("poster_path", "/poster_${startId + i}.jpg")
                        .put("backdrop_path", "/backdrop_${startId + i}.jpg")
                        .put("release_date", if (i == 23) outOfRangeDate else inRangeDate)
                        .put("overview", "Overview $i")
                        .put("vote_average", 7.5)
                        .put("genre_ids", JSONArray().put(28))
                )
            }
            return JSONObject().put("results", arr).toString()
        }

        fun tvResults(): String {
            val arr = JSONArray()
            for (i in 0 until 24) {
                arr.put(
                    JSONObject()
                        .put("id", 3000 + i)
                        .put("name", "Series $i")
                        .put("poster_path", "/tv_$i.jpg")
                        .put("backdrop_path", "/tv_bg_$i.jpg")
                        .put("first_air_date", inRangeDate)
                        .put("original_language", "en")
                        .put("overview", "TV overview $i")
                        .put("vote_average", 8.1)
                        .put("genre_ids", JSONArray().put(18))
                )
            }
            return JSONObject().put("results", arr).toString()
        }

        val animeJson = JSONObject().put(
            "data",
            JSONObject().put(
                "Page",
                JSONObject().put(
                    "media",
                    JSONArray().put(
                        JSONObject()
                            .put("id", 9001)
                            .put("title", JSONObject().put("english", "Upcoming Anime").put("romaji", "Upcoming Anime"))
                            .put("coverImage", JSONObject().put("extraLarge", "https://img.example/anime.jpg"))
                            .put("bannerImage", "https://img.example/anime_banner.jpg")
                            .put("description", "An upcoming anime")
                            .put("averageScore", 84)
                            .put("format", "TV")
                            .put(
                                "startDate",
                                JSONObject()
                                    .put("year", animeDate.year)
                                    .put("month", animeDate.monthValue)
                                    .put("day", animeDate.dayOfMonth)
                            )
                            .put("genres", JSONArray().put("Action"))
                            .put("studios", JSONObject().put("nodes", JSONArray().put(JSONObject().put("name", "MAPPA"))))
                    )
                )
            )
        ).toString()

        stubApp { chain ->
            val url = chain.request().url.toString()
            requests.add(url)
            when {
                url.contains("/discover/movie") && url.contains("with_release_type=2%7C3") ->
                    jsonResponse(chain, movieResults("Cinema", 1000))
                url.contains("/discover/movie") && url.contains("with_release_type=4") ->
                    jsonResponse(chain, movieResults("Streaming", 2000))
                url.contains("/discover/tv") ->
                    jsonResponse(chain, tvResults())
                url.startsWith("https://graphql.anilist.co") ->
                    jsonResponse(chain, animeJson)
                else ->
                    error("Unexpected N+1 or unknown HTTP request: $url")
            }
        }

        val items = ComingSoon.upcoming(force = true)

        assertEquals(4, requests.size, "Expected exactly 4 HTTP calls (2 movie discovers, 1 tv discover, 1 AniList), got: $requests")
        assertTrue(requests.none { it.contains("/release_dates") }, "Should not call per-movie /release_dates")
        assertTrue(requests.none { Regex("/tv/\\d+").containsMatchIn(it) }, "Should not call per-series /tv/{id}")

        val cinemaMovies = items.filter { it.kind == ComingSoon.Kind.Movie && it.channel == ComingSoon.Channel.Cinema }
        val streamingMovies = items.filter { it.kind == ComingSoon.Kind.Movie && it.channel == ComingSoon.Channel.Streaming }
        val series = items.filter { it.kind == ComingSoon.Kind.Series }
        val anime = items.filter { it.kind == ComingSoon.Kind.Anime }

        // 23 in-range movies per channel (item 23 has out-of-range release_date and must be filtered out)
        assertEquals(23, cinemaMovies.size)
        assertEquals(23, streamingMovies.size)
        assertEquals(24, series.size)
        assertEquals(1, anime.size)
        assertTrue(series.all { it.by == null }, "Series items should not perform per-item network lookups and should have by == null")
    }

    @Test
    fun concurrentTmdbJsonCallsForSameUrlTriggerSingleFetch() = runBlocking {
        val networkCalls = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        stubApp { chain ->
            networkCalls.incrementAndGet()
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS), "Timed out waiting to release stubbed response")
            jsonResponse(chain, JSONObject().put("id", 42).put("title", "Coalesced").toString())
        }

        val path = "/movie/coalesce-test-${System.nanoTime()}"
        val callers = (1..8).map {
            async(Dispatchers.IO) { Tmdb.json(path) }
        }

        assertTrue(started.await(5, TimeUnit.SECONDS), "Expected network request to start")
        // Give other callers a brief moment to enter Tmdb.json and attach to the in-flight Deferred
        delay(50)
        release.countDown()

        val results = callers.awaitAll()
        assertEquals(1, networkCalls.get(), "Concurrent Tmdb.json calls for the same URL must coalesce into one fetch")
        assertTrue(results.all { it?.optInt("id") == 42 }, "All callers should receive the parsed JSONObject")
    }

    @Test
    fun failedTmdbFetchRemovesInFlightEntryAndAllowsRetry() = runBlocking {
        val attempt = AtomicInteger(0)
        stubApp { chain ->
            if (attempt.incrementAndGet() == 1) {
                jsonResponse(chain, JSONObject().put("status_code", 34).put("status_message", "Not found").toString(), code = 404)
            } else {
                jsonResponse(chain, JSONObject().put("id", 99).put("title", "Recovered").toString())
            }
        }

        val path = "/movie/retry-test-${System.nanoTime()}"
        assertNull(Tmdb.json(path), "First failed fetch should return null")

        val retried = Tmdb.json(path)
        assertNotNull(retried, "Subsequent retry should succeed after inFlight entry is cleared")
        assertEquals(99, retried.optInt("id"))
        assertEquals(2, attempt.get())
    }

    @Test
    fun cancellingOneWaiterDoesNotCancelOtherCoalescedCallers() = runBlocking {
        val networkCalls = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        stubApp { chain ->
            networkCalls.incrementAndGet()
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS), "Timed out waiting to release stubbed response")
            jsonResponse(chain, JSONObject().put("id", 77).put("title", "Survivor").toString())
        }

        val path = "/movie/cancel-test-${System.nanoTime()}"
        val first = async(Dispatchers.IO) { Tmdb.json(path) }
        assertTrue(started.await(5, TimeUnit.SECONDS), "Expected network request to start")

        val second = async(Dispatchers.IO) { Tmdb.json(path) }
        delay(50)
        first.cancel()
        release.countDown()

        val result = second.await()
        assertNotNull(result, "Cancelling one waiter must not cancel other coalesced callers")
        assertEquals(77, result.optInt("id"))
        assertEquals(1, networkCalls.get())
    }
}
