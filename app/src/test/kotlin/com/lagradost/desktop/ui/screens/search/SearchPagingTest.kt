package com.lagradost.desktop.ui.screens.search

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.ui.search.SearchViewModel
import com.lagradost.desktop.core.VmScope
import com.lagradost.desktop.runtime.AndroidRuntime
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchPagingTest {
    @Test
    fun latePageCannotReplaceOrBlockTheNewSearch() = runBlocking {
        val oldDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        val dir = Files.createTempDirectory("search-page").toFile()
        val scope = VmScope()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val provider = object : MainAPI() {
            override var name = "Paging-" + System.nanoTime()
            override var mainUrl = "https://example.invalid"
            override suspend fun search(query: String, page: Int): SearchResponseList {
                if (query == "before" && page == 2) {
                    started.complete(Unit)
                    release.await()
                }
                // The second page deliberately repeats one record.
                return newSearchResponseList((1..page).map { newMovieSearchResponse("$query-$it", "/$query/$it") }, page == 1)
            }
        }
        try {
            AndroidRuntime.init(dir)
            if (runCatching { AndroidRuntime.context }.isFailure) AndroidRuntime.startApplication(android.app.Application())
            APIHolder.addPluginMapping(provider)
            val vm = scope.get<SearchViewModel>()
            suspend fun search(query: String) {
                vm.searchAndCancel(query, setOf(provider.name))
                while (vm.currentSearch.value?.get(provider.name)?.list?.firstOrNull()?.name != "$query-1" ||
                    vm.searchResponse.value !is Resource.Success) delay(10)
            }
            withTimeout(8_000) {
                search("before")
                val old = async { vm.expandAndReturn(provider.name, "before") }
                started.await()
                search("after")
                val firstSnapshot = vm.currentSearch.value!!.getValue(provider.name)
                val page = vm.expandAndReturn(provider.name, "after")
                assertEquals(listOf("after-1", "after-2"), page?.list?.list?.map { it.name })
                assertEquals(1, firstSnapshot.currentPage)
                assertTrue(firstSnapshot.hasNext)
                release.complete(Unit)
                assertNull(old.await())
                while (vm.currentSearch.value?.get(provider.name)?.currentPage != 2) delay(10)
                assertEquals("after-2", vm.currentSearch.value!!.getValue(provider.name).list.last().name)
                vm.clearSearch()
                assertNull(vm.lastQuery)
                assertNull(vm.expandAndReturn(provider.name, "after"))
            }
        } finally {
            release.complete(Unit)
            scope.clear()
            APIHolder.removePluginMapping(provider)
            oldDir?.let { AndroidRuntime.init(it) }
            dir.deleteRecursively()
        }
    }
}
