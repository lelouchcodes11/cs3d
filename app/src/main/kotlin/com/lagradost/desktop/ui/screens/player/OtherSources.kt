package com.lagradost.desktop.ui.screens.player

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiSettings
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Kids
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Only an explicit search in the player can add links from another provider. */
internal object OtherSources {
    private fun key(value: String) = value.filter(Char::isLetterOrDigit).lowercase()

    internal fun episodeData(episodes: List<Episode>, number: Int, season: Int?): String? =
        episodes.singleOrNull { it.episode == number && (it.season ?: 1) == (season ?: 1) }?.data

    suspend fun find(query: String, current: LoadResponse, episode: ResultEpisode,
                     deliver: (String, ExtractorLink) -> Unit) = withContext(Dispatchers.IO) {
        val enabled = DesktopBootstrap.activity.getApiSettings()
        val selected = DataStoreHelper.searchPreferenceProviders
        val names = setOf(key(query), key(current.name)) - ""
        val slots = Semaphore(4)
        val movie = current is MovieLoadResponse || current.type.isMovieType()
        APIHolder.apis.toList().distinctBy { it.name }.filter {
            it.name != current.apiName && it.name in enabled && (selected.isEmpty() || it.name in selected) &&
                Kids.allows(it) && it.supportedTypes.any { t -> t.isMovieType() == movie }
        }.forEach { api ->
            launch {
                slots.withPermit {
                    try {
                        withTimeoutOrNull(60_000L) {
                            val repo = APIRepository(api)
                            val hits = (repo.search(query, 1) as? Resource.Success)?.value?.items ?: return@withTimeoutOrNull
                            val hit = hits.firstOrNull { key(it.name) in names && it.type != TvType.NSFW &&
                                (it.type == null || it.type?.isMovieType() == movie) } ?: return@withTimeoutOrNull
                            val page = (repo.load(hit.url) as? Resource.Success)?.value ?: return@withTimeoutOrNull
                            if (page.type == TvType.NSFW || (current.year != null && page.year != null && page.year != current.year)) return@withTimeoutOrNull
                            val data = when {
                                movie && page is MovieLoadResponse -> page.dataUrl
                                !movie && page is TvSeriesLoadResponse -> episodeData(page.episodes, episode.episode, episode.season)
                                !movie && page is AnimeLoadResponse -> page.episodes.values.firstNotNullOfOrNull {
                                    episodeData(it, episode.episode, episode.season)
                                }
                                else -> null
                            } ?: return@withTimeoutOrNull
                            repo.loadLinks(data, false, {}) { link ->
                                if (isActive && link.url.isNotBlank()) deliver(api.name, link)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.d("OtherSources", "${api.name}: ${e.javaClass.simpleName}")
                    }
                }
            }
        }
    }
}
