package com.lagradost.desktop.isolate

import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What crosses the pipe between the app and the sandbox: the page of a title with its related titles (an interface in the library) must come back whole */
class IsolationSerdeTest {
    private class Example : MainAPI() {
        override var name = "Example"
        override var mainUrl = "https://example.test"
    }

    private val api = Example()

    @Test
    fun aTitlePageWithRelatedTitlesComesBack() = runBlocking {
        val related = api.newMovieSearchResponse("Related film", "https://example.test/related", TvType.Movie) { posterUrl = "https://example.test/p.jpg" }
        val page = api.newTvSeriesLoadResponse("A series", "https://example.test/series", TvType.TvSeries, listOf(api.newEpisode("https://example.test/e1") { name = "One"; season = 1; episode = 1 })) {
            recommendations = listOf(related)
        }

        val node = IsolationSerde.write(page, LoadResponse::class.java)
        val back = IsolationSerde.read(node, LoadResponse::class.java)

        assertNotNull(back, "the page was read")
        assertTrue(back is TvSeriesLoadResponse)
        assertEquals("A series", back.name)
        assertEquals(1, back.episodes.size)
        val recommendations = back.recommendations
        assertNotNull(recommendations, "the related titles were read")
        assertEquals(1, recommendations.size)
        assertEquals("Related film", recommendations[0].name)
        assertEquals("https://example.test/related", recommendations[0].url)
    }

    @Test
    fun aTitlePageWithoutRelatedTitlesStaysWithout() = runBlocking {
        val page = api.newTvSeriesLoadResponse("Plain", "https://example.test/plain", TvType.TvSeries, listOf(api.newEpisode("https://example.test/p1") { episode = 1 }))
        val back = IsolationSerde.read(IsolationSerde.write(page, LoadResponse::class.java), LoadResponse::class.java)
        assertNotNull(back)
        assertNull(back.recommendations)
    }

    // a series page computes "the latest episode per dub status" with a getter (an immutable one-entry map); it is written as a property and must not be read back into that map
    @Test
    fun aSeriesPageWhoseEpisodesHaveNoNumbersComesBack() = runBlocking {
        val noNumbers = api.newTvSeriesLoadResponse("Numberless", "https://example.test/n", TvType.TvSeries, listOf(api.newEpisode("https://example.test/n1") { name = "Pilot" }))
        val back = IsolationSerde.read(IsolationSerde.write(noNumbers, LoadResponse::class.java), LoadResponse::class.java)
        assertNotNull(back, "a series page whose episodes have no season or number was read")
        assertEquals("Numberless", back.name)
    }

    @Test
    fun aSeriesPageWithSeasonsAndNumbersComesBack() = runBlocking {
        val episodes = (1..3).flatMap { s -> (1..4).map { e -> api.newEpisode("https://example.test/s${s}e$e") { name = "S${s}E$e"; season = s; episode = e } } }
        val page = api.newTvSeriesLoadResponse("Seasons", "https://example.test/seasons", TvType.TvSeries, episodes) { plot = "p"; seasonNames = listOf(com.lagradost.cloudstream3.SeasonData(1, "One")) }
        val back = IsolationSerde.read(IsolationSerde.write(page, LoadResponse::class.java), LoadResponse::class.java)
        assertNotNull(back, "a series page with seasons was read")
        assertTrue(back is TvSeriesLoadResponse)
        assertEquals(12, back.episodes.size)
    }

    @Test
    fun aSearchResultWithAnUnknownClassNameIsRefused() = runBlocking {
        val node = IsolationSerde.write(api.newMovieSearchResponse("x", "https://example.test/x", TvType.Movie), SearchResponse::class.java)
        (node as ObjectNode).put("cls", "java.lang.ProcessBuilder")
        assertNull(IsolationSerde.read(node, SearchResponse::class.java), "a class outside the library is never built")
    }

