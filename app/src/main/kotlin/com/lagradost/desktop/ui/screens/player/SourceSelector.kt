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
    private val langAliases: Map<String, Set<String>> = mapOf(
        "en" to setOf("english", "eng"),
        "eng" to setOf("english", "eng"),
        "hi" to setOf("hindi", "hin"),
        "hin" to setOf("hindi", "hin"),
        "ja" to setOf("japanese", "jpn", "jap"),
        "jpn" to setOf("japanese", "jpn", "jap"),
        "ta" to setOf("tamil", "tam"),
        "tam" to setOf("tamil", "tam"),
        "te" to setOf("telugu", "tel"),
        "tel" to setOf("telugu", "tel"),
        "ko" to setOf("korean", "kor"),
        "kor" to setOf("korean", "kor"),
        "es" to setOf("spanish", "esp", "latino", "castellano"),
        "spa" to setOf("spanish", "esp", "latino", "castellano"),
        "fr" to setOf("french", "fra", "fre", "vff", "vfq"),
        "fra" to setOf("french", "fra", "fre", "vff", "vfq"),
        "fre" to setOf("french", "fra", "fre", "vff", "vfq"),
        "de" to setOf("german", "ger", "deu"),
        "deu" to setOf("german", "ger", "deu"),
        "ger" to setOf("german", "ger", "deu"),
        "ar" to setOf("arabic", "ara"),
        "ara" to setOf("arabic", "ara"),
        "tr" to setOf("turkish", "tur"),
        "tur" to setOf("turkish", "tur"),
        "pt" to setOf("portuguese", "por", "ptbr", "dublado"),
        "por" to setOf("portuguese", "por", "ptbr", "dublado"),
        "ru" to setOf("russian", "rus"),
        "rus" to setOf("russian", "rus"),
        "id" to setOf("indonesian", "ind", "indo"),
        "ind" to setOf("indonesian", "ind", "indo"),
    )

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
        val haystack = parsed.searchHaystack
        for (token in tokens) {
            if (token in haystack && wordRegex(token).containsMatchIn(haystack)) return 2
        }
        for (lang in parsed.languages) {
            if (lang.lowercase() in multiAudioTokens) return 1
        }
        return 0
    }

    internal fun keywordMatchScore(parsed: ParsedSource, preferredWords: List<String>): Int {
        if (preferredWords.isEmpty()) return 0
        var count = 0
        val haystack = parsed.searchHaystack
        for (w in preferredWords) {
            if (w.isNotEmpty() && haystack.contains(w, ignoreCase = true)) count++
        }
        return count
    }

    private fun isBetter(
        aUnreachable: Int, aLang: Int, aKw: Int, aPing: Int, aTorrent: Int, aNonSeekable: Int, aHeavy: Int, aIdx: Int,
        bUnreachable: Int, bLang: Int, bKw: Int, bPing: Int, bTorrent: Int, bNonSeekable: Int, bHeavy: Int, bIdx: Int,
    ): Boolean {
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
        val cleanWords = preferredWords.filter { it.isNotBlank() }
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

            val pingResult = src.hostKey?.let(pings::get)
            val unreachable = if (pingResult is StreamPing.Result.Unreachable) 1 else 0
            val lang = languageMatchScore(src, tokens)
            val kw = keywordMatchScore(src, cleanWords)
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
                    unreachable, lang, kw, ping, torrent, nonSeekable, heavy, idx,
                    bestUnreachable, bestLang, bestKw, bestPing, bestTorrent, bestNonSeekable, bestHeavy, bestIdx,
                )
            ) {
                best = src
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
        val cleanWords = preferredWords.filter { it.isNotBlank() }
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
