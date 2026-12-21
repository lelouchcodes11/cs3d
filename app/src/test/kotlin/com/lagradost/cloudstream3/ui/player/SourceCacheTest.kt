package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class SourceCacheTest {
    @Test fun singleSourcePreloadReplaysAndRefreshStillWorks() = runBlocking {
        var calls = 0
        val provider = object : MainAPI() {
            override var name = "SingleSourceTest"
            override suspend fun loadLinks(data: String, isCasting: Boolean,
                subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
                calls++
                callback(newExtractorLink(name, name, "https://example.org/$calls.mp4"))
                return true
            }
        }
        val episode = ResultEpisode("Test", null, null, 1, 1, 1, "test", provider.name,
            81234, 0, 0L, 0L, null, null, null, TvType.TvSeries, 81233, VideoWatchState.None)
        APIHolder.allProviders.add(provider)
        try {
            suspend fun load(refresh: Boolean): List<String> {
                val urls = mutableListOf<String>()
                RepoLinkGenerator(listOf(episode)).generateLinks(refresh, ExtractorLinkType.entries.toSet(),
                    { it.first?.url?.let(urls::add) }, {}, 0, false)
                return urls
            }
            val preload = load(false)
            assertEquals(listOf("https://example.org/1.mp4"), preload)
            assertEquals(preload, load(false))
            assertEquals(1, calls)
            assertEquals(listOf("https://example.org/2.mp4"), load(true))
            assertEquals(2, calls)
        } finally {
            APIHolder.allProviders.remove(provider)
            RepoLinkGenerator.cache.remove(provider.name to episode.id)
        }
    }
}
