package com.lagradost.desktop.ui.screens.player

import androidx.compose.runtime.Immutable
import com.lagradost.desktop.net.SourceWeight
import com.lagradost.desktop.net.StreamPing
import com.lagradost.desktop.torrent.TorrentEngine
import java.util.concurrent.ConcurrentHashMap

@Immutable
internal data class QualityTierOption(
    val tier: ResolutionTier,
    val best: ParsedSource,
    val count: Int,
    val bestPingMs: Int?,
    val matchesPreferredLanguage: Boolean,
)

/**
 * Picks the best stream source for a chosen resolution tier using reachability,
 * preferred audio language, preferred source keywords, host ping latency, and seekability.
 */
internal object SourceSelector {
    private val langGroups: List<Pair<Set<String>, Set<String>>> = listOf(
        setOf("en", "eng", "english") to setOf("english", "eng"),
        setOf("hi", "hin", "hindi") to setOf("hindi", "hin"),
        setOf("ja", "jpn", "jap", "japanese") to setOf("japanese", "jpn", "jap"),
        setOf("ta", "tam", "tamil") to setOf("tamil", "tam"),
        setOf("te", "tel", "telugu") to setOf("telugu", "tel"),
        setOf("ko", "kor", "korean") to setOf("korean", "kor"),
        setOf("es", "spa", "spanish") to setOf("spanish", "esp", "latino", "castellano"),
        setOf("fr", "fra", "fre", "french") to setOf("french", "fra", "fre", "vff", "vfq"),
        setOf("de", "deu", "ger", "german") to setOf("german", "ger", "deu"),
        setOf("ar", "ara", "arabic") to setOf("arabic", "ara"),
        setOf("tr", "tur", "turkish") to setOf("turkish", "tur"),
        setOf("pt", "por", "portuguese") to setOf("portuguese", "por", "ptbr", "pt-br", "dublado"),
        setOf("ru", "rus", "russian") to setOf("russian", "rus"),
        setOf("id", "ind", "indonesian") to setOf("indonesian", "ind", "indo"),
        setOf("it", "ita", "italian") to setOf("italian", "ita"),
        setOf("zh", "zho", "chi", "chinese") to setOf("chinese", "mandarin", "cantonese", "zho", "chi"),
        setOf("pl", "pol", "polish") to setOf("polish", "pol"),
        setOf("nl", "nld", "dut", "dutch") to setOf("dutch", "nld"),
        setOf("vi", "vie", "vietnamese") to setOf("vietnamese", "vie"),
        setOf("th", "tha", "thai") to setOf("thai", "tha"),
        setOf("uk", "ukr", "ukrainian") to setOf("ukrainian", "ukr"),
        setOf("fa", "fas", "per", "persian", "farsi") to setOf("persian", "farsi", "fas"),
        setOf("he", "heb", "iw", "hebrew") to setOf("hebrew", "heb"),
        setOf("no", "nor", "nb", "nn", "norwegian") to setOf("norwegian", "nor"),
        setOf("sv", "swe", "swedish") to setOf("swedish", "swe"),
        setOf("da", "dan", "danish") to setOf("danish", "dan"),
        setOf("fi", "fin", "finnish") to setOf("finnish", "fin"),
        setOf("cs", "ces", "cze", "czech") to setOf("czech", "ces", "cze"),
        setOf("hu", "hun", "hungarian") to setOf("hungarian", "hun"),
        setOf("ro", "ron", "rum", "romanian") to setOf("romanian", "ron"),
        setOf("el", "ell", "gre", "greek") to setOf("greek", "ell", "gre"),
        setOf("ms", "msa", "may", "malay") to setOf("malay", "msa"),
    )

    private val langAliases: Map<String, Set<String>> = buildMap {
        for ((keys, tokens) in langGroups) {
            for (k in keys) put(k, tokens)
        }
    }

    private val multiAudioTokens = setOf("multi", "dual")
    private val tokenRegexCache = ConcurrentHashMap<String, Regex>()

    private fun wordRegex(token: String): Regex =
        tokenRegexCache.computeIfAbsent(token) { Regex("""\b${Regex.escape(it)}\b""") }

    internal fun languageTokens(preferredLang: String?): Set<String> {
        val raw = preferredLang?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return emptySet()
        val primary = raw.substringBefore('-').substringBefore('_')
        return langAliases[raw] ?: langAliases[primary] ?: setOf(primary)
    }

    /**
     * 2 = explicit match for user's preferred language,
     * 1 = Dual/Multi-audio fallback when user has a preferred language,
     * 0 = no language preference or no match.
     */
    internal fun languageMatchScore(parsed: ParsedSource, preferredLang: String?): Int =
        languageMatchScore(parsed, languageTokens(preferredLang))

    private fun languageMatchScore(parsed: ParsedSource, tokens: Set<String>): Int {
        if (tokens.isEmpty()) return 0
        for (lang in parsed.languages) {
            if (lang.lowercase() in tokens) return 2
        }
        val haystack = parsed.languageHaystack
        for (token in tokens) {
            if (token in haystack && wordRegex(token).containsMatchIn(haystack)) return 2
        }
        for (lang in parsed.languages) {
            if (lang.lowercase() in multiAudioTokens) return 1
        }
        return 0
    }

    private fun normalizeKeywords(preferredWords: List<String>): List<String> =
        preferredWords.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .toList()

    internal fun keywordMatchScore(parsed: ParsedSource, preferredWords: List<String>): Int {
        val clean = normalizeKeywords(preferredWords)
        if (clean.isEmpty()) return 0
        var count = 0
        val haystack = parsed.searchHaystack
        for (w in clean) {
            if (haystack.contains(w, ignoreCase = true)) count++
        }
        return count
    }