    @Test
    fun aPlainExtractorLinkComesBackWhole() = runBlocking {
        val track = newAudioFile("https://example.test/audio.m4a") {
            headers = mapOf("X-Audio" to "1")
        }
        val link = newExtractorLink("Src", "1080p", "https://example.test/video.m3u8", ExtractorLinkType.M3U8) {
            referer = "https://example.test/"
            quality = Qualities.P1080.value
            headers = mapOf("User-Agent" to "TestAgent", "Authorization" to "Bearer abc")
            extractorData = "ext-data"
            audioTracks = listOf(track)
        }

        val node = IsolationSerde.write(link, ExtractorLink::class.java)
        val back = IsolationSerde.read(node, ExtractorLink::class.java)

        assertNotNull(back)
        assertFalse(back is DrmExtractorLink)
        assertEquals("Src", back.source)
        assertEquals("1080p", back.name)
        assertEquals("https://example.test/video.m3u8", back.url)
        assertEquals(ExtractorLinkType.M3U8, back.type)
        assertEquals("https://example.test/", back.referer)
        assertEquals(Qualities.P1080.value, back.quality)
        assertEquals(mapOf("User-Agent" to "TestAgent", "Authorization" to "Bearer abc"), back.headers)
        assertEquals("ext-data", back.extractorData)
        assertEquals(1, back.audioTracks.size)
        assertEquals("https://example.test/audio.m4a", back.audioTracks[0].url)
        assertEquals(mapOf("X-Audio" to "1"), back.audioTracks[0].headers)
    }

    @Test
    fun aClearKeyDrmLinkWithInlineKeyAndAudioTracksComesBackWhole() = runBlocking {
        val track = newAudioFile("https://example.test/en.m4a") {
            headers = mapOf("Accept" to "audio/*")
        }
        val link = newDrmExtractorLink(
            source = "ClearKeySource",
            name = "Channel HD",
            url = "https://example.test/stream.mpd",
            type = ExtractorLinkType.DASH,
            uuid = CLEARKEY_DRM_UUID
        ) {
            referer = "https://example.test/watch"
            quality = Qualities.P1080.value
            headers = mapOf("Origin" to "https://example.test")
            extractorData = "drm-ext"
            kid = "0123456789abcdef0123456789abcdef"
            key = "fedcba9876543210fedcba9876543210"
            kty = "oct"
            audioTracks = listOf(track)
        }

        val node = IsolationSerde.write(link, ExtractorLink::class.java)
        val back = IsolationSerde.read(node, ExtractorLink::class.java)

        assertNotNull(back)
        assertTrue(back is DrmExtractorLink)
        assertEquals("ClearKeySource", back.source)
        assertEquals("Channel HD", back.name)
        assertEquals("https://example.test/stream.mpd", back.url)
        assertEquals(ExtractorLinkType.DASH, back.type)
        assertEquals("https://example.test/watch", back.referer)
        assertEquals(Qualities.P1080.value, back.quality)
        assertEquals(mapOf("Origin" to "https://example.test"), back.headers)
        assertEquals("drm-ext", back.extractorData)
        assertEquals(CLEARKEY_DRM_UUID, back.uuid)
        assertEquals("0123456789abcdef0123456789abcdef", back.kid)
        assertEquals("fedcba9876543210fedcba9876543210", back.key)
        assertEquals("oct", back.kty)
        assertNull(back.licenseUrl)
        assertTrue(back.keyRequestParameters.isEmpty())
        assertEquals(1, back.audioTracks.size)
        assertEquals("https://example.test/en.m4a", back.audioTracks[0].url)
        assertEquals(mapOf("Accept" to "audio/*"), back.audioTracks[0].headers)
    }

