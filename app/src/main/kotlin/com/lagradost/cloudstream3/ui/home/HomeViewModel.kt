package com.lagradost.cloudstream3.ui.home

import android.os.Build
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.context
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.APIRepository.Companion.noneApi
import com.lagradost.cloudstream3.ui.APIRepository.Companion.randomApi
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_FOCUSED
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.search.SearchHelper
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.addProgramsToContinueWatching
import com.lagradost.cloudstream3.utils.AppContextUtils.filterHomePageListByFilmQuality
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.AppContextUtils.filterSearchResultByFilmQuality
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.deleteAllResumeStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAllResumeStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAllWatchStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getBookmarkedData
import com.lagradost.cloudstream3.utils.DataStoreHelper.getCurrentAccount
import com.lagradost.cloudstream3.utils.DataStoreHelper.getLastWatched
import com.lagradost.cloudstream3.utils.DataStoreHelper.getResultWatchState
import com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.desktop.ui.fluent.Appearance
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList

class HomeViewModel : ViewModel() {
    companion object {
        /** desktop: how many titles the banner of Home rotates through (the Android app has three) */
        const val BANNER_TITLES = 8

        suspend fun getResumeWatching(): List<DataStoreHelper.ResumeWatchingResult>? =
            withContext(Dispatchers.IO) {
                val resumeWatching = getAllResumeStateIds()?.mapNotNull { id ->
                    ensureActive()
                    getLastWatched(id)
                }?.sortedByDescending { it.updateTime }
                resumeWatching?.mapNotNull { resume ->
                    ensureActive()
                    val headerCache = getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE,
                        resume.parentId.toString()
                    )

                    val data = if (headerCache == null) {
                        // We store resume watching data in download header cache
                        // Because downloads automatically pruned outdated download headers we
                        // removed resume watching data. We should restore the data for affected users.
                        val oldData = getKey<DownloadObjects.DownloadHeaderCached>(
                            DOWNLOAD_HEADER_CACHE_BACKUP,
                            resume.parentId.toString()
                        ) ?: return@mapNotNull null

                        // Restore data
                        setKey(DOWNLOAD_HEADER_CACHE, resume.parentId.toString(), oldData)
                        oldData
                    } else {
                        headerCache
                    }

                    val watchPos = getViewPos(resume.episodeId)

                    DataStoreHelper.ResumeWatchingResult(
                        data.name,
                        data.url,
                        data.apiName,
                        data.type,
                        data.poster,
                        watchPos,
                        resume.episodeId,
                        resume.parentId,
                        resume.episode,
                        resume.season,
                        resume.isFromDownload
                    )
                }
            }
    }

    fun deleteResumeWatching() {
        deleteAllResumeStateIds()
        loadResumeWatching()
    }

    fun deleteBookmarks(list: List<SearchResponse>) {
        list.forEach { DataStoreHelper.deleteBookmarkedData(it.id) }
        loadStoredData()
    }

    @Volatile var repo: APIRepository? = null

    private val _apiName = MutableLiveData<String>()
    val apiName: LiveData<String> = _apiName

    private val _currentAccount = MutableLiveData<DataStoreHelper.Account?>()
    val currentAccount: MutableLiveData<DataStoreHelper.Account?> = _currentAccount

    private val _randomItems = MutableLiveData<List<SearchResponse>?>(null)
    val randomItems: LiveData<List<SearchResponse>?> = _randomItems

    private val _availableWatchStatusTypes =
        MutableLiveData<Pair<Set<WatchType>, Set<WatchType>>>()
    val availableWatchStatusTypes: LiveData<Pair<Set<WatchType>, Set<WatchType>>> =
        _availableWatchStatusTypes
    private val _bookmarks = MutableLiveData<Pair<Boolean, List<SearchResponse>>>()
    val bookmarks: LiveData<Pair<Boolean, List<SearchResponse>>> = _bookmarks

    private val _resumeWatching = MutableLiveData<List<SearchResponse>>()
    private val _preview = MutableLiveData<Resource<Pair<Boolean, List<LoadResponse>>>>()
    private val _pendingHero = MutableLiveData<SearchResponse?>(null)
    val pendingHero: LiveData<SearchResponse?> = _pendingHero
    private var deferredBanner: List<SearchResponse>? = null
    private var remainingSlides: Iterator<SearchResponse> = emptyList<SearchResponse>().iterator()
    private var slides: List<LoadResponse> = emptyList()

    val resumeWatching: LiveData<List<SearchResponse>> = _resumeWatching
    val preview: LiveData<Resource<Pair<Boolean, List<LoadResponse>>>> = _preview

    private var resumeJob: Job? = null

    @Synchronized
    internal fun loadResumeWatching() {
        resumeJob?.cancel()
        val account = DataStoreHelper.currentAccount
        resumeJob = viewModelScope.launchSafe {
            val resumeWatchingResult = getResumeWatching()
            if (!isActive || account != DataStoreHelper.currentAccount) return@launchSafe
            if (isLayout(TV) && resumeWatchingResult != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ioSafe {
                    // this WILL crash on non tvs, so keep this inside a try catch
                    activity?.addProgramsToContinueWatching(resumeWatchingResult)
                }
            }
            resumeWatchingResult?.let {
                _resumeWatching.postValue(it)
            }
        }
    }

    fun loadStoredData(preferredWatchStatus: Set<WatchType>?) = viewModelScope.launchSafe {
        val watchStatusIds = withContext(Dispatchers.IO) {
            getAllWatchStateIds()?.map { id ->
                Pair(id, getResultWatchState(id))
            }
        }?.distinctBy { it.first } ?: return@launchSafe

        val length = WatchType.entries.size
        val currentWatchTypes = mutableSetOf<WatchType>()

        for (watch in watchStatusIds) {
            currentWatchTypes.add(watch.second)
            if (currentWatchTypes.size >= length) {
                break
            }
        }

        currentWatchTypes.remove(WatchType.NONE)

        if (currentWatchTypes.size <= 0) {
            DataStoreHelper.homeBookmarkedList = intArrayOf()
            _availableWatchStatusTypes.postValue(setOf<WatchType>() to setOf())
            _bookmarks.postValue(Pair(false, ArrayList()))
            return@launchSafe
        }

        val watchPrefNotNull = preferredWatchStatus ?: EnumSet.of(currentWatchTypes.first())
        //if (currentWatchTypes.any { watchPrefNotNull.contains(it) }) watchPrefNotNull else listOf(currentWatchTypes.first())

        DataStoreHelper.homeBookmarkedList = watchPrefNotNull.map { it.internalId }.toIntArray()
        _availableWatchStatusTypes.postValue(

            watchPrefNotNull to
                    currentWatchTypes,

            )

        val list = withContext(Dispatchers.IO) {
            watchStatusIds.filter { watchPrefNotNull.contains(it.second) }
                .mapNotNull { getBookmarkedData(it.first) }
                .sortedBy { -it.latestUpdatedTime }
        }
        _bookmarks.postValue(Pair(true, list))
    }

    private var onGoingLoad: Job? = null

    @Synchronized
    private fun startHome(name: String, api: MainAPI?, forceReload: Boolean) {
        // A plugin refresh can briefly remove the active provider from the registry.
        // Keep the ongoing page by name until a forced reload or a genuine switch.
        // The worker may already be done while LiveData is still queued on a busy
        // window thread. Check the rows committed under this lock, not page.value.
        if (!forceReload && repo?.name == name && (onGoingLoad?.isActive == true || expandable.isNotEmpty())) return
        onGoingLoad?.cancel()
        addJob?.cancel()
        val source = api?.let { APIRepository(it) }
        repo = source
        deferredBanner = null
        expandable.clear()
        _pendingHero.postValue(null)
        remainingSlides = emptyList<SearchResponse>().iterator()
        slides = emptyList()
        _apiName.postValue(source?.name ?: name)
        _randomItems.postValue(emptyList())
        if (source != null && !source.hasMainPage) {
            _page.postValue(Resource.Success(emptyMap()))
            _preview.postValue(Resource.Failure(false, "No homepage"))
            return
        }
        _page.postValue(Resource.Loading())
        _preview.postValue(Resource.Loading())
        onGoingLoad = source?.let { load(it) }
    }

    data class ExpandableHomepageList(
        var list: HomePageList,
        var currentPage: Int,
        var hasNext: Boolean,
    )

    private val expandable: MutableMap<String, ExpandableHomepageList> = mutableMapOf()
    private val _page =
        MutableLiveData<Resource<Map<String, ExpandableHomepageList>>>(Resource.Loading())
    val page: LiveData<Resource<Map<String, ExpandableHomepageList>>> = _page

    val lock: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /**
     * desktop: what the page is given is a copy of the rows. The live map itself was posted, so the value after a row got its next page
     * equalled the one before (the same map) and Compose's state ignored it: a row on Home never showed the titles of its next pages.
     */
    private fun pageSnapshot(): Map<String, ExpandableHomepageList> =
        expandable.mapValues { (_, v) -> v.copy(list = v.list.copy()) }

    suspend fun expandAndReturn(name: String): ExpandableHomepageList? {
        if (!lock.add(name)) return null
        // desktop: the lock is let go however this ends; a "See all" page left while its next page loaded (the request cancelled) kept the
        // row locked, and it never loaded another page
        try {
            val r = repo ?: return null
            r.waitForHomeDelay()
            val current = synchronized(this) {
                if (repo !== r) return null
                expandable[name] ?: return null
            }
            debugAssert({ !current.hasNext }) { "Expand called when not needed" }
            val nextPage = current.currentPage + 1
            val next = r.getMainPage(nextPage, r.mainPage.indexOfFirst { it.name == name })
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            synchronized(this) {
                // A new source may have an identically named row. Check and publish
                // under the same lock used by source switches.
                if (repo !== r || expandable[name] !== current) return null
                if (next is Resource.Success) {
                    next.value.filterNotNull().forEach { main ->
                        main.items.forEach { newList ->
                            val key = newList.name
                            expandable[key]?.apply {
                                hasNext = main.hasNext
                                currentPage = nextPage

                                debugWarning({ newList.list.any { outer -> this.list.list.any { it.url == outer.url } } }) {
                                    "Expanded contained an item that was previously already in the list\n${list.name} = ${this.list.list}\n${newList.name} = ${newList.list}"
                                }

                                // desktop: the distinct list is kept (its result was thrown away, and a page that repeated titles of the one
                                // before put them in the row twice; the row asks for more by its length, so it also stopped paging too early)
                                this.list.list = (this.list.list + newList.list).distinctBy { it.url }
                            } ?: debugWarning {
                                "Expanded an item not in main load named $key, current list is ${expandable.keys}"
                            }
                        }
                    }
                } else {
                    current.hasNext = false
                }
                _page.postValue(Resource.Success(pageSnapshot()))
                return current
            }
        } finally {
            lock -= name
        }
    }

    fun expand(name: String) = viewModelScope.launchSafe {
        expandAndReturn(name)
    }

    private var addJob: Job? = null

    @Synchronized
    fun loadMoreHomeScrollResponses() {
        val source = repo ?: return
        if (addJob?.isActive == true || !remainingSlides.hasNext()) return
        val next = remainingSlides.next()
        addJob = ioSafe {
            val response = (source.load(next.url) as? Resource.Success)?.value
            synchronized(this@HomeViewModel) {
                if (repo !== source || !isActive) return@ioSafe
                if (response != null) slides = slides + response
                _preview.postValue(Resource.Success(remainingSlides.hasNext() to slides))
            }
        }
    }

    /** Use the current shelves once if the user switches the banner back on. */
    @Synchronized
    internal fun resumeDeferredBanner() {
        val source = repo ?: return
        val candidates = deferredBanner ?: return
        deferredBanner = null
        onGoingLoad = ioSafe { loadBanner(source, candidates) }
    }

    private suspend fun loadBanner(
        source: APIRepository,
        candidates: List<SearchResponse>,
        firstRequest: Deferred<LoadResponse?>? = null,
        budget: Int = BANNER_TITLES,
    ) {
        val started = System.nanoTime()
        val pick = candidates.take(budget)
        val shown = synchronized(this) {
            if (repo !== source) return
            if (firstRequest != null) slides.firstOrNull() else null
        }
        collectBanner(pick.size, alreadyShown = shown, load = { i ->
            if (i == 0 && firstRequest != null) firstRequest.await()
            else (source.load(pick[i].url) as? Resource.Success)?.value
        }) { ready, complete ->
            synchronized(this) {
                if (repo !== source) return@collectBanner
                if (complete) remainingSlides = candidates.listIterator(pick.size)
                slides = ready
                if (ready.isEmpty()) {
                    _preview.postValue(Resource.Failure(false, "No homepage responses"))
                } else {
                    _preview.postValue(Resource.Success(remainingSlides.hasNext() to ready))
                }
                _pendingHero.postValue(null)
                android.util.Log.i("HomeVM", "banner: ${ready.size} of ${pick.size} after ${(System.nanoTime() - started) / 1_000_000} ms")
            }
        }
    }

    private fun load(source: APIRepository): Job = ioSafe {
        val api = source.api
        if (repo !== source) return@ioSafe
        // desktop: a failure right at the start (a connection the network resets, a busy host) usually does not repeat; asking
        // again twice spares the user the error page and "Try again"
        val early = java.util.concurrent.atomic.AtomicReference<SearchResponse?>()
        var firstRequest: Deferred<LoadResponse?>? = null
        var fetchingRows = true
        suspend fun fetchHome() = source.getMainPage(1, null) { row ->
            if (early.get() != null || !Appearance.homeBanner) return@getMainPage
            val cards = row.items.flatMap { it.list }
            val allowed = context?.filterSearchResultByFilmQuality(cards) ?: cards
            val poster = allowed.filter { !it.posterUrl.isNullOrBlank() }.randomOrNull() ?: return@getMainPage
            synchronized(this@HomeViewModel) {
                if (repo !== source || !early.compareAndSet(null, poster)) return@getMainPage
                _pendingHero.postValue(poster)
                // Use one of the eight existing slots while other shelves finish.
                // Sequential extensions must finish their row requests first.
                if (!api.sequentialMainPage && source.mainPage.size > 1) {
                    firstRequest = async(Dispatchers.IO) {
                        val title = (source.load(poster.url) as? Resource.Success)?.value
                        ensureActive()
                        synchronized(this@HomeViewModel) {
                            if (title != null && fetchingRows && repo === source && Appearance.homeBanner) {
                                slides = listOf(title)
                                _preview.postValue(Resource.Success(false to slides))
                                _pendingHero.postValue(null)
                            }
                        }
                        title
                    }
                }
            }
        }
        var first = fetchHome()
        var attempt = 0
        while (first is Resource.Failure && attempt < 2 && repo === source && isActive) {
            attempt++
            android.util.Log.w("HomeVM", "${api.name}: ${first.errorString.take(160)}, retrying")
            kotlinx.coroutines.delay(800L * attempt)
            first = fetchHome()
        }
        // desktop: another source was chosen while this one loaded. Its request was cancelled, but the extension's answer (or the "error" a
        // cancelled request turns into) still came back here and replaced the page of the source now chosen
        if (!isActive || repo !== source) return@ioSafe
        synchronized(this@HomeViewModel) { fetchingRows = false }
        when (val data = first) {
            is Resource.Success -> {
                try {
                    val rows = linkedMapOf<String, ExpandableHomepageList>()
                    data.value.filterNotNull().forEach { home ->
                        home.items.forEach { list ->
                            val filtered = context?.filterHomePageListByFilmQuality(list) ?: list
                            rows[list.name] = ExpandableHomepageList(
                                filtered.copy(list = CopyOnWriteArrayList(filtered.list)), 1, home.hasNext,
                            )
                        }
                    }
                    val candidates = rows.values.flatMap { it.list.list }.distinctBy { it.url }.toMutableList()
                    candidates.shuffle()
                    // Include the visible poster in the first batch without an extra detail request.
                    early.get()?.let { poster ->
                        val index = candidates.indexOfFirst { it.url == poster.url }
                        if (index > 0) java.util.Collections.swap(candidates, 0, index)
                    }
                    ensureActive()
                    val showBanner = synchronized(this@HomeViewModel) {
                        if (repo !== source) return@ioSafe
                        // Publish the shelves and any deferred work together. Reuse the
                        // existing candidates so a hidden banner costs no detail requests.
                        val enabled = Appearance.homeBanner
                        if (!enabled) {
                            deferredBanner = candidates
                            _pendingHero.postValue(null)
                        }
                        expandable.putAll(rows)
                        _randomItems.postValue(candidates)
                        _page.postValue(Resource.Success(pageSnapshot()))
                        enabled
                    }
                    try {
                        PluginManager.rememberHomePlugin(api)
                    } catch (e: Exception) {
                        logError(e)
                    }
                    if (showBanner) {
                        // A provider can replace a row with another of the same name.
                        // Drop the superseded title and still respect the request budget.
                        val replaced = firstRequest != null && candidates.firstOrNull()?.url != early.get()?.url
                        if (replaced) {
                            firstRequest?.cancel()
                            loadBanner(source, candidates, budget = BANNER_TITLES - 1)
                        } else {
                            loadBanner(source, candidates, firstRequest)
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    synchronized(this@HomeViewModel) {
                        if (repo !== source || !isActive) return@ioSafe
                        _pendingHero.postValue(null)
                        val failure = Resource.Failure(false, "No homepage responses")
                        if (page.value is Resource.Loading) _page.postValue(failure)
                        _preview.postValue(failure)
                    }
                    logError(e)
                } finally {
                    // A banner timeout also ends any in-flight early request.
                    firstRequest?.cancel()
                }
            }

            is Resource.Failure -> synchronized(this@HomeViewModel) {
                firstRequest?.cancel()
                if (repo !== source) return@ioSafe
                _pendingHero.postValue(null)
                _page.postValue(data)
                _preview.postValue(data)
            }

            else -> Unit
        }
    }

    fun click(callback: SearchClickCallback) {
        if (callback.action != SEARCH_ACTION_FOCUSED) {
            SearchHelper.handleSearchClickCallback(callback)
        }
    }

    private val _popup = MutableLiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?>(null)
    val popup: LiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?> = _popup

    fun popup(list: ExpandableHomepageList?, deleteCallback: (() -> Unit)? = null) {
        if (list == null)
            _popup.postValue(null)
        else
            _popup.postValue(list to deleteCallback)
    }

    private fun bookmarksUpdated(unused: Boolean) {
        reloadStored()
    }

    private fun afterPluginsLoaded(forceReload: Boolean) {
        loadAndCancel(DataStoreHelper.currentHomePage, forceReload)
    }

    private fun afterMainPluginsLoaded(unused: Boolean = false) {
        loadAndCancel(DataStoreHelper.currentHomePage, false)
    }

    private fun reloadHome(unused: Boolean = false) {
        loadAndCancel(DataStoreHelper.currentHomePage, true)
    }

    private fun reloadAccount(unused: Boolean = false) {
        _currentAccount.postValue(
            getCurrentAccount()
        )
    }

    init {
        MainActivity.bookmarksUpdatedEvent += ::bookmarksUpdated
        MainActivity.afterPluginsLoadedEvent += ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent += ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent += ::reloadHome
        MainActivity.reloadAccountEvent += ::reloadAccount
    }

    @Synchronized
    override fun onCleared() {
        repo = null
        deferredBanner = null
        onGoingLoad?.cancel()
        addJob?.cancel()
        MainActivity.bookmarksUpdatedEvent -= ::bookmarksUpdated
        MainActivity.afterPluginsLoadedEvent -= ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent -= ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent -= ::reloadHome
        MainActivity.reloadAccountEvent -= ::reloadAccount
        super.onCleared()
    }

    fun queryTextSubmit(query: String) {
        QuickSearchFragment.pushSearch(
            query,
            repo?.name?.let { arrayOf(it) })
    }

    fun queryTextChange(newText: String) {
        // do nothing
    }

    fun loadStoredData() {
        val list = EnumSet.noneOf(WatchType::class.java)
        DataStoreHelper.homeBookmarkedList.map { WatchType.fromInternalId(it) }.let {
            list.addAll(it)
        }
        loadStoredData(list)
    }

    fun reloadStored() {
        loadResumeWatching()
        loadStoredData()
    }

    fun click(load: LoadClickCallback) {
        loadResult(load.response.url, load.response.apiName, load.response.name, load.action)
    }

    // only save the key if it is from UI, as we don't want internal functions changing the setting
    fun loadAndCancel(
        preferredApiName: String?,
        forceReload: Boolean = true,
        fromUI: Boolean = false
    ) =
        ioSafe {
            val name = preferredApiName?.takeIf { it.isNotBlank() } ?: noneApi.name
            val api = when (name) {
                noneApi.name -> noneApi
                randomApi.name -> context?.filterProviderByPreferredMedia()?.randomOrNull() ?: noneApi
                else -> getApiFromNameNull(name)
            }?.takeIf { it === noneApi || com.lagradost.desktop.core.Kids.allows(it) }
            if (api != null) {
                if (fromUI) DataStoreHelper.currentHomePage = api.name
                startHome(api.name, api, forceReload)
            } else {
                // A missing provider may still be loading. If the user explicitly picked it while extensions are still loading,
                // save the choice and prioritize loading its plugin immediately.
                val finished = PluginManager.loadedOnlinePlugins || PluginManager.isSafeMode()
                if (fromUI && !finished && name != noneApi.name && name != randomApi.name) {
                    DataStoreHelper.currentHomePage = name
                    context?.let { ctx -> ioSafe { PluginManager.prioritizePluginByName(ctx, name) } }
                }
                startHome(name, if (finished) noneApi else null, forceReload)
            }
            reloadAccount()
        }
}