package com.lagradost.desktop.player

import com.lagradost.cloudstream3.utils.videoskip.SkipStamp
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChapterSkipTest {
    @Test
    fun parsesAndSortsMpvChapterListJson() {
        val raw = """
            [
              {"title": "Part A", "time": 95.5},
              {"title": "Opening", "time": 5.0},
              {"title": "Ending", "time": 1320.0}
            ]
        """.trimIndent()
        val chapters = ChapterSkip.parseChapterList(raw)
        assertEquals(3, chapters.size)
        assertEquals("Opening", chapters[0].title)
        assertEquals(5_000L, chapters[0].startMs)
        assertEquals(95_500L, chapters[1].startMs)
        assertEquals(1_320_000L, chapters[2].startMs)
    }

    @Test
    fun classifiesKnownChapterTitlesAndIgnoresNormalScenes() {
        assertEquals(SkipType.Opening, ChapterSkip.classifyTitle("OP"))
        assertEquals(SkipType.Opening, ChapterSkip.classifyTitle("Opening 1"))
        assertEquals(SkipType.Intro, ChapterSkip.classifyTitle("Intro"))
        assertEquals(SkipType.Intro, ChapterSkip.classifyTitle("Main Titles"))
        assertEquals(SkipType.Recap, ChapterSkip.classifyTitle("Previously on..."))
        assertEquals(SkipType.Ending, ChapterSkip.classifyTitle("ED"))
        assertEquals(SkipType.Ending, ChapterSkip.classifyTitle("Ending Theme"))
        assertEquals(SkipType.Credits, ChapterSkip.classifyTitle("End Credits"))
        assertEquals(SkipType.Preview, ChapterSkip.classifyTitle("Next Episode Preview"))

        assertNull(ChapterSkip.classifyTitle("Chapter 1"))
        assertNull(ChapterSkip.classifyTitle("Part A"))
        assertNull(ChapterSkip.classifyTitle("Post-Credits Scene"))
        assertNull(ChapterSkip.classifyTitle(""))
    }

    @Test
    fun buildsValidatedStampsAndMarksTerminalEndingForNextEpisode() {
        val chapters = listOf(
            ChapterSkip.RawChapter("Recap", 0L),
            ChapterSkip.RawChapter("Opening", 30_000L),
            ChapterSkip.RawChapter("Part A", 120_000L),
            ChapterSkip.RawChapter("Ending", 1_350_000L),
        )
        val stamps = ChapterSkip.toSkipStamps(chapters, durationMs = 1_440_000L)
        assertEquals(3, stamps.size)
        assertEquals(SkipType.Recap, stamps[0].timestamp.type)
        assertEquals(0L, stamps[0].timestamp.startMs)
        assertEquals(30_000L, stamps[0].timestamp.endMs)
        assertFalse(stamps[0].skipToNextEpisode)

        assertEquals(SkipType.Opening, stamps[1].timestamp.type)
        assertEquals(30_000L, stamps[1].timestamp.startMs)
        assertEquals(120_000L, stamps[1].timestamp.endMs)

        assertEquals(SkipType.Ending, stamps[2].timestamp.type)
        assertEquals(1_350_000L, stamps[2].timestamp.startMs)
        assertEquals(1_440_000L, stamps[2].timestamp.endMs)
        assertTrue(stamps[2].skipToNextEpisode)
        assertEquals("Chapters", stamps[2].source)
    }

    @Test
    fun ignoresTooShortOrTooLongMislabeledChapters() {
        val chapters = listOf(
            ChapterSkip.RawChapter("Intro", 0L),      // 3 s -> too short
            ChapterSkip.RawChapter("Opening", 3_000L), // 10 min -> exceeds 6 min & 35% cap
            ChapterSkip.RawChapter("Part B", 603_000L),
        )
        val stamps = ChapterSkip.toSkipStamps(chapters, durationMs = 1_200_000L)
        assertTrue(stamps.isEmpty())
    }

    @Test
    fun mergeStampsPrefersPrimaryOnOverlapAndKeepsNonOverlappingChapters() {
        val primary = listOf(
            VideoSkipStamp(SkipStamp(SkipType.Opening, 32_000L, 122_000L), false, "AniSkip"),
        )
        val chapter = listOf(
            VideoSkipStamp(SkipStamp(SkipType.Opening, 30_000L, 120_000L), false, "Chapters"),
            VideoSkipStamp(SkipStamp(SkipType.Ending, 1_350_000L, 1_440_000L), true, "Chapters"),
        )
        val merged = ChapterSkip.mergeStamps(primary, chapter)
        assertEquals(2, merged.size)
        assertEquals("AniSkip", merged[0].source)
        assertEquals("Chapters", merged[1].source)
        assertEquals(SkipType.Ending, merged[1].timestamp.type)
    }

    @Test
    fun chapterNavigationHelpersFindActiveNextAndPrevWithRestartThreshold() {
        val chapters = listOf(
            ChapterSkip.RawChapter("Prologue", 0L),
            ChapterSkip.RawChapter("", 60_000L),
            ChapterSkip.RawChapter("Climax", 300_000L),
        )
        assertEquals(0, ChapterSkip.chapterIndexAt(chapters, 15_000L))
        assertEquals("Prologue", ChapterSkip.chapterTitleAt(chapters, 15_000L))
        assertEquals("Chapter 2", ChapterSkip.chapterTitleAt(chapters, 120_000L))

        val next = ChapterSkip.nextChapter(chapters, 65_000L)
        assertEquals(2, next?.first)
        assertEquals("Climax", next?.second?.title)
        assertNull(ChapterSkip.nextChapter(chapters, 310_000L))

        // Within 3 s of chapter start -> jump to previous chapter
        val prevShort = ChapterSkip.prevChapter(chapters, 62_000L)
        assertEquals(0, prevShort?.first)
        // More than 3 s into chapter -> restart current chapter
        val prevRestart = ChapterSkip.prevChapter(chapters, 70_000L)
        assertEquals(1, prevRestart?.first)
        assertEquals(60_000L, prevRestart?.second?.startMs)
    }

    @Test
    fun screenshotFileNameSanitizesUnsafePathCharacters() {
        val name = com.lagradost.desktop.ui.screens.player.PlayerSession.screenshotFileName(
            title = "Spider-Man: No Way Home / 4K?",
            episodeLabel = "S1 · E2: Finale*",
            timestamp = "20261227-201500",
        )
        assertTrue(name.startsWith("CloudStream-Spider-Man No Way Home"))
        assertTrue(name.endsWith("-20261227-201500.png"))
        assertFalse(name.contains(':'))
        assertFalse(name.contains('/'))
        assertFalse(name.contains('*'))
        assertFalse(name.contains('?'))
    }
}
