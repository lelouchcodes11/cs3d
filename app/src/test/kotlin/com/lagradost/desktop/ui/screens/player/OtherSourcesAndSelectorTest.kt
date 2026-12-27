package com.lagradost.desktop.ui.screens.player

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.net.StreamPing
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OtherSourcesAndSelectorTest {
    private class DummyApi(
        override var name: String,
        override val supportedTypes: Set<TvType>,
    ) : MainAPI()

    private fun makeParsed(
        name: String,
        url: String,
        quality: Int,
        source: String = "Server",
        sizeGb: Double? = null,
        nonSeekable: Boolean = false,
        otherProvider: String? = null,
        errored: Boolean = false,
        durationMs: Long = 7_200_000L,
    ): ParsedSource {
        val link = ExtractorLink(
            source = source,
            name = name,
            url = url,
            referer = "",
            quality = quality,
            type = ExtractorLinkType.VIDEO,
        )
        val item = PlayerSession.SourceItem(
            link = link to null,
            name = name,
            quality = "${quality}p",
            usable = true,
            current = false,
            sizeGb = sizeGb,
            qualityValue = quality,
            nonSeekable = nonSeekable,
            otherProvider = otherProvider,
            errored = errored,
        )
        return SourceMetadata.parse(item, defaultExtension = "Primary", durationMs = durationMs)
    }

    @Test
    fun prioritizesMovieSpecialistsBeforeMultiTypeAndFallbackProviders() {
        val movieOnly = DummyApi("CineMovies", setOf(TvType.Movie))
        val multi = DummyApi("AllFlix", setOf(TvType.Movie, TvType.TvSeries))
        val animeMovie = DummyApi("AniMovies", setOf(TvType.AnimeMovie))
        val seriesOnly = DummyApi("DramaBox", setOf(TvType.TvSeries))
        val liveOnly = DummyApi("LiveTV", setOf(TvType.Live))
        val current = DummyApi("CurrentExt", setOf(TvType.Movie))

        val apis = listOf(liveOnly, seriesOnly, animeMovie, multi, movieOnly, current)
        val enabled = apis.map { it.name }.toSet()

        val ordered = OtherSources.orderProviders(
            apis = apis,
            currentApiName = "CurrentExt",
            targetType = TvType.Movie,
            isMovie = true,
            enabled = enabled,
        )

        assertEquals(listOf("CineMovies", "AllFlix", "AniMovies", "DramaBox"), ordered.map { it.second.name })
        assertEquals(listOf(0, 1, 2, 3), ordered.map { it.first })
        assertNull(OtherSources.providerPriorityTier(setOf(TvType.Live), TvType.Movie, isMovie = true))
    }

    @Test
    fun cleansDecoratedSiteTitlesForCrossExtensionMatching() {
        val rawNames = setOf(OtherSources.rawKey("Inception"))
        val cleanNames = setOf(OtherSources.cleanTitleKey("Inception"))

        assertTrue(OtherSources.matchesTitle("Inception (2010)", rawNames, cleanNames))
        assertTrue(OtherSources.matchesTitle("Inception [Hindi Dubbed] 1080p WEB-DL", rawNames, cleanNames))
        assertTrue(OtherSources.matchesTitle("Inception 2010", rawNames, cleanNames))
        assertFalse(OtherSources.matchesTitle("Interstellar (2014)", rawNames, cleanNames))
    }

    @Test
    fun smartQualitySelectorPicksPreferredLanguageAndLowestPing() {
        val slowHindi4k = makeParsed(
            name = "HubCloud 4K Hindi WEB-DL",
            url = "https://slow-hi.example.com/4k.mkv",
            quality = 2160,
            sizeGb = 12.0,
        )
        val fastHindi4k = makeParsed(
            name = "Pixeldrain 2160p Hindi HEVC",
            url = "https://fast-hi.example.com/4k.mkv",
            quality = 2160,
            sizeGb = 10.5,
        )
        val fastestEng4k = makeParsed(
            name = "FastCDN 4K English Remux",
            url = "https://fast-en.example.com/4k.mkv",
            quality = 2160,
        )
        val unreachableHindi4k = makeParsed(
            name = "DeadCDN 4K Hindi",
            url = "https://dead-hi.example.com/4k.mkv",
            quality = 2160,
        )
        val hd1080 = makeParsed(
            name = "Mirror 1080p Hindi",
            url = "https://hd.example.com/1080p.mkv",
            quality = 1080,
        )

        val pings = mapOf(
            "slow-hi.example.com:443" to StreamPing.Result.Ok(260),
            "fast-hi.example.com:443" to StreamPing.Result.Ok(48),
            "fast-en.example.com:443" to StreamPing.Result.Ok(19),
            "dead-hi.example.com:443" to StreamPing.Result.Unreachable,
            "hd.example.com:443" to StreamPing.Result.Ok(35),
        )

        val all = listOf(unreachableHindi4k, slowHindi4k, fastestEng4k, fastHindi4k, hd1080)

        // When Hindi is preferred, fast reachable Hindi 4K beats both slow Hindi 4K, dead Hindi 4K, and faster English 4K
        val bestHindi4k = SourceSelector.pickBestForQuality(
            tier = ResolutionTier.Uhd4K,
            sources = all,
            pings = pings,
            preferredLang = "hi",
        )
        assertNotNull(bestHindi4k)
        assertEquals(fastHindi4k.title, bestHindi4k.title)
        assertNotNull(fastHindi4k.estimatedBitrate)

        // When English is preferred, fastest English 4K wins
        val bestEng4k = SourceSelector.pickBestForQuality(
            tier = ResolutionTier.Uhd4K,
            sources = all,
            pings = pings,
            preferredLang = "en",
        )
        assertNotNull(bestEng4k)
        assertEquals(fastestEng4k.title, bestEng4k.title)

        // Quality tier options are ordered 4K -> 1080p with accurate counts and best ping
        val tiers = SourceSelector.qualityOptions(all, pings, preferredLang = "hi")
        assertEquals(listOf(ResolutionTier.Uhd4K, ResolutionTier.Fhd1080), tiers.map { it.tier })
        assertEquals(4, tiers[0].count)
        assertEquals(48, tiers[0].bestPingMs)
        assertTrue(tiers[0].matchesPreferredLanguage)
    }

    @Test
    fun cleanTitleKeyPreservesLanguageEditionAndYearTitles() {
        assertEquals("uncutgems", OtherSources.cleanTitleKey("Uncut Gems"))
        assertTrue(
            OtherSources.matchesTitle(
                "Uncut Gems (2019) 1080p WEB-DL",
                setOf(OtherSources.rawKey("Uncut Gems")),
                setOf(OtherSources.cleanTitleKey("Uncut Gems")),
            ),
        )

        assertEquals("hindimedium", OtherSources.cleanTitleKey("Hindi Medium"))
        assertTrue(
            OtherSources.matchesTitle(
                "Hindi Medium (2017) Hindi 1080p",
                setOf(OtherSources.rawKey("Hindi Medium")),
                setOf(OtherSources.cleanTitleKey("Hindi Medium")),
            ),
        )

        val engPatientClean = setOf(OtherSources.cleanTitleKey("The English Patient"))
        assertEquals(setOf("theenglishpatient"), engPatientClean)
        assertTrue(
            OtherSources.matchesTitle(
                "The English Patient (1996) 1080p BluRay",
                setOf(OtherSources.rawKey("The English Patient")),
                engPatientClean,
            ),
        )
        assertFalse(
            OtherSources.matchesTitle(
                "The (2019)",
                setOf(OtherSources.rawKey("The English Patient")),
                engPatientClean,
            ),
        )

        assertEquals("1917", OtherSources.cleanTitleKey("1917"))
        assertTrue(
            OtherSources.matchesTitle(
                "1917 (2019) 1080p",
                setOf(OtherSources.rawKey("1917")),
                setOf(OtherSources.cleanTitleKey("1917")),
            ),
        )
    }

    @Test
    fun selectBestHitHonorsTargetYearRejectsNonVideoAndSupportsAnimeMovies() {
        val api = DummyApi("TestExt", setOf(TvType.Movie, TvType.TvSeries, TvType.Anime))
        val numbered = api.newMovieSearchResponse("Blade Runner 2049", "https://ex/numbered", fix = false)
        assertEquals(numbered, OtherSources.selectBestHit(
            listOf(numbered), setOf("bladerunner2049"), setOf("bladerunner"), isMovie = true, targetYear = 2017,
        ))

        val dune1984 = api.newMovieSearchResponse("Dune", "https://ex/dune-1984", fix = false) { year = 1984 }
        val dune2021 = api.newMovieSearchResponse("Dune", "https://ex/dune-2021", fix = false) { year = 2021 }
        val duneNoYear = api.newMovieSearchResponse("Dune", "https://ex/dune-unknown", fix = false)
        val liveHit = api.newMovieSearchResponse("Dune", "https://ex/dune-live", type = TvType.Live, fix = false)

        val rawNames = setOf(OtherSources.rawKey("Dune"))
        val cleanNames = setOf(OtherSources.cleanTitleKey("Dune"))

        val picked = OtherSources.selectBestHit(
            hits = listOf(liveHit, dune1984, duneNoYear, dune2021),
            rawNames = rawNames,
            cleanNames = cleanNames,
            isMovie = true,
            targetYear = 2021,
        )
        assertEquals("https://ex/dune-2021", picked?.url)

        // Non-video types (Live for movie, Music for series) are rejected
        assertNull(
            OtherSources.selectBestHit(
                hits = listOf(liveHit),
                rawNames = rawNames,
                cleanNames = cleanNames,
                isMovie = true,
            ),
        )
        val musicHit = api.newTvSeriesSearchResponse("Dune", "https://ex/dune-music", type = TvType.Music, fix = false)
        assertNull(
            OtherSources.selectBestHit(
                hits = listOf(musicHit),
                rawNames = rawNames,
                cleanNames = cleanNames,
                isMovie = false,
            ),
        )

        // AnimeMovie matches Anime hits from anime extensions
        val animeHit = api.newAnimeSearchResponse("Your Name", "https://ex/your-name", type = TvType.Anime, fix = false) { year = 2016 }
        val pickedAnime = OtherSources.selectBestHit(
            hits = listOf(animeHit),
            rawNames = setOf(OtherSources.rawKey("Your Name")),
            cleanNames = setOf(OtherSources.cleanTitleKey("Your Name")),
            isMovie = true,
            targetYear = 2016,
            targetType = TvType.AnimeMovie,
        )
        assertEquals("https://ex/your-name", pickedAnime?.url)
    }

    @Test
    fun episodeDataRejectsAmbiguousLinksAndSupportsSingleEpisodeAnimeMovie() = runBlocking {
        val api = DummyApi("AniExt", setOf(TvType.Anime, TvType.AnimeMovie))
        val dupA = api.newEpisode(url = "https://ex/ep3-a", initializer = { episode = 3; season = 1 }, fix = false)
        val dupB = api.newEpisode(url = "https://ex/ep3-b", initializer = { episode = 3; season = 1 }, fix = false)
        assertNull(OtherSources.episodeData(listOf(dupA, dupB), number = 3, season = 1))
        assertEquals("https://ex/ep3-a", OtherSources.episodeData(listOf(dupA), number = 3, season = null))

        val singleMovieEp = api.newEpisode(url = "https://ex/movie-data", initializer = { episode = 1 }, fix = false)
        val animeMoviePage = api.newAnimeLoadResponse("Your Name", "https://ex/your-name", TvType.AnimeMovie) {
            addEpisodes(DubStatus.Subbed, listOf(singleMovieEp))
        }
        val dummyResultEpisode = ResultEpisode(
            headerName = "Your Name",
            name = "Your Name",
            poster = null,
            episode = 1,
            seasonIndex = null,
            season = null,
            data = "orig",
            apiName = "Primary",
            id = 1,
            index = 0,
            position = 0L,
            duration = 0L,
            score = null,
            description = null,
            isFiller = null,
            tvType = TvType.AnimeMovie,
            parentId = 1,
            videoWatchState = VideoWatchState.None,
        )
        assertEquals("https://ex/movie-data", OtherSources.resolvePageData(animeMoviePage, isMovie = true, episode = dummyResultEpisode))
    }

    @Test
    fun sourceSelectorIgnoresCdnUrlLanguageFalsePositivesDedupsKeywordsAndDeprioritizesErrored() {
        val frankfurtEnglish = makeParsed(
            name = "Mirror 1080p English",
            url = "https://fra-01.cdn.example.com/movie.mkv",
            quality = 1080,
        )
        val actualFrench = makeParsed(
            name = "Mirror 1080p French VFF",
            url = "https://us-01.cdn.example.com/movie.mkv",
            quality = 1080,
        )
        assertEquals(0, SourceSelector.languageMatchScore(frankfurtEnglish, "fr"))
        assertEquals(2, SourceSelector.languageMatchScore(actualFrench, "French"))

        // Full language names and Italian 'it' do not collide with the English word "it"
        val movieIt = makeParsed(
            name = "It 2017 1080p English",
            url = "https://cdn.example.com/it.mkv",
            quality = 1080,
        )
        assertEquals(0, SourceSelector.languageMatchScore(movieIt, "it"))
        assertEquals(2, SourceSelector.languageMatchScore(movieIt, "English"))

        // Duplicate preferred keywords are counted once
        assertEquals(1, SourceSelector.keywordMatchScore(frankfurtEnglish, listOf("Mirror", "mirror", " MIRROR ")))

        // Errored source is strictly deprioritized behind non-errored source even with lower ping
        val erroredFast = makeParsed(
            name = "FastBroken 1080p English",
            url = "https://fast.example.com/broken.mkv",
            quality = 1080,
            errored = true,
        )
        val healthySlower = makeParsed(
            name = "Healthy 1080p English",
            url = "https://healthy.example.com/ok.mkv",
            quality = 1080,
            errored = false,
        )
        val pings = mapOf(
            "fast.example.com:443" to StreamPing.Result.Ok(15),
            "healthy.example.com:443" to StreamPing.Result.Ok(120),
        )
        val picked = SourceSelector.pickBestForQuality(
            tier = ResolutionTier.Fhd1080,
            sources = listOf(erroredFast, healthySlower),
            pings = pings,
            preferredLang = "en",
        )
        assertEquals("Healthy 1080p English", picked?.title)
    }
}
