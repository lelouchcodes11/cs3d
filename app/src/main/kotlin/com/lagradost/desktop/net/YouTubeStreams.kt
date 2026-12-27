package com.lagradost.desktop.net

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.tmdb.TrailerResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * YouTube streams for a trailer, taken from YouTube's own player service the way its iPhone app asks for them. The extractor of the library
 * (NewPipe) is tried first; when YouTube has changed something it fails and the trailer used to open in the browser. Video and sound are
 * separate files (the player opens the sound beside the video, see MpvPlayer `audioTracks`).
 */
object YouTubeStreams {
    private const val TAG = "YouTubeStreams"
    private const val CLIENT_VERSION = "20.10.4"
    private const val USER_AGENT = "com.google.ios.youtube/$CLIENT_VERSION (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
    private const val WEB_CLIENT_VERSION = "2.20250301.00.00"
    private const val WEB_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private val idPattern = Regex("(?:youtu\\.be/|youtube(?:-nocookie)?\\.com/(?:.*v=|v/|u/\\w/|embed/|shorts/|live/))([\\w-]{11})")

    data class StreamResult(
        val links: List<ExtractorLink>,
        val hasLocalizedAudio: Boolean = false,
        val hasOriginalAudio: Boolean = false,
    )

    data class TrailerSearchHit(
        val videoId: String,
        val title: String,
        val durationSec: Int? = null,
        val isClip: Boolean = false,
    )

    internal data class AudioFormat(
        val url: String,
        val mime: String,
        val bitrate: Int,
        val drc: Boolean,
        val langCode: String? = null,
        val isDefault: Boolean = false,
        val isOriginal: Boolean = false,
    )

    fun isYouTube(url: String): Boolean = idPattern.containsMatchIn(url)

    fun extractVideoId(url: String): String? = idPattern.find(url)?.groupValues?.get(1)

    suspend fun links(
        url: String,
        preferredAudioLang: String? = null,
        preferOriginal: Boolean = false,
    ): List<ExtractorLink> = resolve(url, preferredAudioLang, preferOriginal).links

    suspend fun resolve(
        url: String,
        preferredAudioLang: String? = null,
        preferOriginal: Boolean = false,
    ): StreamResult = withContext(Dispatchers.IO) {
        val id = extractVideoId(url) ?: return@withContext StreamResult(emptyList())
        try {
            fetch(id, preferredAudioLang, preferOriginal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "$id: $e")
            StreamResult(emptyList())
        }
    }

    /** Selects and orders audio streams for multi-audio YouTube videos (preferring dubbed or original track cleanly). */
    internal fun orderAudioFormats(
        audio: List<AudioFormat>,
        preferredAudioLang: String?,
        preferOriginal: Boolean,
    ): Triple<List<AudioFormat>, Boolean, Boolean> {
        if (audio.isEmpty()) return Triple(emptyList(), false, false)
        val pref = TrailerResolver.normalizeLanguageCode(preferredAudioLang)
        val distinctLangs = audio.mapNotNull { it.langCode }.distinct()
        val hasLocalized = pref != null && audio.any { it.langCode == pref }
        val hasOriginal = distinctLangs.size > 1 && audio.any { it.isOriginal || it.isDefault } &&
            audio.any { (it.isOriginal || it.isDefault) && it.langCode != pref }

        val sorted = audio.sortedWith(
            compareBy<AudioFormat>(
                { f ->
                    when {
                        !preferOriginal && pref != null && f.langCode == pref -> 0
                        preferOriginal && (f.isOriginal || f.isDefault) -> 0
                        f.isDefault -> 1
                        f.isOriginal -> 2
                        else -> 3
                    }
                },
                { it.drc },
                { if (it.mime.startsWith("audio/mp4")) 0 else 1 },
                { -it.bitrate },
            ),
        )
        return Triple(sorted, hasLocalized && hasOriginal, hasOriginal)
    }

