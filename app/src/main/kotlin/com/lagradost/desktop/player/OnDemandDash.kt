package com.lagradost.desktop.player

import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.w3c.dom.Element
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Static DASH manifests that ffmpeg's DASH reader plays but cannot seek in (IStreamFlare's OK.ru links), played another way:
 *  - "on demand" (profile isoff-on-demand: every quality is one fragmented MP4 file, `SegmentBase` with an `indexRange` that points at the
 *    file's seek index): ffmpeg takes each file for one endless segment. The files are played directly; mpv seeks inside them with HTTP ranges.
 *  - numbered segments (`SegmentTemplate` with a `SegmentTimeline` or a fixed duration): ffmpeg opens every quality and stalls after a seek.
 *    The chosen qualities become HLS playlists (the init segment as EXT-X-MAP), which ffmpeg's HLS reader seeks reliably.
 * Either way: the best video quality for the screen, with the best audio as an external track. ExoPlayer on Android plays both kinds natively.
 */
object OnDemandDash {
    private const val TAG = "OnDemandDash"
    internal const val MAX_SEGMENTS = 50_000

    data class AudioTrack(
        val url: String,
        val language: String? = null,
        val label: String? = null,
        val bandwidth: Long = 0L,
    )

    data class SubtitleTrack(
        val url: String,
        val name: String,
        val language: String? = null,
        val mimeType: String? = null,
    )

    /** [video] and [audio] (null when the video has its own sound) to play instead of the manifest: files or loopback HLS playlists */
    data class Files(
        val video: String,
        val audio: String?,
        val height: Int,
        val audioTracks: List<AudioTrack> = emptyList(),
        val subtitles: List<SubtitleTrack> = emptyList(),
    ) {
        fun cancelAll() {
            VideoProxyRouter.cancel(video)
            VideoProxyRouter.cancel(audio)
            for (track in audioTracks) VideoProxyRouter.cancel(track.url)
            for (sub in subtitles) VideoProxyRouter.cancel(sub.url)
        }
    }

    private val client by lazy {
        val base = com.lagradost.cloudstream3.app.baseClient
        com.lagradost.desktop.net.PrivateNetworkHttp.guard(
            base.newBuilder().callTimeout(10, TimeUnit.SECONDS),
            base.dns,
        ).build()
    }

    /** The highest video the screen can show (at least 1080 lines): a 4K file on a smaller screen only costs bandwidth */
    private fun heightCap(): Int = runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.maxOf { it.displayMode.height }
    }.getOrDefault(1080).coerceAtLeast(1080)

    private class Rep(
        val url: String,
        val bandwidth: Long,
        val height: Int,
        val hasAudio: Boolean,
        val language: String? = null,
        val label: String? = null,
        val groupKey: String = "",
    )

    private class ParsedSubtitle(
        val urlOrPlaylist: String,
        val name: String,
        val language: String?,
        val mimeType: String?,
        val templated: Boolean,
    )

    private class HlsPeriod(
        val initUrl: String?,
        val segments: List<Pair<String, Double>>,
        val maxDurationSec: Double,
    )

    private class ParsedPeriod(
        val video: Rep,
        val videoHls: HlsPeriod?,
        val audios: List<Rep>,
        val audioHlsByGroup: Map<String, HlsPeriod>,
    )

    private val templateToken = Regex("""\$(RepresentationID|Bandwidth|Number|Time)(%(0)?(\d+)?([diuxX]))?\$|\$\$""")

    private fun isTextSubtitle(contentType: String, mimeType: String, codecs: String): Boolean =
        contentType == "text" ||
            mimeType == "text/vtt" ||
            mimeType.startsWith("text/") ||
            mimeType.contains("ttml") ||
            codecs.contains("wvtt") ||
            codecs.contains("stpp")

    /** What to play instead of the manifest at [url], or null when it is another kind of DASH (live, segment lists, DRM...) */
    fun resolve(url: String, headers: Map<String, String>, interceptor: okhttp3.Interceptor? = null): Files? {
        val manifestUrl = com.lagradost.desktop.net.PrivateNetworkHttp.requireAllowedHttpUrl(url)
        val cookieStore = ProxyCookieStore()
        val builder = Request.Builder().url(manifestUrl)
        for ((k, v) in headers) if (!k.equals("Range", true)) com.lagradost.desktop.net.RawHeaders.set(builder, k, v)
        val fetchClient = interceptor?.let {
            val base = com.lagradost.cloudstream3.app.baseClient
            com.lagradost.desktop.net.PrivateNetworkHttp.guard(
                base.newBuilder().callTimeout(60, TimeUnit.SECONDS).addInterceptor(it),
                base.dns,
            ).build()
        } ?: client
        val (xml, finalUrl) = fetchClient.newCall(builder.build()).execute().use { r ->
            cookieStore.rememberFromResponse(r)
            if (!r.isSuccessful || r.body.contentLength() > (8L shl 20)) return null
            r.body.string() to r.request.url.toString()
        }
        if (!xml.contains("<MPD") || (!xml.contains("SegmentBase") && !xml.contains("SegmentTemplate"))) return null
        // encrypted streams keep going through the DASH reader (keys, license)
        if (xml.contains("ContentProtection")) return null
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }.newDocumentBuilder().parse(xml.byteInputStream())
        val mpd = doc.documentElement
        if (mpd.getAttribute("type") == "dynamic") return null
        val periods = mpd.children("Period")
        if (periods.isEmpty()) return null
        if (doc.getElementsByTagName("SegmentList").length > 0) return null
        val mpdBase = mpd.baseUrl()?.let { resolveUrl(finalUrl, it) ?: return null } ?: finalUrl
        val mpdDuration = parseDuration(mpd.getAttribute("mediaPresentationDuration"))
        val cap = heightCap()

        if (periods.size == 1) {
            val period = periods.first()
            val templated = doc.getElementsByTagName("SegmentTemplate").length > 0
            val totalSeconds = parseDuration(period.getAttribute("duration")) ?: mpdDuration
            val base = period.baseUrl()?.let { resolveUrl(mpdBase, it) ?: return null } ?: mpdBase
            val videos = ArrayList<Rep>()
            val audios = ArrayList<Rep>()
            val parsedSubtitles = ArrayList<ParsedSubtitle>()
            val seenSubUrls = HashSet<String>()
            for ((setIndex, set) in period.children("AdaptationSet").withIndex()) {
                val setBase = set.baseUrl()?.let { resolveUrl(base, it) ?: return null } ?: base
                val setContentType = set.getAttribute("contentType").lowercase()
                val setMimeType = set.getAttribute("mimeType").lowercase()
                val setType = setContentType.ifEmpty { setMimeType.substringBefore('/') }
                val setLang = set.getAttribute("lang").trim().takeIf { it.isNotEmpty() }
                val setLabel = set.children("Label").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                    ?: set.getAttribute("label").trim().takeIf { it.isNotEmpty() }
                val reps = set.children("Representation")
                if (reps.isEmpty() && isTextSubtitle(setContentType, setMimeType, set.getAttribute("codecs").lowercase())) {
                    val rawSub = set.baseUrl()
                    val subUrl = rawSub?.let { resolveAllowedUrl(base, it) }
                    if (subUrl != null && seenSubUrls.add(subUrl)) {
                        val name = setLabel ?: setLang ?: "Subtitle ${parsedSubtitles.size + 1}"
                        parsedSubtitles.add(ParsedSubtitle(subUrl, name, setLang, setMimeType.ifEmpty { null }, templated = false))
                    }
                    continue
                }
                for (rep in reps) {
                    val repMime = rep.getAttribute("mimeType").lowercase().ifEmpty { setMimeType }
                    val codecs = rep.getAttribute("codecs").ifEmpty { set.getAttribute("codecs") }
                    if (isTextSubtitle(setContentType, repMime, codecs.lowercase())) {
                        val lang = rep.getAttribute("lang").trim().takeIf { it.isNotEmpty() } ?: setLang
                        val label = rep.children("Label").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                            ?: rep.getAttribute("label").trim().takeIf { it.isNotEmpty() }
                            ?: setLabel
                        val name = label ?: lang ?: "Subtitle ${parsedSubtitles.size + 1}"
                        val repBaseUrl = rep.baseUrl()
                        val setBaseUrl = set.baseUrl()
                        val directUrl = when {
                            repBaseUrl != null -> resolveAllowedUrl(setBase, repBaseUrl)
                            setBaseUrl != null && rep.children("SegmentTemplate").isEmpty() && set.children("SegmentTemplate").isEmpty() ->
                                resolveAllowedUrl(base, setBaseUrl)
                            else -> null
                        }
                        if (directUrl != null) {
                            if (seenSubUrls.add(directUrl)) {
                                parsedSubtitles.add(ParsedSubtitle(directUrl, name, lang, repMime.ifEmpty { null }, templated = false))
                            }
                        } else if (repBaseUrl == null && (rep.children("SegmentTemplate").isNotEmpty() || set.children("SegmentTemplate").isNotEmpty())) {
                            val repBase = setBase
                            val playlist = hlsOf(rep, set, repBase, totalSeconds)
                            if (playlist != null && seenSubUrls.add(playlist)) {
                                parsedSubtitles.add(ParsedSubtitle(playlist, name, lang, repMime.ifEmpty { null }, templated = true))
                            }
                        }
                        continue
                    }
                    val type = setType.ifEmpty { repMime.substringBefore('/') }
                    if (type != "video" && type != "audio") continue
                    val repBase = rep.baseUrl()?.let { resolveUrl(setBase, it) ?: return null } ?: setBase
                    val target = if (templated) {
                        val playlist = hlsOf(rep, set, repBase, totalSeconds) ?: return null
                        playlist
                    } else {
                        val fileUrl = rep.baseUrl()?.let { resolveAllowedUrl(setBase, it) } ?: return null
                        fileUrl
                    }
                    val lang = rep.getAttribute("lang").trim().takeIf { it.isNotEmpty() } ?: setLang
                    val label = rep.children("Label").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                        ?: rep.getAttribute("label").trim().takeIf { it.isNotEmpty() }
                        ?: setLabel
                    val groupKey = if (lang == null && label == null) {
                        "set:$setIndex"
                    } else {
                        "${lang.orEmpty().lowercase()}|${label.orEmpty().lowercase()}"
                    }
                    val r = Rep(
                        url = target,
                        bandwidth = rep.getAttribute("bandwidth").toLongOrNull() ?: 0L,
                        height = rep.getAttribute("height").toIntOrNull() ?: 0,
                        hasAudio = codecs.contains("mp4a") || codecs.contains("opus") || codecs.contains("ac-3") || codecs.contains("ec-3"),
                        language = lang,
                        label = label,
                        groupKey = groupKey,
                    )
                    if (type == "video") videos.add(r) else audios.add(r)
                }
            }
            if (videos.isEmpty()) return null
            val video = videos.filter { it.height in 1..cap }.maxWithOrNull(compareBy({ it.height }, { it.bandwidth }))
                ?: videos.minByOrNull { it.height } ?: return null
            val distinctAudios = if (video.hasAudio) {
                emptyList()
            } else {
                audios.groupBy { it.groupKey }
                    .values
                    .mapNotNull { group -> group.maxByOrNull { it.bandwidth } }
                    .sortedByDescending { it.bandwidth }
            }
            val sessionCookies = cookieStore.takeIf { it.isNotEmpty() }
            val finalSubtitles = parsedSubtitles.map { sub ->
                if (sub.templated) {
                    val served = HlsProxy.serve(sub.urlOrPlaylist, headers, interceptor, cookies = sessionCookies)
                    SubtitleTrack(served, sub.name, sub.language, sub.mimeType)
                } else {
                    SubtitleTrack(sub.urlOrPlaylist, sub.name, sub.language, sub.mimeType)
                }
            }
            val directStreamSubs = parsedSubtitles.filter { !it.templated }.map {
                HlsProxy.StreamSubtitle(it.urlOrPlaylist, it.name, it.language)
            }
            val directSubUrls = parsedSubtitles.filter { !it.templated }.map { it.urlOrPlaylist }.toSet()
            val kind = if (templated) "segment template as HLS" else "on-demand files"
            Log.i(TAG, "static DASH ($kind): ${video.height}p of ${videos.map { it.height }.sorted()} (cap $cap), audio tracks=${distinctAudios.size}, subtitles=${finalSubtitles.size}")
            return when {
                templated -> {
                    val videoAddr = HlsProxy.serve(
                        playlist = video.url,
                        headers = headers,
                        interceptor = interceptor,
                        cookies = sessionCookies,
                        streamSubtitles = directStreamSubs,
                    )
                    val audioList = distinctAudios.map { a ->
                        AudioTrack(
                            url = HlsProxy.serve(a.url, headers, interceptor, cookies = sessionCookies),
                            language = a.language,
                            label = a.label,
                            bandwidth = a.bandwidth,
                        )
                    }
                    Files(videoAddr, audioList.firstOrNull()?.url, video.height, audioList, finalSubtitles)
                }
                interceptor != null || sessionCookies != null -> {
                    val videoAddr = RangeProxy.wrap(
                        url = video.url,
                        headers = headers,
                        interceptor = interceptor,
                        cookies = sessionCookies,
                        allowedResources = directSubUrls,
                    )
                    val audioList = distinctAudios.map { a ->
                        AudioTrack(
                            url = RangeProxy.wrap(a.url, headers, interceptor, cookies = sessionCookies),
                            language = a.language,
                            label = a.label,
                            bandwidth = a.bandwidth,
                        )
                    }
                    Files(videoAddr, audioList.firstOrNull()?.url, video.height, audioList, finalSubtitles)
                }
                else -> {
                    val audioList = distinctAudios.map { a ->
                        AudioTrack(
                            url = a.url,
                            language = a.language,
                            label = a.label,
                            bandwidth = a.bandwidth,
                        )
                    }
                    Files(video.url, audioList.firstOrNull()?.url, video.height, audioList, finalSubtitles)
                }
            }
        }

        // Multi-period static MPD: expand each period and concatenate with #EXT-X-DISCONTINUITY into VOD HLS playlists
        val periodStarts = periods.map { parseDurationAllowZero(it.getAttribute("start")) }
        val parsedPeriods = ArrayList<ParsedPeriod>(periods.size)
        val parsedSubtitles = ArrayList<ParsedSubtitle>()
        val seenSubUrls = HashSet<String>()
        for ((pIdx, period) in periods.withIndex()) {
            val periodDuration = parseDuration(period.getAttribute("duration"))
                ?: run {
                    val s = periodStarts[pIdx]
                    val next = periodStarts.getOrNull(pIdx + 1)
                    if (s != null && next != null && next > s) next - s else null
                }
                ?: run {
                    val s = periodStarts[pIdx]
                    if (pIdx == periods.lastIndex && s != null && mpdDuration != null && mpdDuration > s) mpdDuration - s else null
                }
            val base = period.baseUrl()?.let { resolveUrl(mpdBase, it) ?: return null } ?: mpdBase
            val videos = ArrayList<Pair<Rep, HlsPeriod>>()
            val audios = ArrayList<Pair<Rep, HlsPeriod>>()
            for ((setIndex, set) in period.children("AdaptationSet").withIndex()) {
                val setBase = set.baseUrl()?.let { resolveUrl(base, it) ?: return null } ?: base
                val setContentType = set.getAttribute("contentType").lowercase()
                val setMimeType = set.getAttribute("mimeType").lowercase()
                val setType = setContentType.ifEmpty { setMimeType.substringBefore('/') }
                val setLang = set.getAttribute("lang").trim().takeIf { it.isNotEmpty() }
                val setLabel = set.children("Label").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                    ?: set.getAttribute("label").trim().takeIf { it.isNotEmpty() }
                val reps = set.children("Representation")
                if (reps.isEmpty() && isTextSubtitle(setContentType, setMimeType, set.getAttribute("codecs").lowercase())) {
                    val rawSub = set.baseUrl()
                    val subUrl = rawSub?.let { resolveAllowedUrl(base, it) }
                    if (subUrl != null && seenSubUrls.add(subUrl)) {
                        val name = setLabel ?: setLang ?: "Subtitle ${parsedSubtitles.size + 1}"
                        parsedSubtitles.add(ParsedSubtitle(subUrl, name, setLang, setMimeType.ifEmpty { null }, templated = false))
                    }
                    continue
                }
                for (rep in reps) {
                    val repMime = rep.getAttribute("mimeType").lowercase().ifEmpty { setMimeType }
                    val codecs = rep.getAttribute("codecs").ifEmpty { set.getAttribute("codecs") }
                    if (isTextSubtitle(setContentType, repMime, codecs.lowercase())) {
                        val lang = rep.getAttribute("lang").trim().takeIf { it.isNotEmpty() } ?: setLang
                        val label = rep.children("Label").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                            ?: rep.getAttribute("label").trim().takeIf { it.isNotEmpty() }
                            ?: setLabel
                        val name = label ?: lang ?: "Subtitle ${parsedSubtitles.size + 1}"
                        val repBaseUrl = rep.baseUrl()
                        val setBaseUrl = set.baseUrl()
                        val directUrl = when {
                            repBaseUrl != null -> resolveAllowedUrl(setBase, repBaseUrl)
                            setBaseUrl != null && rep.children("SegmentTemplate").isEmpty() && set.children("SegmentTemplate").isEmpty() ->
                                resolveAllowedUrl(base, setBaseUrl)
                            else -> null
                        }
                        if (directUrl != null && seenSubUrls.add(directUrl)) {
                            parsedSubtitles.add(ParsedSubtitle(directUrl, name, lang, repMime.ifEmpty { null }, templated = false))
                        }
                        continue
                    }
                    val type = setType.ifEmpty { repMime.substringBefore('/') }
                    if (type != "video" && type != "audio") continue
                    val repBase = rep.baseUrl()?.let { resolveUrl(setBase, it) ?: return null } ?: setBase
                    val hasTemplate = rep.children("SegmentTemplate").isNotEmpty() || set.children("SegmentTemplate").isNotEmpty()
                    val hlsPeriod = if (hasTemplate) {
                        periodPlaylistData(rep, set, repBase, periodDuration) ?: return null
                    } else {
                        val fileUrl = rep.baseUrl()?.let { resolveAllowedUrl(setBase, it) } ?: return null
                        val dur = periodDuration?.takeIf { it > 0.0 } ?: return null
                        HlsPeriod(initUrl = null, segments = listOf(fileUrl to dur), maxDurationSec = dur)
                    }
                    val lang = rep.getAttribute("lang").trim().takeIf { it.isNotEmpty() } ?: setLang
                    val label = rep.children("Label").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                        ?: rep.getAttribute("label").trim().takeIf { it.isNotEmpty() }
                        ?: setLabel
                    val groupKey = if (lang == null && label == null) {
                        "set:$setIndex"
                    } else {
                        "${lang.orEmpty().lowercase()}|${label.orEmpty().lowercase()}"
                    }
                    val r = Rep(
                        url = "",
                        bandwidth = rep.getAttribute("bandwidth").toLongOrNull() ?: 0L,
                        height = rep.getAttribute("height").toIntOrNull() ?: 0,
                        hasAudio = codecs.contains("mp4a") || codecs.contains("opus") || codecs.contains("ac-3") || codecs.contains("ec-3"),
                        language = lang,
                        label = label,
                        groupKey = groupKey,
                    )
                    if (type == "video") videos.add(r to hlsPeriod) else audios.add(r to hlsPeriod)
                }
            }
            if (videos.isEmpty()) return null
            val chosenVideo = videos.filter { it.first.height in 1..cap }.maxWithOrNull(compareBy({ it.first.height }, { it.first.bandwidth }))
                ?: videos.minByOrNull { it.first.height } ?: return null
            val chosenAudios = if (chosenVideo.first.hasAudio) {
                emptyList()
            } else {
                audios.groupBy { it.first.groupKey }
                    .values
                    .mapNotNull { group -> group.maxByOrNull { it.first.bandwidth } }
                    .sortedByDescending { it.first.bandwidth }
            }
            parsedPeriods.add(
                ParsedPeriod(
                    video = chosenVideo.first,
                    videoHls = chosenVideo.second,
                    audios = chosenAudios.map { it.first },
                    audioHlsByGroup = chosenAudios.associate { it.first.groupKey to it.second },
                ),
            )
        }
        val videoPlaylist = renderHlsPeriods(parsedPeriods.mapNotNull { it.videoHls }) ?: return null
        val firstPeriod = parsedPeriods.first()
        val sessionCookies = cookieStore.takeIf { it.isNotEmpty() }
        val finalSubtitles = parsedSubtitles.map { sub ->
            SubtitleTrack(sub.urlOrPlaylist, sub.name, sub.language, sub.mimeType)
        }
        val directStreamSubs = parsedSubtitles.filter { !it.templated }.map {
            HlsProxy.StreamSubtitle(it.urlOrPlaylist, it.name, it.language)
        }
        val videoAddr = HlsProxy.serve(
            playlist = videoPlaylist,
            headers = headers,
            interceptor = interceptor,
            cookies = sessionCookies,
            streamSubtitles = directStreamSubs,
        )
        val audioList = firstPeriod.audios.mapNotNull { baseAudio ->
            val audioPeriods = parsedPeriods.map { p ->
                p.audioHlsByGroup[baseAudio.groupKey]
                    ?: p.audioHlsByGroup.values.singleOrNull()
                    ?: return@mapNotNull null
            }
            val audioPlaylist = renderHlsPeriods(audioPeriods) ?: return@mapNotNull null
            AudioTrack(
                url = HlsProxy.serve(audioPlaylist, headers, interceptor, cookies = sessionCookies),
                language = baseAudio.language,
                label = baseAudio.label,
                bandwidth = baseAudio.bandwidth,
            )
        }
        val maxHeight = parsedPeriods.maxOf { it.video.height }
        Log.i(TAG, "static DASH (multi-period x${periods.size} as HLS): ${maxHeight}p, audio tracks=${audioList.size}, subtitles=${finalSubtitles.size}")
        return Files(videoAddr, audioList.firstOrNull()?.url, maxHeight, audioList, finalSubtitles)
    }

    /**
     * The HLS media playlist of a templated representation (text, addresses absolute), or null for a template this does not understand.
     * Supports `$RepresentationID$`, `$Bandwidth$`, `$Number$`, and `$Time$` with ISO/IEC 23009-1 format tags
     * (`%d`, `%5d`, `%05d`, `%05u`, `%08x`, `%08X`); a `SegmentTimeline`, or `duration` with the period length.
     */
    private fun hlsOf(rep: Element, set: Element, base: String, totalSeconds: Double?): String? {
        val period = periodPlaylistData(rep, set, base, totalSeconds) ?: return null
        return renderHlsPeriods(listOf(period))
    }

    private fun periodPlaylistData(rep: Element, set: Element, base: String, totalSeconds: Double?): HlsPeriod? {
        val repTemplate = rep.children("SegmentTemplate").firstOrNull()
        val setTemplate = set.children("SegmentTemplate").firstOrNull()
        if (repTemplate == null && setTemplate == null) return null
        fun attr(name: String): String = repTemplate?.getAttribute(name)?.takeIf { it.isNotEmpty() } ?: setTemplate?.getAttribute(name).orEmpty()
        val timescale = attr("timescale").toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val startNumber = attr("startNumber").toLongOrNull() ?: 1L
        val pto = attr("presentationTimeOffset").toLongOrNull() ?: 0L
        val media = attr("media").ifEmpty { return null }
        val init = attr("initialization")
        val id = rep.getAttribute("id")
        val bandwidth = rep.getAttribute("bandwidth")

        fun fill(t: String, number: Long, time: Long): String = templateToken.replace(t) { m ->
            if (m.value == "$$") return@replace "$"
            val ident = m.groupValues[1]
            if (ident == "RepresentationID") return@replace id
            val spec = m.groupValues[5]
            if (spec.isEmpty()) {
                return@replace when (ident) {
                    "Bandwidth" -> bandwidth
                    "Number" -> number.toString()
                    else -> time.toString()
                }
            }
            val num = when (ident) {
                "Bandwidth" -> bandwidth.toLongOrNull() ?: 0L
                "Number" -> number
                else -> time
            }
            val formatted = when (spec) {
                "d", "i" -> num.toString(10)
                "u" -> num.toULong().toString(10)
                "x" -> num.toULong().toString(16)
                "X" -> num.toULong().toString(16).uppercase(java.util.Locale.ROOT)
                else -> num.toString(10)
            }
            val width = m.groupValues[4].toIntOrNull() ?: 0
            if (width > 0 && formatted.startsWith("-")) {
                "-" + formatted.substring(1).padStart((width - 1).coerceAtLeast(0), '0')
            } else {
                formatted.padStart(width, '0')
            }
        }

        // (start time, duration) of every segment in timescale units
        val segments = ArrayList<Pair<Long, Long>>()
        val timeline = (repTemplate?.children("SegmentTimeline")?.firstOrNull() ?: setTemplate?.children("SegmentTimeline")?.firstOrNull())
        if (timeline != null) {
            var t = pto
            val entries = timeline.children("S")
            for ((i, s) in entries.withIndex()) {
                s.getAttribute("t").toLongOrNull()?.let { t = it }
                val d = s.getAttribute("d").toLongOrNull()?.takeIf { it > 0 } ?: return null
                val r = s.getAttribute("r").toLongOrNull() ?: 0L
                val remaining = (MAX_SEGMENTS - segments.size).toLong()
                val n = if (r < 0) {
                    // repeat until the next entry's start or the end of the period
                    val end = entries.getOrNull(i + 1)?.getAttribute("t")?.toLongOrNull()
                        ?: totalSeconds?.let {
                            val endDouble = pto.toDouble() + it * timescale.toDouble()
                            if (!endDouble.isFinite() || endDouble > Long.MAX_VALUE.toDouble() || endDouble < Long.MIN_VALUE.toDouble()) return null
                            endDouble.toLong()
                        } ?: return null
                    if (end < t) return null
                    val span = end - t
                    if (span < 0L) return null
                    if (span == 0L) 0L else (span - 1) / d + 1
                } else {
                    if (r >= remaining) return null
                    r + 1
                }
                if (n > remaining) return null
                repeat(n.toInt()) { segments.add(t to d); t += d }
            }
        } else {
            val d = attr("duration").toLongOrNull()?.takeIf { it > 0 } ?: return null
            val total = totalSeconds ?: return null
            val countDouble = kotlin.math.ceil(total * timescale.toDouble() / d.toDouble())
            if (!countDouble.isFinite() || countDouble <= 0.0 || countDouble > MAX_SEGMENTS.toDouble()) return null
            val count = countDouble.toLong()
            if (count <= 0L || count > MAX_SEGMENTS) return null
            for (i in 0 until count) segments.add(pto + i * d to d)
        }
        if (segments.isEmpty() || segments.size > MAX_SEGMENTS) return null

        val initUrl = if (init.isNotEmpty()) {
            resolveAllowedUrl(base, fill(init, startNumber, segments.first().first)) ?: return null
        } else null
        val resolvedSegments = ArrayList<Pair<String, Double>>(segments.size)
        var maxDurationSec = 0.0
        for ((i, seg) in segments.withIndex()) {
            val segUrl = resolveAllowedUrl(base, fill(media, startNumber + i, seg.first)) ?: return null
            val durSec = seg.second.toDouble() / timescale
            if (durSec > maxDurationSec) maxDurationSec = durSec
            resolvedSegments.add(segUrl to durSec)
        }
        return HlsPeriod(initUrl = initUrl, segments = resolvedSegments, maxDurationSec = maxDurationSec)
    }

    private fun renderHlsPeriods(periods: List<HlsPeriod>): String? {
        if (periods.isEmpty()) return null
        val totalSegs = periods.sumOf { it.segments.size }
        if (totalSegs <= 0 || totalSegs > MAX_SEGMENTS) return null
        val targetDuration = kotlin.math.ceil(periods.maxOf { it.maxDurationSec }).toLong().coerceAtLeast(1L)
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MEDIA-SEQUENCE:0\n")
        sb.append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n')
        for ((idx, period) in periods.withIndex()) {
            if (idx > 0) sb.append("#EXT-X-DISCONTINUITY\n")
            if (period.initUrl != null) {
                sb.append("#EXT-X-MAP:URI=\"").append(period.initUrl).append("\"\n")
            }
            for ((segUrl, durSec) in period.segments) {
                sb.append("#EXTINF:").append(String.format(java.util.Locale.ROOT, "%.3f", durSec)).append(",\n")
                sb.append(segUrl).append('\n')
            }
        }
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    /** ISO 8601 durations of manifests (PT2H49M4.144S) in seconds, returning null when zero or invalid */
    private fun parseDuration(v: String): Double? = parseDurationAllowZero(v)?.takeIf { it > 0 }

    /** ISO 8601 durations including PT0S (used for Period@start) */
    private fun parseDurationAllowZero(v: String): Double? {
        val trimmed = v.trim()
        if (trimmed.isEmpty()) return null
        val m = Regex("P(?:(\\d+)D)?T?(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?").matchEntire(trimmed) ?: return null
        val (d, h, min, s) = m.destructured
        if (d.isEmpty() && h.isEmpty() && min.isEmpty() && s.isEmpty()) return null
        return (d.toDoubleOrNull() ?: 0.0) * 86400 + (h.toDoubleOrNull() ?: 0.0) * 3600 + (min.toDoubleOrNull() ?: 0.0) * 60 + (s.toDoubleOrNull() ?: 0.0)
    }

    private fun resolveUrl(base: String, ref: String): String? = base.toHttpUrlOrNull()?.resolve(ref.trim())?.toString()

    private fun resolveAllowedUrl(base: String, ref: String): String? {
        val trimmed = ref.trim()
        if (trimmed.isEmpty() || trimmed.any { it == '\r' || it == '\n' || it == '"' }) return null
        val resolved = resolveUrl(base, trimmed) ?: return null
        if (resolved.any { it == '\r' || it == '\n' || it == '"' }) return null
        if (!com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(resolved)) return null
        if (!com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedPlaybackUrl(resolved, allowOwnTorrent = false)) return null
        return resolved
    }

    private fun Element.children(name: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.takeIf { it.tagName.substringAfter(':') == name }?.let(out::add)
        return out
    }

    private fun Element.baseUrl(): String? = children("BaseURL").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}
