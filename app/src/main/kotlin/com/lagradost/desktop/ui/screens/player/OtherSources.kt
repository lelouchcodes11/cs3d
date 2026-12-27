package com.lagradost.desktop.ui.screens.player

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiSettings
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Kids
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Searches all enabled extensions simultaneously for streams matching the currently playing title.
 * Providers matching the title's media type (e.g. movie-focused providers for a movie) are
 * prioritized first, followed by multi-type and other compatible providers.
 */
internal object OtherSources {
    private const val MAX_CONCURRENT = 12
    private const val SEARCH_TIMEOUT_MS = 18_000L
    private const val LOAD_TIMEOUT_MS = 18_000L
    private const val LINKS_TIMEOUT_MS = 28_000L

    private val bracketedMeta = Regex("""[\(\[\{][^)\]}]*[\)\]\}]""")
    private val trailingTags = Regex(
        """(?i)\b(2160p|1440p|1080p|720p|480p|360p|4k|uhd|fhd|hdrip|web[\s.-]?dl|web[\s.-]?rip|blu[\s.-]?ray|bdrip|brrip|remux|camrip|hdcam|hdts|dual[\s.-]?audio|multi[\s.-]?audio|hindi|english|tamil|telugu|dubbed|subbed|uncut|extended|full\s+movie)\b.*$""",
    )
    private val trailingYear = Regex("""\b(19|20)\d{2}\s*$""")

    private val animeTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
    private val movieTypes = setOf(TvType.Movie, TvType.AnimeMovie, TvType.Video)
    private val seriesTypes = setOf(TvType.TvSeries, TvType.AsianDrama, TvType.Cartoon, TvType.Anime, TvType.OVA)
    private val nonVideoOnlyTypes = setOf(TvType.Live, TvType.Music, TvType.Audio, TvType.Podcast, TvType.AudioBook, TvType.NSFW)

    internal fun rawKey(value: String): String = value.filter(Char::isLetterOrDigit).lowercase()

    internal fun cleanTitleKey(value: String): String {
        var s = bracketedMeta.replace(value, " ")
        s = trailingTags.replace(s, " ")
        s = trailingYear.replace(s.trim(), " ")
        return rawKey(s)
    }

    internal fun matchesTitle(candidateName: String, rawNames: Set<String>, cleanNames: Set<String>): Boolean {
        val raw = rawKey(candidateName)
        if (raw.isNotEmpty() && raw in rawNames) return true
        val clean = cleanTitleKey(candidateName)
        return clean.isNotEmpty() && clean in cleanNames
    }

    /**
     * Computes provider search priority tier (lower = searched first), or null if incompatible.
     *  - Tier 0: Specialist provider dedicated to this media family (e.g., movie-only provider for a movie)
     *  - Tier 1: Multi-type provider that explicitly declares [targetType]
     *  - Tier 2: Compatible provider in the same movie vs episodic category
     *  - Tier 3: General/fallback video providers (Others, Torrent, CustomMedia, or other video extensions)
     */
    internal fun providerPriorityTier(
        supportedTypes: Set<TvType>,
        targetType: TvType,
        isMovie: Boolean,
    ): Int? {
        if (supportedTypes.isEmpty()) return 3
        val videoTypes = supportedTypes - nonVideoOnlyTypes
        if (videoTypes.isEmpty()) {
            return if (targetType == TvType.NSFW && TvType.NSFW in supportedTypes) 0 else null
        }
        val targetFamily = when {
            targetType in animeTypes -> animeTypes
            isMovie -> movieTypes
            else -> seriesTypes
        }
        val exactMatch = targetType in supportedTypes
        if (exactMatch && videoTypes.all { it in targetFamily }) return 0
        if (exactMatch) return 1
        if (videoTypes.any { it.isMovieType() == isMovie }) return 2
        return 3
    }

