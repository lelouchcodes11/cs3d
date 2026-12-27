package com.lagradost.desktop.tmdb

import com.lagradost.desktop.net.YouTubeStreams
import com.lagradost.desktop.ui.fluent.Motion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

enum class TrailerAudioKind { Localized, Original }

data class TrailerCandidate(
    val url: String,
    val key: String?,
    val title: String,
    val language: String?,
    val kind: TrailerAudioKind,
    val isClipFallback: Boolean = false,
    val official: Boolean = false,
    val source: String = "TMDB",
)

data class ResolvedTrailers(
    val localized: TrailerCandidate? = null,
    val original: TrailerCandidate? = null,
    val extraUrls: List<String> = emptyList(),
) {
    val defaultCandidate: TrailerCandidate?
        get() = localized ?: original

    val hasAny: Boolean
        get() = defaultCandidate != null || extraUrls.isNotEmpty()

    val hasBothVersions: Boolean
        get() = localized != null && original != null && localized.url != original.url

    fun forKind(kind: TrailerAudioKind): TrailerCandidate? = when (kind) {
        TrailerAudioKind.Localized -> localized ?: original
        TrailerAudioKind.Original -> original ?: localized
    }

    fun urlsForKind(kind: TrailerAudioKind): List<String> {
        val primary = forKind(kind)?.url
        val secondary = when (kind) {
            TrailerAudioKind.Localized -> original?.url
            TrailerAudioKind.Original -> localized?.url
        }
        return (listOfNotNull(primary, secondary) + extraUrls).distinct()
    }

    val allUrls: List<String>
        get() = (listOfNotNull(localized?.url, original?.url) + extraUrls).distinct()
}

/** Pure policy evaluator for auto-playing muted trailer previews in the Details header. */
object HeaderTrailerPolicy {
    fun shouldAutoPlay(
        showTrailers: Boolean,
        autoPlayPref: Boolean,
        lowEndActive: Boolean,
        motion: Motion,
    ): Boolean = showTrailers && autoPlayPref && !lowEndActive && motion == Motion.Full

    fun pauseReason(
        showTrailers: Boolean,
        autoPlayPref: Boolean,
        lowEndActive: Boolean,
        motion: Motion,
    ): String? = when {
        !showTrailers -> "Trailers are turned off."
        !autoPlayPref -> null
        lowEndActive -> "Low-end PC mode is active: header trailer preview is paused while this preference stays saved."
        motion != Motion.Full -> "Animations are reduced or off: header trailer preview is paused while this preference stays saved."
        else -> null
    }
}

object TrailerResolver {
    private val ISO3_TO_ISO1 = mapOf(
        "eng" to "en", "hin" to "hi", "spa" to "es", "ara" to "ar", "tur" to "tr",
        "fra" to "fr", "fre" to "fr", "deu" to "de", "ger" to "de", "por" to "pt",
        "rus" to "ru", "ind" to "id", "jpn" to "ja", "kor" to "ko", "zho" to "zh",
        "chi" to "zh", "ita" to "it", "tam" to "ta", "tel" to "te", "mal" to "ml",
        "kan" to "kn", "ben" to "bn", "mar" to "mr", "urd" to "ur", "tha" to "th",
        "vie" to "vi", "pol" to "pl", "nld" to "nl", "dut" to "nl", "swe" to "sv",
        "fas" to "fa", "per" to "fa", "heb" to "he", "ukr" to "uk", "msa" to "ms",
        "may" to "ms", "fil" to "tl", "tgl" to "tl",
    )

