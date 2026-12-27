package com.lagradost.desktop.ui.screens.player

import androidx.compose.runtime.Immutable
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.desktop.net.StreamPing
import com.lagradost.desktop.torrent.TorrentEngine

internal enum class ResolutionTier(val label: String, val rank: Int) {
    Uhd4K("4K", 5),
    Qhd1440("1440p", 4),
    Fhd1080("1080p", 3),
    Hd720("720p", 2),
    Sd("SD", 1),
}

internal enum class ReleaseType(val label: String) {
    Remux("REMUX"),
    BluRay("BluRay"),
    WebDl("WEB-DL"),
    WebRip("WEBRip"),
    Hdtv("HDTV"),
    Cam("CAM"),
}

internal enum class SpecBadgeKind {
    Resolution,
    Hdr,
    Codec,
    Audio,
    Language,
    Release,
    Transport,
    Extension,
    Size,
    Seeders,
    Speed,
    PingGood,
    PingFair,
    PingSlow,
    Caution,
}

@Immutable
internal data class SpecBadge(
    val label: String,
    val kind: SpecBadgeKind,
    val tooltip: String? = null,
)

@Immutable
internal data class ParsedSource(
    val item: PlayerSession.SourceItem,
    val title: String,
    val host: String?,
    val hostKey: String?,
    val extension: String?,
    val resolution: ResolutionTier?,
    val release: ReleaseType?,
    val languages: List<String>,
    val estimatedBitrate: String?,
    val badges: List<SpecBadge>,
    val searchHaystack: String,
    val languageHaystack: String = searchHaystack,
)

@Immutable
internal data class LiveMediaStats(
    val source: String? = null,
    val pingMs: Int? = null,
    val videoCodec: String? = null,
    val resolution: String? = null,
    val fps: String? = null,
    val bitrate: String? = null,
    val audioCodec: String? = null,
    val channels: String? = null,
    val sampleRate: String? = null,
    val hwdec: String? = null,
) {
    val hasAny: Boolean
        get() = videoCodec != null || resolution != null || fps != null || bitrate != null ||
            audioCodec != null || channels != null || sampleRate != null
}

internal enum class SourceLaunchTarget(val label: String) {
    BuiltIn("Built-in"),
    Mpv("mpv"),
    Vlc("VLC"),
    PotPlayer("PotPlayer"),
}

/**
 * Pure, allocation-light metadata extraction and filtering for stream sources.
 * Keeps stream cards scannable without blocking I/O or extra network requests.
 */
