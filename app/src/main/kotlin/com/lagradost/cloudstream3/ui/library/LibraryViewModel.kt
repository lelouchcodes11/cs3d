package com.lagradost.cloudstream3.ui.library

import androidx.annotation.StringRes
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.throwAbleToResource
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

enum class ListSorting(@StringRes val stringRes: Int) {
    Query(R.string.none),
    RatingHigh(R.string.sort_rating_desc),
    RatingLow(R.string.sort_rating_asc),
    UpdatedNew(R.string.sort_updated_new),
    UpdatedOld(R.string.sort_updated_old),
    AlphabeticalA(R.string.sort_alphabetical_a),
    AlphabeticalZ(R.string.sort_alphabetical_z),
    ReleaseDateNew(R.string.sort_release_date_new),
    ReleaseDateOld(R.string.sort_release_date_old),
}

const val LAST_SYNC_API_KEY = "last_sync_api"

class LibraryViewModel : ViewModel() {
    fun switchPage(page: Int) {
        _currentPage.postValue(page)
    }

    private val _currentPage: MutableLiveData<Int> = MutableLiveData(0)
    val currentPage: LiveData<Int> = _currentPage

    private val _pages: MutableLiveData<Resource<List<SyncAPI.Page>>> = MutableLiveData(null)
    val pages: LiveData<Resource<List<SyncAPI.Page>>> = _pages

    private val _currentApiName: MutableLiveData<String> = MutableLiveData("")
    val currentApiName: LiveData<String> = _currentApiName

    private val availableSyncApis
        get() = AccountManager.syncApis.filter { it.isAvailable }

    var currentSyncApi = availableSyncApis.let { allApis ->
        val lastSelection = getKey<String>("$currentAccount/$LAST_SYNC_API_KEY")
        allApis.firstOrNull { it.name == lastSelection } ?: allApis.firstOrNull()
    }
        private set(value) {
            field = value
            setKey("$currentAccount/$LAST_SYNC_API_KEY", field?.name)
        }

    val availableApiNames: List<String>
        get() = availableSyncApis.map { it.name }

    var sortingMethods = emptyList<ListSorting>()
        private set

    var currentSortingMethod: ListSorting? = sortingMethods.firstOrNull()
        private set

    var activeQuery: String? = null
        private set

    fun switchList(name: String) {
        // desktop: a list that is gone (an account signed out meanwhile, a saved choice from before) is ignored: indexOf gave -1 and the page crashed
        currentSyncApi = availableSyncApis.firstOrNull { it.name == name } ?: return
        reloadPages(true)
    }

    private var sortJob: Job? = null
    private var loadJob: Job? = null

    // LiveData.postValue is asynchronous. A keystroke after a source change must
    // see the new loading state even if the EDT still displays the previous list.
    private var latestPages: Resource<List<SyncAPI.Page>>? = null

    private fun postPages(value: Resource<List<SyncAPI.Page>>) {
        latestPages = value
        _pages.postValue(value)
    }

    @Synchronized
    fun sort(method: ListSorting, query: String? = null): Job {
        sortJob?.cancel()
        val source = (latestPages ?: _pages.value) as? Resource.Success
        return ioSafe {
            val sorted = (source ?: return@ioSafe).value.map { page ->
                ensureActive()
                page.copy().also { it.sortWithCancellation(method, query) { ensureActive() } }
            }
            // A new query, source switch or refresh invalidates a computation already in flight.
            synchronized(this@LibraryViewModel) {
                ensureActive()
                publish(method, query, sorted)
            }
        }.also { sortJob = it }
    }

    private fun publish(method: ListSorting, query: String?, sorted: List<SyncAPI.Page>) {
        // desktop: typing in the library's search box orders the titles by closeness to the words; that is not a sort order the viewer
        // picked. It replaced theirs ("A-Z" became "None", remembered after a restart) and clearing the box left the search's order.
        if (method != ListSorting.Query || query == null) {
            currentSortingMethod = method
            DataStoreHelper.librarySortingMode = method.ordinal
        }
        activeQuery = if (method == ListSorting.Query) query?.takeIf { it.isNotBlank() } else null

        postPages(Resource.Success(sorted))
    }

    // desktop: each load is numbered; only the newest one may fill the page. Switching from a slow AniList to the local list showed
    // the local list, then AniList's late answer replaced it while the switcher still said "Local".
    private val loadGeneration = java.util.concurrent.atomic.AtomicInteger()

    @Synchronized
    fun reloadPages(forceReload: Boolean) {
        // Reopening the screen can reuse an in-flight fetch or the latest snapshot.
        if (!forceReload) {
            if (loadJob?.isActive == true) return
            if ((latestPages as? Resource.Success)?.value?.isNotEmpty() == true &&
                currentSyncApi?.requireLibraryRefresh != true
            ) return
        }

        val repo = currentSyncApi ?: return
        val generation = loadGeneration.incrementAndGet()
        sortJob?.cancel()
        _currentApiName.postValue(repo.name)
        postPages(Resource.Loading())
        loadJob = ioSafe {
            val result = repo.library()
            if (generation != loadGeneration.get()) return@ioSafe
            val library = result.getOrNull()
            if (library == null) {
                val failure = result.exceptionOrNull()?.let { throwAbleToResource(it) }
                    ?: Resource.Failure(false, "Unable to fetch library")
                synchronized(this@LibraryViewModel) {
                    if (generation == loadGeneration.get()) postPages(failure)
                }
                return@ioSafe
            }

            val method = ListSorting.entries.getOrNull(DataStoreHelper.librarySortingMode)
                ?.takeIf { it in library.supportedListSorting } ?: ListSorting.Query
            val sorted = library.allLibraryLists.map {
                if (generation != loadGeneration.get()) return@ioSafe
                SyncAPI.Page(it.name, it.items).apply { sort(method) }
            }
            synchronized(this@LibraryViewModel) {
                if (generation != loadGeneration.get()) return@ioSafe
                sortingMethods = library.supportedListSorting.toList()
                repo.requireLibraryRefresh = false
                publish(method, null, sorted)
            }
        }
    }

    init {
        MainActivity.reloadLibraryEvent += ::reloadPages
    }

    @Synchronized
    override fun onCleared() {
        loadGeneration.incrementAndGet()
        loadJob?.cancel()
        sortJob?.cancel()
        MainActivity.reloadLibraryEvent -= ::reloadPages
        super.onCleared()
    }
}