    private val NAME_TO_ISO1 = mapOf(
        "english" to "en", "hindi" to "hi", "spanish" to "es", "espanol" to "es", "español" to "es",
        "latino" to "es", "castellano" to "es", "arabic" to "ar", "turkish" to "tr", "turkce" to "tr",
        "türkçe" to "tr", "french" to "fr", "francais" to "fr", "français" to "fr", "german" to "de",
        "deutsch" to "de", "portuguese" to "pt", "portugues" to "pt", "português" to "pt",
        "russian" to "ru", "indonesian" to "id", "bahasa" to "id", "japanese" to "ja",
        "korean" to "ko", "chinese" to "zh", "mandarin" to "zh", "italian" to "it", "italiano" to "it",
        "tamil" to "ta", "telugu" to "te", "malayalam" to "ml", "kannada" to "kn", "bengali" to "bn",
        "urdu" to "ur", "thai" to "th", "vietnamese" to "vi", "polish" to "pl", "dutch" to "nl",
    )

    private val LANGUAGE_DISPLAY = mapOf(
        "en" to "English", "hi" to "Hindi", "es" to "Spanish", "ar" to "Arabic", "tr" to "Turkish",
        "fr" to "French", "de" to "German", "pt" to "Portuguese", "ru" to "Russian", "id" to "Indonesian",
        "ja" to "Japanese", "ko" to "Korean", "zh" to "Chinese", "it" to "Italian", "ta" to "Tamil",
        "te" to "Telugu", "ml" to "Malayalam", "kn" to "Kannada", "bn" to "Bengali", "ur" to "Urdu",
        "th" to "Thai", "vi" to "Vietnamese", "pl" to "Polish", "nl" to "Dutch",
    )

    private val DUB_TITLE_HINTS: List<Pair<String, Regex>> = listOf(
        "hi" to Regex("""(?i)\b(hindi(\s+dub(bed)?)?|हिंदी)\b"""),
        "es" to Regex("""(?i)\b(español|espanol|latino|castellano|doblado|spanish\s+dub)\b"""),
        "ar" to Regex("""(?i)(\b(arabic\s+dub|مدبلج|بالعربية)\b|مدبلج)"""),
        "tr" to Regex("""(?i)\b(türkçe\s+dublaj|turkce\s+dublaj|dublaj|turkish\s+dub)\b"""),
        "fr" to Regex("""(?i)\b(vf|vff|français|francais|french\s+dub)\b"""),
        "de" to Regex("""(?i)\b(deutsch|german\s+dub)\b"""),
        "pt" to Regex("""(?i)\b(dublado|português|portugues|pt-br|portuguese\s+dub)\b"""),
        "ru" to Regex("""(?i)(\b(russian\s+dub)\b|дубляж|на русском)"""),
        "id" to Regex("""(?i)\b(dub\s+indo|bahasa\s+indonesia|indonesian\s+dub)\b"""),
        "ta" to Regex("""(?i)\b(tamil(\s+dub(bed)?)?)\b"""),
        "te" to Regex("""(?i)\b(telugu(\s+dub(bed)?)?)\b"""),
        "en" to Regex("""(?i)\b(english\s+dub(bed)?|eng\s+dub)\b"""),
    )

    private val NOISE_TITLE_REGEX = Regex(
        """(?i)\b(reaction|review|breakdown|ending\s+explained|behind\s+the\s+scenes|interview|making\s+of|bloopers|cast\s+interview|fan\s+made)\b""",
    )

    /** Normalizes ISO 639-1, ISO 639-2/B/T, BCP-47 tags ("hi-IN"), or language names ("Hindi") to a 2-letter code. */
    fun normalizeLanguageCode(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        if (cleaned == "und" || cleaned == "null" || cleaned == "none" || cleaned == "auto") return null
        val head = cleaned.substringBefore('-').substringBefore('_').substringBefore(' ').trim()
        if (head.length == 2 && head.all { it in 'a'..'z' }) return head
        ISO3_TO_ISO1[head]?.let { return it }
        NAME_TO_ISO1[cleaned]?.let { return it }
        NAME_TO_ISO1[head]?.let { return it }
        // Handle labels like "Hindi (India)" or "Spanish - Latin America"
        val firstWord = cleaned.split(Regex("""[\s(\[/-]+""")).firstOrNull()?.trim()
        if (!firstWord.isNullOrBlank()) {
            ISO3_TO_ISO1[firstWord]?.let { return it }
            NAME_TO_ISO1[firstWord]?.let { return it }
        }
        return null
    }

