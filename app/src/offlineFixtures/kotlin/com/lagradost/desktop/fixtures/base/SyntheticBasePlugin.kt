package com.lagradost.desktop.fixtures.base

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.plugins.BasePlugin

/** Synthetic extension extending BasePlugin directly (no openSettings property). */
class SyntheticBasePlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(SyntheticBaseProvider())
    }
}

class SyntheticBaseProvider : MainAPI() {
    override var mainUrl = "http://127.0.0.1"
    override var name = "SyntheticBaseProvider"
    override val supportedTypes = setOf(TvType.Movie)

    override suspend fun search(query: String): List<SearchResponse> =
        listOf(newMovieSearchResponse("Synthetic Base Hit", "http://127.0.0.1/base/1", TvType.Movie))

    override suspend fun load(url: String): LoadResponse =
        newMovieLoadResponse("Synthetic Base Film", url, TvType.Movie, url)
}
