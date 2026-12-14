package com.lagradost.cloudstream3.ui.search

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext


data class ExpandableSearchList(
    var list: List<SearchResponse>, var currentPage: Int, var hasNext: Boolean,
)

const val SEARCH_HISTORY_KEY = "search_history"

class SearchViewModel : ViewModel() {
    private val _searchResponse: MutableLiveData<Resource<ExpandableSearchList>> =
        MutableLiveData()
    val searchResponse: LiveData<Resource<ExpandableSearchList>> get() = _searchResponse

    private val _currentSearch: MutableLiveData<Map<String, ExpandableSearchList>> =
        MutableLiveData()
    val currentSearch: LiveData<Map<String, ExpandableSearchList>> get() = _currentSearch

    private val _currentHistory: MutableLiveData<List<SearchHistoryItem>> = MutableLiveData()
    val currentHistory: LiveData<List<SearchHistoryItem>> get() = _currentHistory

    private val _searchSuggestions: MutableLiveData<List<String>> = MutableLiveData()
    val searchSuggestions: LiveData<List<String>> get() = _searchSuggestions

    // desktop: which extensions are still searching (the page shows each extension as soon as it answers)
    data class SearchProgress(val pending: List<String>, val total: Int)

    private val _progress: MutableLiveData<SearchProgress> = MutableLiveData(SearchProgress(emptyList(), 0))
    val progress: LiveData<SearchProgress> get() = _progress

    private var suggestionJob: Job? = null

    @Volatile private var repos = apis.withLock { apis.map { APIRepository(it) } }

    /** desktop: the error of a host name that does not resolve: throwAbleToResource's text for an UnknownHostException, or the message itself (as the extension sandbox passes it on) */
    internal fun noSuchHost(error: String): Boolean = listOf("Cannot connect to server, try again later.", "No such host is known", "UnknownHostException", "Unable to resolve host", "nodename nor servname")
        .any { error.contains(it, ignoreCase = true) }

    /**
     * desktop: also stops the search that is running. The page clears the results when its query is empty or one letter, and a search still
     * running then filled them in again: the results of the earlier query showed under the new one.
     */
    @Synchronized
    fun clearSearch() {
        synchronized(expandableSearches) {
            currentSearchIndex++
            onGoingSearch?.cancel()
            clearResults()
        }
    }

    private fun clearResults() {
        _searchResponse.postValue(Resource.Success(ExpandableSearchList(emptyList(), 0, false)))
        _currentSearch.postValue(emptyMap())
        _progress.postValue(SearchProgress(emptyList(), 0))
        expandableSearches.clear()
        lastQuery = null
    }

    // Called under expandableSearches so snapshots are posted in completion order.
    // Keep the item lists shared until a provider replaces its page.
    private fun publishSearches() {
        _currentSearch.postValue(expandableSearches.mapValues { it.value.copy() })
    }

    @Volatile var lastQuery: String? = null

    /** Save which providers can searched again and which search result page they are on.
     * Maps provider name to search list.
     * @see [HomeViewModel.expandable] */
    private val expandableSearches: MutableMap<String, ExpandableSearchList> = mutableMapOf()

    @Volatile private var currentSearchIndex = 0
    private var onGoingSearch: Job? = null

    fun reloadRepos() {
        repos = apis.withLock { apis.map { APIRepository(it) } }
    }

    // desktop: the native Search page never called reloadRepos (the Android fragment does, on creation and after plugins load), so a
    // search made after this view model was created while extensions were still loading only asked those. Follows the loaded
    // extensions now; rebuilt only when they changed because every APIRepository registers a listener.
    private fun refreshRepos() {
        val current = apis.withLock { apis.toList() }
        val previous = repos
        if (current.size != previous.size || current.indices.any { current[it] !== previous[it].api }) {
            repos = current.map { APIRepository(it) }
        }
    }

    @Synchronized
    fun searchAndCancel(
        query: String,
        providersActive: Set<String> = setOf(),
        ignoreSettings: Boolean = false,
        isQuickSearch: Boolean = false,
    ) {
        val index = synchronized(expandableSearches) {
            onGoingSearch?.cancel()
            lastQuery = null
            ++currentSearchIndex
        }
        onGoingSearch = search(query, providersActive, ignoreSettings, isQuickSearch, index)
    }

    private var historyJob: Job? = null

