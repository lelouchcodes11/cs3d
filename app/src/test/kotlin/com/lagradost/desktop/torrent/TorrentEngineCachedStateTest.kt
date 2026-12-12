package com.lagradost.desktop.torrent

import androidx.preference.PreferenceManager
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TorrentEngineCachedStateTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("torrent-cached-state-test").toFile()
        if (!AndroidRuntime.isInitialized) {
            AndroidRuntime.init(tempDir)
        }
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(android.app.Application())
        }
        TorrentEngine.binary.parentFile.deleteRecursively()
        PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit()
            .remove("desktop_torrent_version")
            .remove("desktop_torrent_sha256")
            .commit()
        TorrentEngine.reloadForTest()
    }

    @AfterTest
    fun tearDown() {
        TorrentEngine.binary.parentFile.deleteRecursively()
        TorrentEngine.reloadForTest()
        tempDir.deleteRecursively()
    }

    @Test
    fun readingPropertiesDoesNotCreateTorrServerDirectory() {
        val torrDir = TorrentEngine.binary.parentFile
        torrDir.deleteRecursively()
        assertFalse(torrDir.exists(), "precondition: torrserver directory should not exist")

        // Reading getters and cached state must perform zero mkdirs() syscalls
        val binary = TorrentEngine.binary
        val cacheDir = TorrentEngine.cacheDir
        val installed = TorrentEngine.installed
        val sizeMb = TorrentEngine.sizeMb
        val diskUse = TorrentEngine.diskUseMb()

        assertFalse(installed)
        assertEquals(0, sizeMb)
        assertEquals(0L, diskUse)
        assertFalse(torrDir.exists(), "reading binary/cacheDir/installed/sizeMb/diskUseMb must not create $torrDir")
        assertFalse(binary.exists())
        assertFalse(cacheDir.exists())
    }

    @Test
    fun installedAndSizeMbAreCachedAndRefreshedOnReloadAndUninstall() = runBlocking {
        assertFalse(TorrentEngine.installed)
        assertEquals(0, TorrentEngine.sizeMb)

        // Create a 31 MB sparse binary externally; cached state must not hit disk until reloadForTest()
        val binary = TorrentEngine.binary
        binary.parentFile.mkdirs()
        RandomAccessFile(binary, "rw").use { it.setLength(31L * 1024 * 1024) }
        PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit()
            .putString("desktop_torrent_version", "MatriX.150")
            .commit()

        assertFalse(TorrentEngine.installed, "cached installed should remain false until refreshed")
        assertEquals(0, TorrentEngine.sizeMb, "cached sizeMb should remain 0 until refreshed")

        TorrentEngine.reloadForTest()
        assertTrue(TorrentEngine.installed, "reloadForTest() must refresh installed state from disk")
        assertEquals(31, TorrentEngine.sizeMb, "reloadForTest() must refresh sizeMb from disk")

        // Deleting the file externally without calling uninstall() leaves cached values intact (proving zero syscalls on read)
        assertTrue(binary.delete())
        assertTrue(TorrentEngine.installed, "reading installed must use cached state, not file.isFile")
        assertEquals(31, TorrentEngine.sizeMb, "reading sizeMb must use cached state, not file.length()")

        // uninstall() refreshes cached state asynchronously
        TorrentEngine.uninstall()
        var waited = 0
        while (TorrentEngine.installed && waited < 3_000) {
            delay(25)
            waited += 25
        }
        assertFalse(TorrentEngine.installed, "uninstall() must clear cached installed state")
        assertEquals(0, TorrentEngine.sizeMb, "uninstall() must reset cached sizeMb to 0")
    }

    @Test
    fun installProgressThrottlesChunkTicksToOnePercentOr100Ms() {
        val totalBytes = 60L * 1024 * 1024
        val chunkBytes = 128L * 1024
        var lastProgress = 0f
        var lastUpdateMs = 1_000L
        var nowMs = 1_000L
        var published = 0

        // Fast download: 480 chunks of 128 KB at 2 ms per chunk (~960 ms total)
        var done = 0L
        while (done < totalBytes) {
            done = (done + chunkBytes).coerceAtMost(totalBytes)
            nowMs += 2L
            val next = (done.toFloat() / totalBytes).coerceIn(0f, 1f)
            if (next != lastProgress && TorrentEngine.shouldPublishInstallProgress(lastProgress, next, lastUpdateMs, nowMs)) {
                published++
                lastProgress = next
                lastUpdateMs = nowMs
            }
        }
        assertTrue(published in 90..110, "expected ~100 throttled progress updates for 60 MB fast download, got $published")
        assertEquals(1f, lastProgress)

        // Slow download: tiny progress increments (0.1%) spaced 100 ms apart should still publish
        assertFalse(TorrentEngine.shouldPublishInstallProgress(0.10f, 0.101f, 1_000L, 1_050L))
        assertTrue(TorrentEngine.shouldPublishInstallProgress(0.10f, 0.101f, 1_000L, 1_100L))
        assertTrue(TorrentEngine.shouldPublishInstallProgress(0.995f, 1.0f, 1_000L, 1_005L))
    }
}
