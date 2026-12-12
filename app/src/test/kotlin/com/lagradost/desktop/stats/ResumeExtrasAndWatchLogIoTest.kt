package com.lagradost.desktop.stats

import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResumeExtrasAndWatchLogIoTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("stats-io-test").toFile()
        if (!AndroidRuntime.isInitialized) {
            AndroidRuntime.init(tempDir)
        }
        ResumeExtras.resetForTest()
        WatchLog.reset()
    }

    @AfterTest
    fun tearDown() {
        ResumeExtras.resetForTest()
        WatchLog.reset()
        File(AndroidRuntime.dataDir, "resume_extras.json").delete()
        File(AndroidRuntime.dataDir, "watchlog.json").delete()
        tempDir.deleteRecursively()
    }

    @Test
    fun resumeExtrasReadsDoNotTouchDiskBeforeLoadAsync() = runBlocking {
        val extrasFile = File(AndroidRuntime.dataDir, "resume_extras.json")
        extrasFile.writeText(
            JSONObject()
                .put("thumbs", JSONObject().put("101", "https://example.invalid/still.jpg"))
                .put("sources", JSONObject().put("202", "TestSource"))
                .toString(),
        )
        ResumeExtras.resetForTest()

        // Synchronous reads return null from memory without blocking on disk
        assertNull(ResumeExtras.thumbOf(101))
        assertNull(ResumeExtras.sourceOf(202))

        // Async IO load populates the in-memory cache
        ResumeExtras.loadAsync()

        assertEquals("https://example.invalid/still.jpg", ResumeExtras.thumbOf(101))
        assertEquals("TestSource", ResumeExtras.sourceOf(202))
    }

    @Test
    fun resumeExtrasSetBeforeLoadAsyncPreservesDiskEntries() = runBlocking {
        val extrasFile = File(AndroidRuntime.dataDir, "resume_extras.json")
        extrasFile.writeText(
            JSONObject()
                .put("thumbs", JSONObject().put("11", "https://example.invalid/old.jpg"))
                .put("sources", JSONObject().put("22", "OldSource"))
                .toString(),
        )
        ResumeExtras.resetForTest()

        // Write a new entry before loadAsync() has run
        ResumeExtras.setThumb(33, "https://example.invalid/new.jpg")
        assertEquals("https://example.invalid/new.jpg", ResumeExtras.thumbOf(33))

        ResumeExtras.loadAsync()

        assertEquals("https://example.invalid/old.jpg", ResumeExtras.thumbOf(11))
        assertEquals("OldSource", ResumeExtras.sourceOf(22))
        assertEquals("https://example.invalid/new.jpg", ResumeExtras.thumbOf(33))
    }

    @Test
    fun watchLogResetAsyncRunsOffCallerThreadAndDeletesFile() = runBlocking {
        val logFile = File(AndroidRuntime.dataDir, "watchlog.json")
        WatchLog.add(
            WatchLog.Meta(
                key = "title-1",
                name = "Test Title",
                type = "Movie",
                api = "TestApi",
                poster = null,
            ),
            60_000L,
        )
        WatchLog.flush()
        assertTrue(logFile.isFile, "expected watchlog.json to exist after flush()")
        assertEquals(1, WatchLog.snapshot().titles.size)

        val singleThread = Executors.newSingleThreadExecutor { r -> Thread(r, "fake-ui-thread") }
        try {
            val uiDispatcher = singleThread.asCoroutineDispatcher()
            withContext(uiDispatcher) {
                val callerThread = Thread.currentThread()
                assertTrue(callerThread.name.startsWith("fake-ui-thread"), "unexpected thread: ${callerThread.name}")
                WatchLog.resetAsync()
                assertEquals(callerThread, Thread.currentThread())
            }
        } finally {
            singleThread.shutdownNow()
        }

        assertFalse(logFile.exists(), "expected watchlog.json to be deleted by resetAsync()")
        assertTrue(WatchLog.snapshot().titles.isEmpty(), "expected WatchLog titles to be cleared")
        assertTrue(WatchLog.snapshot().days.isEmpty(), "expected WatchLog days to be cleared")
    }
}
