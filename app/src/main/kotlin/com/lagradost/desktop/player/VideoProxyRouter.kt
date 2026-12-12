package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AudioFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PlayListItem
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.lagradost.desktop.net.RawHeaders
import com.lagradost.desktop.net.UrlFix
import okhttp3.Interceptor
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Shared proxy routing for [ExtractorLink]s across in-app playback ([MpvPlayer]), recording ([MpvRecorder]),
 * and external players ([ExternalPlayers]). Resolves [com.lagradost.cloudstream3.MainAPI.getVideoInterceptor],
 * normalizes request headers, and wraps `VIDEO`, `M3U8`, and `DASH` links in the matching loopback proxy.
 */
object VideoProxyRouter {
    private const val TAG = "VideoProxyRouter"
    private val HOP_BY_HOP_HEADERS = setOf("host", "content-length", "connection", "accept-encoding", "range")

    fun isHls(link: ExtractorLink): Boolean =
        link.type == ExtractorLinkType.M3U8 || isHlsUrl(link.url)

    fun isDash(link: ExtractorLink): Boolean =
        link.type == ExtractorLinkType.DASH || isDashUrl(link.url)

    fun isHlsUrl(url: String): Boolean = url.contains(".m3u8", ignoreCase = true)

    fun isDashUrl(url: String): Boolean = url.substringBefore('?').endsWith(".mpd", ignoreCase = true)

    /**
     * Validates [link] for playback, recording, or external player launch.
     * For [ExtractorLinkPlayList], requires a non-empty playlist where every item URL passes both
     * [PrivateNetworkHttp.isAllowedPlaybackUrl] and [PrivateNetworkHttp.isAllowedHttpUrl].
     */
    fun isAllowedLink(link: ExtractorLink, allowOwnTorrent: Boolean = true): Boolean {
        if (link is ExtractorLinkPlayList) {
            if (link.playlist.isEmpty()) return false
            return link.playlist.all { item ->
                PrivateNetworkHttp.isAllowedPlaybackUrl(item.url, allowOwnTorrent = false) &&
                    PrivateNetworkHttp.isAllowedHttpUrl(UrlFix.encode(item.url))
            }
        }
        return PrivateNetworkHttp.isAllowedPlaybackUrl(link.url, allowOwnTorrent = allowOwnTorrent)
    }