    @Synchronized
    fun updateHistory(): Job {
        historyJob?.cancel()
        val account = currentAccount
        return ioSafe {
            val items = getKeys("$account/$SEARCH_HISTORY_KEY")?.mapNotNull {
                if (!isActive) return@ioSafe
                getKey<SearchHistoryItem>(it)
            }?.sortedByDescending { it.searchedAt } ?: emptyList()
            synchronized(this@SearchViewModel) {
                if (isActive && account == currentAccount) _currentHistory.postValue(items)
            }
        }.also { historyJob = it }
    }

    /**
     * Fetches search suggestions with debouncing.
     * Waits 300ms before making the API call to avoid too many requests.
     * 
     * @param query The search query to get suggestions for
     */
    fun fetchSuggestions(query: String) {
        suggestionJob?.cancel()
        
        if (query.isBlank() || query.length < 2) {
            _searchSuggestions.postValue(emptyList())
            return
        }
        
        suggestionJob = ioSafe {
            delay(300) // Debounce
            val suggestions = SearchSuggestionApi.getSuggestions(query)
            // desktop: getSuggestions answers a cancelled request too (with nothing, or with what came late): only the newest text is shown
            if (!isActive) return@ioSafe
            _searchSuggestions.postValue(suggestions)
        }
    }

    /**
     * Clears the current search suggestions.
     */
    fun clearSuggestions() {
        suggestionJob?.cancel()
        _searchSuggestions.postValue(emptyList())
    }

    private val expanding = mutableSetOf<Pair<Int, String>>()

    // A slow page from a previous query must neither block nor append to its replacement.
    suspend fun expandAndReturn(name: String, forQuery: String? = null): HomeViewModel.ExpandableHomepageList? {
        val query: String
        val repo: APIRepository
        val current: ExpandableSearchList
        val key: Pair<Int, String>
        synchronized(expandableSearches) {
            query = lastQuery ?: return null
            if (forQuery != null && forQuery != query) return null
            current = expandableSearches[name] ?: return null
            repo = repos.firstOrNull { it.name == name } ?: return null
            key = currentSearchIndex to name
            if (!expanding.add(key)) return null
        }
        try {
            debugAssert({ !current.hasNext }) { "Expand called when not needed" }
            val page = current.currentPage + 1
            val next = repo.search(query, page)
            val updated = if (next is Resource.Success) {
                val seen = HashSet<String>()
                val items = buildList(current.list.size + next.value.items.size) {
                    for (item in current.list) if (seen.add(item.url)) add(item)
                    for (item in next.value.items) if (seen.add(item.url)) add(item)
                }
                ExpandableSearchList(items, page, next.value.hasNext)
            } else current.copy(hasNext = false)

            synchronized(expandableSearches) {
                if (key.first != currentSearchIndex || expandableSearches[name] !== current) return null
                expandableSearches[name] = updated
                _searchResponse.postValue(Resource.Success(bundleSearch(expandableSearches)))
                publishSearches()
            }
            return HomeViewModel.ExpandableHomepageList(
                HomePageList(name, updated.list), updated.currentPage, updated.hasNext,
            )
        } finally {
            synchronized(expandableSearches) { expanding.remove(key) }
        }
    }

    private fun bundleSearch(lists: MutableMap<String, ExpandableSearchList>): ExpandableSearchList {
        if (lists.size == 1) {
            return lists.values.first()
        }

        val list = ArrayList<SearchResponse>()
        val nestedList =
            lists.map { it.value.list }

        // I do it this way to move the relevant search results to the top
        var index = 0
        while (true) {
            var added = 0
            for (sublist in nestedList) {
                if (sublist.size > index) {
                    list.add(sublist[index])
                    added++
                }
            }
            if (added == 0) break
            index++
        }

        return ExpandableSearchList(list, 1, false)
    }