    fun languageDisplayName(code: String?): String? {
        val norm = normalizeLanguageCode(code) ?: return null
        return LANGUAGE_DISPLAY[norm] ?: Locale(norm).getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() }
    }

    internal fun titleHintLanguage(name: String): String? {
        for ((lang, regex) in DUB_TITLE_HINTS) {
            if (regex.containsMatchIn(name)) return lang
        }
        return null
    }

    internal fun effectiveLanguage(video: TmdbVideo): String? {
        val hint = titleHintLanguage(video.name)
        val tag = normalizeLanguageCode(video.language)
        // Explicit dub marker in title (e.g. "Hindi Dubbed Trailer" uploaded with en metadata) overrides generic tag
        return hint ?: tag
    }

    internal fun isClipFallbackType(type: String): Boolean {
        val t = type.trim().lowercase(Locale.ROOT)
        return t != "trailer" && t != "teaser"
    }

    internal fun videoScore(video: TmdbVideo, preferredRegion: String?): Int {
        val typeScore = when (video.type.trim().lowercase(Locale.ROOT)) {
            "trailer" -> if (video.official) 100 else 80
            "teaser" -> if (video.official) 65 else 50
            "clip" -> if (video.official) 38 else 26
            "opening credits" -> if (video.official) 22 else 14
            "featurette" -> if (video.official) 16 else 10
            else -> if (video.official) 8 else 4
        }
        var bonus = 0
        if (!preferredRegion.isNullOrBlank() && video.country.equals(preferredRegion, ignoreCase = true)) bonus += 8
        if (video.size >= 1080) bonus += 4 else if (video.size >= 720) bonus += 2
        if (NOISE_TITLE_REGEX.containsMatchIn(video.name)) bonus -= 40
        return typeScore + bonus
    }

    private fun toCandidate(video: TmdbVideo, kind: TrailerAudioKind): TrailerCandidate = TrailerCandidate(
        url = video.youtubeUrl,
        key = video.key,
        title = video.name.ifBlank { video.type.ifBlank { "Trailer" } },
        language = effectiveLanguage(video),
        kind = kind,
        isClipFallback = isClipFallbackType(video.type),
        official = video.official,
        source = "TMDB",
    )

    /**
     * Pure selection algorithm: picks the best localized/dubbed and original trailer/teaser/clip candidates
     * from TMDB videos and extension trailer URLs.
     */
    fun select(
        videos: List<TmdbVideo>,
        preferredLang: String?,
        originalLang: String?,
        preferredRegion: String? = null,
        extensionUrls: List<String> = emptyList(),
    ): ResolvedTrailers {
        val yt = videos
            .filter { it.site.equals("YouTube", ignoreCase = true) && it.key.isNotBlank() }
            .distinctBy { it.key }
        val pref = normalizeLanguageCode(preferredLang)
        val orig = normalizeLanguageCode(originalLang)
        val wantsLocalized = pref != null && (orig == null || pref != orig)

        val scored = yt.mapIndexed { idx, v ->
            Triple(v, videoScore(v, preferredRegion), idx)
        }.sortedWith(
            compareByDescending<Triple<TmdbVideo, Int, Int>> { it.second }
                .thenByDescending { it.first.publishedAt.orEmpty() }
                .thenBy { it.third },
        )

        var localizedVideo: TmdbVideo? = null
        var originalVideo: TmdbVideo? = null

        if (wantsLocalized) {
            localizedVideo = scored.firstOrNull { (v, _, _) ->
                effectiveLanguage(v) == pref
            }?.first

            // Prefer original-language video without an explicit foreign dub hint in its title
            originalVideo = scored.firstOrNull { (v, _, _) ->
                v.key != localizedVideo?.key &&
                    orig != null &&
                    effectiveLanguage(v) == orig &&
                    (titleHintLanguage(v.name) == null || titleHintLanguage(v.name) == orig)
            }?.first
                ?: scored.firstOrNull { (v, _, _) ->
                    v.key != localizedVideo?.key &&
                        pref != "en" &&
                        effectiveLanguage(v) == "en"
                }?.first
                ?: scored.firstOrNull { (v, _, _) ->
                    v.key != localizedVideo?.key
                }?.first
        } else {
            originalVideo = scored.firstOrNull { (v, _, _) ->
                orig != null && effectiveLanguage(v) == orig
            }?.first
                ?: scored.firstOrNull { (v, _, _) ->
                    effectiveLanguage(v) == "en"
                }?.first
                ?: scored.firstOrNull()?.first
        }

        val localizedCand = localizedVideo?.let { toCandidate(it, TrailerAudioKind.Localized) }
        var originalCand = originalVideo?.let { toCandidate(it, TrailerAudioKind.Original) }

        val cleanExt = extensionUrls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (localizedCand == null && originalCand == null && cleanExt.isNotEmpty()) {
            val firstExt = cleanExt.first()
            originalCand = TrailerCandidate(
                url = firstExt,
                key = null,
                title = "Trailer",
                language = orig,
                kind = TrailerAudioKind.Original,
                isClipFallback = false,
                official = false,
                source = "Extension",
            )
        }

        val usedUrls = setOfNotNull(localizedCand?.url, originalCand?.url)
        val extra = buildList {
            for (u in cleanExt) if (u !in usedUrls) add(u)
            for ((v, _, _) in scored.take(6)) {
                val u = v.youtubeUrl
                if (u !in usedUrls) add(u)
            }
        }.distinct()

        return ResolvedTrailers(
            localized = localizedCand,
            original = originalCand,
            extraUrls = extra,
        )
    }

    private const val CACHE_TTL_MS = 6L * 3_600_000L

    private class CacheEntry(val value: ResolvedTrailers, val cachedAt: Long)

    internal var clock: () -> Long = System::currentTimeMillis

    private val resolvedCache = object : LinkedHashMap<String, CacheEntry>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?) = size > 48
    }

    internal fun clearCacheForTest() {
        synchronized(resolvedCache) { resolvedCache.clear() }
        clock = System::currentTimeMillis
    }

    /**
     * Full non-blocking trailer resolution on [Dispatchers.IO]:
     * 1. Merges TMDB videos for preferred language, original language, and English.
     * 2. Selects Localized (dubbed) + Original candidates (falling back to teasers/clips).
     * 3. Falls back to a YouTube trailer/clip search when TMDB lacks a localized or any trailer.
     */
    suspend fun resolve(
        title: String,
        year: Int?,
        tmdb: TmdbInfo?,
        preferredLang: String?,
        preferredRegion: String?,
        extensionUrls: List<String> = emptyList(),
        fetchMoreVideos: suspend (Int, Boolean, Collection<String>) -> List<TmdbVideo> = { id, movie, langs ->
            Tmdb.videosForLanguages(id, movie, langs)
        },
        searchYouTube: suspend (String, Int?, String?, String?) -> YouTubeStreams.TrailerSearchHit? = { t, y, code, name ->
            YouTubeStreams.searchTrailer(t, y, code, name)
        },
    ): ResolvedTrailers = withContext(Dispatchers.IO) {
        val pref = normalizeLanguageCode(preferredLang)
        val orig = normalizeLanguageCode(tmdb?.originalLanguageCode)
        val videoSig = tmdb?.videos.orEmpty().joinToString(",") { "${it.key}:${it.type}:${it.language.orEmpty()}" }
        val cacheKey = "${tmdb?.id ?: 0}|${tmdb?.isMovie}|$title|$year|$pref|$preferredRegion|${extensionUrls.joinToString(",")}|$videoSig"
        val now = clock()
        synchronized(resolvedCache) {
            val entry = resolvedCache[cacheKey]
            if (entry != null) {
                if (now - entry.cachedAt < CACHE_TTL_MS) return@withContext entry.value
                resolvedCache.remove(cacheKey)
            }
        }

        val mergedVideos = LinkedHashMap<String, TmdbVideo>()
        tmdb?.videos.orEmpty().forEach { v -> if (v.key.isNotBlank()) mergedVideos[v.key] = v }

        var fetchMoreFailed = false
        // Fetch original-language or preferred-language TMDB videos if they weren't covered by the initial load
        if (tmdb != null && Tmdb.enabled) {
            val existingLangs = mergedVideos.values.mapNotNull { normalizeLanguageCode(it.language) }.toSet()
            val missingLangs = listOfNotNull(pref, orig, "en").distinct().filter { it !in existingLangs }
            if (missingLangs.isNotEmpty()) {
                val extra = try {
                    fetchMoreVideos(tmdb.id, tmdb.isMovie, missingLangs)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    fetchMoreFailed = true
                    emptyList()
                }
                ensureActive()
                extra.forEach { v -> if (v.key.isNotBlank()) mergedVideos.putIfAbsent(v.key, v) }
            }
        }

        var resolved = select(
            videos = mergedVideos.values.toList(),
            preferredLang = pref,
            originalLang = orig,
            preferredRegion = preferredRegion,
            extensionUrls = extensionUrls,
        )

        val wantsLocalized = pref != null && (orig == null || pref != orig)
        val searchTitle = tmdb?.title?.takeIf { it.isNotBlank() } ?: Tmdb.cleanTitle(title).ifBlank { title }

        var localizedSearchFailed = false
        // If user prefers a dubbed/localized language and TMDB has no localized trailer/clip, try YouTube search fallback
        if (wantsLocalized && resolved.localized == null && searchTitle.isNotBlank()) {
            val langName = languageDisplayName(pref)
            val hit = try {
                searchYouTube(searchTitle, year, pref, langName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                localizedSearchFailed = true
                null
            }
            ensureActive()
            if (hit != null && hit.videoId != resolved.original?.key) {
                resolved = resolved.copy(
                    localized = TrailerCandidate(
                        url = "https://www.youtube.com/watch?v=${hit.videoId}",
                        key = hit.videoId,
                        title = hit.title,
                        language = pref,
                        kind = TrailerAudioKind.Localized,
                        isClipFallback = hit.isClip,
                        official = false,
                        source = "YouTube",
                    ),
                )
            }
        }

        var fallbackSearchFailed = false
        // If neither TMDB nor the extension had any trailer at all, try a YouTube trailer/clip fallback
        if (!resolved.hasAny && searchTitle.isNotBlank()) {
            val hit = try {
                searchYouTube(searchTitle, year, orig ?: pref, languageDisplayName(orig ?: pref))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                fallbackSearchFailed = true
                null
            }
            ensureActive()
            if (hit != null) {
                resolved = resolved.copy(
                    original = TrailerCandidate(
                        url = "https://www.youtube.com/watch?v=${hit.videoId}",
                        key = hit.videoId,
                        title = hit.title,
                        language = orig ?: pref,
                        kind = TrailerAudioKind.Original,
                        isClipFallback = hit.isClip,
                        official = false,
                        source = "YouTube",
                    ),
                )
            }
        }

        ensureActive()
        val incompleteFromFailure =
            (fetchMoreFailed && (!resolved.hasAny || (wantsLocalized && resolved.localized == null))) ||
                (localizedSearchFailed && resolved.localized == null) ||
                (fallbackSearchFailed && !resolved.hasAny)
        if (!incompleteFromFailure) {
            synchronized(resolvedCache) { resolvedCache[cacheKey] = CacheEntry(resolved, clock()) }
        }
        resolved
    }
}
