package com.lagradost.desktop.tmdb

import com.lagradost.cloudstream3.app
import com.lagradost.desktop.net.YouTubeStreams
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.awt.EventQueue
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class TrailerResolverTest {
    @BeforeTest
    fun setUp() {
        TrailerResolver.clearCacheForTest()
        YouTubeStreams.clearSearchCacheForTest()
    }

    @Test
    fun normalizesLanguageCodesAndNames() {
        assertEquals("hi", TrailerResolver.normalizeLanguageCode("hi"))
        assertEquals("hi", TrailerResolver.normalizeLanguageCode("hi-IN"))
        assertEquals("hi", TrailerResolver.normalizeLanguageCode("hin"))
        assertEquals("hi", TrailerResolver.normalizeLanguageCode("Hindi"))
        assertEquals("hi", TrailerResolver.normalizeLanguageCode("Hindi (India)"))
        assertEquals("es", TrailerResolver.normalizeLanguageCode("es-MX"))
        assertEquals("es", TrailerResolver.normalizeLanguageCode("spa"))
        assertEquals("fr", TrailerResolver.normalizeLanguageCode("fre"))
        assertEquals("de", TrailerResolver.normalizeLanguageCode("ger"))
        assertEquals("ar", TrailerResolver.normalizeLanguageCode("ara"))
        assertEquals("ja", TrailerResolver.normalizeLanguageCode("Japanese"))
        assertNull(TrailerResolver.normalizeLanguageCode("und"))
        assertNull(TrailerResolver.normalizeLanguageCode("auto"))
        assertNull(TrailerResolver.normalizeLanguageCode(""))
        assertNull(TrailerResolver.normalizeLanguageCode(null))
    }

    @Test
    fun selectsLocalizedAndOriginalTrailersWhenPreferredDiffersFromOriginal() {
        val videos = listOf(
            TmdbVideo("orig_teaser", "Official Teaser", "YouTube", "Teaser", official = true, language = "en", country = "US", size = 1080),
            TmdbVideo("orig_trailer", "Official Trailer", "YouTube", "Trailer", official = true, language = "en", country = "US", size = 1080),
            TmdbVideo("hi_clip", "Hindi Scene Clip", "YouTube", "Clip", official = true, language = "hi", country = "IN", size = 1080),
            TmdbVideo("hi_trailer", "Official Hindi Trailer", "YouTube", "Trailer", official = true, language = "hi", country = "IN", size = 1080),
        )
        val resolved = TrailerResolver.select(videos, preferredLang = "hin", originalLang = "en", preferredRegion = "IN")
        assertTrue(resolved.hasBothVersions)
        assertEquals("hi_trailer", resolved.localized?.key)
        assertEquals(TrailerAudioKind.Localized, resolved.localized?.kind)
        assertFalse(resolved.localized!!.isClipFallback)
        assertEquals("orig_trailer", resolved.original?.key)
        assertEquals(TrailerAudioKind.Original, resolved.original?.kind)
        assertEquals("hi_trailer", resolved.defaultCandidate?.key)
        assertEquals("https://www.youtube.com/watch?v=hi_trailer", resolved.urlsForKind(TrailerAudioKind.Localized).first())
        assertEquals("https://www.youtube.com/watch?v=orig_trailer", resolved.urlsForKind(TrailerAudioKind.Original).first())
    }

    @Test
    fun omitsLocalizedSwitchWhenPreferredMatchesOriginalLanguage() {
        val videos = listOf(
            TmdbVideo("en_trailer", "Official Trailer", "YouTube", "Trailer", official = true, language = "en", country = "US"),
            TmdbVideo("en_clip", "Action Clip", "YouTube", "Clip", official = true, language = "en", country = "US"),
        )
        val resolved = TrailerResolver.select(videos, preferredLang = "en", originalLang = "en", preferredRegion = "US")
        assertFalse(resolved.hasBothVersions)
        assertNull(resolved.localized)
        assertEquals("en_trailer", resolved.original?.key)
        assertEquals("en_trailer", resolved.defaultCandidate?.key)
    }

    @Test
    fun fallsBackToClipWhenNoTrailerOrTeaserExists() {
        val videos = listOf(
            TmdbVideo("es_clip", "Escena Oficial", "YouTube", "Clip", official = true, language = "es", country = "MX", size = 1080),
            TmdbVideo("en_clip", "Official Clip", "YouTube", "Clip", official = true, language = "en", country = "US", size = 1080),
        )
        val resolved = TrailerResolver.select(videos, preferredLang = "es", originalLang = "en", preferredRegion = "MX")
        assertTrue(resolved.hasBothVersions)
        assertEquals("es_clip", resolved.localized?.key)
        assertTrue(resolved.localized!!.isClipFallback)
        assertEquals("en_clip", resolved.original?.key)
        assertTrue(resolved.original!!.isClipFallback)
    }

    @Test
    fun detectsDubbedTitleHintEvenWhenTmdbTagsVideoAsEnglish() {
        val videos = listOf(
            TmdbVideo("ja_orig", "PV1", "YouTube", "Trailer", official = true, language = "ja", country = "JP"),
            TmdbVideo("en_dub", "English Dub Official Trailer", "YouTube", "Trailer", official = true, language = "en", country = "US"),
            TmdbVideo("hi_dub", "Dune Hindi Dubbed Official Trailer", "YouTube", "Trailer", official = false, language = "en", country = "IN"),
        )
        val resolved = TrailerResolver.select(videos, preferredLang = "hi", originalLang = "ja", preferredRegion = "IN")
        assertTrue(resolved.hasBothVersions)
        assertEquals("hi_dub", resolved.localized?.key)
        assertEquals("ja_orig", resolved.original?.key)
    }

    @Test
    fun fallsBackToExtensionUrlsWhenTmdbHasNoVideos() {
        val resolved = TrailerResolver.select(
            videos = emptyList(),
            preferredLang = "en",
            originalLang = "en",
            extensionUrls = listOf("https://youtu.be/abc123def45"),
        )
        assertTrue(resolved.hasAny)
        assertFalse(resolved.hasBothVersions)
        assertEquals("https://youtu.be/abc123def45", resolved.original?.url)
        assertEquals("Extension", resolved.original?.source)
    }

    @Test
    fun resolveFetchesMissingOriginalLanguageAndYouTubeFallbackOffEdt() = runBlocking(Dispatchers.Main) {
        val fetchCalledOffEdt = AtomicBoolean(false)
        val ytCalledOffEdt = AtomicBoolean(false)
        val ytCalls = AtomicInteger(0)
        val tmdb = TmdbInfo(
            id = 42, isMovie = false, title = "Demon Slayer", tagline = null, overview = null,
            rating = 8.7, votes = 5000, runtime = 24, status = "Returning Series", date = "2019-04-06",
            certification = "TV-14", genres = listOf("Animation"), studios = emptyList(),
            logo = null, backdrop = null, poster = null, backdrops = emptyList(), cast = emptyList(),
            directors = emptyList(), writers = emptyList(), trailerKey = "en_trailer_1",
            reviews = emptyList(), providers = emptyList(), similar = emptyList(), collection = null,
            imdbId = null, seasons = 4, episodes = 55, networks = emptyList(),
            originalLanguageCode = "ja",
            videos = listOf(
                TmdbVideo("en_trailer_1", "English Trailer", "YouTube", "Trailer", official = true, language = "en"),
            ),
        )
        val resolved = TrailerResolver.resolve(
            title = "Demon Slayer",
            year = 2019,
            tmdb = tmdb,
            preferredLang = "hi",
            preferredRegion = "IN",
            fetchMoreVideos = { _, _, langs ->
                fetchCalledOffEdt.set(!EventQueue.isDispatchThread())
                assertTrue("ja" in langs)
                listOf(TmdbVideo("ja_pv_1", "Official PV", "YouTube", "Trailer", official = true, language = "ja", country = "JP"))
            },
            searchYouTube = { _, _, langCode, langName ->
                ytCalledOffEdt.set(!EventQueue.isDispatchThread())
                ytCalls.incrementAndGet()
                assertEquals("hi", langCode)
                assertEquals("Hindi", langName)
                YouTubeStreams.TrailerSearchHit("hi_yt_99999", "Demon Slayer Hindi Dubbed Official Trailer", 110, isClip = false)
            },
        )
        assertTrue(fetchCalledOffEdt.get())
        assertTrue(ytCalledOffEdt.get())
        assertEquals(1, ytCalls.get())
        assertTrue(resolved.hasBothVersions)
        assertEquals("hi_yt_99999", resolved.localized?.key)
        assertEquals("YouTube", resolved.localized?.source)
        assertEquals("ja_pv_1", resolved.original?.key)
    }

    @Test
    fun resolvePropagatesCancellationWithoutCaching() = runBlocking {
        assertFailsWith<CancellationException> {
            TrailerResolver.resolve(
                title = "Cancel Test Film",
                year = 2025,
                tmdb = null,
                preferredLang = "hi",
                preferredRegion = "IN",
                searchYouTube = { _, _, _, _ -> throw CancellationException("cancelled") },
            )
        }
        // Subsequent call must still execute (not return a cached empty result)
        var called = false
        val second = TrailerResolver.resolve(
            title = "Cancel Test Film",
            year = 2025,
            tmdb = null,
            preferredLang = "hi",
            preferredRegion = "IN",
            searchYouTube = { _, _, _, _ ->
                called = true
                YouTubeStreams.TrailerSearchHit("ok_vid_1234", "Cancel Test Film Hindi Trailer", 95, false)
            },
        )
        assertTrue(called)
        assertEquals("ok_vid_1234", second.localized?.key)
    }

    @Test
    fun youtubeAudioTrackOrderingAndSearchHitFiltering() {
        val formats = listOf(
            YouTubeStreams.AudioFormat("https://a/en", "audio/mp4", 128_000, drc = false, langCode = "en", isDefault = true, isOriginal = true),
            YouTubeStreams.AudioFormat("https://a/hi", "audio/mp4", 128_000, drc = false, langCode = "hi", isDefault = false, isOriginal = false),
            YouTubeStreams.AudioFormat("https://a/hi-drc", "audio/mp4", 128_000, drc = true, langCode = "hi", isDefault = false, isOriginal = false),
        )
        val (dubOrdered, hasLoc, hasOrig) = YouTubeStreams.orderAudioFormats(formats, preferredAudioLang = "hi", preferOriginal = false)
        assertTrue(hasLoc)
        assertTrue(hasOrig)
        assertEquals("https://a/hi", dubOrdered.first().url)

        val (origOrdered, _, _) = YouTubeStreams.orderAudioFormats(formats, preferredAudioLang = "hi", preferOriginal = true)
        assertEquals("https://a/en", origOrdered.first().url)

        val hits = listOf(
            YouTubeStreams.TrailerSearchHit("spam1111111", "Dune Part Two Hindi Trailer REACTION!", 420),
            YouTubeStreams.TrailerSearchHit("wrong222222", "Dune Part Two Official Trailer", 150),
            YouTubeStreams.TrailerSearchHit("good3333333", "Dune Part Two | Official Hindi Dubbed Trailer", 145),
        )
        val best = YouTubeStreams.pickBestSearchHit(hits, "Dune Part Two", "hi", "Hindi")
        assertEquals("good3333333", best?.videoId)
        assertEquals(false, best?.isClip)
        assertEquals(145, YouTubeStreams.parseDurationSeconds("2:25"))
        assertEquals(3661, YouTubeStreams.parseDurationSeconds("1:01:01"))
    }

    @Test
    fun headerTrailerPolicyRespectsTrailersLowEndAndMotion() {
        assertTrue(HeaderTrailerPolicy.shouldAutoPlay(showTrailers = true, autoPlayPref = true, lowEndActive = false, motion = Motion.Full))
        assertFalse(HeaderTrailerPolicy.shouldAutoPlay(showTrailers = false, autoPlayPref = true, lowEndActive = false, motion = Motion.Full))
        assertFalse(HeaderTrailerPolicy.shouldAutoPlay(showTrailers = true, autoPlayPref = false, lowEndActive = false, motion = Motion.Full))
        assertFalse(HeaderTrailerPolicy.shouldAutoPlay(showTrailers = true, autoPlayPref = true, lowEndActive = true, motion = Motion.Full))
        assertFalse(HeaderTrailerPolicy.shouldAutoPlay(showTrailers = true, autoPlayPref = true, lowEndActive = false, motion = Motion.Reduced))
        assertFalse(HeaderTrailerPolicy.shouldAutoPlay(showTrailers = true, autoPlayPref = true, lowEndActive = false, motion = Motion.Off))
        assertNotNull(HeaderTrailerPolicy.pauseReason(showTrailers = true, autoPlayPref = true, lowEndActive = true, motion = Motion.Full))
        assertNotNull(HeaderTrailerPolicy.pauseReason(showTrailers = true, autoPlayPref = true, lowEndActive = false, motion = Motion.Reduced))
        assertNull(HeaderTrailerPolicy.pauseReason(showTrailers = true, autoPlayPref = true, lowEndActive = false, motion = Motion.Full))
    }

    @Test
    fun resolveDoesNotCacheTransientFailureAndRefreshesWhenVideosOrTtlChange() = runBlocking {
        val now = AtomicLong(1_000_000L)
        TrailerResolver.clock = { now.get() }
        val shouldFail = AtomicBoolean(true)
        val attempts = AtomicInteger(0)

        val first = TrailerResolver.resolve(
            title = "Transient Film",
            year = 2025,
            tmdb = null,
            preferredLang = "hi",
            preferredRegion = "IN",
            searchYouTube = { _, _, _, _ ->
                attempts.incrementAndGet()
                if (shouldFail.get()) throw IOException("simulated timeout")
                YouTubeStreams.TrailerSearchHit("rec_vid_123", "Transient Film Official Hindi Trailer", 100, false)
            },
        )
        assertFalse(first.hasAny, "First attempt should be empty on transient error")
        val attemptsAfterFailure = attempts.get()
        assertTrue(attemptsAfterFailure >= 1)

        shouldFail.set(false)
        val recovered = TrailerResolver.resolve(
            title = "Transient Film",
            year = 2025,
            tmdb = null,
            preferredLang = "hi",
            preferredRegion = "IN",
            searchYouTube = { _, _, _, _ ->
                attempts.incrementAndGet()
                YouTubeStreams.TrailerSearchHit("rec_vid_123", "Transient Film Official Hindi Trailer", 100, false)
            },
        )
        val attemptsAfterRecovery = attempts.get()
        assertTrue(attemptsAfterRecovery > attemptsAfterFailure, "Transient network failure must not be cached")
        assertEquals("rec_vid_123", recovered.localized?.key)

        // Cached while within TTL
        TrailerResolver.resolve(
            title = "Transient Film",
            year = 2025,
            tmdb = null,
            preferredLang = "hi",
            preferredRegion = "IN",
            searchYouTube = { _, _, _, _ ->
                attempts.incrementAndGet()
                null
            },
        )
        assertEquals(attemptsAfterRecovery, attempts.get(), "Successful resolution should hit cache within TTL")

        // Advances past 6h TTL -> re-resolves
        now.addAndGet(7L * 3_600_000L)
        val refreshed = TrailerResolver.resolve(
            title = "Transient Film",
            year = 2025,
            tmdb = null,
            preferredLang = "hi",
            preferredRegion = "IN",
            searchYouTube = { _, _, _, _ ->
                attempts.incrementAndGet()
                YouTubeStreams.TrailerSearchHit("new_vid_456", "Transient Film Official Hindi Trailer", 100, false)
            },
        )
        assertEquals(attemptsAfterRecovery + 1, attempts.get(), "Expired cache entry should re-resolve")
        assertEquals("new_vid_456", refreshed.localized?.key)
    }

    @Test
    fun youtubeSearchTrailerDoesNotCacheNetworkFailureAndExpiresMisses() = runBlocking {
        val savedApp = app
        val now = AtomicLong(2_000_000L)
        YouTubeStreams.clock = { now.get() }
        val calls = AtomicInteger(0)
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    when (calls.incrementAndGet()) {
                        1 -> throw IOException("offline")
                        2 -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("""{"contents":{}}""".toResponseBody("application/json".toMediaType()))
                            .build()
                        else -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{"contents":{"videoRenderer":{"videoId":"abc12345678","title":{"simpleText":"Dune Official Trailer"},"lengthText":{"simpleText":"2:10"}}}}"""
                                    .toResponseBody("application/json".toMediaType()),
                            )
                            .build()
                    }
                })
                .build()
            app = Requests(baseClient = client, responseParser = savedApp.responseParser)

            // 1. Network failure returns null and must NOT poison searchCache
            assertNull(YouTubeStreams.searchTrailer("Dune", 2021, "en", "English"))
            // 2. Confirmed empty response returns null and IS cached until miss TTL expires
            assertNull(YouTubeStreams.searchTrailer("Dune", 2021, "en", "English"))
            assertEquals(2, calls.get(), "Network failure should not be cached")
            // 3. Within 30 min miss TTL, returns cached null without network call
            assertNull(YouTubeStreams.searchTrailer("Dune", 2021, "en", "English"))
            assertEquals(2, calls.get(), "Confirmed empty search should hit miss cache within TTL")
            // 4. After 30 min miss TTL, queries again and picks up the new trailer
            now.addAndGet(31L * 60_000L)
            val hit = YouTubeStreams.searchTrailer("Dune", 2021, "en", "English")
            assertEquals(3, calls.get())
            assertEquals("abc12345678", hit?.videoId)
        } finally {
            app = savedApp
            YouTubeStreams.clearSearchCacheForTest()
        }
    }
}
