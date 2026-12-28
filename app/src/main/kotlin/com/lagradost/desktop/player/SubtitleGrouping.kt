package com.lagradost.desktop.player

import com.lagradost.cloudstream3.utils.SubtitleHelper
import java.util.Locale

/**
 * Declutters long subtitle track lists by keeping the active subtitle and preferred languages
 * at the top and folding remaining languages behind an expandable "Other languages" toggle.
 */
object SubtitleGrouping {
    const val DEFAULT_FOLD_THRESHOLD = 4

    data class Partitioned<T>(
        val primary: List<Pair<String, T>>,
        val other: List<Pair<String, T>>,
    )

    /** Expands ISO / IETF language tags into lowercase tokens to match human-readable subtitle labels. */
    fun matchTokens(langTags: Collection<String>): Set<String> {
        val tokens = HashSet<String>()
        for (raw in langTags) {
            val tag = raw.trim().replace('_', '-').lowercase(Locale.ROOT)
            if (tag.isEmpty()) continue
            val base = tag.substringBefore('-')
            tokens.add(tag)
            tokens.add(base)
            SubtitleHelper.fromTagToLanguageName(tag)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { tokens.add(it) }
            SubtitleHelper.fromTagToLanguageName(base)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { tokens.add(it) }
            runCatching {
                val loc = Locale.forLanguageTag(base)
                loc.getDisplayLanguage(Locale.ENGLISH).trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() && it != base }?.let { tokens.add(it) }
                loc.getDisplayLanguage(loc).trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() && it != base }?.let { tokens.add(it) }
                loc.isO3Language.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }?.let { tokens.add(it) }
            }
        }
        return tokens
    }

    private val WORD_SPLIT = Regex("""[^\p{L}\p{N}]+""")

    fun matchesAnyToken(groupName: String, tokens: Set<String>): Boolean {
        if (tokens.isEmpty()) return false
        val norm = groupName.trim().lowercase(Locale.ROOT)
        if (norm.isEmpty()) return false
        if (norm in tokens) return true
        val words = norm.split(WORD_SPLIT).filter { it.isNotEmpty() }
        if (words.any { it in tokens }) return true
        return tokens.any { tok -> tok.length >= 4 && norm.contains(tok) }
    }

    /**
     * Partitions subtitle groups into [Partitioned.primary] (always visible) and [Partitioned.other]
     * (folded when >= [foldThreshold] groups remain). If no preferred group matches, keeps all
     * groups visible so the menu never hides everything behind a folder.
     */
    fun <T> partition(
        groups: List<Pair<String, T>>,
        selectedGroupName: String?,
        preferredLangTags: Collection<String>,
        foldThreshold: Int = DEFAULT_FOLD_THRESHOLD,
    ): Partitioned<T> {
        if (groups.size <= foldThreshold) return Partitioned(groups, emptyList())
        val effectiveTags = preferredLangTags.filter { it.isNotBlank() }.ifEmpty { listOf("en") }
        val tokens = matchTokens(effectiveTags)
        val primary = ArrayList<Pair<String, T>>()
        val other = ArrayList<Pair<String, T>>()
        for (entry in groups) {
            val name = entry.first
            val isSelected = selectedGroupName != null && name == selectedGroupName
            if (isSelected || matchesAnyToken(name, tokens)) {
                primary.add(entry)
            } else {
                other.add(entry)
            }
        }
        if (primary.isEmpty() || other.size < foldThreshold) {
            return Partitioned(groups, emptyList())
        }
        return Partitioned(primary, other)
    }
}
