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

    /** [video] and [audio] (null when the video has its own sound) to play instead of the manifest: files or loopback HLS playlists */
    data class Files(val video: String, val audio: String?, val height: Int)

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

    private class Rep(val url: String, val bandwidth: Long, val height: Int, val hasAudio: Boolean)

    /** What to play instead of the manifest at [url], or null when it is another kind of DASH (live, segment lists, DRM...) */
    fun resolve(url: String, headers: Map<String, String>, interceptor: okhttp3.Interceptor? = null): Files? {
        val manifestUrl = com.lagradost.desktop.net.PrivateNetworkHttp.requireAllowedHttpUrl(url)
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
        // several periods (ads, chapters) are left to the DASH reader
        if (periods.size != 1) return null
        val period = periods.first()
        if (doc.getElementsByTagName("SegmentList").length > 0) return null
        val templated = doc.getElementsByTagName("SegmentTemplate").length > 0
        val totalSeconds = parseDuration(period.getAttribute("duration")) ?: parseDuration(mpd.getAttribute("mediaPresentationDuration"))

        var base = finalUrl
        for (e in listOf(mpd, period)) {
            val rawBase = e.baseUrl()
            if (rawBase != null) {
                base = resolveUrl(base, rawBase) ?: return null
            }
        }
        val videos = ArrayList<Rep>()
        val audios = ArrayList<Rep>()
        for (set in period.children("AdaptationSet")) {
            val setBase = set.baseUrl()?.let { resolveUrl(base, it) ?: return null } ?: base
            val setType = set.getAttribute("contentType").ifEmpty { set.getAttribute("mimeType").substringBefore('/') }
            for (rep in set.children("Representation")) {
                val type = setType.ifEmpty { rep.getAttribute("mimeType").substringBefore('/') }
                if (type != "video" && type != "audio") continue
                val repBase = rep.baseUrl()?.let { resolveUrl(setBase, it) ?: return null } ?: setBase
                val target = if (templated) {
                    val playlist = hlsOf(rep, set, repBase, totalSeconds) ?: return null
                    playlist
                } else {
                    val fileUrl = rep.baseUrl()?.let { resolveAllowedUrl(setBase, it) } ?: return null
                    fileUrl
                }
                val codecs = rep.getAttribute("codecs").ifEmpty { set.getAttribute("codecs") }
                val r = Rep(
                    target, rep.getAttribute("bandwidth").toLongOrNull() ?: 0L, rep.getAttribute("height").toIntOrNull() ?: 0,
                    codecs.contains("mp4a") || codecs.contains("opus") || codecs.contains("ac-3") || codecs.contains("ec-3"),
                )
                if (type == "video") videos.add(r) else audios.add(r)
            }
        }
        if (videos.isEmpty()) return null
        val cap = heightCap()
        val video = videos.filter { it.height in 1..cap }.maxWithOrNull(compareBy({ it.height }, { it.bandwidth }))
            ?: videos.minByOrNull { it.height } ?: return null
        val audio = if (video.hasAudio) null else audios.maxByOrNull { it.bandwidth }?.url
        val kind = if (templated) "segment template as HLS" else "on-demand files"
        Log.i(TAG, "static DASH ($kind): ${video.height}p of ${videos.map { it.height }.sorted()} (cap $cap), audio ${if (audio != null) "separate" else "in the video"}")
        return when {
            templated -> Files(
                HlsProxy.serve(video.url, headers, interceptor),
                audio?.let { HlsProxy.serve(it, headers, interceptor) },
                video.height,
            )
            interceptor != null -> Files(
                RangeProxy.wrap(video.url, headers, interceptor),
                audio?.let { RangeProxy.wrap(it, headers, interceptor) },
                video.height,
            )
            else -> Files(video.url, audio, video.height)
        }
    }

    /**
     * The HLS media playlist of a templated representation (text, addresses absolute), or null for a template this does not understand.
     * `$RepresentationID$`, `$Bandwidth$`, `$Number$` and `$Time$` (also with a width like `%05d`); a `SegmentTimeline`, or `duration`
     * with the period length.
     */
    private fun hlsOf(rep: Element, set: Element, base: String, totalSeconds: Double?): String? {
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

        fun fill(t: String, number: Long, time: Long): String = Regex("\\$(RepresentationID|Bandwidth|Number|Time)(%0(\\d+)d)?\\$|\\$\\$").replace(t) { m ->
            if (m.value == "$$") return@replace "$"
            val v = when (m.groupValues[1]) {
                "RepresentationID" -> return@replace id
                "Bandwidth" -> bandwidth
                "Number" -> number.toString()
                else -> time.toString()
            }
            val width = m.groupValues[3].toIntOrNull() ?: 0
            v.padStart(width, '0')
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

        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MEDIA-SEQUENCE:0\n")
        sb.append("#EXT-X-TARGETDURATION:").append(kotlin.math.ceil(segments.maxOf { it.second }.toDouble() / timescale).toLong()).append('\n')
        if (init.isNotEmpty()) {
            val initUrl = resolveAllowedUrl(base, fill(init, startNumber, segments.first().first)) ?: return null
            sb.append("#EXT-X-MAP:URI=\"").append(initUrl).append("\"\n")
        }
        for ((i, seg) in segments.withIndex()) {
            val segUrl = resolveAllowedUrl(base, fill(media, startNumber + i, seg.first)) ?: return null
            sb.append("#EXTINF:").append(String.format(java.util.Locale.ROOT, "%.3f", seg.second.toDouble() / timescale)).append(",\n")
            sb.append(segUrl).append('\n')
        }
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    /** ISO 8601 durations of manifests (PT2H49M4.144S) in seconds */
    private fun parseDuration(v: String): Double? {
        val m = Regex("P(?:(\\d+)D)?T?(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?").matchEntire(v.trim()) ?: return null
        val (d, h, min, s) = m.destructured
        val total = (d.toDoubleOrNull() ?: 0.0) * 86400 + (h.toDoubleOrNull() ?: 0.0) * 3600 + (min.toDoubleOrNull() ?: 0.0) * 60 + (s.toDoubleOrNull() ?: 0.0)
        return total.takeIf { it > 0 }
    }

    private fun resolveUrl(base: String, ref: String): String? = base.toHttpUrlOrNull()?.resolve(ref.trim())?.toString()

    private fun resolveAllowedUrl(base: String, ref: String): String? {
        val trimmed = ref.trim()
        if (trimmed.isEmpty() || trimmed.any { it == '\r' || it == '\n' || it == '"' }) return null
        val resolved = resolveUrl(base, trimmed) ?: return null
        if (resolved.any { it == '\r' || it == '\n' || it == '"' }) return null
        if (!com.lagradost.desktop.net.PrivateNetworkHttp.isAllowedHttpUrl(resolved)) return null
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
