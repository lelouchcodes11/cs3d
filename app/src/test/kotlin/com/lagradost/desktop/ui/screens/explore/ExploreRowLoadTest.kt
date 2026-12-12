package com.lagradost.desktop.ui.screens.explore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class ExploreRowLoadTest {
    @Test fun overlappingHeroAndShelfShareOneRequestThenAllowRefresh() = runBlocking {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val row = ExploreRow("Trending", null) {
            calls++
            release.await()
            emptyList()
        }
        val hero = async(start = CoroutineStart.UNDISPATCHED) { row.load() }
        val shelf = async(start = CoroutineStart.UNDISPATCHED) { row.load() }
        release.complete(Unit)
        assertEquals(hero.await(), shelf.await())
        assertEquals(1, calls)
        row.load()
        assertEquals(2, calls)
    }

    @Test fun shelfCanFinishWhenHeroLeavesDuringFetch() = runBlocking {
        var calls = 0
        val row = ExploreRow("Trending", null) {
            if (++calls == 1) awaitCancellation()
            emptyList()
        }
        val hero = async(start = CoroutineStart.UNDISPATCHED) { row.load() }
        val shelf = async(start = CoroutineStart.UNDISPATCHED) { row.load() }
        hero.cancelAndJoin()
        withTimeout(2_000) { shelf.await() }
        assertEquals(2, calls)
    }
}
