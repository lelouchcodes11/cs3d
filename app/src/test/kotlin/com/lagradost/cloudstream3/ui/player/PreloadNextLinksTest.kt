package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * Issue #4: after 80 % of an episode the player asks for the next episode's links on every position tick. The preload ran again each time the
 * previous one ended (about every 0.75 s), and it ran as the job behind isLoadingLinks, so the "Looking for subtitles…" pill flashed on and off.
 */
class PreloadNextLinksTest {
    private class FakeGenerator : VideoGenerator<String>(listOf("e1", "e2")) {
        override val hasCache = true
        override val canSkipLoading = true
        override fun getId(index: Int): Int = 100 + index

        val offsets: MutableList<Int> = Collections.synchronizedList(ArrayList())
        /** The current episode's own load waits on this (sources still coming in) */
        var currentEpisodeGate: CompletableDeferred<Unit>? = null
        var currentEpisodeCancelled = false

        override suspend fun generateLinks(
            clearCache: Boolean,
            sourceTypes: Set<ExtractorLinkType>,
            callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
            subtitleCallback: (SubtitleData) -> Unit,
            offset: Int,
            isCasting: Boolean
        ): Boolean {
            offsets += offset
            if (offset == 0) {
                try {
                    currentEpisodeGate?.await()
                } catch (t: kotlinx.coroutines.CancellationException) {
                    currentEpisodeCancelled = true
                    throw t
                }
            } else {
                delay(50) // a preload from the cache: quick
            }
            return true
        }
    }

    private suspend fun waitUntil(what: String, check: () -> Boolean) {
        withTimeout(5_000) { while (!check()) delay(10) }
        assertTrue(what, check())
    }

    @Test fun preloadRunsOncePerEpisodeAndIsNotCountedAsLoadingLinks() = runBlocking {
        val vm = PlayerGeneratorViewModel()
        val gen = FakeGenerator()
        vm.attachGenerator(gen, 0)

        // 20 position ticks past 80 %, each after the previous preload had time to finish
        repeat(20) {
            vm.preLoadNextLinks()
            assertFalse("the next episode's preload must not count as loading this episode's links", vm.isLoadingLinks)
            delay(100)
        }
        assertEquals("one preload for the episode", listOf(1), gen.offsets.toList())
    }

    @Test fun preloadWaitsForTheCurrentEpisodesSourcesInsteadOfCancellingThem() = runBlocking {
        val vm = PlayerGeneratorViewModel()
        val gen = FakeGenerator()
        val gate = CompletableDeferred<Unit>()
        gen.currentEpisodeGate = gate
        vm.attachGenerator(gen, 0)

        vm.loadLinks()
        waitUntil("the current episode's load started") { gen.offsets.contains(0) }
        assertTrue(vm.isLoadingLinks)

        vm.preLoadNextLinks()
        delay(200)
        assertFalse("sources still coming in were cancelled by the preload", gen.currentEpisodeCancelled)
        assertFalse("preloaded while this episode's sources were still loading", gen.offsets.contains(1))

        gate.complete(Unit)
        waitUntil("the current episode's load ended") { !vm.isLoadingLinks }
        vm.preLoadNextLinks()
        waitUntil("preloaded once the sources were in") { gen.offsets.contains(1) }
        assertEquals(listOf(0, 1), gen.offsets.toList())
    }
}
