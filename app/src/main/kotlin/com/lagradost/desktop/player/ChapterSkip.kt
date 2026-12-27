package com.lagradost.desktop.player

import com.lagradost.cloudstream3.utils.videoskip.SkipStamp
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Extracts skippable intro, opening, recap, credits, ending, and preview segments from mpv's
 * embedded `chapter-list` JSON so TV shows, movies, and MKV anime get skip stamps even when
 * online skip databases have no entry.
 */
object ChapterSkip {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private const val MIN_SKIP_MS = 5_000L
    private const val MAX_SKIP_MS = 360_000L // 6 minutes max for any intro/recap/credits chapter
    private const val MAX_DURATION_FRACTION = 0.35

    private val NON_ALNUM = Regex("[^a-z0-9\\s]+")
    private val WHITESPACE = Regex("\\s+")
    private val OPENING_REGEX = Regex("^(?:op|opening(?:\\s+\\d+|\\s+theme|\\s+song|\\s+credits|\\s+sequence)?|intro(?:duction)?|main\\s+titles?|title\\s+sequence|theme\\s+song)(?:\\s*\\d+)?$")
    private val RECAP_REGEX = Regex("^(?:recap|previously(?:\\s+on.*)?|last\\s+time(?:\\s+on.*)?|story\\s+so\\s+far)$")
    private val ENDING_REGEX = Regex("^(?:ed|ending(?:\\s+\\d+|\\s+theme|\\s+song|\\s+sequence)?|outro)(?:\\s*\\d+)?$")
    private val CREDITS_REGEX = Regex("^(?:(?:end\\s+|closing\\s+)?credits|staff\\s+roll)$")
    private val PREVIEW_REGEX = Regex("^(?:preview|next\\s+episode(?:\\s+preview)?|next\\s+time(?:\\s+on.*)?|teaser)$")

    data class RawChapter(val title: String, val startMs: Long)

