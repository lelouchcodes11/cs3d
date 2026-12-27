package com.lagradost.desktop.ui.screens.player

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.net.StreamPing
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
}