internal object SourceMetadata {
    private val rx4k = Regex("""(?<![a-z0-9])(2160p?|4k|uhd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val rx1440 = Regex("""(?<![a-z0-9])(1440p?|2k|qhd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val rx1080 = Regex("""(?<![a-z0-9])(1080p?|fhd|full[\s.-]?hd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val rx720 = Regex("""(?<![a-z0-9])(720p?|(?<!dts[\s.-])(?<!-)hd(?!-))(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val rxSd = Regex("""(?<![a-z0-9])(480p?|360p?|576p?|sd)(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    private val rxRemux = Regex("""\bremux\b""", RegexOption.IGNORE_CASE)
    private val rxBluRay = Regex("""\b(blu[\s.-]?ray|bdrip|brrip|bdremux)\b""", RegexOption.IGNORE_CASE)
    private val rxWebDl = Regex("""\bweb[\s.-]?dl\b""", RegexOption.IGNORE_CASE)
    private val rxWebRip = Regex("""\bweb[\s.-]?rip\b""", RegexOption.IGNORE_CASE)
    private val rxHdtv = Regex("""\bhdtv\b""", RegexOption.IGNORE_CASE)
    private val rxCam = Regex("""\b(hdcam|camrip|hdts|telesync|tsrip|cam)\b""", RegexOption.IGNORE_CASE)

    private val rxDv = Regex("""\b(dolby[\s.-]?vision|dovi|dv)\b""", RegexOption.IGNORE_CASE)
    private val rxHdr10Plus = Regex("""\bhdr10\s*\+|\bhdr10plus\b""", RegexOption.IGNORE_CASE)
    private val rxHdr = Regex("""\bhdr10?\b""", RegexOption.IGNORE_CASE)

    private val rxHevc = Regex("""\b(hevc|h\.?265|x265)\b""", RegexOption.IGNORE_CASE)
    private val rxAv1 = Regex("""\bav1\b""", RegexOption.IGNORE_CASE)
    private val rxAvc = Regex("""\b(avc|h\.?264|x264)\b""", RegexOption.IGNORE_CASE)
    private val rx10Bit = Regex("""\b10[\s.-]?bit\b""", RegexOption.IGNORE_CASE)

    private val rxAtmos = Regex("""\batmos\b""", RegexOption.IGNORE_CASE)
    private val rxTrueHd = Regex("""\btruehd\b""", RegexOption.IGNORE_CASE)
    private val rxDtsHd = Regex("""\bdts[\s.-]?hd\b""", RegexOption.IGNORE_CASE)
    private val rxDts = Regex("""\bdts\b""", RegexOption.IGNORE_CASE)
    private val rxDdp = Regex("""\b(ddp|dd\+|e-?ac-?3|eac3)\b""", RegexOption.IGNORE_CASE)
    private val rxAc3 = Regex("""\b(ac-?3|dd5\.1)\b""", RegexOption.IGNORE_CASE)
    private val rxAac = Regex("""\baac\b""", RegexOption.IGNORE_CASE)
    private val rxOpus = Regex("""\bopus\b""", RegexOption.IGNORE_CASE)
    private val rxFlac = Regex("""\bflac\b""", RegexOption.IGNORE_CASE)
    private val rx71 = Regex("""(?<!\d)7\.1(?!\d)""")
    private val rx51 = Regex("""(?<!\d)5\.1(?!\d)""")

    private val languagePatterns: List<Pair<Regex, String>> = listOf(
        Regex("""\bmulti(?:[\s.-]?audio)?\b""", RegexOption.IGNORE_CASE) to "Multi",
        Regex("""\bdual(?:[\s.-]?audio)?\b""", RegexOption.IGNORE_CASE) to "Dual",
        Regex("""\b(hindi|hin)\b""", RegexOption.IGNORE_CASE) to "Hindi",
        Regex("""\b(english|eng)\b""", RegexOption.IGNORE_CASE) to "English",
        Regex("""\b(japanese|jpn|jap)\b""", RegexOption.IGNORE_CASE) to "Japanese",
        Regex("""\b(tamil|tam)\b""", RegexOption.IGNORE_CASE) to "Tamil",
        Regex("""\b(telugu|tel)\b""", RegexOption.IGNORE_CASE) to "Telugu",
        Regex("""\b(korean|kor)\b""", RegexOption.IGNORE_CASE) to "Korean",
        Regex("""\b(spanish|esp|latino|castellano)\b""", RegexOption.IGNORE_CASE) to "Spanish",
        Regex("""\b(french|fra|fre|vff|vfq)\b""", RegexOption.IGNORE_CASE) to "French",
        Regex("""\b(german|ger|deu)\b""", RegexOption.IGNORE_CASE) to "German",
        Regex("""\b(arabic|ara)\b""", RegexOption.IGNORE_CASE) to "Arabic",
        Regex("""\b(dubbed|dub)\b""", RegexOption.IGNORE_CASE) to "Dub",
        Regex("""\b(subbed|esub|msub)\b""", RegexOption.IGNORE_CASE) to "Sub",
    )

    private val whitespace = Regex("""\s+""")

    fun parse(item: PlayerSession.SourceItem, defaultExtension: String?, durationMs: Long = 0L): ParsedSource {
        val link = item.link.first
        val text = buildString {
            append(item.name)
            if (item.quality.isNotBlank()) { append(' '); append(item.quality) }
            link?.source?.takeIf { it.isNotBlank() && it != item.name }?.let { append(' '); append(it) }
        }
        val title = item.name.lineSequence().firstOrNull()?.trim()?.ifBlank { null } ?: item.name.trim().ifBlank { "Source" }
        val host = link?.source?.trim()?.takeIf { it.isNotBlank() && !title.contains(it, ignoreCase = true) }
        val hostKey = StreamPing.hostKey(link?.url)
        val extension = item.otherProvider ?: defaultExtension?.takeIf { it.isNotBlank() }

        val resolution = detectResolution(item.qualityValue, text)
        val lower = text.lowercase()
        val release = detectRelease(lower)
        val matchedLanguages = ArrayList<String>(4)
        val estimatedBitrate = formatEstimatedBitrate(item.sizeGb, durationMs)

        val badges = buildList {
            if (resolution != null) add(SpecBadge(resolution.label, SpecBadgeKind.Resolution))
            if (release != null) add(SpecBadge(release.label, SpecBadgeKind.Release))

            // HDR (fast substring guards skip regexes on the 90% SDR streams)
            when {
                ("dv" in lower || "dovi" in lower || "dolby" in lower) && rxDv.containsMatchIn(lower) -> add(SpecBadge("DV", SpecBadgeKind.Hdr))
                "hdr10" in lower && rxHdr10Plus.containsMatchIn(lower) -> add(SpecBadge("HDR10+", SpecBadgeKind.Hdr))
                "hdr" in lower && rxHdr.containsMatchIn(lower) -> add(SpecBadge("HDR", SpecBadgeKind.Hdr))
            }

            // Video codec
            when {
                "av1" in lower && rxAv1.containsMatchIn(lower) -> add(SpecBadge("AV1", SpecBadgeKind.Codec))
                ("hevc" in lower || "265" in lower) && rxHevc.containsMatchIn(lower) -> add(SpecBadge("HEVC", SpecBadgeKind.Codec))
                ("avc" in lower || "264" in lower) && rxAvc.containsMatchIn(lower) -> add(SpecBadge("AVC", SpecBadgeKind.Codec))
            }
            if ("10" in lower && "bit" in lower && rx10Bit.containsMatchIn(lower)) add(SpecBadge("10-bit", SpecBadgeKind.Codec))

            // Audio codec + channels
            when {
                "atmos" in lower && rxAtmos.containsMatchIn(lower) -> add(SpecBadge("Atmos", SpecBadgeKind.Audio))
                "truehd" in lower && rxTrueHd.containsMatchIn(lower) -> add(SpecBadge("TrueHD", SpecBadgeKind.Audio))
                "dts" in lower && rxDtsHd.containsMatchIn(lower) -> add(SpecBadge("DTS-HD", SpecBadgeKind.Audio))
                "dts" in lower && rxDts.containsMatchIn(lower) -> add(SpecBadge("DTS", SpecBadgeKind.Audio))
                ("dd" in lower || "ac" in lower) && rxDdp.containsMatchIn(lower) -> add(SpecBadge("DDP", SpecBadgeKind.Audio))
                ("ac" in lower || "dd5" in lower) && rxAc3.containsMatchIn(lower) -> add(SpecBadge("AC3", SpecBadgeKind.Audio))
                "flac" in lower && rxFlac.containsMatchIn(lower) -> add(SpecBadge("FLAC", SpecBadgeKind.Audio))
                "opus" in lower && rxOpus.containsMatchIn(lower) -> add(SpecBadge("Opus", SpecBadgeKind.Audio))
                "aac" in lower && rxAac.containsMatchIn(lower) -> add(SpecBadge("AAC", SpecBadgeKind.Audio))
            }
            when {
                "7.1" in lower && rx71.containsMatchIn(lower) -> add(SpecBadge("7.1", SpecBadgeKind.Audio))
                "5.1" in lower && rx51.containsMatchIn(lower) -> add(SpecBadge("5.1", SpecBadgeKind.Audio))
            }

            // Languages (all tracked for smart selector; badges capped at 3 so cards remain compact)
            for ((rx, label) in languagePatterns) {
                if (rx.containsMatchIn(lower)) {
                    matchedLanguages.add(label)
                    if (matchedLanguages.size <= 3) add(SpecBadge(label, SpecBadgeKind.Language))
                }
            }

            // Size, estimated bitrate & seeders
            item.sizeGb?.let { add(SpecBadge(formatSize(it), SpecBadgeKind.Size)) }
            estimatedBitrate?.let {
                add(SpecBadge(it, SpecBadgeKind.Speed, tooltip = "Estimated bitrate from file size and runtime"))
            }
            item.seeders?.let { add(SpecBadge("$it seeds", SpecBadgeKind.Seeders)) }

            // Transport / container
            when {
                TorrentEngine.isTorrent(link) -> add(SpecBadge("Torrent", SpecBadgeKind.Transport))
                link?.type == ExtractorLinkType.M3U8 -> add(SpecBadge("HLS", SpecBadgeKind.Transport))
                link?.type == ExtractorLinkType.DASH -> add(SpecBadge("DASH", SpecBadgeKind.Transport))
                link?.url?.contains(".mkv", ignoreCase = true) == true -> add(SpecBadge("MKV", SpecBadgeKind.Transport))
                link?.url?.contains(".mp4", ignoreCase = true) == true -> add(SpecBadge("MP4", SpecBadgeKind.Transport))
            }

            if (item.otherProvider != null) {
                add(SpecBadge(item.otherProvider, SpecBadgeKind.Extension))
            }
            if (item.nonSeekable) {
                add(
                    SpecBadge(
                        com.lagradost.desktop.net.SourceSeekability.LABEL,
                        SpecBadgeKind.Caution,
                        tooltip = com.lagradost.desktop.net.SourceSeekability.TOOLTIP,
                    )
                )
            }
        }

        val languageHaystack = buildString {
            append(item.name).append(' ')
            append(item.quality).append(' ')
            append(link?.source.orEmpty()).append(' ')
            matchedLanguages.forEach { append(it).append(' ') }
        }.lowercase()

        val haystack = buildString {
            append(languageHaystack)
            append(link?.url.orEmpty()).append(' ')
            append(extension.orEmpty()).append(' ')
            badges.forEach { append(it.label).append(' ') }
            if (item.nonSeekable) append("not seekable non-seekable ")
        }.lowercase()

        return ParsedSource(
            item = item,
            title = title,
            host = host,
            hostKey = hostKey,
            extension = extension,
            resolution = resolution,
            release = release,
            languages = matchedLanguages,
            estimatedBitrate = estimatedBitrate,
            badges = badges,
            searchHaystack = haystack,
            languageHaystack = languageHaystack,
        )
    }

    fun pingBadge(result: StreamPing.Result?): SpecBadge? = when (result) {
        null -> null
        is StreamPing.Result.Ok -> {
            val kind = when (StreamPing.tierOf(result)) {
                StreamPing.SpeedTier.Good -> SpecBadgeKind.PingGood
                StreamPing.SpeedTier.Fair -> SpecBadgeKind.PingFair
                StreamPing.SpeedTier.Slow, StreamPing.SpeedTier.Unreachable -> SpecBadgeKind.PingSlow
            }
            SpecBadge(StreamPing.format(result), kind, tooltip = "Server TCP connect latency")
        }
        StreamPing.Result.Unreachable -> SpecBadge(
            StreamPing.format(result),
            SpecBadgeKind.PingSlow,
            tooltip = "Server did not answer TCP ping within timeout",
        )
    }

    fun formatEstimatedBitrate(sizeGb: Double?, durationMs: Long): String? {
        val gb = sizeGb?.takeIf { it > 0.0 } ?: return null
        if (durationMs < 60_000L) return null
        val bps = (gb * 8.0 * 1_073_741_824.0) / (durationMs / 1000.0)
        return formatBitrate(bps)?.let { "~$it" }
    }

    fun detectResolution(qualityValue: Int, text: String): ResolutionTier? {
        if (qualityValue != Qualities.Unknown.value) {
            if (qualityValue >= 2000) return ResolutionTier.Uhd4K
            if (qualityValue in 1300..1999) return ResolutionTier.Qhd1440
            if (qualityValue in 950..1299) return ResolutionTier.Fhd1080
            if (qualityValue in 650..949) return ResolutionTier.Hd720
            if (qualityValue in 1..649) return ResolutionTier.Sd
        }
        return when {
            rx4k.containsMatchIn(text) -> ResolutionTier.Uhd4K
            rx1440.containsMatchIn(text) -> ResolutionTier.Qhd1440
            rx1080.containsMatchIn(text) -> ResolutionTier.Fhd1080
            rx720.containsMatchIn(text) -> ResolutionTier.Hd720
            rxSd.containsMatchIn(text) -> ResolutionTier.Sd
            else -> null
        }
    }

    fun effectiveQuality(parsed: ParsedSource): Int {
        val q = parsed.item.qualityValue
        if (q > 0 && q != Qualities.Unknown.value) return q
        return when (parsed.resolution) {
            ResolutionTier.Uhd4K -> 2160
            ResolutionTier.Qhd1440 -> 1440
            ResolutionTier.Fhd1080 -> 1080
            ResolutionTier.Hd720 -> 720
            ResolutionTier.Sd -> 480
            null -> 0
        }
    }

    fun detectRelease(text: String): ReleaseType? {
        val low = text.lowercase()
        return when {
            "remux" in low && rxRemux.containsMatchIn(low) -> ReleaseType.Remux
            ("blu" in low || "bdrip" in low || "brrip" in low || "bdremux" in low) && rxBluRay.containsMatchIn(low) -> ReleaseType.BluRay
            "web" in low && rxWebDl.containsMatchIn(low) -> ReleaseType.WebDl
            "web" in low && rxWebRip.containsMatchIn(low) -> ReleaseType.WebRip
            "hdtv" in low && rxHdtv.containsMatchIn(low) -> ReleaseType.Hdtv
            ("cam" in low || "ts" in low || "telesync" in low) && rxCam.containsMatchIn(low) -> ReleaseType.Cam
            else -> null
        }
    }

    fun filter(
        sources: List<ParsedSource>,
        query: String,
        extension: String?,
        resolution: ResolutionTier?,
        release: ReleaseType?,
    ): List<ParsedSource> {
        val words = query.trim().lowercase().split(whitespace).filter { it.isNotEmpty() }
        return sources.filter { src ->
            (extension == null || src.extension.equals(extension, ignoreCase = true)) &&
                (resolution == null || src.resolution == resolution) &&
                (release == null || src.release == release) &&
                (words.isEmpty() || words.all { it in src.searchHaystack })
        }
    }

    fun formatSize(gb: Double): String =
        if (gb >= 1.0) String.format(java.util.Locale.US, "%.2f GB", gb).replace(".00 ", " ")
        else "%d MB".format(kotlin.math.round(gb * 1024.0).toInt().coerceAtLeast(1))

    fun formatBitrate(bps: Double?): String? {
        val b = bps?.takeIf { it > 0.0 } ?: return null
        val mbps = b / 1_000_000.0
        return if (mbps >= 1.0) String.format(java.util.Locale.US, "%.1f Mbps", mbps) else "%d kbps".format(kotlin.math.round(b / 1000.0).toInt())
    }

    fun formatFps(fps: Double?): String? {
        val f = fps?.takeIf { it > 1.0 && it < 240.0 } ?: return null
        val rounded = kotlin.math.round(f)
        return if (kotlin.math.abs(f - rounded) < 0.01) "${rounded.toInt()} fps" else String.format(java.util.Locale.US, "%.2f fps", f)
    }

    fun formatCodec(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val low = s.lowercase()
        return when {
            "hevc" in low || "h265" in low || "h.265" in low -> "HEVC"
            "h264" in low || "h.264" in low || "avc" in low -> "H.264"
            "av1" in low -> "AV1"
            "vp9" in low -> "VP9"
            "eac3" in low || "e-ac-3" in low -> "EAC3"
            "ac3" in low -> "AC3"
            "aac" in low -> "AAC"
            "opus" in low -> "Opus"
            "flac" in low -> "FLAC"
            "truehd" in low -> "TrueHD"
            "dts" in low -> "DTS"
            "mp3" in low -> "MP3"
            else -> s.substringBefore(' ').uppercase()
        }
    }

    fun formatChannels(count: Int?): String? = when (count) {
        null -> null
        1 -> "1.0"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> if (count > 0) "${count}ch" else null
    }

    fun formatSampleRate(hz: Int?): String? {
        val v = hz?.takeIf { it > 0 } ?: return null
        return if (v % 1000 == 0) "${v / 1000} kHz" else String.format(java.util.Locale.US, "%.1f kHz", v / 1000.0)
    }
}