    /** Parses mpv's `chapter-list` JSON string into ordered [RawChapter] entries. */
    fun parseChapterList(rawJson: String?): List<RawChapter> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(rawJson).jsonArray
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val timeSec = obj["time"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                if (!timeSec.isFinite() || timeSec < 0.0) return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.content?.trim().orEmpty()
                RawChapter(title = title, startMs = (timeSec * 1000.0).toLong())
            }.sortedBy { it.startMs }
        }.getOrDefault(emptyList())
    }

    /** Classifies a chapter title into a [SkipType], or `null` if it represents regular content. */
    fun classifyTitle(title: String): SkipType? {
        val norm = NON_ALNUM.replace(title.lowercase(), " ").replace(WHITESPACE, " ").trim()
        if (norm.isEmpty()) return null
        return when {
            RECAP_REGEX.matches(norm) -> SkipType.Recap
            PREVIEW_REGEX.matches(norm) -> SkipType.Preview
            CREDITS_REGEX.matches(norm) -> SkipType.Credits
            ENDING_REGEX.matches(norm) -> SkipType.Ending
            OPENING_REGEX.matches(norm) -> if (norm.startsWith("intro") || norm.startsWith("main title") || norm.startsWith("title sequence")) SkipType.Intro else SkipType.Opening
            else -> null
        }
    }

    /**
     * Converts raw embedded chapters into validated [VideoSkipStamp]s bounded by [durationMs].
     * Chapters shorter than 5 s, longer than 6 min, or exceeding 35% of the video are ignored
     * so mislabeled full-act chapters never trigger erroneous skips.
     */
    fun toSkipStamps(chapters: List<RawChapter>, durationMs: Long): List<VideoSkipStamp> {
        if (chapters.isEmpty() || durationMs <= MIN_SKIP_MS) return emptyList()
        val maxAllowedMs = minOf(MAX_SKIP_MS, (durationMs * MAX_DURATION_FRACTION).toLong())
        val result = ArrayList<VideoSkipStamp>()
        for (i in chapters.indices) {
            val ch = chapters[i]
            val type = classifyTitle(ch.title) ?: continue
            val startMs = ch.startMs.coerceIn(0L, durationMs)
            val nextStartMs = chapters.getOrNull(i + 1)?.startMs?.coerceIn(startMs, durationMs) ?: durationMs
            val lengthMs = nextStartMs - startMs
            if (lengthMs < MIN_SKIP_MS || lengthMs > maxAllowedMs) continue
            val skipToNext = (type == SkipType.Ending || type == SkipType.Credits) && (durationMs - nextStartMs <= 10_000L)
            result += VideoSkipStamp(
                timestamp = SkipStamp(type = type, startMs = startMs, endMs = nextStartMs),
                skipToNextEpisode = skipToNext,
                source = "Chapters",
            )
        }
        return result
    }

    /**
     * Merges [primary] (e.g. AniSkip) stamps with [chapterStamps], keeping all [primary] entries and
     * adding any non-overlapping chapter stamps sorted by start time.
     */
    fun mergeStamps(primary: List<VideoSkipStamp>, chapterStamps: List<VideoSkipStamp>): List<VideoSkipStamp> {
        if (chapterStamps.isEmpty()) return primary
        if (primary.isEmpty()) return chapterStamps
        val merged = ArrayList<VideoSkipStamp>(primary.size + chapterStamps.size)
        merged.addAll(primary)
        for (ch in chapterStamps) {
            val overlaps = primary.any { p ->
                ch.timestamp.startMs < p.timestamp.endMs && ch.timestamp.endMs > p.timestamp.startMs
            }
            if (!overlaps) merged += ch
        }
        merged.sortBy { it.timestamp.startMs }
        return merged
    }

    /** Display title for [chapter] at 0-based [index], falling back to "Chapter N" when untitled. */
    fun displayTitle(index: Int, chapter: RawChapter): String =
        chapter.title.ifBlank { "Chapter ${index + 1}" }

    /** Index of the chapter active at [posMs], or `-1` when [chapters] is empty. */
    fun chapterIndexAt(chapters: List<RawChapter>, posMs: Long): Int {
        if (chapters.isEmpty()) return -1
        var idx = 0
        for (i in chapters.indices) {
            if (chapters[i].startMs <= posMs) idx = i else break
        }
        return idx
    }

    /** Display title of the chapter active at [posMs], or `null` when fewer than 2 chapters exist. */
    fun chapterTitleAt(chapters: List<RawChapter>, posMs: Long): String? {
        if (chapters.size < 2) return null
        val idx = chapterIndexAt(chapters, posMs)
        return if (idx >= 0) displayTitle(idx, chapters[idx]) else null
    }

    /** Returns the next chapter strictly after the chapter active at [posMs], or `null` if on the last chapter. */
    fun nextChapter(chapters: List<RawChapter>, posMs: Long): Pair<Int, RawChapter>? {
        if (chapters.size < 2) return null
        val idx = chapterIndexAt(chapters, posMs)
        val next = idx + 1
        return if (next in chapters.indices) next to chapters[next] else null
    }

    /**
     * Returns the target chapter when jumping backward from [posMs]:
     * if playback is more than [restartThresholdMs] into the current chapter, restarts the current chapter;
     * otherwise jumps to the previous chapter (clamped at chapter 0).
     */
    fun prevChapter(
        chapters: List<RawChapter>,
        posMs: Long,
        restartThresholdMs: Long = 3_000L,
    ): Pair<Int, RawChapter>? {
        if (chapters.size < 2) return null
        val idx = chapterIndexAt(chapters, posMs).coerceAtLeast(0)
        val cur = chapters[idx]
        val targetIdx = if (posMs - cur.startMs > restartThresholdMs || idx == 0) idx else idx - 1
        return targetIdx to chapters[targetIdx]
    }
}
