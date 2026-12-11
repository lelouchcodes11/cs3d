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

        vm.sort(ListSorting.Query, "naruto")
        Thread.sleep(150)
        flushEdt()
        assertEquals("naruto", vm.activeQuery)
        val afterQuery = (vm.pages.value as Resource.Success).value.first().items.map { it.name }
        assertEquals("Naruto", afterQuery.first())

        vm.sort(ListSorting.AlphabeticalA, null)
        Thread.sleep(150)
        flushEdt()
        assertNull(vm.activeQuery)
        val afterClear = (vm.pages.value as Resource.Success).value.first().items.map { it.name }
        assertEquals(listOf("Alpha", "Naruto", "Zeta"), afterClear)
    }
}
