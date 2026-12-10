package com.lagradost.desktop.notify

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
import java.time.LocalDate
import java.time.ZoneId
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

class AiringScheduleCoalescingTest {
    private val savedApp = app

    @BeforeTest
    fun setUp() {
        AiringSchedule.clearCacheForTest()
    }

    @AfterTest
    fun tearDown() {
        app = savedApp
        AiringSchedule.clearCacheForTest()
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

    private fun requestJson(chain: Interceptor.Chain): JSONObject {
        val buf = Buffer()
        chain.request().body?.writeTo(buf)
        return JSONObject(buf.readUtf8())
    }

    private fun airingEntry(mediaId: Int, title: String, episode: Int, airingAt: Long): JSONObject =
        JSONObject()
            .put("airingAt", airingAt)
            .put("episode", episode)
            .put(
                "media",
                JSONObject()
                    .put("id", mediaId)
                    .put("title", JSONObject().put("english", title).put("romaji", title))
                    .put("coverImage", JSONObject().put("large", "https://img.example/$mediaId.jpg"))
                    .put("format", "TV")
                    .put("isAdult", false)
                    .put("averageScore", 80)
                    .put("popularity", 10000),
            )

    private fun pageJson(hasNextPage: Boolean, vararg entries: JSONObject): String {
        val arr = JSONArray()
        entries.forEach { arr.put(it) }
        return JSONObject().put(
            "data",
            JSONObject().put(
                "Page",
                JSONObject()
                    .put("pageInfo", JSONObject().put("hasNextPage", hasNextPage))
                    .put("airingSchedules", arr),
            ),
        ).toString()
    }

    @Test
    fun concurrentUpcomingAndTimetableCoalesceIntoSinglePaginatedFetch() = runBlocking {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val nowSec = System.currentTimeMillis() / 1000L
        val ep1At = nowSec + 1800L
        val ep2At = nowSec + 3600L

        val pageRequests = CopyOnWriteArrayList<Int>()
        val page1Started = CountDownLatch(1)
        val releasePage1 = CountDownLatch(1)

        stubApp { chain ->
            val vars = requestJson(chain).getJSONObject("variables")
            val page = vars.getInt("page")
            pageRequests.add(page)
            if (page == 1) {
                page1Started.countDown()
                assertTrue(releasePage1.await(5, TimeUnit.SECONDS), "Timed out waiting to release page 1")
                jsonResponse(chain, pageJson(true, airingEntry(101, "Anime One", 1, ep1At)))
            } else {
                jsonResponse(chain, pageJson(false, airingEntry(102, "Anime Two", 2, ep2At)))
            }
        }

        val upcomingJob = async(Dispatchers.IO) { AiringSchedule.upcoming(7) }
        assertTrue(page1Started.await(5, TimeUnit.SECONDS), "Expected AniList fetch to start")
        val timetableJob = async(Dispatchers.IO) { AiringSchedule.timetable(today, 7) }
        delay(50)
        releasePage1.countDown()

        val (upcoming, timetable) = awaitAll(upcomingJob, timetableJob)
        assertEquals(listOf(1, 2), pageRequests, "Concurrent upcoming(7) and timetable(today, 7) must run only one paginated fetch sequence")
        assertEquals(listOf(101, 102), upcoming.map { it.mediaId })
        assertEquals(listOf(101, 102), timetable.map { it.mediaId })
    }

    @Test
    fun sharedCacheFiltersExactTimeBoundsForUpcomingAndTimetable() = runBlocking {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val todayStart = today.atStartOfDay(zone).toEpochSecond()
        val timetableEnd = today.plusDays(7).atStartOfDay(zone).toEpochSecond()
        val nowSec = System.currentTimeMillis() / 1000L

        // Earlier today at exact midnight (in timetable, outside upcoming when now is >1h past midnight;
        // if running between 00:00 and 01:00 local time, this is in both — we verify dynamically against exact bounds)
        val atMidnight = todayStart
        // Definitely in both windows: now + 2 hours (always < today + 7d midnight)
        val inBoth = nowSec + 7200L
        // After timetable's 7-day midnight bound, before upcoming's now + 7d bound (when now > todayStart + 60s)
        val afterTimetableEnd = timetableEnd + 30L
        // Before both windows
        val wayTooEarly = todayStart - 7200L
        // After both windows
        val wayTooLate = timetableEnd + 2 * 86400L

        val calls = AtomicInteger(0)
        stubApp { chain ->
            calls.incrementAndGet()
            jsonResponse(
                chain,
                pageJson(
                    false,
                    airingEntry(1, "Too Early", 1, wayTooEarly),
                    airingEntry(2, "Midnight Today", 1, atMidnight),
                    airingEntry(3, "In Both", 2, inBoth),
                    airingEntry(4, "After Timetable End", 3, afterTimetableEnd),
                    airingEntry(5, "Too Late", 4, wayTooLate),
                ),
            )
        }

        val upcoming = AiringSchedule.upcoming(7)
        val timetable = AiringSchedule.timetable(today, 7)

        assertEquals(1, calls.get(), "Second call must reuse shared cache without additional AniList requests")

        val upcomingIds = upcoming.map { it.mediaId }.toSet()
        val timetableIds = timetable.map { it.mediaId }.toSet()

        assertTrue(1 !in upcomingIds && 1 !in timetableIds, "Episode before both bounds must be excluded")
        assertTrue(5 !in upcomingIds && 5 !in timetableIds, "Episode after both bounds must be excluded")
        assertTrue(3 in upcomingIds && 3 in timetableIds, "Episode inside both bounds must be returned to both callers")
        assertTrue(2 in timetableIds, "Episode at midnight of today must be included in timetable")
        assertTrue(4 !in timetableIds, "Episode at or after today+7d midnight must be excluded from timetable")
        if (afterTimetableEnd < nowSec + 7 * 86400L) {
            assertTrue(4 in upcomingIds, "Episode before now+7d must be included in upcoming")
        }
        if (atMidnight <= nowSec - 3600L) {
            assertTrue(2 !in upcomingIds, "Episode older than now-1h must be excluded from upcoming")
        }
    }

    @Test
    fun forceRefreshBypassesCacheAndErrorsDoNotCacheEmptyList() = runBlocking {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val epAt = System.currentTimeMillis() / 1000L + 3600L
        val calls = AtomicInteger(0)

        stubApp { chain ->
            when (calls.incrementAndGet()) {
                1 -> jsonResponse(
                    chain,
                    JSONObject()
                        .put("errors", JSONArray().put(JSONObject().put("message", "Too Many Requests.").put("status", 429)))
                        .put("data", JSONObject.NULL)
                        .toString(),
                    code = 429,
                )
                2 -> jsonResponse(chain, pageJson(false, airingEntry(201, "First Fetch", 1, epAt)))
                else -> jsonResponse(chain, pageJson(false, airingEntry(202, "Refreshed Fetch", 2, epAt)))
            }
        }

        assertFailsWith<IllegalStateException> {
            AiringSchedule.timetable(today, 7)
        }

        val recovered = AiringSchedule.timetable(today, 7)
        assertEquals(listOf(201), recovered.map { it.mediaId })

        val cached = AiringSchedule.timetable(today, 7)
        assertEquals(listOf(201), cached.map { it.mediaId })
        assertEquals(2, calls.get(), "Non-forced call should hit cache")

        val forced = AiringSchedule.timetable(today, 7, force = true)
        assertEquals(listOf(202), forced.map { it.mediaId })
        assertEquals(3, calls.get(), "force = true must bypass cache and fetch fresh data")
    }
}