    @Test
    fun aClearKeyDrmLinkWithLicenseUrlAndKeyRequestParametersComesBackWhole() = runBlocking {
        val link = newDrmExtractorLink(
            source = "LicenseSource",
            name = "Live TV",
            url = "https://example.test/live.mpd",
            type = ExtractorLinkType.DASH,
            uuid = CLEARKEY_DRM_UUID
        ) {
            licenseUrl = "https://license.example.test/clearkey?token=xyz"
            keyRequestParameters = hashMapOf("X-Token" to "secret", "X-Device" to "desktop")
        }

        val node = IsolationSerde.write(link, ExtractorLink::class.java)
        val back = IsolationSerde.read(node, ExtractorLink::class.java)

        assertNotNull(back)
        assertTrue(back is DrmExtractorLink)
        assertEquals(CLEARKEY_DRM_UUID, back.uuid)
        assertEquals("https://license.example.test/clearkey?token=xyz", back.licenseUrl)
        assertEquals(hashMapOf("X-Token" to "secret", "X-Device" to "desktop"), back.keyRequestParameters)
        assertNull(back.kid)
        assertNull(back.key)
        assertEquals("oct", back.kty)
        assertNull(back.extractorData)
        assertTrue(back.headers.isEmpty())
        assertTrue(back.audioTracks.isEmpty())
    }

    @Test
    fun aWidevineDrmLinkWithNullOptionalsAndEmptyMapsComesBackWhole() = runBlocking {
        val link = newDrmExtractorLink(
            source = "WidevineSource",
            name = "Protected",
            url = "https://example.test/wv.mpd",
            type = ExtractorLinkType.DASH,
            uuid = WIDEVINE_DRM_UUID
        ) {
            kty = null
            kid = null
            key = null
            licenseUrl = null
            extractorData = null
            headers = emptyMap()
            keyRequestParameters = hashMapOf()
            audioTracks = emptyList()
        }

        val node = IsolationSerde.write(link, ExtractorLink::class.java)
        val back = IsolationSerde.read(node, ExtractorLink::class.java)

        assertNotNull(back)
        assertTrue(back is DrmExtractorLink)
        assertEquals(WIDEVINE_DRM_UUID, back.uuid)
        assertNull(back.kty)
        assertNull(back.kid)
        assertNull(back.key)
        assertNull(back.licenseUrl)
        assertNull(back.extractorData)
        assertTrue(back.headers.isEmpty())
        assertTrue(back.keyRequestParameters.isEmpty())
        assertTrue(back.audioTracks.isEmpty())
    }

    @Test
    fun aDrmLinkWithMalformedOrNonStringUuidIsRefused() = runBlocking {
        val link = newDrmExtractorLink(
            source = "Src",
            name = "Bad",
            url = "https://example.test/bad.mpd",
            type = ExtractorLinkType.DASH,
            uuid = CLEARKEY_DRM_UUID
        )

        val badString = IsolationSerde.write(link, ExtractorLink::class.java) as ObjectNode
        (badString.get("json") as ObjectNode).put("uuid", "not-a-valid-uuid")
        assertNull(IsolationSerde.read(badString, ExtractorLink::class.java), "malformed uuid string must be rejected")

        val nonString = IsolationSerde.write(link, ExtractorLink::class.java) as ObjectNode
        (nonString.get("json") as ObjectNode).put("uuid", 12345)
        assertNull(IsolationSerde.read(nonString, ExtractorLink::class.java), "non-string uuid must be rejected")
    }

    private class CustomSearchItem(
        override val name: String,
        override val url: String,
        override val apiName: String,
        override var type: TvType?,
        override var posterUrl: String? = null,
        override var posterHeaders: Map<String, String>? = null,
        override var id: Int? = null,
        override var quality: com.lagradost.cloudstream3.SearchQuality? = null,
        override var score: com.lagradost.cloudstream3.Score? = null,
        val extraPluginField: String = "ignored",
    ) : SearchResponse