    internal fun orderProviders(
        apis: List<MainAPI>,
        currentApiName: String,
        targetType: TvType,
        isMovie: Boolean,
        enabled: Set<String>,
        allowed: (MainAPI) -> Boolean = { true },
        preferredOrder: List<String> = emptyList(),
    ): List<Pair<Int, MainAPI>> {
        val rankMap = preferredOrder.withIndex().associate { (i, name) -> name to i }
        return apis.distinctBy { it.name }
            .filter { it.name != currentApiName && it.name in enabled && allowed(it) }
            .mapNotNull { api ->
                val tier = providerPriorityTier(api.supportedTypes, targetType, isMovie) ?: return@mapNotNull null
                tier to api
            }
            .sortedWith(
                compareBy<Pair<Int, MainAPI>>(
                    { it.first },
                    { rankMap[it.second.name] ?: Int.MAX_VALUE },
                    { it.second.name.lowercase() },
                )
            )
    }

    internal fun episodeData(episodes: List<Episode>, number: Int, season: Int?): String? =
        episodes.singleOrNull { it.episode == number && (it.season ?: 1) == (season ?: 1) }?.data

    suspend fun find(
        query: String,
        current: LoadResponse,
        episode: ResultEpisode,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        deliver: (String, ExtractorLink) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val enabled = DesktopBootstrap.activity.getApiSettings()
        val rawNames = setOf(rawKey(query), rawKey(current.name)) - ""
        val cleanNames = setOf(cleanTitleKey(query), cleanTitleKey(current.name)) - ""
        val isMovie = current is MovieLoadResponse || current.type.isMovieType()
        val ordered = orderProviders(
            apis = APIHolder.apis.toList(),
            currentApiName = current.apiName,
            targetType = current.type,
            isMovie = isMovie,
            enabled = enabled,
            allowed = { Kids.allows(it) },
        )
        val total = ordered.size
        onProgress(0, total)
        if (total == 0) return@withContext

        val doneCount = AtomicInteger(0)
        val slots = Semaphore(MAX_CONCURRENT)
        coroutineScope {
            for ((tier, api) in ordered) {
                launch {
                    // Give dedicated/matching media-type providers a brief head-start on semaphore slots
                    if (tier == 2) delay(150L) else if (tier >= 3) delay(350L)
                    try {
                        slots.withPermit {
                            val repo = APIRepository(api)
                            val hits = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                                (repo.search(query, 1) as? Resource.Success)?.value?.items
                            } ?: return@withPermit
                            val hit = selectBestHit(hits, rawNames, cleanNames, isMovie, current.type == TvType.NSFW)
                                ?: return@withPermit
                            val page = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                                (repo.load(hit.url) as? Resource.Success)?.value
                            } ?: return@withPermit
                            if (page.type == TvType.NSFW && current.type != TvType.NSFW) return@withPermit
                            if (current.year != null && page.year != null && kotlin.math.abs(current.year!! - page.year!!) > 1) {
                                return@withPermit
                            }
                            val data = when {
                                isMovie && page is MovieLoadResponse -> page.dataUrl
                                !isMovie && page is TvSeriesLoadResponse -> episodeData(page.episodes, episode.episode, episode.season)
                                !isMovie && page is AnimeLoadResponse -> page.episodes.values.firstNotNullOfOrNull {
                                    episodeData(it, episode.episode, episode.season)
                                }
                                else -> null
                            } ?: return@withPermit
                            withTimeoutOrNull(LINKS_TIMEOUT_MS) {
                                repo.loadLinks(data, false, {}) { link ->
                                    if (isActive && link.url.isNotBlank()) deliver(api.name, link)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.d("OtherSources", "${api.name}: ${e.javaClass.simpleName}")
                    } finally {
                        onProgress(doneCount.incrementAndGet(), total)
                    }
                }
            }
        }
    }

    internal fun selectBestHit(
        hits: List<SearchResponse>,
        rawNames: Set<String>,
        cleanNames: Set<String>,
        isMovie: Boolean,
        allowNsfw: Boolean = false,
    ): SearchResponse? {
        val eligible = hits.filter { hit ->
            (allowNsfw || hit.type != TvType.NSFW) &&
                (hit.type == null || hit.type == TvType.Others || hit.type == TvType.Torrent || hit.type?.isMovieType() == isMovie) &&
                matchesTitle(hit.name, rawNames, cleanNames)
        }
        return eligible.firstOrNull { rawKey(it.name) in rawNames } ?: eligible.firstOrNull()
    }
}
