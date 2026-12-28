package com.lagradost.desktop.ui.screens.search

import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType

/** How multi-extension Search results are presented. */
enum class SearchViewMode(val label: String) {
    Grouped("Grouped"),
    ByExtension("By extension"),
    AllResults("All results"),
}

/** A single deduplicated title backed by one or more matching extensions in rank order. */
data class DeduplicatedSearchItem(
    val primary: SearchResponse,
    val sources: List<SearchResponse>,
) {
    val sourceCount: Int get() = sources.size
}

object SearchDedupe {
    private val BRACKET_TAG_REGEX = Regex("""[\[(](?:\d{4}|dub|sub|dubbed|subbed|raw|uncensored|censored|tv|hd|4k|1080p|720p|cam|ts|hindi|eng|english|dual audio|multi)[\])]""", RegexOption.IGNORE_CASE)
    private val TRAILING_TAG_REGEX = Regex("""(?:\s+[-|•]\s+|\s+)(?:dub|sub|dubbed|subbed|uncensored|hd|4k|1080p|720p)$""", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")

    /** Normalizes a title for cross-extension grouping while keeping sequel/part numbers distinct. */
    fun canonicalTitleKey(name: String?): String {
        if (name.isNullOrBlank()) return ""
        var cleaned = name.trim()
        // Strip bracketed decorative tags like "(2024)", "[HD]", "(Dub)", "(Sub)"
        var prev: String
        do {
            prev = cleaned
            cleaned = BRACKET_TAG_REGEX.replace(cleaned, " ").trim()
            cleaned = TRAILING_TAG_REGEX.replace(cleaned, "").trim()
        } while (cleaned != prev && cleaned.isNotEmpty())
        val normalized = NON_ALNUM_REGEX.replace(cleaned.lowercase(), " ").trim()
        return normalized.ifEmpty { NON_ALNUM_REGEX.replace(name.lowercase(), " ").trim() }
    }

    /** Coarse media bucket so a Movie and TV Series with the same title stay separate cards. */
    fun mediaBucket(type: TvType?): String = when (type) {
        TvType.Movie, TvType.AnimeMovie -> "movie"
        TvType.TvSeries, TvType.Anime, TvType.OVA, TvType.Cartoon, TvType.AsianDrama -> "series"
        TvType.Live -> "live"
        TvType.Documentary -> "doc"
        TvType.Music, TvType.Audio, TvType.AudioBook, TvType.Podcast -> "audio"
        else -> "other"
    }

    /**
     * Groups a ranked flat list of [SearchResponse]s so each logical title appears once,
     * preserving the rank order of its first appearance and promoting the first source with artwork.
     */
    fun deduplicate(merged: List<SearchResponse>): List<DeduplicatedSearchItem> {
        if (merged.isEmpty()) return emptyList()
        class Bucket(var primary: SearchResponse, val sources: ArrayList<SearchResponse>, val seenApis: HashSet<String>)

        val byKey = LinkedHashMap<String, Bucket>(merged.size)
        var untitledSeq = 0
        for (item in merged) {
            val titleKey = canonicalTitleKey(item.name)
            val key = if (titleKey.isEmpty()) {
                "untitled:${untitledSeq++}:${item.url}"
            } else {
                "${mediaBucket(item.type)}:$titleKey"
            }
            val existing = byKey[key]
            if (existing == null) {
                val apis = HashSet<String>(4)
                apis.add(sourceIdentity(item))
                byKey[key] = Bucket(item, arrayListOf(item), apis)
            } else {
                val id = sourceIdentity(item)
                if (existing.seenApis.add(id)) {
                    existing.sources.add(item)
                }
                if (existing.primary.posterUrl.isNullOrBlank() && !item.posterUrl.isNullOrBlank()) {
                    existing.primary = item
                }
            }
        }
        return byKey.values.map { DeduplicatedSearchItem(it.primary, it.sources) }
    }

    private fun sourceIdentity(item: SearchResponse): String =
        item.apiName.trim().lowercase().ifEmpty { item.url }

    fun sourceCountLabel(count: Int): String =
        if (count == 1) "1 source" else "$count sources"
}
