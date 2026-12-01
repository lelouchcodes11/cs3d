package com.lagradost.desktop.ui.screens.details

import com.lagradost.cloudstream3.utils.Qualities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Feature tags and resolution fallbacks parsed from source names shown in the source picker */
class SourceTagsTest {
    @Test
    fun remuxReleaseExtractsAllTagsInStableOrder() {
        assertEquals(
            listOf("4K", "DV", "HDR10", "HEVC", "REMUX", "Atmos", "TrueHD", "7.1"),
            SourceTags.of("Movie.2023.2160p.UHD.BluRay.REMUX.DV.HDR10.HEVC.TrueHD.Atmos.7.1"),
        )
    }

    @Test
    fun webDlNormalizesCodecAndGluedChannels() {
        assertEquals(
            listOf("1080p", "HEVC", "5.1"),
            SourceTags.of("1080p WEB-DL x265 DDP5.1"),
        )
    }

    @Test
    fun plainNameProducesNoTags() {
        assertEquals(emptyList(), SourceTags.of("Server 1 - Direct Stream"))
        assertEquals(emptyList(), SourceTags.of(""))
        assertEquals(emptyList(), SourceTags.of("   "))
    }

    @Test
    fun unrelatedWordsUrlsAndFileSizesDoNotFalseMatch() {
        // substrings inside ordinary words or host/group names
        assertEquals(emptyList(), SourceTags.of("Cathedral.Hydro.HDRip.Adventure.DVD.Credits.Atmosphere.4kHdHub.Com"))
        // full URLs and path segments that contain tag-like folders
        assertEquals(emptyList(), SourceTags.of("https://example.com/hdr/dv/hevc/2160p/remux/atmos/5.1/video.mkv"))
        assertEquals(emptyList(), SourceTags.of("Mirror /cdn/hdr/dv/1080p/stream.m3u8"))
        assertEquals(emptyList(), SourceTags.of("cdn.example.org/hdr/dts/file.mp4"))
        // file sizes and numbers must not be read as surround channel layouts
        assertEquals(emptyList(), SourceTags.of("Direct Stream [5.1 GB]"))
        assertEquals(emptyList(), SourceTags.of("Movie 7.1 MB"))
        assertEquals(emptyList(), SourceTags.of("Release 15.1"))
        // 10-bit colour depth after HDR is plain HDR, not HDR10
        assertEquals(listOf("HDR"), SourceTags.of("Movie HDR 10bit"))
    }

    @Test
    fun ignoresCaseDeduplicatesAndKeepsStableOrder() {
        assertEquals(
            listOf("4K", "DV", "HDR10+", "HEVC", "REMUX", "DTS-HD", "7.1"),
            SourceTags.of("7.1 dts-hd dts remux x265 hevc hdr hdr10 hdr10+ dovi dv 4k 1080p"),
        )
        assertEquals(
            listOf("1440p", "DV", "AV1", "DTS", "5.1"),
            SourceTags.of("Show_S01E01_1440p_Dolby_Vision_AV1_DTS_5.1ch"),
        )
        // H.264 is shown only when no newer video codec is present
        assertEquals(listOf("720p", "H.264"), SourceTags.of("Show 720p x264"))
        assertEquals(listOf("720p", "H.264"), SourceTags.of("Show 720p H.264"))
        assertEquals(listOf("480p", "HEVC"), SourceTags.of("Show 480p H.265 H.264"))
    }

    @Test
    fun resolutionFallbackOnlyAppliesWhenQualityIsUnknown() {
        assertEquals("4K", SourceTags.qualityLabel(Qualities.Unknown.value, "Movie.2160p.HEVC"))
        assertEquals("1440p", SourceTags.qualityLabel(Qualities.Unknown.value, "Clip 1440p"))
        assertEquals("1080p", SourceTags.qualityLabel(Qualities.Unknown.value, "Show 1080p WEB-DL"))
        assertEquals("720p", SourceTags.qualityLabel(Qualities.Unknown.value, "Clip 720p"))
        assertEquals("480p", SourceTags.qualityLabel(Qualities.Unknown.value, "Clip 480p"))
        assertEquals("", SourceTags.qualityLabel(Qualities.Unknown.value, "Direct Stream"))
        assertNull(SourceTags.resolution("Direct Stream"))

        // a known link.quality wins over anything in the name
        assertEquals("1080p", SourceTags.qualityLabel(Qualities.P1080.value, "4K Mirror"))
        assertEquals("4K", SourceTags.qualityLabel(Qualities.P2160.value, "Direct Stream"))

        // omitting resolution avoids duplicating the quality pill in the tag row
        assertEquals(listOf("HEVC", "5.1"), SourceTags.of("1080p WEB-DL x265 DDP5.1", includeResolution = false))
    }
}
