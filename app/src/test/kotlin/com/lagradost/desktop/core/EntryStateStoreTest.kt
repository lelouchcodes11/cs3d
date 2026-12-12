package com.lagradost.desktop.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.ui.library.LibraryViewModel
import com.lagradost.cloudstream3.ui.library.ListSorting
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.screens.common.SectionPage
import com.lagradost.desktop.ui.shell.LocalWarmup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EntryStateStoreTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        setStack(Route.Home)
    }

    @After
    fun tearDown() {
        setStack(Route.Home)
    }

    private fun flushEdt() {
        repeat(4) { EventQueue.invokeAndWait {} }
    }

    private fun setStack(vararg routes: Route) {
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
    }

    private fun card(index: Int): SearchResponse = SyncAPI.LibraryItem(
        name = "Title $index",
        url = "https://example.invalid/title/$index",
        syncId = "id-$index",
        episodesCompleted = null,
        episodesTotal = null,
        personalRating = null,
        lastUpdatedUnixTime = null,
        apiName = "TestExt",
        type = TvType.Movie,
        posterUrl = null,
        posterHeaders = null,
        quality = null,
        releaseDate = null,
        id = index,
    )

    @Test
    fun rememberEntryStatePersistsAcrossReentryAndIsolatesEntries() {
        val entryA = Entry(Route.History)
        val entryB = Entry(Route.History)
        var activeEntry by mutableStateOf(entryA)
        var observed by mutableStateOf(-1)
        var setter: ((Int) -> Unit)? = null

        compose.setContent {
            CompositionLocalProvider(LocalNavEntry provides activeEntry) {
                var value by rememberEntryState("counter") { mutableStateOf(0) }
                observed = value
                setter = { value = it }
            }
        }
        compose.waitForIdle()
        assertEquals(0, observed)

        setter!!.invoke(42)
        compose.waitForIdle()
        assertEquals(42, observed)

        // Switch to entryB: entryA leaves composition, entryB starts fresh
        activeEntry = entryB
        compose.waitForIdle()
        assertEquals(0, observed)

        setter.invoke(99)
        compose.waitForIdle()
        assertEquals(99, observed)

        // Return to entryA: state is restored from entryA.uiState
        activeEntry = entryA
        compose.waitForIdle()
        assertEquals(42, observed)
    }

    @Test
    fun warmupDoesNotReadOrMutateActiveEntryState() {
        val liveEntry = Entry(Route.Search())
        val liveState = liveEntry.uiState.getOrPut("search:draft") { mutableStateOf("live-query") }
        var warmupObserved = ""

        compose.setContent {
            CompositionLocalProvider(
                LocalNavEntry provides liveEntry,
                LocalWarmup provides true,
            ) {
                var draft by rememberEntryState("search:draft") { mutableStateOf("warmup-default") }
                var extra by rememberEntryState("warmup:only") { mutableStateOf("should-not-store") }
                warmupObserved = draft
                if (draft == "warmup-default") {
                    draft = "mutated-during-warmup"
                    extra = "changed"
                }
            }
        }
        compose.waitForIdle()

        assertEquals("live-query", liveState.value)
        assertFalse("warmup:only" in liveEntry.uiState)
        assertTrue(warmupObserved == "warmup-default" || warmupObserved == "mutated-during-warmup")
    }

    @Test
    fun navigatorClearsEntryUiStateOnBackGoTabResetSearchReplaceAndCapEviction() {
        // 1. Back pop
        setStack(Route.Home)
        Navigator.go(Route.History)
        flushEdt()
        val historyEntry = Navigator.current
        historyEntry.uiState.getOrPut("history:query") { mutableStateOf("cowboy") }
        assertEquals(1, historyEntry.uiState.size)
        assertTrue(Navigator.back())
        flushEdt()
        assertEquals(0, historyEntry.uiState.size)

        // 2. goTab pops child entries above tab root
        Navigator.go(Route.Details("https://example.invalid/1", "TestExt", "One"))
        flushEdt()
        val detailsEntry = Navigator.current
        detailsEntry.uiState.getOrPut("details:tab") { mutableStateOf("Cast") }
        assertEquals(1, detailsEntry.uiState.size)
        Navigator.goTab(Tab.Home)
        flushEdt()
        assertEquals(0, detailsEntry.uiState.size)

        // 3. Search replacement
        Navigator.go(Route.Search(query = "first"))
        flushEdt()
        val firstSearch = Navigator.current
        firstSearch.uiState.getOrPut("search:merged") { mutableStateOf(true) }
        assertEquals(1, firstSearch.uiState.size)
        Navigator.go(Route.Search(query = "second"))
        flushEdt()
        assertEquals(0, firstSearch.uiState.size)

        // 4. Reset clears all stacked entries
        val secondSearch = Navigator.current
        secondSearch.uiState.getOrPut("search:merged") { mutableStateOf(true) }
        Navigator.reset(Route.Home)
        flushEdt()
        assertEquals(0, secondSearch.uiState.size)

        // 5. 40-entry stack cap eviction frees paginated SearchResponse list
        val evictedCandidate: Entry
        Navigator.go(Route.Section("Evicted", listOf(card(1))))
        flushEdt()
        evictedCandidate = Navigator.current
        evictedCandidate.uiState.getOrPut("section:items") { mutableStateOf(List(20) { card(it) }) }
        assertTrue("section:items" in evictedCandidate.uiState)

        for (i in 1..40) {
            Navigator.go(Route.Details("https://example.invalid/d/$i", "TestExt", "D$i"))
        }
        flushEdt()
        assertEquals(40, Navigator.stack.size)
        assertEquals(0, evictedCandidate.uiState.size)
        assertFalse("section:items" in evictedCandidate.uiState)
    }

    @Test
    fun sectionPageRestoresPaginatedItemsAndResetsTransientLoadingOnBack() {
        val page1 = (1..4).map { card(it) }
        val page2 = (1..8).map { card(it) }
        val page3 = (1..12).map { card(it) }
        val calls = AtomicInteger(0)
        val page3Gate = CompletableDeferred<Unit>()
        val route = Route.Section(
            title = "Popular",
            items = page1,
            more = {
                when (calls.incrementAndGet()) {
                    1 -> page2 to true
                    2 -> {
                        // Suspended until cancelled (simulating navigating away mid-load)
                        page3Gate.await()
                        page3 to false
                    }
                    else -> page3 to false
                }
            },
        )
        val sectionEntry = Entry(route)
        val childEntry = Entry(Route.Details("https://example.invalid/title/1", "TestExt", "Title 1"))
        var current by mutableStateOf(sectionEntry)

        compose.setContent {
            val holder = rememberSaveableStateHolder()
            FluentTheme {
                holder.SaveableStateProvider(current.id) {
                    CompositionLocalProvider(LocalNavEntry provides current) {
                        if (current === sectionEntry) {
                            Box(Modifier.size(800.dp, 600.dp)) {
                                SectionPage(route)
                            }
                        } else {
                            Box(Modifier.size(800.dp, 600.dp))
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        // Page 2 should have been fetched automatically since all 4 items fit on screen
        compose.onNodeWithText("8+ titles").assertIsDisplayed()

        // Navigate away while page 3 request is in-flight (or pending)
        current = childEntry
        compose.waitForIdle()

        // Return via Back: page 2 items are still restored, and transient loading flag reset so page 3 loads cleanly
        current = sectionEntry
        compose.waitForIdle()
        compose.onNodeWithText("12 titles").assertIsDisplayed()
        assertTrue(calls.get() >= 2, "Expected interrupted pagination to resume cleanly on Back")
    }

    @Test
    fun downloadsHeaderAndChildListStatesStayIndependentAcrossSaveableReentry() {
        val downloadsEntry = Entry(Route.Downloads)
        val otherEntry = Entry(Route.Details("https://example.invalid/d", "TestExt", "D"))
        var current by mutableStateOf(downloadsEntry)
        var folderOpen by mutableStateOf(false)
        var lastHeaderIndex = -1
        var lastChildIndex = -1
        var scrollAction: ((Int) -> Unit)? = null

        compose.setContent {
            val holder = rememberSaveableStateHolder()
            holder.SaveableStateProvider(current.id) {
                CompositionLocalProvider(LocalNavEntry provides current) {
                    if (current === downloadsEntry) {
                        val headerListState = rememberLazyListState()
                        val childListState = rememberLazyListState()
                        val listState = if (!folderOpen) headerListState else childListState
                        val scope = rememberCoroutineScope()
                        lastHeaderIndex = headerListState.firstVisibleItemIndex
                        lastChildIndex = childListState.firstVisibleItemIndex
                        scrollAction = { idx -> scope.launch { listState.scrollToItem(idx) } }
                        LazyColumn(Modifier.size(300.dp, 200.dp), state = listState) {
                            items((0 until 40).toList(), key = { it }) { i ->
                                Box(Modifier.height(40.dp))
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize())
                    }
                }
            }
        }
        compose.waitForIdle()

        // Scroll header list to index 12
        scrollAction!!.invoke(12)
        compose.waitForIdle()
        assertEquals(12, lastHeaderIndex)

        // Open child folder and scroll child list to index 25
        folderOpen = true
        compose.waitForIdle()
        scrollAction.invoke(25)
        compose.waitForIdle()
        assertEquals(25, lastChildIndex)
        assertEquals(12, lastHeaderIndex)

        // Navigate away and come back
        current = otherEntry
        compose.waitForIdle()
        current = downloadsEntry
        compose.waitForIdle()
        assertEquals(25, lastChildIndex)

        // Close folder back to header list: header scroll offset is preserved without leaking child offset
        folderOpen = false
        compose.waitForIdle()
        assertEquals(12, lastHeaderIndex)
    }

    @Test
    fun libraryRankingPreservesFuzzyScoresAndStableTies() {
        val names = listOf("NARUTO", "One Piece", "Naruto", "Naru", "Another", "Náruto", "Naruto II", "ナルト")
        val items = names.mapIndexed { index, name ->
            SyncAPI.LibraryItem(name, "https://example.invalid/$index", "$index", null, null, null, null, "Local", null, null, null, null, null)
        }
        for (query in listOf("nAruTO", "", "ナ", "narto", "one piece")) {
            val expected = items.sortedByDescending {
                com.lagradost.cloudstream3.utils.Levenshtein.partialRatio(query.lowercase(), it.name.lowercase())
            }
            val page = SyncAPI.Page(txt("Watching"), items)
            page.sort(ListSorting.Query, query)
            assertEquals(expected, page.items)
        }
    }

    @Test
    fun libraryViewModelTracksActiveQueryAndClearsOnSortReset() {
        val vm = LibraryViewModel()
        val items = listOf(
            SyncAPI.LibraryItem("Zeta", "https://example.invalid/z", "z", null, null, null, null, "Local", null, null, null, null, null),
            SyncAPI.LibraryItem("Alpha", "https://example.invalid/a", "a", null, null, null, null, "Local", null, null, null, null, null),
            SyncAPI.LibraryItem("Naruto", "https://example.invalid/n", "n", null, null, null, null, "Local", null, null, null, null, null),
        )
        val pagesField = LibraryViewModel::class.java.getDeclaredField("_pages").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val mutablePages = pagesField.get(vm) as androidx.lifecycle.MutableLiveData<Resource<List<SyncAPI.Page>>>
        EventQueue.invokeAndWait {
            mutablePages.value = Resource.Success(listOf(SyncAPI.Page(txt("Watching"), items)))
        }

        kotlinx.coroutines.runBlocking {
            val stale = List(12) { vm.sort(ListSorting.Query, "alpha$it") }
            vm.sort(ListSorting.Query, "naruto").join()
            stale.forEach { it.join() }
        }
        flushEdt()
        assertEquals("naruto", vm.activeQuery)
        val afterQuery = (vm.pages.value as Resource.Success).value.first().items.map { it.name }
        assertEquals("Naruto", afterQuery.first())

        kotlinx.coroutines.runBlocking { vm.sort(ListSorting.AlphabeticalA, null).join() }
        flushEdt()
        assertNull(vm.activeQuery)
        val afterClear = (vm.pages.value as Resource.Success).value.first().items.map { it.name }
        assertEquals(listOf("Alpha", "Naruto", "Zeta"), afterClear)
    }

    @Test
    fun produceEntryStateCachesAcrossReentryAndPreservesLazyListScroll() {
        val entryA = Entry(Route.Person(1, "Ada", null))
        val entryB = Entry(Route.Details("https://example.invalid/1", "TestExt", "Film"))
        var current by mutableStateOf(entryA)
        val calls = AtomicInteger(0)
        val observedValuesOnReentry = mutableListOf<List<Int>?>()
        var trackingReentry = false
        var lastScrollIndex = -1
        var scrollAction: ((Int) -> Unit)? = null

        compose.setContent {
            val holder = rememberSaveableStateHolder()
            holder.SaveableStateProvider(current.id) {
                CompositionLocalProvider(LocalNavEntry provides current) {
                    if (current === entryA) {
                        val items by produceEntryState<List<Int>?>("test:items", null, 1) {
                            calls.incrementAndGet()
                            value = (0 until 40).toList()
                        }
                        if (trackingReentry) observedValuesOnReentry.add(items)
                        val listState = rememberLazyListState()
                        val scope = rememberCoroutineScope()
                        lastScrollIndex = listState.firstVisibleItemIndex
                        scrollAction = { idx -> scope.launch { listState.scrollToItem(idx) } }
                        if (items != null) {
                            LazyColumn(Modifier.size(300.dp, 200.dp), state = listState) {
                                items(items!!, key = { it }) {
                                    Box(Modifier.height(40.dp))
                                }
                            }
                        } else {
                            Box(Modifier.size(300.dp, 200.dp))
                        }
                    } else {
                        Box(Modifier.fillMaxSize())
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, calls.get())

        // Scroll down to item 15
        scrollAction!!.invoke(15)
        compose.waitForIdle()
        assertEquals(15, lastScrollIndex)

        // Navigate away (disposes entryA's composition)
        current = entryB
        compose.waitForIdle()

        // Return via Back: frame 1 must already have the retained list (no null flash) and keep scroll index 15
        trackingReentry = true
        current = entryA
        compose.waitForIdle()
        assertEquals(1, calls.get(), "Expected produceEntryState to skip reloading on Back when keys match")
        assertTrue(observedValuesOnReentry.isNotEmpty())
        assertTrue(observedValuesOnReentry.all { it != null && it.size == 40 }, "Expected no null loading flash on Back re-entry")
        assertEquals(15, lastScrollIndex, "Expected LazyListState scroll position to survive Back without clamping")
    }

    @Test
    fun produceEntryStateReloadsWhenKeysChangeAndUpdatesRetainedValue() {
        val entryA = Entry(Route.FullCast("Show", 10, false, listOf(1, 2), null))
        val entryB = Entry(Route.Person(2, "Bob", null))
        var current by mutableStateOf(entryA)
        var season by mutableStateOf<Int?>(1)
        var tries by mutableStateOf(0)
        val calls = AtomicInteger(0)
        var observed: String? = null

        compose.setContent {
            CompositionLocalProvider(LocalNavEntry provides current) {
                if (current === entryA) {
                    val data by produceEntryState<String?>("test:credits", null, season, tries) {
                        val n = calls.incrementAndGet()
                        value = "s=$season,t=$tries,c=$n"
                    }
                    observed = data
                }
            }
        }
        compose.waitForIdle()
        assertEquals("s=1,t=0,c=1", observed)
        assertEquals(1, calls.get())

        // Changing season invalidates key and reloads
        season = 2
        compose.waitForIdle()
        assertEquals("s=2,t=0,c=2", observed)
        assertEquals(2, calls.get())

        // Navigate away and back with unchanged keys: retained value restored without reload
        current = entryB
        compose.waitForIdle()
        current = entryA
        compose.waitForIdle()
        assertEquals("s=2,t=0,c=2", observed)
        assertEquals(2, calls.get())

        // Incrementing tries invalidates key and reloads
        tries = 1
        compose.waitForIdle()
        assertEquals("s=2,t=1,c=3", observed)
        assertEquals(3, calls.get())
    }

    @Test
    fun produceEntryStateRetriesInterruptedLoadOnReentry() {
        val entryA = Entry(Route.Schedule)
        val entryB = Entry(Route.Details("https://example.invalid/2", "TestExt", "Two"))
        var current by mutableStateOf(entryA)
        val calls = AtomicInteger(0)
        val firstCallGate = CompletableDeferred<Unit>()
        var observed: String? = null

        compose.setContent {
            CompositionLocalProvider(LocalNavEntry provides current) {
                if (current === entryA) {
                    val data by produceEntryState<String?>("test:schedule", null, "week1") {
                        val attempt = calls.incrementAndGet()
                        if (attempt == 1) {
                            firstCallGate.await()
                        }
                        value = "loaded-attempt-$attempt"
                    }
                    observed = data
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, calls.get())
        assertNull(observed)

        // Leave while first load is still suspended
        current = entryB
        compose.waitForIdle()

        // Return: incomplete load must re-run and complete
        current = entryA
        compose.waitForIdle()
        assertEquals(2, calls.get())
        assertEquals("loaded-attempt-2", observed)

        // Subsequent leave and return: completed load is now cached
        current = entryB
        compose.waitForIdle()
        current = entryA
        compose.waitForIdle()
        assertEquals(2, calls.get())
        assertEquals("loaded-attempt-2", observed)
    }

    @Test
    fun produceEntryStateBypassesEntryStateDuringWarmup() {
        val liveEntry = Entry(Route.Person(99, "Live", null))
        var warming by mutableStateOf(false)
        val liveCalls = AtomicInteger(0)
        val warmupCalls = AtomicInteger(0)
        var observedLive: String? = null
        var observedWarmup: String? = null

        compose.setContent {
            CompositionLocalProvider(
                LocalNavEntry provides liveEntry,
                LocalWarmup provides warming,
            ) {
                if (!warming) {
                    val data by produceEntryState<String?>("person:loaded", null, 99) {
                        liveCalls.incrementAndGet()
                        value = "live-person"
                    }
                    observedLive = data
                } else {
                    val data by produceEntryState<String?>("person:loaded", null, 99) {
                        warmupCalls.incrementAndGet()
                        value = "warmup-person"
                    }
                    val extra by produceEntryState<String?>("warmup:asyncOnly", null, 99) {
                        value = "should-not-store"
                    }
                    observedWarmup = "$data|$extra"
                }
            }
        }
        compose.waitForIdle()
        assertEquals("live-person", observedLive)
        assertEquals(1, liveCalls.get())
        assertTrue("person:loaded" in liveEntry.uiState)

        // Warmup runs isolated without reading or mutating liveEntry.uiState
        warming = true
        compose.waitForIdle()
        assertEquals(1, warmupCalls.get())
        assertEquals("warmup-person|should-not-store", observedWarmup)
        assertFalse("warmup:asyncOnly" in liveEntry.uiState)

        // Returning to live composition still has original live value without reloading
        warming = false
        compose.waitForIdle()
        assertEquals("live-person", observedLive)
        assertEquals(1, liveCalls.get())
    }

    @Test
    fun produceEntryStateClearedWhenEntryPopsFromNavigator() {
        setStack(Route.Home)
        Navigator.go(Route.Person(7, "Popped", null))
        flushEdt()
        val personEntry = Navigator.current

        compose.setContent {
            CompositionLocalProvider(LocalNavEntry provides personEntry) {
                produceEntryState<String?>("person:loaded", null, 7) {
                    value = "person-7"
                }
            }
        }
        compose.waitForIdle()
        assertTrue("person:loaded" in personEntry.uiState)

        assertTrue(Navigator.back())
        flushEdt()
        assertFalse("person:loaded" in personEntry.uiState)
        assertEquals(0, personEntry.uiState.size)
    }
}
