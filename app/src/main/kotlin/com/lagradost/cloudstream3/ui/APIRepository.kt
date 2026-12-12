package com.lagradost.cloudstream3.ui

import com.lagradost.cloudstream3.APIHolder.unixTime
import com.lagradost.cloudstream3.APIHolder.unixTimeMS
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safeApiCall
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.Coroutines.atomicListOf
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class APIRepository(val api: MainAPI) {
    companion object {
        // 2 minute timeout to prevent bad extensions/extractors from hogging the resources
        // No real provider should take longer, so we hard kill them.
        private const val DEFAULT_TIMEOUT = 120_000L
        private const val MAX_TIMEOUT = 4 * DEFAULT_TIMEOUT
        private const val MIN_TIMEOUT = 5_000L
        /** How long the slow rows of a home page are waited for once one row is in (see getMainPage) */
        private const val SLOW_ROW_GRACE_MS = 20_000L

        var dubStatusActive = HashSet<DubStatus>()

        val noneApi = object : MainAPI() {
            override var name = "None"
            override val supportedTypes = emptySet<TvType>()
            override var lang = ""
        }
        val randomApi = object : MainAPI() {
            override var name = "Random"
            override val supportedTypes = emptySet<TvType>()
            override var lang = ""
        }

        fun isInvalidData(data: String): Boolean {
            return data.isEmpty() || data == "[]" || data == "about:blank"
        }

        data class SavedLoadResponse(
            val unixTime: Long,
            val response: LoadResponse,
            val hash: Pair<String, String>
        )

        private val cache = atomicListOf<SavedLoadResponse>()

        init {
            afterPluginsLoadedEvent += { forceReload ->
                if (forceReload) cache.clear()
            }
        }

        private var cacheIndex: Int = 0
        const val CACHE_SIZE = 20

        fun getTimeout(desired: Long?): Long {
            return (desired ?: DEFAULT_TIMEOUT).coerceIn(MIN_TIMEOUT, MAX_TIMEOUT)
        }
    }

    val hasMainPage = api.hasMainPage
    val providerType = api.providerType
    val name = api.name
    val mainUrl = api.mainUrl
    val mainPage get() = api.mainPage
    val hasQuickSearch = api.hasQuickSearch
    val vpnStatus = api.vpnStatus

    suspend fun load(url: String): Resource<LoadResponse> {
        return safeApiCall {
            withTimeout(getTimeout(api.loadTimeoutMs)) {
                if (isInvalidData(url)) throw ErrorLoadingException()
                val fixedUrl = api.fixUrl(url)
                val lookingForHash = Pair(api.name, fixedUrl)

                val cached = cache.withLock {
                    var found: LoadResponse? = null
                    for (item in cache) {
                        // 10 min save
                        if (item.hash == lookingForHash && (unixTime - item.unixTime) < 60 * 10) {
                            found = item.response
                            break
                        }
                    }
                    found
                }

                if (cached != null) return@withTimeout cached
                api.load(fixedUrl)?.also { response ->
                    // Remove all blank tags as early as possible
                    response.tags = response.tags?.filter { it.isNotBlank() }
                    val add = SavedLoadResponse(unixTime, response, lookingForHash)

                    cache.withLock {
                        if (cache.size > CACHE_SIZE) {
                            cache[cacheIndex] = add // rolling cache
                            cacheIndex = (cacheIndex + 1) % CACHE_SIZE
                        } else {
                            cache.add(add)
                        }
                    }
                } ?: throw ErrorLoadingException()
            }
        }
    }

    suspend fun search(query: String, page: Int): Resource<SearchResponseList> {
        if (query.isEmpty())
            return Resource.Success(newSearchResponseList(emptyList()))

        return safeApiCall {
            // desktop: a search that has not answered after 40 s (Cloudflare walls, dead hosts) must not keep the whole page "loading" for 2 minutes
            withTimeout(getTimeout(api.searchTimeoutMs ?: 40_000L)) {
                (api.search(query, page)
                    ?: throw ErrorLoadingException())
                //                .filter { typesActive.contains(it.type) }
            }
        }
    }

    suspend fun quickSearch(query: String): Resource<SearchResponseList> {
        if (query.isEmpty())
            return Resource.Success(newSearchResponseList(emptyList()))

        return safeApiCall {
            withTimeout(getTimeout(api.quickSearchTimeoutMs)) {
                newSearchResponseList(
                    api.quickSearch(query) ?: throw ErrorLoadingException(),
                    false
                )
            }
        }
    }

    suspend fun waitForHomeDelay() {
        val delta = api.sequentialMainPageScrollDelay + api.lastHomepageRequest - unixTimeMS
        if (delta < 0) return
        delay(delta)
    }

    suspend fun getMainPage(page: Int, nameIndex: Int? = null): Resource<List<HomePageResponse?>> =
        getMainPage(page, nameIndex, null)

    // Home can display art from a completed row while siblings are still fetching.
    // Keep the existing public JVM signature and return rows in provider order.
    internal suspend fun getMainPage(
        page: Int,
        nameIndex: Int?,
        onRow: ((HomePageResponse) -> Unit)?,
    ): Resource<List<HomePageResponse?>> {
        suspend fun fetch(data: com.lagradost.cloudstream3.MainPageData): HomePageResponse? {
            val result = api.getMainPage(page, MainPageRequest(data.name, data.data, data.horizontalImages))
            if (result != null && onRow != null) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                try {
                    onRow(result)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A preview failure must never discard an otherwise usable shelf.
                    logError(e)
                }
            }
            return result
        }

        return safeApiCall {
            withTimeout(getTimeout(api.getMainPageTimeoutMs)) {
                api.lastHomepageRequest = unixTimeMS

                nameIndex?.let { api.mainPage.getOrNull(it) }?.let { data ->
                    listOf(fetch(data))
                } ?: run {
                    if (api.sequentialMainPage) {
                        var first = true
                        // desktop: a row that fails is left out (it failed the whole page), see the parallel case below
                        var error: Throwable? = null
                        val out = api.mainPage.map { data ->
                            if (!first) // dont want to sleep on first request
                                delay(api.sequentialMainPageDelay)
                            first = false

                            try {
                                fetch(data)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                if (error == null) error = e
                                android.util.Log.w("APIRepository", "${api.name}: row \"${data.name}\" failed: $e")
                                null
                            }
                        }
                        error?.let { if (out.all { it == null }) throw it }
                        out
                    } else {
                        // desktop: each row on its own. One row that failed (a category address the site changed) cancelled the others, and
                        // the whole page was an error; one that hung held the page for the full timeout (2 min). Now a failed row is left out,
                        // a slow one gets [SLOW_ROW_GRACE_MS] after the first row came, and only a page whose rows all failed is an error.
                        kotlinx.coroutines.supervisorScope {
                            val firstRow = kotlinx.coroutines.CompletableDeferred<Unit>()
                            val rows = api.mainPage.map { data ->
                                async {
                                    fetch(data).also { firstRow.complete(Unit) }
                                }
                            }
                            val cutOff = launch {
                                firstRow.await()
                                delay(SLOW_ROW_GRACE_MS)
                                rows.forEachIndexed { i, row ->
                                    if (row.isActive) {
                                        android.util.Log.i("APIRepository", "${api.name}: row \"${api.mainPage.getOrNull(i)?.name}\" still loading ${SLOW_ROW_GRACE_MS / 1000} s after the others: left out")
                                        row.cancel()
                                    }
                                }
                            }
                            var error: Throwable? = null
                            val out = rows.mapIndexed { i, row ->
                                try {
                                    row.await()
                                } catch (e: Throwable) {
                                    if (e !is kotlinx.coroutines.CancellationException) {
                                        if (error == null) error = e
                                        android.util.Log.w("APIRepository", "${api.name}: row \"${api.mainPage.getOrNull(i)?.name}\" failed: $e")
                                    }
                                    null
                                }
                            }
                            cutOff.cancel()
                            // the page itself was cancelled (timeout, another extension picked): not a result
                            ensureActive()
                            error?.let { if (out.all { it == null }) throw it }
                            out
                        }
                    }
                }
            }
        }
    }

    suspend fun extractorVerifierJob(extractorData: String?) {
        safeApiCall {
            api.extractorVerifierJob(extractorData)
        }
    }

    suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (isInvalidData(data)) return false // this makes providers cleaner
        return try {
            withTimeout(getTimeout(api.loadLinksTimeoutMs)) {
                api.loadLinks(data, isCasting, subtitleCallback) { link ->
                    com.lagradost.desktop.net.LinkRepair.apply(link)
                    callback(link)
                }
            }
        } catch (throwable: Throwable) {
            logError(throwable)
            return false
        }
    }
}