    /**
     * Builds a VOD HLS playlist with `#EXT-X-DISCONTINUITY` separators from [playlist] after
     * validating every item URL against [PrivateNetworkHttp.isAllowedPlaybackUrl] and
     * [PrivateNetworkHttp.isAllowedHttpUrl].
     */
    internal fun buildPlaylistM3u8(playlist: List<PlayListItem>): String {
        if (playlist.isEmpty()) throw PrivateNetworkBlockedException("Blocked disallowed playback URL")
        val validatedItems = playlist.map { item ->
            if (!PrivateNetworkHttp.isAllowedPlaybackUrl(item.url, allowOwnTorrent = false)) {
                throw PrivateNetworkBlockedException("Blocked disallowed playback URL")
            }
            val encoded = UrlFix.encode(item.url)
            if (!PrivateNetworkHttp.isAllowedHttpUrl(encoded)) {
                throw PrivateNetworkBlockedException("Blocked disallowed playback URL")
            }
            val durationSec = if (item.durationUs > 0L) {
                (item.durationUs / 1_000_000.0).coerceAtLeast(0.001)
            } else {
                10.0
            }
            encoded to durationSec
        }
        val targetDuration = ceil(validatedItems.maxOf { it.second }).toLong().coerceAtLeast(1L)
        val sb = StringBuilder(256 + validatedItems.size * 96)
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-PLAYLIST-TYPE:VOD\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:0\n")
        sb.append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n')
        for ((index, pair) in validatedItems.withIndex()) {
            if (index > 0) sb.append("#EXT-X-DISCONTINUITY\n")
            sb.append("#EXTINF:").append(String.format(Locale.ROOT, "%.3f", pair.second)).append(",\n")
            sb.append(pair.first).append('\n')
        }
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    /** Resolves the extension's video interceptor for [link], or null when none is defined or resolution fails. */
    fun resolveInterceptor(link: ExtractorLink): Interceptor? =
        runCatching {
            APIHolder.getApiFromNameNull(link.source)?.getVideoInterceptor(link)
        }.onFailure {
            Log.w(TAG, "getVideoInterceptor of ${link.source} failed: ${it.message}")
        }.getOrNull()

    /** Normalizes headers for outbound proxy requests: ensures a User-Agent, preserves link headers (minus Range), and applies link.referer when absent. */
    fun normalizeHeaders(link: ExtractorLink, defaultUserAgent: String = USER_AGENT): Map<String, String> = buildMap {
        val hasUa = link.headers.entries.any { it.key.equals("User-Agent", ignoreCase = true) && it.value.isNotBlank() }
        if (!hasUa) put("User-Agent", defaultUserAgent)
        for ((k, v) in link.headers) {
            if (k.lowercase() in HOP_BY_HOP_HEADERS) continue
            if (k.equals("User-Agent", ignoreCase = true) && v.isBlank()) continue
            put(k, v)
        }
        val hasReferer = link.headers.entries.any { it.key.equals("Referer", ignoreCase = true) && it.value.isNotBlank() }
        if (link.referer.isNotBlank() && !hasReferer) put("Referer", link.referer)
    }

    /** Merges [track]'s per-track headers case-insensitively over [link]'s normalized headers, stripping hop-by-hop headers. */
    fun normalizeAudioHeaders(
        link: ExtractorLink,
        track: AudioFile,
        defaultUserAgent: String = USER_AGENT,
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>(normalizeHeaders(link, defaultUserAgent))
        for ((k, v) in track.headers.orEmpty()) {
            if (k.lowercase() in HOP_BY_HOP_HEADERS) continue
            if (k.equals("User-Agent", ignoreCase = true) && v.isBlank()) continue
            merged.keys.removeIf { it.equals(k, ignoreCase = true) }
            merged[k] = v
        }
        return merged
    }

    /**
     * Wraps an external [AudioFile] track in the matching loopback proxy when per-track headers, a [VideoInterceptor],
     * or a probed HLS/DASH manifest are present; returns the encoded URL directly when none are needed.
     */
    fun wrapAudioTrack(
        link: ExtractorLink,
        track: AudioFile,
        headers: Map<String, String>? = null,
        interceptor: Interceptor? = resolveInterceptor(link),
        defaultUserAgent: String = USER_AGENT,
        forcedType: ExtractorLinkType? = null,
        allowProbe: Boolean = true,
    ): String {
        val address = UrlFix.encode(track.url)
        val hasCustomHeaders = !track.headers.isNullOrEmpty()
        val merged = headers ?: normalizeAudioHeaders(link, track, defaultUserAgent)
        val probedType = forcedType ?: when {
            isDashUrl(address) -> ExtractorLinkType.DASH
            isHlsUrl(address) -> ExtractorLinkType.M3U8
            allowProbe && PrivateNetworkHttp.isAllowedHttpUrl(address) -> probeManifestType(address, merged, interceptor)
            else -> null
        }
        if (!hasCustomHeaders && interceptor == null && probedType == null) return address
        return when {
            probedType == ExtractorLinkType.DASH -> DashProxy.wrap(
                url = address,
                headers = merged,
                interceptor = interceptor,
            )
            probedType == ExtractorLinkType.M3U8 -> HlsProxy.wrap(
                url = address,
                headers = merged,
                interceptor = interceptor,
                proxyMedia = hasCustomHeaders,
            )
            else -> RangeProxy.wrap(
                url = address,
                headers = merged,
                interceptor = interceptor,
            )
        }
    }

    private const val PROBE_MAX_BYTES = 512
    private const val PROBE_CONNECT_TIMEOUT_SECONDS = 3L
    private const val PROBE_READ_TIMEOUT_SECONDS = 3L
    private const val PROBE_CALL_TIMEOUT_SECONDS = 4L

    private val KNOWN_DIRECT_MEDIA_EXTENSIONS = setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "wmv",
        "m4a", "mp3", "ogg", "opus", "flac", "aac", "wav", "ts", "mts", "m2ts",
    )

