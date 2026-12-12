package com.lagradost.desktop.ui.fluent

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.desktop.runtime.AndroidRuntime
import java.awt.EventQueue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CardLibraryAsyncTest {
    private var savedDataDir: File? = null
    private var tempDataDir: File? = null

    @BeforeTest
    fun setUp() {
        savedDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("card-library-async-test").toFile().also {
            AndroidRuntime.init(it)
            AndroidRuntime.startApplication(CloudStreamApp())
        }
    }

    @AfterTest
    fun tearDown() {
        savedDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir?.deleteRecursively()
        tempDataDir = null
    }

    private fun sampleCard(suffix: String): SearchResponse = object : SearchResponse {
        override val name: String = "Async Test Movie $suffix"
        override val url: String = "https://example.invalid/movie/$suffix"
        override val apiName: String = "TestApi"
        override var type: TvType? = TvType.Movie
        override var posterUrl: String? = null
        override var posterHeaders: Map<String, String>? = null
        override var id: Int? = null
        override var quality: SearchQuality? = null
        override var score: Score? = null
    }

    @Test
    fun setStatusPersistsAsynchronouslyAndNotifiesOnEdt() {
        val card = sampleCard("bookmark-${System.nanoTime()}")
        assertEquals(WatchType.NONE, CardLibrary.status(card))

        val addLatch = CountDownLatch(1)
        val addChanged = AtomicBoolean(false)
        val addCallbackOnEdt = AtomicBoolean(false)
        CardLibrary.setStatus(card, WatchType.PLANTOWATCH) { changed ->
            addChanged.set(changed)
            addCallbackOnEdt.set(EventQueue.isDispatchThread())
            addLatch.countDown()
        }

        assertTrue(addLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for async setStatus(PLANTOWATCH)")
        assertTrue(addChanged.get(), "Expected status change to succeed")
        assertTrue(addCallbackOnEdt.get(), "Expected callback to run on Dispatchers.Main (AWT EDT)")
        assertEquals(WatchType.PLANTOWATCH, CardLibrary.status(card))

        val removeLatch = CountDownLatch(1)
        val removeChanged = AtomicBoolean(false)
        CardLibrary.setStatus(card, WatchType.NONE) { changed ->
            removeChanged.set(changed)
            removeLatch.countDown()
        }

        assertTrue(removeLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for async setStatus(NONE)")
        assertTrue(removeChanged.get(), "Expected status removal to succeed")
        assertEquals(WatchType.NONE, CardLibrary.status(card))
    }

    @Test
    fun toggleFavouritePersistsAsynchronouslyAndNotifiesOnEdt() {
        val card = sampleCard("fav-${System.nanoTime()}")
        assertFalse(CardLibrary.isFavourite(card))

        val addLatch = CountDownLatch(1)
        val addOk = AtomicBoolean(false)
        val addCallbackOnEdt = AtomicBoolean(false)
        CardLibrary.toggleFavourite(card) { ok ->
            addOk.set(ok)
            addCallbackOnEdt.set(EventQueue.isDispatchThread())
            addLatch.countDown()
        }

        assertTrue(addLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for async toggleFavourite add")
        assertTrue(addOk.get())
        assertTrue(addCallbackOnEdt.get(), "Expected favourite callback on Dispatchers.Main (AWT EDT)")
        assertTrue(CardLibrary.isFavourite(card))

        val removeLatch = CountDownLatch(1)
        val removeOk = AtomicBoolean(false)
        CardLibrary.toggleFavourite(card) { ok ->
            removeOk.set(ok)
            removeLatch.countDown()
        }

        assertTrue(removeLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for async toggleFavourite remove")
        assertTrue(removeOk.get())
        assertFalse(CardLibrary.isFavourite(card))
    }
}