    private class CustomLoadItem(
        override var name: String,
        override var url: String,
        override var apiName: String,
        override var type: TvType,
        override var posterUrl: String? = null,
        override var year: Int? = null,
        override var plot: String? = null,
        override var score: com.lagradost.cloudstream3.Score? = null,
        override var tags: List<String>? = null,
        override var duration: Int? = null,
        override var trailers: MutableList<com.lagradost.cloudstream3.TrailerData> = mutableListOf(),
        override var recommendations: List<SearchResponse>? = null,
        override var actors: List<com.lagradost.cloudstream3.ActorData>? = null,
        override var comingSoon: Boolean = false,
        override var syncData: MutableMap<String, String> = mutableMapOf(),
        override var posterHeaders: Map<String, String>? = null,
        override var backgroundPosterUrl: String? = null,
        override var logoUrl: String? = null,
        override var contentRating: String? = null,
        override var uniqueUrl: String = url,
        val extraPluginField: String = "ignored",
    ) : LoadResponse

    @Test
    fun customSearchResponseAndLoadResponseMapToConcreteLibraryDtos() {
        val customMovieSearch = CustomSearchItem("Film", "https://example.test/film", "Example", TvType.Movie, posterUrl = "https://example.test/p.jpg")
        assertEquals(com.lagradost.cloudstream3.MovieSearchResponse::class.java.name, IsolationSerde.libraryName(customMovieSearch, SearchResponse::class.java))
        val backMovieSearch = IsolationSerde.read(IsolationSerde.write(customMovieSearch, SearchResponse::class.java), SearchResponse::class.java)
        assertNotNull(backMovieSearch)
        assertTrue(backMovieSearch is com.lagradost.cloudstream3.MovieSearchResponse)
        assertEquals("Film", backMovieSearch.name)

        val customAnimeSearch = CustomSearchItem("Anime", "https://example.test/anime", "Example", TvType.Anime)
        val backAnimeSearch = IsolationSerde.read(IsolationSerde.write(customAnimeSearch, SearchResponse::class.java), SearchResponse::class.java)
        assertNotNull(backAnimeSearch)
        assertTrue(backAnimeSearch is com.lagradost.cloudstream3.AnimeSearchResponse)

        val customMovieLoad = CustomLoadItem(
            name = "Custom Movie",
            url = "https://example.test/m",
            apiName = "Example",
            type = TvType.Movie,
            plot = "A custom plot",
            recommendations = listOf(customMovieSearch),
        )
        assertEquals(com.lagradost.cloudstream3.MovieLoadResponse::class.java.name, IsolationSerde.libraryName(customMovieLoad, LoadResponse::class.java))
        val backMovieLoad = IsolationSerde.read(IsolationSerde.write(customMovieLoad, LoadResponse::class.java), LoadResponse::class.java)
        assertNotNull(backMovieLoad)
        assertTrue(backMovieLoad is com.lagradost.cloudstream3.MovieLoadResponse)
        assertEquals("Custom Movie", backMovieLoad.name)
        assertEquals("https://example.test/m", backMovieLoad.dataUrl)
        assertEquals(1, backMovieLoad.recommendations?.size)

        val customSeriesLoad = CustomLoadItem("Custom Show", "https://example.test/s", "Example", TvType.TvSeries)
        val backSeriesLoad = IsolationSerde.read(IsolationSerde.write(customSeriesLoad, LoadResponse::class.java), LoadResponse::class.java)
        assertNotNull(backSeriesLoad)
        assertTrue(backSeriesLoad is TvSeriesLoadResponse)
        assertEquals("Custom Show", backSeriesLoad.name)
    }

    @Test
    fun readRejectsInterfaceAndAbstractClassNames() {
        val interfaceNode = mapper.createObjectNode().put("cls", SearchResponse::class.java.name).also {
            it.set<ObjectNode>("json", mapper.createObjectNode().put("name", "x").put("url", "https://example.test").put("apiName", "Ex"))
        }
        assertNull(IsolationSerde.read(interfaceNode, SearchResponse::class.java), "interface class name must be rejected")

        val abstractNode = mapper.createObjectNode().put("cls", com.lagradost.cloudstream3.utils.ExtractorApi::class.java.name).also {
            it.set<ObjectNode>("json", mapper.createObjectNode())
        }
        assertNull(IsolationSerde.read(abstractNode, com.lagradost.cloudstream3.utils.ExtractorApi::class.java), "abstract class name must be rejected")
    }
}
