package com.lagradost.desktop.fixtures.full

import android.content.Context
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink

class SyntheticFullPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SyntheticMediaProvider())
        openSettings = { _ -> }
    }
}

class SyntheticMediaProvider : MainAPI() {
    override var mainUrl = "http://127.0.0.1"
    override var name = "SyntheticMediaProvider"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie)
    override val mainPage = listOf(MainPageData("Featured", "featured", false))

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val item = newMovieSearchResponse("Synthetic Fixture Film", "http://127.0.0.1/title/1", TvType.Movie)
        return newHomePageResponse(HomePageList(request.name, listOf(item)), hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val target = if (query.startsWith("http://127.0.0.1")) query else "http://127.0.0.1/title/1"
        return listOf(newMovieSearchResponse("Synthetic Search Hit", target, TvType.Movie))
    }

    override suspend fun load(url: String): LoadResponse {
        return newMovieLoadResponse("Synthetic Fixture Film", url, TvType.Movie, url)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val base = data.trimEnd('/')
        // The fixture describes a server owned by the test host, outside the AppContainer.
        val source = "OfflinePlaybackFixture"
        callback(
            newExtractorLink(source, "Synthetic HLS", "$base/vod.m3u8", ExtractorLinkType.M3U8) {
                referer = "$base/"
                quality = Qualities.P720.value
                headers = mapOf("X-Fixture-Source" to "hls")
            }
        )
        callback(
            newExtractorLink(source, "Synthetic DASH", "$base/manifest.mpd", ExtractorLinkType.DASH) {
                referer = "$base/"
                quality = Qualities.P720.value
                headers = mapOf("X-Fixture-Source" to "dash")
            }
        )
        callback(
            newExtractorLink(source, "Synthetic Range", "$base/stream.wav", ExtractorLinkType.VIDEO) {
                referer = "$base/"
                quality = Qualities.P720.value
                headers = mapOf("X-Fixture-Source" to "range")
            }
        )
        callback(
            newDrmExtractorLink(
                source = source,
                name = "Synthetic ClearKey",
                url = "$base/manifest.mpd",
                type = ExtractorLinkType.DASH,
                uuid = CLEARKEY_DRM_UUID,
            ) {
                referer = "$base/"
                quality = Qualities.P720.value
                licenseUrl = "$base/clearkey"
            }
        )
        return true
    }
}