    private fun isBetter(
        aErrored: Int, aUnreachable: Int, aLang: Int, aKw: Int, aPing: Int, aTorrent: Int, aNonSeekable: Int, aHeavy: Int, aIdx: Int,
        bErrored: Int, bUnreachable: Int, bLang: Int, bKw: Int, bPing: Int, bTorrent: Int, bNonSeekable: Int, bHeavy: Int, bIdx: Int,
    ): Boolean {
        if (aErrored != bErrored) return aErrored < bErrored
        if (aUnreachable != bUnreachable) return aUnreachable < bUnreachable
        if (aLang != bLang) return aLang > bLang
        if (aKw != bKw) return aKw > bKw
        if (aPing != bPing) return aPing < bPing
        if (aTorrent != bTorrent) return aTorrent < bTorrent
        if (aNonSeekable != bNonSeekable) return aNonSeekable < bNonSeekable
        if (aHeavy != bHeavy) return aHeavy < bHeavy
        return aIdx < bIdx
    }

    /** Single-pass O(N) best-candidate selection without per-comparison allocations. */
    fun pickBestForQuality(
        tier: ResolutionTier,
        sources: List<ParsedSource>,
        pings: Map<String, StreamPing.Result>,
        preferredLang: String? = null,
        preferredWords: List<String> = emptyList(),
        preferSmooth: Boolean = false,
    ): ParsedSource? {
        val tokens = languageTokens(preferredLang)
        val cleanWords = normalizeKeywords(preferredWords)
        return pickBestInGroup(sources, tier, pings, tokens, cleanWords, preferSmooth)?.first
    }

    private fun pickBestInGroup(
        sources: List<ParsedSource>,
        requiredTier: ResolutionTier?,
        pings: Map<String, StreamPing.Result>,
        tokens: Set<String>,
        cleanWords: List<String>,
        preferSmooth: Boolean,
    ): Pair<ParsedSource, Int>? {
        var best: ParsedSource? = null
        var bestErrored = 0
        var bestUnreachable = 0
        var bestLang = 0
        var bestKw = 0
        var bestPing = 0
        var bestTorrent = 0
        var bestNonSeekable = 0
        var bestHeavy = 0
        var bestIdx = 0

        for (idx in sources.indices) {
            val src = sources[idx]
            if (!src.item.usable) continue
            if (requiredTier != null && src.resolution != requiredTier) continue

            val errored = if (src.item.errored) 1 else 0
            val pingResult = src.hostKey?.let(pings::get)
            val unreachable = if (pingResult is StreamPing.Result.Unreachable) 1 else 0
            val lang = languageMatchScore(src, tokens)
            var kw = 0
            if (cleanWords.isNotEmpty()) {
                val haystack = src.searchHaystack
                for (w in cleanWords) {
                    if (haystack.contains(w, ignoreCase = true)) kw++
                }
            }
            val ping = when (pingResult) {
                is StreamPing.Result.Ok -> pingResult.ms
                null -> 450
                StreamPing.Result.Unreachable -> Int.MAX_VALUE
            }
            val link = src.item.link.first
            val torrent = if (TorrentEngine.isTorrent(link)) 1 else 0
            val nonSeekable = if (src.item.nonSeekable) 1 else 0
            val heavy = if (preferSmooth && SourceWeight.heavy(link)) 1 else 0

            if (best == null || isBetter(
                    errored, unreachable, lang, kw, ping, torrent, nonSeekable, heavy, idx,
                    bestErrored, bestUnreachable, bestLang, bestKw, bestPing, bestTorrent, bestNonSeekable, bestHeavy, bestIdx,
                )
            ) {
                best = src
                bestErrored = errored
                bestUnreachable = unreachable
                bestLang = lang
                bestKw = kw
                bestPing = ping
                bestTorrent = torrent
                bestNonSeekable = nonSeekable
                bestHeavy = heavy
                bestIdx = idx
            }
        }
        return best?.let { it to bestLang }
    }

    fun qualityOptions(
        sources: List<ParsedSource>,
        pings: Map<String, StreamPing.Result>,
        preferredLang: String? = null,
        preferredWords: List<String> = emptyList(),
        preferSmooth: Boolean = false,
    ): List<QualityTierOption> {
        val tokens = languageTokens(preferredLang)
        val cleanWords = normalizeKeywords(preferredWords)
        val byTier = HashMap<ResolutionTier, MutableList<ParsedSource>>()
        for (src in sources) {
            val tier = src.resolution
            if (src.item.usable && tier != null) {
                byTier.getOrPut(tier) { ArrayList() }.add(src)
            }
        }
        if (byTier.isEmpty()) return emptyList()
        return byTier.keys.sortedByDescending { it.rank }.mapNotNull { tier ->
            val group = byTier[tier] ?: return@mapNotNull null
            val (best, bestLang) = pickBestInGroup(group, null, pings, tokens, cleanWords, preferSmooth)
                ?: return@mapNotNull null
            var bestPing = (best.hostKey?.let(pings::get) as? StreamPing.Result.Ok)?.ms
            if (bestPing == null) {
                for (src in group) {
                    val ms = (src.hostKey?.let(pings::get) as? StreamPing.Result.Ok)?.ms ?: continue
                    if (bestPing == null || ms < bestPing) bestPing = ms
                }
            }
            QualityTierOption(
                tier = tier,
                best = best,
                count = group.size,
                bestPingMs = bestPing,
                matchesPreferredLanguage = bestLang > 0,
            )
        }
    }
}
