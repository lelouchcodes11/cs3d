package com.lagradost.cloudstream3.ui.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BannerLoaderTest {
    @Test
    fun fastTitleIsPinnedWhileTheRestLoadInProviderOrder() = runBlocking {
        val first = CompletableDeferred<List<Int>>()
        val rest = CompletableDeferred<Unit>()
        val updates = mutableListOf<List<Int>>()
        val job = launch {
            collectBanner(8, load = { i ->
                if (i != 5) rest.await()
                if (i == 4) error("provider failure")
                if (i == 6) null else i
            }) { titles, complete ->
                updates += titles
                if (!complete) first.complete(titles)
            }
        }
        assertEquals(listOf(5), withTimeout(2_000) { first.await() })
        assertTrue(job.isActive)
        rest.complete(Unit)
        job.join()
        assertEquals(listOf(listOf(5), listOf(5, 0, 1, 2, 3, 7)), updates)
    }

    @Test
    fun switchingSourceCancelsLateResults() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val updates = mutableListOf<List<Int>>()
        val job = launch {
            collectBanner(2, load = { if (it == 1) awaitCancellation() else it }) { titles, _ ->
                updates += titles
                first.complete(Unit)
            }
        }
        withTimeout(2_000) { first.await() }
        job.cancelAndJoin()
        assertEquals(listOf(listOf(0)), updates)
    }

    @Test
    fun slowAndEmptySourcesFinishWithoutHanging() = runBlocking {
        for (size in listOf(0, 2, 8)) {
            var last: List<Int>? = null
            withTimeout(3_000) {
                collectBanner(size, softMs = 350, hardMs = 700, load = {
                    if (it < 3 && size > 2) it else awaitCancellation()
                }) { titles, complete -> if (complete) last = titles }
            }
            assertEquals(if (size > 2) listOf(0, 1, 2) else emptyList(), last?.sorted())
        }
    }
}
