package com.lagradost.desktop.net

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceSeekabilityTest {
    private var nowMs = 1_700_000_000_000L
    private var persisted: String? = null

    private fun link(
        source: String,
        name: String,
        url: String = "https://example.invalid/video.mkv",
        linkType: ExtractorLinkType = ExtractorLinkType.VIDEO,
    ): ExtractorLink = runBlocking {
        newExtractorLink(source, name, url, type = linkType) { quality = 1080 }
    }

    @BeforeTest
    fun setUp() {
        nowMs = 1_700_000_000_000L
        persisted = null
        SourceSeekability.resetForTest(
            now = { nowMs },
            store = { next ->
                if (next != null) persisted = next
                persisted
            },
        )
    }

    @AfterTest
    fun tearDown() {
        SourceSeekability.resetForTest()
    }

    @Test
    fun priorTagsKnownDirectNonSeekableMirrorsOnly() {
        assertTrue(SourceSeekability.isNonSeekable(link("HubCloud", "HubCloud [10Gbps] 1080p", "https://cdn.invalid/a.mkv")))
        assertTrue(SourceSeekability.isNonSeekable(link("10Gbps", "10Gbps [Download] 1080p", "https://cdn.invalid/b.mkv")))
        assertFalse(SourceSeekability.isNonSeekable(link("HubCloud", "HubCloud [Pixeldrain] 1080p", "https://cdn.invalid/c.mkv")))
        assertFalse(SourceSeekability.isNonSeekable(link("HubCloud", "HubCloud [10Gbps] 1080p", "https://cdn.invalid/d.m3u8", ExtractorLinkType.M3U8)))
    }

    @Test
    fun learnedNonSeekablePersistsForDirectMirrorKindAndSelfHeals() {
        val first = link("HostA", "HostA [DirectMirror] 1080p", "https://cdn.invalid/ep1.mkv")
        val second = link("HostA", "HostA [DirectMirror] 1080p", "https://cdn.invalid/ep2.mkv")
        val otherMirror = link("HostA", "HostA [FastMirror] 1080p", "https://cdn.invalid/ep2-fast.mkv")

        assertFalse(SourceSeekability.isNonSeekable(first))
        SourceSeekability.record(first, seekable = false)
        assertTrue(SourceSeekability.isNonSeekable(first))
        assertTrue(SourceSeekability.isNonSeekable(second))
        assertFalse(SourceSeekability.isNonSeekable(otherMirror))

        // Simulate reload from persisted store
        val saved = persisted
        SourceSeekability.resetForTest(now = { nowMs }, store = { next -> if (next != null) persisted = next; saved })
        assertTrue(SourceSeekability.isNonSeekable(second))

        // Self-heals when a stream of the same kind is later observed seekable
        SourceSeekability.record(second, seekable = true)
        assertFalse(SourceSeekability.isNonSeekable(second))
        assertFalse(SourceSeekability.isNonSeekable(link("HostA", "HostA [DirectMirror] 1080p", "https://cdn.invalid/ep3.mkv")))
    }

    @Test
    fun seekableObservationOverridesBuiltInPrior() {
        val mirrorA = link("HubCloud", "HubCloud [10Gbps] 1080p", "https://cdn.invalid/10g-a.mkv")
        val mirrorB = link("HubCloud", "HubCloud [10Gbps] 1080p", "https://cdn.invalid/10g-b.mkv")

        assertTrue(SourceSeekability.isNonSeekable(mirrorA))
        SourceSeekability.record(mirrorA, seekable = true)
        assertFalse(SourceSeekability.isNonSeekable(mirrorA))
        assertFalse(SourceSeekability.isNonSeekable(mirrorB))
    }

    @Test
    fun nonVideoLinksOnlyMarkExactUrlNotWholeKind() {
        val hls1 = link("SiteX", "SiteX [Server 1]", "https://cdn.invalid/one.m3u8", ExtractorLinkType.M3U8)
        val hls2 = link("SiteX", "SiteX [Server 1]", "https://cdn.invalid/two.m3u8", ExtractorLinkType.M3U8)

        SourceSeekability.record(hls1, seekable = false)
        assertTrue(SourceSeekability.isNonSeekable(hls1))
        assertFalse(SourceSeekability.isNonSeekable(hls2))
    }

    @Test
    fun persistedKindExpiresAfterFourteenDays() {
        val ep1 = link("HostB", "HostB [Slow] 1080p", "https://cdn.invalid/1.mkv")
        val ep2 = link("HostB", "HostB [Slow] 1080p", "https://cdn.invalid/2.mkv")
        SourceSeekability.record(ep1, seekable = false)
        assertTrue(SourceSeekability.isNonSeekable(ep2))

        nowMs += 15L * 24 * 3_600_000L
        assertFalse(SourceSeekability.isNonSeekable(ep2))
    }
}
