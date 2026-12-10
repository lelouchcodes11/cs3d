package com.lagradost.desktop.player

import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.net.UrlFix
import okhttp3.Interceptor

/**
 * Shared proxy routing for [ExtractorLink]s across in-app playback ([MpvPlayer]), recording ([MpvRecorder]),
 * and external players ([ExternalPlayers]). Resolves [com.lagradost.cloudstream3.MainAPI.getVideoInterceptor],
 * normalizes request headers, and wraps `VIDEO`, `M3U8`, and `DASH` links in the matching loopback proxy.
 */
object VideoProxyRouter {
    private const val TAG = "VideoProxyRouter"

    fun isHls(link: ExtractorLink): Boolean =
        link.type == ExtractorLinkType.M3U8 || link.url.contains(".m3u8", ignoreCase = true)

    fun isDash(link: ExtractorLink): Boolean =
        link.type == ExtractorLinkType.DASH || link.url.substringBefore('?').endsWith(".mpd", ignoreCase = true)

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
            if (k.equals("Range", ignoreCase = true)) continue
            if (k.equals("User-Agent", ignoreCase = true) && v.isBlank()) continue
            put(k, v)
        }
        val hasReferer = link.headers.entries.any { it.key.equals("Referer", ignoreCase = true) && it.value.isNotBlank() }
        if (link.referer.isNotBlank() && !hasReferer) put("Referer", link.referer)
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
    ): String {
        val address = UrlFix.encode(link.url)
        return when {
            isDash(link) -> DashProxy.wrap(
                url = address,
                headers = headers,
                maxBandwidth = dashMaxBandwidth,
                startBehindSeconds = startBehindSeconds,
                exactBandwidth = dashExactBandwidth,
                interceptor = interceptor,
            )
            isHls(link) -> HlsProxy.wrap(
                url = address,
                headers = headers,
                interceptor = interceptor,
                startBehindSeconds = startBehindSeconds,
                audioLanguage = audioLanguage,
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
