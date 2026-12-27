package com.lagradost.desktop.tmdb

import android.app.Application
import com.lagradost.cloudstream3.app
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.screens.home.stripHtml
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.Dispatchers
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
import java.awt.EventQueue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TmdbOffEdtAndHelpersTest {
    private val savedApp = app
    private val savedEnabled = Appearance.tmdbEnabled
    private val savedRegion = Appearance.tmdbRegion
    private var savedDataDir: File? = null
    private var tempDataDir: File? = null

    @BeforeTest
    fun setUp() {
        savedDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("tmdb-off-edt-test").toFile().also {
            AndroidRuntime.init(it)
            AndroidRuntime.startApplication(Application())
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
        app = Requests(baseClient = client, responseParser = savedApp.responseParser)
    }

    private fun jsonResponse(chain: Interceptor.Chain, body: String): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun tmdbParsingMethodsRunOffEdtWhenCalledFromMain() = runBlocking(Dispatchers.Main) {
        assertTrue(EventQueue.isDispatchThread(), "Caller should be on AWT EDT (Dispatchers.Main)")

        val ranOnEdt = AtomicBoolean(false)
        stubApp { chain ->
            if (EventQueue.isDispatchThread()) ranOnEdt.set(true)
            val url = chain.request().url.toString()
            when {
                url.contains("/movie/popular") -> jsonResponse(
                    chain,
                    JSONObject().put(
                        "results",
                        JSONArray().put(
                            JSONObject()
                                .put("id", 101)
                                .put("title", "Example Film")
                                .put("poster_path", "/p.jpg")
                                .put("release_date", "2024-05-01")
                                .put("vote_average", 7.8)
                        )
                    ).toString()
                )
                url.contains("/search/multi") -> jsonResponse(
                    chain,
                    JSONObject().put(
                        "results",
                        JSONArray()
                            .put(JSONObject().put("id", 201).put("media_type", "movie").put("title", "Dune").put("poster_path", "/d1.jpg").put("release_date", "1984-12-14"))
                            .put(JSONObject().put("id", 202).put("media_type", "movie").put("title", "Dune").put("poster_path", "/d2.jpg").put("release_date", "2021-10-22"))
                    ).toString()
                )
                url.contains("/tv/55/season/1") -> jsonResponse(
                    chain,
                    JSONObject().put(
                        "episodes",
                        JSONArray().put(
                            JSONObject()
                                .put("episode_number", 1)
                                .put("name", "Pilot")
                                .put("overview", "First episode")
                                .put("still_path", "/s1.jpg")
                                .put("vote_average", 8.2)
                                .put("runtime", 48)
                        )
                    ).toString()
                )
                url.contains("/movie/101") -> jsonResponse(
                    chain,
                    JSONObject()
                        .put("id", 101)
                        .put("title", "Example Film")
                        .put("overview", "A great movie")
                        .put("poster_path", "/p.jpg")
                        .put("backdrop_path", "/b.jpg")
                        .put("release_date", "2024-05-01")
                        .put("vote_average", 7.8)
                        .put("vote_count", 120)
                        .put("runtime", 112)
                        .toString()
                )
                else -> jsonResponse(chain, JSONObject().put("results", JSONArray()).toString())
            }
        }

        val list = Tmdb.list("/movie/popular", forceMovie = true)
        assertEquals(1, list.size)
        assertEquals("Example Film", list[0].name)

        val candidates = Tmdb.searchCandidates("Dune 2021")
        assertEquals(2, candidates.size)
        assertEquals(2021, candidates[0].year)

        val season = Tmdb.season(55, 1)
        assertNotNull(season)
        assertEquals("Pilot", season[1]?.name)

        val info = Tmdb.info("Example Film", 2024, isMovie = true, hints = listOf("tmdb:101"))
        assertNotNull(info)
        assertEquals("Example Film", info.title)

        assertFalse(ranOnEdt.get(), "TMDB network/parsing work must not run on AWT EDT")
        assertTrue(EventQueue.isDispatchThread(), "Control should resume on Dispatchers.Main")
    }

    @Test
    fun cleanTitleUsesPrecompiledRegexesCorrectly() {
        assertEquals("Raw", Tmdb.cleanTitle("Raw (Hindi) [Dub]"))
        assertEquals("Naruto", Tmdb.cleanTitle("Naruto - Season 2"))
        assertEquals("Inception", Tmdb.cleanTitle("Inception Dual Audio Uncut"))
        assertEquals("One Piece", Tmdb.cleanTitle("One Piece: Season 10 (Sub)"))
        assertEquals("Breaking Bad", Tmdb.cleanTitle("  Breaking   Bad  "))
    }

    @Test
    fun stripHtmlUsesPrecompiledRegexesCorrectly() {
        assertEquals(
            "Hello & world\nLine \"2\" 'ok'",
            stripHtml("<p>Hello &amp; <b>world</b><br/>Line &quot;2&quot; &#39;ok&#39;&nbsp;</p>")
        )
        assertEquals("A\nB", stripHtml("A<BR>B"))
    }

    @Test
    fun disabledTmdbDoesNotReturnStaleCachedInfo() = runBlocking {
        val calls = AtomicInteger(0)
        stubApp { chain ->
            calls.incrementAndGet()
            jsonResponse(
                chain,
                JSONObject()
                    .put("id", 101)
                    .put("title", "Cached Film")
                    .put("overview", "Overview")
                    .toString(),
            )
        }

        val initial = Tmdb.byId(101, movie = true)
        assertNotNull(initial)
        assertEquals("Cached Film", initial.title)
        assertEquals(1, calls.get())

        Appearance.tmdbEnabled = false
        assertNull(Tmdb.byId(101, movie = true), "byId must return null when TMDB is disabled")
        assertNull(Tmdb.info("Cached Film", 2024, isMovie = true, hints = listOf("tmdb:101")), "info must return null when TMDB is disabled")
        assertEquals(1, calls.get(), "No network request should be made while TMDB is disabled")
    }

    @Test
    fun backgroundStaleRevalidationEvictsStaleInfoCache() = runBlocking {
        val currentTitle = AtomicReference("Old Title")
        stubApp { chain ->
            jsonResponse(
                chain,
                JSONObject()
                    .put("id", 707)
                    .put("title", currentTitle.get())
                    .put("overview", "Overview")
                    .toString(),
            )
        }

        val seeded = Tmdb.byId(707, movie = true)
        assertEquals("Old Title", seeded?.title)

        val cacheDir = File(requireNotNull(tempDataDir), "cache/tmdb")
        val diskFiles = cacheDir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        assertTrue(diskFiles.isNotEmpty(), "Expected TMDB disk cache file to be written")
        val fourDaysAgo = System.currentTimeMillis() - 4L * 24 * 3_600_000L
        diskFiles.forEach { assertTrue(it.setLastModified(fourDaysAgo)) }

        // Clear in-memory caches so next read serves stale disk entry and triggers background revalidation
        Tmdb.clearCacheForTest()
        currentTitle.set("Fresh Title")

        val stale = Tmdb.byId(707, movie = true)
        assertEquals("Old Title", stale?.title)

        // Wait for background revalidation to finish and evict the stale infoCache entry
        var refreshedTitle: String? = null
        repeat(80) {
            delay(25)
            refreshedTitle = Tmdb.byId(707, movie = true)?.title
            if (refreshedTitle == "Fresh Title") return@repeat
        }
        assertEquals("Fresh Title", refreshedTitle, "infoCache must be evicted when background stale-while-revalidate completes")
    }
}
