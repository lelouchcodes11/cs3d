package com.lagradost.desktop.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalVideosTest {

    @Test
    fun folderPersistenceAndProgressRoundTrip() {
        val tempRoot = Files.createTempDirectory("cs3d-local-videos-test").toFile()
        try {
            LocalVideos.clearCacheForTest()
            val store = File(tempRoot, "local_videos.properties")
            val dirA = File(tempRoot, "Movies").apply { mkdirs() }
            val dirB = File(tempRoot, "Anime").apply { mkdirs() }
            val video = File(dirA, "Interstellar.2014.1080p.mkv").apply { writeBytes(ByteArray(1024)) }

            assertTrue(LocalVideos.addFolder(dirA, store))
            assertFalse(LocalVideos.addFolder(dirA, store)) // duplicate ignored
            assertTrue(LocalVideos.addFolder(dirB, store))
            assertEquals(2, LocalVideos.folders(store).size)

            LocalVideos.saveProgress(video, 620_000L, 6_000_000L, store)
            val prog = LocalVideos.getProgress(video, store)
            assertNotNull(prog)
            assertTrue(prog!!.canResume)
            assertFalse(prog.isFinished)
            assertEquals(620_000L, LocalVideos.getResumeMs(video, store))

            // Clearing cache forces reload from disk
            LocalVideos.clearCacheForTest()
            assertEquals(620_000L, LocalVideos.getResumeMs(video, store))

            // >= 95% counts as finished and does not resume near the end
            LocalVideos.saveProgress(video, 5_800_000L, 6_000_000L, store)
            assertTrue(LocalVideos.getProgress(video, store)!!.isFinished)
            assertEquals(0L, LocalVideos.getResumeMs(video, store))

            LocalVideos.clearProgress(video, store)
            assertNull(LocalVideos.getProgress(video, store))

            assertTrue(LocalVideos.removeFolder(dirA, store))
            assertEquals(1, LocalVideos.folders(store).size)
        } finally {
            LocalVideos.clearCacheForTest()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun scanFoldersFindsVideosSidecarSubtitlesAndOrdersInProgressFirst() {
        val tempRoot = Files.createTempDirectory("cs3d-local-scan-test").toFile()
        try {
            LocalVideos.clearCacheForTest()
            val store = File(tempRoot, "local_videos.properties")
            val media = File(tempRoot, "Videos").apply { mkdirs() }
            val subDir = File(media, "Series").apply { mkdirs() }
            val hidden = File(media, ".hidden").apply { mkdirs() }

            val olderWatched = File(media, "My.Movie_01.mkv").apply {
                writeBytes(ByteArray(2048))
                setLastModified(1_000_000L)
            }
            File(media, "My.Movie_01.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nHi")
            File(media, "My.Movie_01.en.ass").writeText("[Script Info]")
            File(media, "Other.srt").writeText("unrelated")
            File(media, "notes.txt").writeText("ignored")
            File(hidden, "secret.mp4").writeBytes(ByteArray(512))

            val newerUnwatched = File(subDir, "Episode_02.mp4").apply {
                writeBytes(ByteArray(4096))
                setLastModified(9_000_000L)
            }

            LocalVideos.saveProgress(olderWatched, 120_000L, 1_200_000L, store)
            val items = LocalVideos.scanFolders(listOf(media), LocalVideos.allProgress(store))

            assertEquals(2, items.size)
            // In-progress video sorts above newer unwatched file
            assertEquals(olderWatched.canonicalPath, items[0].file.canonicalPath)
            assertEquals("My Movie 01", items[0].displayTitle)
            assertEquals("MKV", items[0].extensionUpper)
            assertEquals(2, items[0].subtitleCount)
            assertTrue(items[0].progress?.canResume == true)

            assertEquals(newerUnwatched.canonicalPath, items[1].file.canonicalPath)
            assertEquals("Episode 02", items[1].displayTitle)
            assertEquals("MP4", items[1].extensionUpper)
            assertEquals(0, items[1].subtitleCount)

            val subs = LocalVideos.findSidecarSubtitles(olderWatched)
            assertEquals(2, subs.size)
            assertEquals("10:20", LocalVideos.formatTimestamp(620_000L))
            assertEquals("1:02:05", LocalVideos.formatTimestamp(3_725_000L))
        } finally {
            LocalVideos.clearCacheForTest()
            tempRoot.deleteRecursively()
        }
    }
}
