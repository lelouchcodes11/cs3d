package com.lagradost.desktop

import com.lagradost.desktop.ui.screens.stats.formatStatsSummary
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopPolishLoop4Test {
    @Test
    fun resolveUriToFileHandlesPlainPathsFileUrisAndRejectsRemoteUrls() {
        val temp = File.createTempFile("cs3d-uri-", ".tmp")
        try {
            val fromFileUri = DesktopPlatform.resolveUriToFile(temp.toURI().toString())
            assertNotNull(fromFileUri)
            assertEquals(temp.canonicalPath, fromFileUri.canonicalPath)

            val fromPlain = DesktopPlatform.resolveUriToFile(temp.absolutePath)
            assertNotNull(fromPlain)
            assertEquals(temp.canonicalPath, fromPlain.canonicalPath)

            assertNull(DesktopPlatform.resolveUriToFile("https://example.com/video.mp4"))
            assertNull(DesktopPlatform.resolveUriToFile("content://com.android.externalstorage/doc"))
            assertNull(DesktopPlatform.resolveUriToFile("   "))
        } finally {
            temp.delete()
        }
    }

    @Test
    fun formatStatsSummaryFormatsHoursStreakGenreAndTitle() {
        val summary = formatStatsSummary(
            allMs = 3_900_000L, // 1 h 5 min
            weekMs = 1_800_000L, // 30 min
            streakDays = 4,
            titlesCount = 12,
            topGenre = "Sci-Fi",
            topTitle = "Andor",
        )
        assertTrue(summary.contains("All time: 1 h 5 min"))
        assertTrue(summary.contains("Last 7 days: 30 min"))
        assertTrue(summary.contains("Streak: 4 days · Titles: 12"))
        assertTrue(summary.contains("Top genre: Sci-Fi"))
        assertTrue(summary.contains("Most watched: Andor"))
    }
}