    private fun search(
        query: String,
        providersActive: Set<String>,
        ignoreSettings: Boolean,
        isQuickSearch: Boolean,
        currentIndex: Int,
    ) =
        viewModelScope.launchSafe {
            if (query.length <= 1) {
                synchronized(expandableSearches) {
                    if (currentIndex == currentSearchIndex) clearResults()
                }
                return@launchSafe
            }

            refreshRepos()
            val homeApi = com.lagradost.cloudstream3.utils.DataStoreHelper.currentHomePage
            val chosen = repos.filter { a ->
                (ignoreSettings || (providersActive.isEmpty() || providersActive.contains(a.name))) && (!isQuickSearch || a.hasQuickSearch) &&
                    com.lagradost.desktop.core.Kids.allows(a.api)
            }.sortedWith(
                // desktop: launch pinned extensions and the current Home source first so top results arrive fastest
                compareBy(
                    { com.lagradost.desktop.net.ExtensionPriority.rank(it.name) },
                    { if (it.name == homeApi) 0 else 1 },
                )
            )
            // desktop: every extension that answers is published at once, the ones still searching stay listed as pending
            val pending = LinkedHashSet(chosen.map { it.name })
            synchronized(expandableSearches) {
                if (currentIndex != currentSearchIndex) return@launchSafe
                expandableSearches.clear()
                _searchResponse.postValue(Resource.Loading())
                _currentSearch.postValue(emptyMap())
                _progress.postValue(SearchProgress(pending.toList(), chosen.size))
                lastQuery = query
            }

            withContext(Dispatchers.IO) { // This interrupts UI otherwise
                if (!isQuickSearch) {
                    val key = query.hashCode().toString()
                    setKey(
                        "$currentAccount/$SEARCH_HISTORY_KEY",
                        key,
                        SearchHistoryItem(
                            searchedAt = System.currentTimeMillis(),
                            searchText = query,
                            type = emptyList(), // TODO implement tv type
                            key = key,
                        )
                    )
                }

                // desktop: bound parallel search fan-out so pinned & Home providers are not starved by 40+ concurrent sockets,
                // and coalesce rapid provider completions (~100ms) while publishing the first non-empty hit immediately.
                val permits = kotlinx.coroutines.sync.Semaphore(10)
                var publishedFirstHit = false
                var lastPublishNs = 0L
                var dirtySearches = false
                var dirtyProgress = false
                chosen.amap { a -> // Parallel
                    permits.acquire()
                    val search = try {
                        val firstStartNs = System.nanoTime()
                        var res = if (isQuickSearch) a.quickSearch(query) else a.search(query, 1)
                        // desktop: retry once on fast transient failures (< 5 s); do not spend 30+ s retrying slow/dead hosts twice
                        val maxRetries = if (System.nanoTime() - firstStartNs >= 5_000_000_000L) 0 else 1
                        var attempt = 0
                        while (res is Resource.Failure && attempt < maxRetries && currentSearchIndex == currentIndex && !noSuchHost(res.errorString)) {
                            android.util.Log.w("SearchVM", "${a.name}: ${res.errorString.lineSequence().firstOrNull { it.isNotBlank() }?.take(160)}, retrying")
                            attempt++
                            kotlinx.coroutines.delay(600L)
                            res = if (isQuickSearch) a.quickSearch(query) else a.search(query, 1)
                        }
                        if (res is Resource.Failure) android.util.Log.w("SearchVM", "${a.name} failed: ${res.errorString.lineSequence().firstOrNull { it.isNotBlank() }?.take(200)}")
                        res
                    } finally {
                        permits.release()
                    }
                    // desktop: the check is made under the lock the next search clears the results with; made before it, an answer that came
                    // just as a new search started was put among the new query's results
                    synchronized(expandableSearches) {
                        if (currentSearchIndex != currentIndex) return@amap
                        var isFirstHit = false
                        if (search is Resource.Success && search.value.items.isNotEmpty()) {
                            val result = search.value
                            expandableSearches[a.name] = ExpandableSearchList(result.items, 1, result.hasNext)
                            dirtySearches = true
                            if (!publishedFirstHit) {
                                publishedFirstHit = true
                                isFirstHit = true
                            }
                        }
                        pending.remove(a.name)
                        dirtyProgress = true
                        val nowNs = System.nanoTime()
                        if (isFirstHit || pending.isEmpty() || nowNs - lastPublishNs >= 100_000_000L) {
                            if (dirtySearches) {
                                publishSearches()
                                dirtySearches = false
                            }
                            if (dirtyProgress) {
                                _progress.postValue(SearchProgress(pending.toList(), chosen.size))
                                dirtyProgress = false
                            }
                            lastPublishNs = nowNs
                        }
                    }
                }

                synchronized(expandableSearches) {
                    if (currentSearchIndex == currentIndex) {
                        if (dirtySearches) publishSearches()
                        if (dirtyProgress) _progress.postValue(SearchProgress(pending.toList(), chosen.size))
                        _searchResponse.postValue(Resource.Success(bundleSearch(expandableSearches)))
                    }
                }
            }
        }

    override fun onCleared() {
        historyJob?.cancel()
        suggestionJob?.cancel()
        super.onCleared()
    }
}
