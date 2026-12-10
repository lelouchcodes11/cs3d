package com.lagradost.desktop.ui.screens.schedule

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lagradost.cloudstream3.app
import com.lagradost.desktop.notify.AiringSchedule
import com.lagradost.desktop.notify.UpdateNotices
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.nicehttp.Requests
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduleScreenDeferredTimetableTest {
    @get:Rule
    val compose = createComposeRule()

    private val savedApp = app
    private val savedNotices = mutableListOf<UpdateNotices.Notice>()

    @Before
    fun setUp() {
        AiringSchedule.clearCacheForTest()
        savedNotices.clear()
        savedNotices.addAll(UpdateNotices.items)
        UpdateNotices.items.clear()
    }

    @After
    fun tearDown() {
        app = savedApp
        AiringSchedule.clearCacheForTest()
        UpdateNotices.items.clear()
        UpdateNotices.items.addAll(savedNotices)
    }

    private fun stubApp(handler: (Interceptor.Chain) -> Response) {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor(handler))
            .build()
        app = Requests(baseClient = client, responseParser = savedApp.responseParser)
    }

    private fun emptyPageResponse(chain: Interceptor.Chain): Response {
        val body = JSONObject().put(
            "data",
            JSONObject().put(
                "Page",
                JSONObject()
                    .put("pageInfo", JSONObject().put("hasNextPage", false))
                    .put("airingSchedules", JSONArray()),
            ),
        ).toString()
        return Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    @Test
    fun rememberTimetableDefersFetchUntilActive() {
        val calls = AtomicInteger(0)
        val fetched = CountDownLatch(1)
        stubApp { chain ->
            calls.incrementAndGet()
            fetched.countDown()
            emptyPageResponse(chain)
        }

        var active by mutableStateOf(false)
        var captured: TimetableState? = null

        compose.setContent {
            FluentTheme {
                captured = rememberTimetable(active = active)
            }
        }
        compose.waitForIdle()

        assertEquals(0, calls.get(), "rememberTimetable(active = false) must not call AiringSchedule.timetable()")
        assertNull(captured?.loaded, "Timetable state must remain unloaded while inactive")

        active = true
        compose.waitForIdle()
        assertTrue(fetched.await(5, TimeUnit.SECONDS), "Expected timetable fetch once active becomes true")
        compose.waitUntil(timeoutMillis = 5_000) { captured?.loaded != null }
        assertEquals(1, calls.get(), "Activating timetable should trigger a single fetch")
        assertNotNull(captured?.loaded)

        // Switching away and back does not re-trigger fetch
        active = false
        compose.waitForIdle()
        active = true
        compose.waitForIdle()
        assertEquals(1, calls.get(), "Switching back to already-visited timetable must not trigger extra fetches")
    }

    @Test
    fun scheduleScreenWithUnreadNoticesRunsAtMostOneAniListFetch() {
        val calls = AtomicInteger(0)
        val fetched = CountDownLatch(1)
        stubApp { chain ->
            calls.incrementAndGet()
            fetched.countDown()
            emptyPageResponse(chain)
        }

        UpdateNotices.items.add(
            UpdateNotices.Notice(
                key = "1:ep1",
                title = "Unread Show",
                text = "Episode 1 aired",
                apiName = "TestExt",
                url = "https://example.com/show",
                poster = null,
                posterHeaders = null,
                time = System.currentTimeMillis(),
                read = false,
                episode = 1,
            ),
        )
        assertTrue(UpdateNotices.unread > 0)

        compose.setContent {
            FluentTheme {
                ScheduleScreen()
            }
        }
        compose.waitForIdle()
        assertTrue(fetched.await(5, TimeUnit.SECONDS), "Expected UpcomingCard to fetch upcoming schedule")
        compose.waitForIdle()

        assertEquals(
            1,
            calls.get(),
            "Opening ScheduleScreen on Notifications tab must run at most one AniList schedule fetch (UpcomingCard only, not timetable)",
        )
    }
}
