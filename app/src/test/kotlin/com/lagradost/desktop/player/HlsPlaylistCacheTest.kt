package com.lagradost.desktop.player

import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test

class HlsPlaylistCacheTest {
    private val direct = Executor { it.run() }
    private val tasks = ArrayDeque<Runnable>()
    private val queued = Executor { tasks.addLast(it) }
    private var clock = 0L
    private val cache = HlsPlaylistCache(maxBytes = { 6 }, maxEntries = 3, now = { clock })
    private fun playlist(bytes: Int = 2, final: Boolean = true) = HlsProxy.Fetched(200, ByteArray(bytes), final)
    private fun read(key: String) = cache.fetch(key, true, direct) { playlist() }.join()

    @Test
    fun prefetchAndPlayerShareOneReadEvenDuringEviction() {
        val pending = cache.fetch("a", false, queued) { playlist(final = false) }
        repeat(10) { read("other$it") }
        val player = cache.fetch("a", true, queued) { error("duplicate") }
        assertSame(pending, player)
        tasks.single().run()
        assertNotSame(player.join(), read("a"))
    }

    @Test
    fun livePrefetchExpiresAndCanBeConsumedOnlyOnce() {
        val fresh = cache.fetch("a", false, direct) { playlist(final = false) }.join()
        val stale = cache.fetch("b", false, direct) { playlist(final = false) }.join()
        clock = 19_999
        assertSame(fresh, read("a"))
        assertNotSame(fresh, read("a"))
        clock++
        assertNotSame(stale, read("b"))
    }

    @Test
    fun byteLimitProtectsRecentPlaylistsAndDoesNotRetainOversizedBodies() {
        val a = read("a")
        val b = read("b")
        assertSame(a, read("a"))
        val seeded = playlist(4)
        cache.seed("c", seeded)
        assertSame(seeded, read("c"))
        val huge = cache.fetch("large", true, direct) { playlist(7) }.join()
        assertSame(a, read("a"))
        assertNotSame(b, read("b"))
        assertNotSame(huge, read("large"))
    }

    @Test
    fun countLimitAppliesEvenToEmptyResponses() {
        val first = playlist(0)
        cache.seed("first", first)
        repeat(3) { cache.seed("key$it", playlist(0)) }
        assertNotSame(first, read("first"))
    }

    @Test
    fun cancelSkipsQueuedNetworkWorkAndDoesNotRemoveReplacement() {
        val other = read("ab|list")
        var calls = 0
        val old = cache.fetch("a|list", false, queued) { calls++; playlist() }
        cache.cancel("a|")
        assertTrue(old.isCancelled)
        val replacement = cache.fetch("a|list", true, queued) { calls++; playlist() }
        tasks.removeFirst().run()
        assertSame(replacement, cache.fetch("a|list", true, queued) { error("duplicate") })
        tasks.single().run()
        assertSame(replacement.join(), read("a|list"))
        assertEquals(1, calls)
        assertSame(other, read("ab|list"))
        cache.cancel()
        assertNotSame(other, read("ab|list"))
    }

    @Test
    fun failedAndCancelledRequestsAreRetried() {
        assertTrue(cache.fetch("a", true, direct) { error("failed") }.isCompletedExceptionally)
        assertEquals(503, cache.fetch("a", true, direct) { HlsProxy.Fetched(503, byteArrayOf(), false) }.join().status)
        assertTrue(cache.fetch("a", true, queued) { error("cancelled") }.cancel(true))
        assertEquals(200, read("a").status)
    }
}