    internal fun isKnownDirectMediaUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#')
        val lastSegment = path.substringAfterLast('/')
        val dot = lastSegment.lastIndexOf('.')
        if (dot <= 0 || dot == lastSegment.lastIndex) return false
        return lastSegment.substring(dot + 1).lowercase() in KNOWN_DIRECT_MEDIA_EXTENSIONS
    }

    /**
     * Bounded, SSRF-guarded manifest probe for public HTTP URLs without `.m3u8` or `.mpd` extensions.
     * Sends a short-timeout `Range: bytes=0-511` request, reads at most 512 bytes, and classifies with [sniffManifestType].
     * Returns null for disallowed/private URLs, obvious direct media files, non-manifest responses, or transient network errors.
     */
    fun probeManifestType(
        url: String,
        headers: Map<String, String> = emptyMap(),
        interceptor: Interceptor? = null,
    ): ExtractorLinkType? {
        val encoded = UrlFix.encode(url)
        if (isHlsUrl(encoded)) return ExtractorLinkType.M3U8
        if (isDashUrl(encoded)) return ExtractorLinkType.DASH
        if (isKnownDirectMediaUrl(encoded)) return null
        if (!PrivateNetworkHttp.isAllowedHttpUrl(encoded)) return null
        return runCatching {
            val httpUrl = PrivateNetworkHttp.requireAllowedHttpUrl(encoded)
            val base = com.lagradost.cloudstream3.app.baseClient
            val builder = base.newBuilder()
                .connectTimeout(PROBE_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(PROBE_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(PROBE_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (interceptor != null) builder.addInterceptor(interceptor)
            val client = PrivateNetworkHttp.guard(builder, base.dns).build()

            val reqBuilder = Request.Builder().url(httpUrl).get()
            var hasUa = false
            for ((k, v) in headers) {
                if (k.lowercase() in HOP_BY_HOP_HEADERS) continue
                if (k.equals("User-Agent", ignoreCase = true)) {
                    if (v.isBlank()) continue
                    hasUa = true
                }
                RawHeaders.set(reqBuilder, k, v)
            }
            if (!hasUa) reqBuilder.header("User-Agent", USER_AGENT)
            reqBuilder.header("Range", "bytes=0-${PROBE_MAX_BYTES - 1}")

            client.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val contentType = response.header("Content-Type")
                sniffManifestType(contentType, null)?.let { return@runCatching it }
                val headBytes = response.body.byteStream().use { stream ->
                    stream.readNBytes(PROBE_MAX_BYTES)
                }
                sniffManifestType(contentType, headBytes)?.let { return@runCatching it }
                val finalUrl = response.request.url.toString()
                when {
                    isHlsUrl(finalUrl) -> ExtractorLinkType.M3U8
                    isDashUrl(finalUrl) -> ExtractorLinkType.DASH
                    else -> null
                }
            }
        }.onFailure { err ->
            if (err is PrivateNetworkBlockedException) {
                Log.w(TAG, "manifest probe blocked: ${err.message}")
            } else {
                Log.d(TAG, "manifest probe skipped/failed for ${encoded.take(100)}: ${err.message}")
            }
        }.getOrNull()
    }

    /**
     * Probes [link] when it is a public HTTP URL without an explicit `M3U8` or `DASH` type and without `.m3u8`/`.mpd` extensions.
     * Returns null when [link] already declares a known manifest type, is a playlist/torrent/magnet, or does not sniff as HLS/DASH.
     */
    fun probeManifestType(
        link: ExtractorLink,
        headers: Map<String, String> = normalizeHeaders(link),
        interceptor: Interceptor? = null,
    ): ExtractorLinkType? {
        if (link is ExtractorLinkPlayList) return null
        if (isHls(link) || isDash(link)) return null
        if (link.type == ExtractorLinkType.TORRENT || link.type == ExtractorLinkType.MAGNET) return null
        return probeManifestType(link.url, headers, interceptor)
    }

    /** Sniffs HLS (`#EXTM3U`) or DASH (`<MPD`) manifest types from HTTP `Content-Type` and/or leading response bytes. */
    fun sniffManifestType(contentType: String?, headBytes: ByteArray? = null): ExtractorLinkType? {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase()
        if (ct != null) {
            if (ct.contains("mpegurl")) return ExtractorLinkType.M3U8
            if (ct.contains("dash+xml")) return ExtractorLinkType.DASH
        }
        if (headBytes != null && headBytes.isNotEmpty()) {
            val head = String(headBytes, 0, minOf(headBytes.size, 512), Charsets.UTF_8)
                .removePrefix("\uFEFF")
                .trimStart()
            if (head.startsWith("#EXTM3U")) return ExtractorLinkType.M3U8
            if (head.startsWith("<MPD", ignoreCase = true) ||
                (head.startsWith("<?xml", ignoreCase = true) && head.contains("<MPD", ignoreCase = true))
            ) {
                return ExtractorLinkType.DASH
            }
        }
        return null
    }

    /** Wraps [link] in [DashProxy], [HlsProxy], or [RangeProxy] with normalized headers and the resolved interceptor. */
    fun wrap(
        link: ExtractorLink,
        headers: Map<String, String> = normalizeHeaders(link),
        interceptor: Interceptor? = resolveInterceptor(link),
        dashMaxBandwidth: Long = 0L,
        dashExactBandwidth: Long = 0L,
        startBehindSeconds: Double = 0.0,
        audioLanguage: String? = null,
        forcedType: ExtractorLinkType? = null,
        clearKeys: Map<String, String> = emptyMap(),
        proxyMedia: Boolean = false,
    ): String {
        if (link is ExtractorLinkPlayList) {
            val playlist = buildPlaylistM3u8(link.playlist)
            return HlsProxy.serve(
                playlist = playlist,
                headers = headers,
                interceptor = interceptor,
            )
        }
        val address = UrlFix.encode(link.url)
        return when {
            forcedType == ExtractorLinkType.DASH || isDash(link) -> DashProxy.wrap(
                url = address,
                headers = headers,
                maxBandwidth = dashMaxBandwidth,
                startBehindSeconds = startBehindSeconds,
                exactBandwidth = dashExactBandwidth,
                interceptor = interceptor,
                clearKeys = clearKeys,
            )
            forcedType == ExtractorLinkType.M3U8 || isHls(link) -> HlsProxy.wrap(
                url = address,
                headers = headers,
                interceptor = interceptor,
                startBehindSeconds = startBehindSeconds,
                audioLanguage = audioLanguage,
                proxyMedia = proxyMedia,
            )
            else -> RangeProxy.wrap(
                url = address,
                headers = headers,
                interceptor = interceptor,
            )
        }
    }

    /** Cancels any active proxy entry associated with [address] across all loopback proxies. */
    fun cancel(address: String?) {
        if (address == null) return
        runCatching { DashProxy.cancel(address) }
        runCatching { HlsProxy.cancel(address) }
        runCatching { RangeProxy.cancel(address) }
    }
}
