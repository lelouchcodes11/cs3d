package com.lagradost.desktop.ui.screens.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import java.util.Locale
import kotlin.test.*

class SourceMetadataTest {
    private fun fakeLink(
        name: String,
        source: String = "HubCloud",
        url: String = "https://cdn.example.com/movie.mkv",
        quality: Int = 1080,
        type: ExtractorLinkType = ExtractorLinkType.VIDEO,
    ) = ExtractorLink(
        source = source,
        name = name,
        url = url,
        referer = "",
        quality = quality,
        type = type,
    )

    @Test fun parsesResolutionReleaseHdrCodecsAudioLanguagesAndSize() {
        val link = fakeLink(
            name = "HubCloud · Movie.2024.2160p.WEB-DL.DV.HEVC.10bit.DDP.5.1.Hindi.English.2.4GB",
            source = "HubCloud",
            quality = 2160,
        )
        val item = PlayerSession.SourceItem(
            link = link to null,
            name = link.name,
            quality = "2160p",
            usable = true,
            current = false,
            sizeGb = 2.4,
            qualityValue = 2160,
        )
        val parsed = SourceMetadata.parse(item, defaultExtension = "MovieFox")
        assertEquals(ResolutionTier.Uhd4K, parsed.resolution)
        assertEquals(ReleaseType.WebDl, parsed.release)
        assertEquals("MovieFox", parsed.extension)
        val labels = parsed.badges.map { it.label }
        assertTrue("4K" in labels)
        assertTrue("WEB-DL" in labels)
        assertTrue("DV" in labels)
        assertTrue("HEVC" in labels)
        assertTrue("10-bit" in labels)
        assertTrue("DDP" in labels)
        assertTrue("5.1" in labels)
        assertTrue("Hindi" in labels)
        assertTrue("English" in labels)
        assertTrue("2.40 GB" in labels)
        assertTrue("MKV" in labels)
    }

    @Test fun filtersByExtensionResolutionReleaseAndFreeText() {
        val a = SourceMetadata.parse(
            PlayerSession.SourceItem(
                link = fakeLink("AniVortex 1080p BluRay x265 English", source = "AniVortex", quality = 1080) to null,
                name = "AniVortex 1080p BluRay x265 English",
                quality = "1080p",
                usable = true,
                current = false,
                qualityValue = 1080,
            ),
            defaultExtension = "MovieFox",
        )
        val b = SourceMetadata.parse(
            PlayerSession.SourceItem(
                link = fakeLink("Sflix 720p WEB-DL Hindi", source = "Sflix", quality = 720, type = ExtractorLinkType.M3U8) to null,
                name = "Sflix 720p WEB-DL Hindi",
                quality = "720p",
                usable = true,
                current = false,
                qualityValue = 720,
                otherProvider = "StreamPlay",
            ),
            defaultExtension = "MovieFox",
        )
        val all = listOf(a, b)
        assertEquals(listOf(a), SourceMetadata.filter(all, "", extension = "MovieFox", resolution = null, release = null))
        assertEquals(listOf(b), SourceMetadata.filter(all, "", extension = "StreamPlay", resolution = null, release = null))
        assertEquals(listOf(a), SourceMetadata.filter(all, "", extension = null, resolution = ResolutionTier.Fhd1080, release = null))
        assertEquals(listOf(b), SourceMetadata.filter(all, "", extension = null, resolution = null, release = ReleaseType.WebDl))
        assertEquals(listOf(b), SourceMetadata.filter(all, "hls hindi", extension = null, resolution = null, release = null))
    }

    @Test fun formatsLiveMediaTechnicalValuesCleanly() {
        assertEquals("HEVC", SourceMetadata.formatCodec("hevc (High 10)"))
        assertEquals("H.264", SourceMetadata.formatCodec("h264"))
        assertEquals("EAC3", SourceMetadata.formatCodec("eac3"))
        assertEquals("6.4 Mbps", SourceMetadata.formatBitrate(6_400_000.0))
        assertEquals("320 kbps", SourceMetadata.formatBitrate(320_000.0))
        assertEquals("23.98 fps", SourceMetadata.formatFps(23.976))
        assertEquals("60 fps", SourceMetadata.formatFps(59.99))
        assertEquals("5.1", SourceMetadata.formatChannels(6))
        assertEquals("48 kHz", SourceMetadata.formatSampleRate(48000))
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("44.1 kHz", SourceMetadata.formatSampleRate(44100))
        } finally {
            Locale.setDefault(prevLocale)
        }
        assertEquals("519 MB", SourceMetadata.formatSize(519.0 / 1024.0))
    }

    @Test fun unknownQualityFallsThroughToTextAndAvoidsFalseSdOrDtsHd720p() {
        val uhdUnknown = SourceMetadata.parse(
            PlayerSession.SourceItem(
                link = fakeLink("Torrentio 4K 2160p Remux", quality = Qualities.Unknown.value) to null,
                name = "Torrentio 4K 2160p Remux",
                quality = "",
                usable = true,
                current = false,
                qualityValue = Qualities.Unknown.value,
            ),
            defaultExtension = "Torrentio",
        )
        assertEquals(ResolutionTier.Uhd4K, uhdUnknown.resolution)
        assertEquals(2160, SourceMetadata.effectiveQuality(uhdUnknown))

        val autoUnknown = SourceMetadata.parse(
            PlayerSession.SourceItem(
                link = fakeLink("VidSrc Auto DTS-HD 5.1", quality = Qualities.Unknown.value) to null,
                name = "VidSrc Auto DTS-HD 5.1",
                quality = "",
                usable = true,
                current = false,
                qualityValue = Qualities.Unknown.value,
            ),
            defaultExtension = "VidSrc",
        )
        assertNull(autoUnknown.resolution)
        assertEquals(0, SourceMetadata.effectiveQuality(autoUnknown))

        assertEquals(ResolutionTier.Fhd1080, SourceMetadata.detectResolution(Qualities.Unknown.value, "Server Full-HD"))
        assertEquals(ResolutionTier.Hd720, SourceMetadata.detectResolution(Qualities.Unknown.value, "Server HD"))
        assertEquals(ResolutionTier.Sd, SourceMetadata.detectResolution(Qualities.P480.value, "Server"))
    }
}
