package com.lagradost.desktop.ui.screens.details

import com.lagradost.cloudstream3.app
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
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AnimeRelationsTest {
    private val savedApp = app

    @BeforeTest
    fun setUp() {
        AnimeRelations.clearCacheForTest()
    }

    @AfterTest
    fun tearDown() {
        app = savedApp
        AnimeRelations.clearCacheForTest()
    }

    private fun stubApp(handler: (Interceptor.Chain) -> Response) {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor(handler))
            .build()
        app = Requests(baseClient = client, responseParser = savedApp.responseParser)
    }

    private fun jsonResponse(chain: Interceptor.Chain, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun requestBody(chain: Interceptor.Chain): String {
        val buf = Buffer()
        chain.request().body?.writeTo(buf)
        return buf.readUtf8()
    }

    private fun combinedResponse(mediaId: Int, relationName: String = "Sequel Show", recName: String = "Recommended Show"): String {
        val relationEdge = JSONObject()
            .put("relationType", "SEQUEL")
            .put(
                "node",
                JSONObject()
                    .put("id", mediaId + 1000)
                    .put("type", "ANIME")
                    .put("format", "TV")
                    .put("status", "FINISHED")
                    .put("seasonYear", 2025)
                    .put("title", JSONObject().put("english", relationName).put("romaji", relationName))
                    .put("coverImage", JSONObject().put("extraLarge", "https://img.example/rel.jpg"))
                    .put("averageScore", 85)
                    .put("genres", JSONArray().put("Action")),
            )
        val recNode = JSONObject()
            .put("rating", 42)
            .put(
                "mediaRecommendation",
                JSONObject()
                    .put("id", mediaId + 2000)
                    .put("type", "ANIME")
                    .put("format", "TV")
                    .put("seasonYear", 2024)
                    .put("title", JSONObject().put("english", recName).put("romaji", recName))
                    .put("coverImage", JSONObject().put("extraLarge", "https://img.example/rec.jpg"))
                    .put("averageScore", 88)
                    .put("genres", JSONArray().put("Drama")),
            )
        return JSONObject().put(
            "data",
            JSONObject().put(
                "Media",
                JSONObject()
                    .put("id", mediaId)
                    .put("relations", JSONObject().put("edges", JSONArray().put(relationEdge)))
                    .put("recommendations", JSONObject().put("nodes", JSONArray().put(recNode))),
            ),
        ).toString()
    }

    @Test
    fun singlePostPopulatesBothRelationsAndRecommendations() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        stubApp { chain ->
            assertEquals("POST", chain.request().method)
            assertEquals("https://graphql.anilist.co/", chain.request().url.toString())
            requests.add(requestBody(chain))
            jsonResponse(chain, combinedResponse(500, "Frieren S2", "Violet Evergarden"))
        }

        val details = AnimeRelations.loadAll("Frieren", mapOf("anilist" to "500"))
        assertEquals(1, requests.size, "Expected exactly one POST request to AniList")
        assertTrue(requests.single().contains("relations"), "Combined query must request relations")
        assertTrue(requests.single().contains("recommendations"), "Combined query must request recommendations")
        assertEquals(1, details.relations.size)
        assertEquals("Frieren S2", details.relations.single().card.name)
        assertEquals(1, details.recommendations.size)
        assertEquals("Violet Evergarden", details.recommendations.single().card.name)

        // Thin wrappers reuse the cached combined entry with zero extra network calls
        assertEquals("Frieren S2", AnimeRelations.load("Frieren", mapOf("anilist" to "500")).single().card.name)
        assertEquals("Violet Evergarden", AnimeRelations.recommendations("Frieren", mapOf("anilist" to "500")).single().card.name)
        assertEquals(1, requests.size, "Wrapper calls must hit the shared cache")
    }

    @Test
    fun concurrentWrapperCallsCoalesceIntoSinglePost() = runBlocking {
        val calls = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        stubApp { chain ->
            calls.incrementAndGet()
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            jsonResponse(chain, combinedResponse(600))
        }

        val relJob = async(Dispatchers.IO) { AnimeRelations.load("Coalesce Anime", mapOf("anilist" to "600")) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val recJob = async(Dispatchers.IO) { AnimeRelations.recommendations("Coalesce Anime", mapOf("anilist" to "600")) }
        delay(50)
        release.countDown()

        val (rels, recs) = awaitAll(relJob, recJob)
        assertEquals(1, calls.get(), "Concurrent load() and recommendations() must coalesce into one POST")
        assertEquals(1, rels.size)
        assertEquals(1, recs.size)
    }

    @Test
    fun graphQlNullDataErrorThrowsDoesNotCacheAndRecovers() = runBlocking {
        val attempt = AtomicInteger(0)
        stubApp { chain ->
            if (attempt.incrementAndGet() == 1) {
                jsonResponse(
                    chain,
                    JSONObject()
                        .put("errors", JSONArray().put(JSONObject().put("message", "AniList temporarily unavailable").put("status", 503)))
                        .put("data", JSONObject.NULL)
                        .toString(),
                    code = 200,
                )
            } else {
                jsonResponse(chain, combinedResponse(701, "Recovered Sequel", "Recovered Rec"))
            }
        }

        assertFailsWith<IllegalStateException> {
            AnimeRelations.loadAll("Outage Show", mapOf("anilist" to "701"))
        }

        val recovered = AnimeRelations.loadAll("Outage Show", mapOf("anilist" to "701"))
        assertEquals(2, attempt.get(), "Second call must retry after failed response was not cached")
        assertEquals("Recovered Sequel", recovered.relations.single().card.name)
        assertEquals("Recovered Rec", recovered.recommendations.single().card.name)
    }

    @Test
    fun http429RateLimitThrowsDoesNotCacheAndRecovers() = runBlocking {
        val attempt = AtomicInteger(0)
        stubApp { chain ->
            if (attempt.incrementAndGet() == 1) {
                jsonResponse(
                    chain,
                    JSONObject()
                        .put("errors", JSONArray().put(JSONObject().put("message", "Too Many Requests.").put("status", 429)))
                        .put("data", JSONObject.NULL)
                        .toString(),
                    code = 429,
                )
            } else {
                jsonResponse(chain, combinedResponse(702, "Post-429 Sequel", "Post-429 Rec"))
            }
        }

        assertFailsWith<IllegalStateException> {
            AnimeRelations.loadAll("Rate Limited Show", mapOf("anilist" to "702"))
        }

        val recovered = AnimeRelations.loadAll("Rate Limited Show", mapOf("anilist" to "702"))
        assertEquals(2, attempt.get(), "Second call must retry after HTTP 429 was not cached")
        assertEquals("Post-429 Sequel", recovered.relations.single().card.name)
        assertEquals("Post-429 Rec", recovered.recommendations.single().card.name)
    }

    @Test
    fun cacheEvictsEldestEntryWhenMaxEntriesExceeded() = runBlocking {
        val calls = AtomicInteger(0)
        stubApp { chain ->
            val count = calls.incrementAndGet()
            jsonResponse(chain, combinedResponse(count))
        }

        val max = AnimeRelations.MAX_CACHE_ENTRIES
        // Populate max + 1 distinct entries (id 1..max+1), which must evict id 1
        for (id in 1..(max + 1)) {
            AnimeRelations.loadAll("Title $id", mapOf("anilist" to id.toString()))
        }
        assertEquals(max + 1, calls.get())

        // Most recent entry (max + 1) must still be cached (0 extra requests)
        AnimeRelations.loadAll("Title ${max + 1}", mapOf("anilist" to (max + 1).toString()))
        assertEquals(max + 1, calls.get(), "Recent entry must remain in LRU cache")

        // Eldest entry (id 1) was evicted and must trigger a new request
        AnimeRelations.loadAll("Title 1", mapOf("anilist" to "1"))
        assertEquals(max + 2, calls.get(), "Eldest entry must have been evicted once MAX_CACHE_ENTRIES was exceeded")
    }
}