    private suspend fun fetch(
        id: String,
        preferredAudioLang: String?,
        preferOriginal: Boolean,
    ): StreamResult {
        val hl = TrailerResolver.normalizeLanguageCode(preferredAudioLang) ?: "en"
        val body = JSONObject()
            .put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "IOS").put("clientVersion", CLIENT_VERSION).put("hl", hl)
                        .put("deviceMake", "Apple").put("deviceModel", "iPhone16,2").put("osName", "iPhone").put("osVersion", "18.3.2.22D82"),
                ),
            )
            .put("videoId", id).put("contentCheckOk", true).put("racyCheckOk", true)
        val text = app.post(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            headers = mapOf("User-Agent" to USER_AGENT, "X-YouTube-Client-Name" to "5", "X-YouTube-Client-Version" to CLIENT_VERSION),
            requestBody = body.toString().toRequestBody("application/json".toMediaType()),
            timeout = 10,
        ).text
        currentCoroutineContext().ensureActive()
        val json = JSONObject(text)
        val status = json.optJSONObject("playabilityStatus")?.optString("status")
        val streaming = json.optJSONObject("streamingData")
        if (streaming == null) {
            Log.w(TAG, "$id: no streams (status $status)")
            return StreamResult(emptyList())
        }

        // a live trailer (a premiere): the playlist plays as it is
        streaming.optString("hlsManifestUrl").takeIf { it.isNotBlank() }?.let { hls ->
            return StreamResult(
                listOf(newExtractorLink("YouTube", "YouTube Live", hls, ExtractorLinkType.M3U8) { headers = mapOf("User-Agent" to USER_AGENT) }),
            )
        }

        class VideoFormat(val url: String, val mime: String, val height: Int, val bitrate: Int)
        val video = ArrayList<VideoFormat>()
        val audioRaw = ArrayList<AudioFormat>()
        streaming.optJSONArray("adaptiveFormats")?.let { a ->
            for (i in 0 until a.length()) {
                val f = a.optJSONObject(i) ?: continue
                val u = f.optString("url").takeIf { it.isNotBlank() } ?: continue
                val mime = f.optString("mimeType")
                val bitrate = f.optInt("bitrate")
                if (mime.startsWith("audio/")) {
                    val track = f.optJSONObject("audioTrack")
                    val trackId = track?.optString("id").orEmpty()
                    val displayName = track?.optString("displayName").orEmpty()
                    val lang = TrailerResolver.normalizeLanguageCode(trackId.substringBefore('.'))
                        ?: TrailerResolver.normalizeLanguageCode(displayName)
                    val isDef = track?.optBoolean("audioIsDefault", false) ?: false
                    val isOrig = displayName.contains("original", ignoreCase = true) || trackId.endsWith(".4") && isDef
                    audioRaw += AudioFormat(u, mime, bitrate, u.contains("xtags=drc"), lang, isDef, isOrig)
                } else if (mime.startsWith("video/")) {
                    val h = f.optInt("height")
                    if (h in 1..1080) video += VideoFormat(u, mime, h, bitrate)
                }
            }
        }

        val (orderedAudio, hasLocalized, hasOriginal) = orderAudioFormats(audioRaw, preferredAudioLang, preferOriginal)
        if (orderedAudio.isEmpty()) return StreamResult(emptyList())
        val sound = orderedAudio.take(2).map { newAudioFile(it.url) }

        // up to 1080p (a 4K trailer asks a lot of the PC); H.264 decodes on every graphics card, VP9 and AV1 are the fallback
        fun codec(m: String) = when {
            m.contains("avc1") -> "H264"
            m.contains("vp9") || m.contains("vp09") -> "VP9"
            m.contains("av01") -> "AV1"
            else -> ""
        }
        val links = video.sortedWith(
            compareByDescending<VideoFormat> { it.height }.thenBy { if (codec(it.mime) == "H264") 0 else 1 },
        ).take(8).map { v ->
            newExtractorLink("YouTube", "YouTube ${codec(v.mime)}", v.url) {
                quality = v.height
                headers = mapOf("User-Agent" to USER_AGENT)
                audioTracks = sound
            }
        }
        return StreamResult(links, hasLocalizedAudio = hasLocalized, hasOriginalAudio = hasOriginal)
    }

    // ------------------------------------------------------------------ YouTube trailer / clip fallback search

    private const val SEARCH_HIT_TTL_MS = 6L * 3_600_000L
    private const val SEARCH_MISS_TTL_MS = 30L * 60_000L

    private class SearchCacheEntry(val hit: TrailerSearchHit?, val cachedAt: Long)

    internal var clock: () -> Long = System::currentTimeMillis

    private val searchCache = object : LinkedHashMap<String, SearchCacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SearchCacheEntry>?) = size > 64
    }

    internal fun clearSearchCacheForTest() {
        synchronized(searchCache) { searchCache.clear() }
        clock = System::currentTimeMillis
    }

    private val SPAM_VIDEO_REGEX = Regex(
        """(?i)\b(reaction|review|breakdown|ending\s+explained|full\s+movie|gameplay|walkthrough|ost|soundtrack|lyrical|status|shorts|edits?|amv|fan\s+made|concept\s+trailer|ai\s+trailer)\b""",
    )

    internal fun parseDurationSeconds(text: String?): Int? {
        val parts = text?.trim()?.split(':')?.mapNotNull { it.trim().toIntOrNull() } ?: return null
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private val nonWordSpaceRx = Regex("""[^\p{L}\p{N}\s]""")
    private val whitespaceSplitRx = Regex("""\s+""")

    internal fun pickBestSearchHit(
        candidates: List<TrailerSearchHit>,
        title: String,
        languageCode: String?,
        languageName: String?,
    ): TrailerSearchHit? {
        val titleTokens = title.lowercase(Locale.ROOT)
            .replace(nonWordSpaceRx, " ")
            .split(whitespaceSplitRx)
            .filter { it.length >= 2 }
            .distinct()
        if (titleTokens.isEmpty()) return null
        val langNorm = TrailerResolver.normalizeLanguageCode(languageCode)
        val langNameLower = languageName?.lowercase(Locale.ROOT)

        return candidates.mapNotNull { hit ->
            val lower = hit.title.lowercase(Locale.ROOT)
            if (SPAM_VIDEO_REGEX.containsMatchIn(lower)) return@mapNotNull null
            val dur = hit.durationSec
            if (dur != null && (dur < 15 || dur > 360)) return@mapNotNull null
            val matchedTokens = titleTokens.count { lower.contains(it) }
            val minRequired = if (titleTokens.size <= 2) titleTokens.size else (titleTokens.size * 2 + 2) / 3
            if (matchedTokens < minRequired) return@mapNotNull null

            var score = matchedTokens * 10
            val isTrailer = lower.contains("trailer") || lower.contains("teaser") || lower.contains("tráiler") || lower.contains("fragman") || lower.contains("трейлер") || lower.contains("إعلان")
            val isClip = !isTrailer && (lower.contains("clip") || lower.contains("preview") || lower.contains("scene") || lower.contains("sneak peek"))
            if (!isTrailer && !isClip) return@mapNotNull null
            score += if (isTrailer) 40 else 18
            if (lower.contains("official") || lower.contains("oficial") || lower.contains("officielle") || lower.contains("offizieller") || lower.contains("رسمي")) score += 20
            if (langNorm != null && langNorm != "en") {
                val hint = TrailerResolver.titleHintLanguage(hit.title)
                if (hint == langNorm || (langNameLower != null && lower.contains(langNameLower))) {
                    score += 35
                } else {
                    // When searching specifically for a dubbed/localized trailer, require a clear language match
                    return@mapNotNull null
                }
            }
            hit.copy(isClip = isClip) to score
        }.maxByOrNull { it.second }?.first
    }

    /**
     * Searches YouTube for a localized trailer or clip fallback, strictly off-Main with bounded caching.
     */
    suspend fun searchTrailer(
        title: String,
        year: Int?,
        languageCode: String?,
        languageName: String?,
    ): TrailerSearchHit? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return@withContext null
        val normLang = TrailerResolver.normalizeLanguageCode(languageCode)
        val cacheKey = "$cleanTitle|${year ?: ""}|${normLang ?: ""}"
        val now = clock()
        synchronized(searchCache) {
            val cached = searchCache[cacheKey]
            if (cached != null) {
                val ttl = if (cached.hit != null) SEARCH_HIT_TTL_MS else SEARCH_MISS_TTL_MS
                if (now - cached.cachedAt < ttl) return@withContext cached.hit
                searchCache.remove(cacheKey)
            }
        }

        val query = buildString {
            append(cleanTitle)
            if (year != null) append(' ').append(year)
            if (!languageName.isNullOrBlank() && normLang != "en") append(' ').append(languageName).append(" dubbed")
            append(" official trailer")
        }

        var requestSucceeded = false
        val result = try {
            val body = JSONObject()
                .put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject()
                            .put("clientName", "WEB")
                            .put("clientVersion", WEB_CLIENT_VERSION)
                            .put("hl", normLang ?: "en"),
                    ),
                )
                .put("query", query)
            val text = app.post(
                "https://www.youtube.com/youtubei/v1/search?prettyPrint=false",
                headers = mapOf("User-Agent" to WEB_USER_AGENT),
                requestBody = body.toString().toRequestBody("application/json".toMediaType()),
                timeout = 5,
            ).text
            ensureActive()
            val hits = parseSearchHits(JSONObject(text))
            requestSucceeded = true
            pickBestSearchHit(hits, cleanTitle, normLang, languageName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "searchTrailer($query): $e")
            null
        }

        ensureActive()
        if (requestSucceeded) {
            synchronized(searchCache) { searchCache[cacheKey] = SearchCacheEntry(result, clock()) }
        }
        result
    }

    private fun parseSearchHits(root: JSONObject): List<TrailerSearchHit> {
        val out = ArrayList<TrailerSearchHit>(12)
        fun walk(node: Any?) {
            if (out.size >= 16) return
            when (node) {
                is JSONObject -> {
                    val vr = node.optJSONObject("videoRenderer")
                    if (vr != null) {
                        val id = vr.optString("videoId").takeIf { it.length == 11 }
                        val titleRuns = vr.optJSONObject("title")?.optJSONArray("runs")
                        val title = buildString {
                            if (titleRuns != null) {
                                for (i in 0 until titleRuns.length()) {
                                    append(titleRuns.optJSONObject(i)?.optString("text").orEmpty())
                                }
                            } else {
                                append(vr.optJSONObject("title")?.optString("simpleText").orEmpty())
                            }
                        }.trim()
                        val lengthText = vr.optJSONObject("lengthText")?.optString("simpleText")
                        if (id != null && title.isNotBlank()) {
                            out += TrailerSearchHit(id, title, parseDurationSeconds(lengthText))
                        }
                        return
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        walk(node.opt(keys.next()))
                        if (out.size >= 16) return
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        walk(node.opt(i))
                        if (out.size >= 16) return
                    }
                }
            }
        }
        walk(root)
        return out
    }
}
