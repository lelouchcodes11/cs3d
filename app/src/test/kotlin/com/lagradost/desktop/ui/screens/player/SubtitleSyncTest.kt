package com.lagradost.desktop.ui.screens.player

import kotlinx.coroutines.asCoroutineDispatcher
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleSyncTest {
    /** 2 minutes in 100 ms bins: talking in bursts of 1-4 s with pauses; the loudness is noisy, music-like noise in the pauses */
    private fun talk(seed: Int): Pair<Map<Int, Float>, BooleanArray> {
        val r = Random(seed)
        val speech = BooleanArray(1200)
        var i = 0
        while (i < speech.size) {
            val on = 10 + r.nextInt(30)
            for (k in i until minOf(speech.size, i + on)) speech[k] = true
            i += on + 5 + r.nextInt(25)
        }
        val loud = speech.indices.associateWith { if (speech[it]) -22f + r.nextFloat() * 8f else -38f + r.nextFloat() * 14f }
        return loud to speech
    }

    private fun shown(speech: BooleanArray, lateBins: Int): Map<Int, Boolean> = speech.indices.associateWith { speech.getOrElse(it - lateBins) { false } }

    @Test
    fun findsLateSubtitles() {
        val (loud, speech) = talk(1)
        // lines show 1.5 s after the voice: the lines must move 15 bins earlier
        assertEquals(15, SubtitleSync.bestShift(loud, shown(speech, 15)))
    }

    @Test
    fun findsEarlySubtitles() {
        val (loud, speech) = talk(2)
        assertEquals(-32, SubtitleSync.bestShift(loud, shown(speech, -32)))
    }

    @Test
    fun inTimeStaysPut() {
        val (loud, speech) = talk(3)
        assertEquals(0, SubtitleSync.bestShift(loud, shown(speech, 1)))
    }

    @Test
    fun noiseChangesNothing() {
        val r = Random(4)
        val loud = (0 until 1200).associateWith { -30f + r.nextFloat() * 10f }
        val text = (0 until 1200).associateWith { r.nextInt(3) == 0 }
        assertNull(SubtitleSync.bestShift(loud, text))
    }
}

class SubtitleSyncEarlyTest {
    @Test
    fun clearMatchIn30Seconds() {
        val r = Random(5)
        val speech = BooleanArray(300)
        var i = 0
        while (i < speech.size) { val on = 10 + r.nextInt(30); for (k in i until minOf(speech.size, i + on)) speech[k] = true; i += on + 5 + r.nextInt(25) }
        val loud = speech.indices.associateWith { if (speech[it]) -22f + r.nextFloat() * 8f else -38f + r.nextFloat() * 14f }
        val text = speech.indices.associateWith { speech.getOrElse(it - 20) { false } }
        assertEquals(20, SubtitleSync.bestShift(loud, text, minPeak = 3f, minCorrelation = 0.3f, minLead = 1.6f))
    }

    @Test
    fun earlyRulesIgnoreNoise() {
        for (seed in 10..19) {
            val r = Random(seed)
            val loud = (0 until 300).associateWith { -30f + r.nextFloat() * 10f }
            val text = (0 until 300).associateWith { r.nextInt(3) == 0 }
            assertNull(SubtitleSync.bestShift(loud, text, minPeak = 3f, minCorrelation = 0.3f, minLead = 1.6f), "seed $seed")
        }
    }
}

class SubtitleCueTest {
    @Test
    fun srtAndVtt() {
        val srt = "1\n00:00:01,500 --> 00:00:03,250\nHi\n\n2\n01:02:03,040 --> 01:02:05,000\nThere\n"
        assertEquals(listOf(1.5 to 3.25, 3723.04 to 3725.0), SubtitleSync.parseCues(srt))
        val vtt = "WEBVTT\n\n00:01.000 --> 00:02.500\nShort\n"
        assertEquals(listOf(1.0 to 2.5), SubtitleSync.parseCues(vtt))
    }

    @Test
    fun ass() {
        val ass = "[Events]\nFormat: Layer, Start, End, Style, Text\nDialogue: 0,0:00:04.12,0:00:06.50,Default,,0,0,0,,Hello\n"
        assertEquals(listOf(4.12 to 6.5), SubtitleSync.parseCues(ass))
    }
}

class DelayInputTest {
    @Test
    fun typedDelays() {
        assertEquals(1500L, parseDelay("1500"))
        assertEquals(-250L, parseDelay(" -250 ms"))
        assertEquals(1500L, parseDelay("1.5 s"))
        assertEquals(-400L, parseDelay("-0,4s"))
        assertEquals(300L, parseDelay("+300"))
        assertNull(parseDelay("abc"))
    }
}

class SubtitleSyncRuntimeTest {
    private lateinit var mainExecutor: java.util.concurrent.ExecutorService
    private lateinit var ioExecutor: java.util.concurrent.ExecutorService
    private lateinit var mainDispatcher: kotlinx.coroutines.CoroutineDispatcher
    private lateinit var ioDispatcher: kotlinx.coroutines.CoroutineDispatcher
    private val stateWriteThreads = java.util.concurrent.CopyOnWriteArrayList<String>()

    private class FakeSyncTarget(initialDelayMs: Long = 0L) : SubtitleSync.SyncTarget {
        @Volatile override var isReleased: Boolean = false
        @Volatile override var isPlaybackHealthy: Boolean = true
        @Volatile private var delayMs: Long = initialDelayMs
        val delayReadThreads = java.util.concurrent.CopyOnWriteArrayList<String>()
        val delayWriteThreads = java.util.concurrent.CopyOnWriteArrayList<String>()
        val notes = java.util.concurrent.CopyOnWriteArrayList<String>()
        var setDelayCalls: Int = 0
            private set

        override val subtitleDelayMs: Long
            get() {
                delayReadThreads += Thread.currentThread().name
                return delayMs
            }

        override fun setSubtitleDelay(ms: Long) {
            delayWriteThreads += Thread.currentThread().name
            setDelayCalls++
            delayMs = ms
        }

        fun simulateManualEdit(ms: Long) {
            delayMs = ms
        }

        fun currentDelayMs(): Long = delayMs

        override fun showSubtitleNote(text: String) {
            notes += text
        }
    }

    @kotlin.test.BeforeTest
    fun setUp() {
        SubtitleSync.resetForTest()
        stateWriteThreads.clear()
        mainExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "subsync-test-main") }
        ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "subsync-test-io") }
        mainDispatcher = mainExecutor.asCoroutineDispatcher()
        ioDispatcher = ioExecutor.asCoroutineDispatcher()
        SubtitleSync.mainDispatcher = mainDispatcher
        SubtitleSync.mainImmediateDispatcher = mainDispatcher
        SubtitleSync.ioDispatcher = ioDispatcher
        SubtitleSync.onStateWrite = { stateWriteThreads += Thread.currentThread().name }
    }

    @kotlin.test.AfterTest
    fun tearDown() {
        SubtitleSync.resetForTest()
        mainExecutor.shutdownNow()
        ioExecutor.shutdownNow()
    }

    private suspend fun drainMain() {
        kotlinx.coroutines.withContext(mainDispatcher) { }
    }

    @Test
    fun tickReturnsEarlyWhenAutomaticIsFalse() = kotlinx.coroutines.runBlocking {
        var keyCalls = 0
        SubtitleSync.automatic = false
        SubtitleSync.keyProvider = { keyCalls++; "video.mkv|1" }
        val target = FakeSyncTarget()

        SubtitleSync.tick(target)

        assertEquals(0, keyCalls)
        assertEquals(SubtitleSync.State.Idle, SubtitleSync.state)
    }

    @Test
    fun tickQueriesKeyOnIoAndResetsStaleStateOnMain() = kotlinx.coroutines.runBlocking {
        val target = FakeSyncTarget(initialDelayMs = 0L)
        val keyThreads = java.util.concurrent.CopyOnWriteArrayList<String>()
        var currentKey: String? = "video1.mkv|1"
        SubtitleSync.activePlayerProvider = { Any() }
        SubtitleSync.keyProvider = {
            keyThreads += Thread.currentThread().name
            currentKey
        }
        SubtitleSync.readAheadProvider = { _, _ -> 10 to null }

        SubtitleSync.start(target)
        SubtitleSync.currentJob()?.join()
        drainMain()
        assertEquals(SubtitleSync.State.Done(-1000L), SubtitleSync.state)

        keyThreads.clear()
        stateWriteThreads.clear()
        currentKey = null
        SubtitleSync.automatic = true

        SubtitleSync.tick(target)
        drainMain()

        assertEquals(1, keyThreads.size)
        kotlin.test.assertTrue(keyThreads.all { it.startsWith("subsync-test-io") }, "Key threads: $keyThreads")
        assertEquals(SubtitleSync.State.Idle, SubtitleSync.state)
        assertEquals(1, stateWriteThreads.size)
        kotlin.test.assertTrue(stateWriteThreads.all { it.startsWith("subsync-test-main") }, "State writes: $stateWriteThreads")
    }

    @Test
    fun startAndCancelFromBackgroundThreadWriteStateOnlyOnMain() = kotlinx.coroutines.runBlocking {
        val target = FakeSyncTarget()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        SubtitleSync.activePlayerProvider = { Any() }
        SubtitleSync.keyProvider = { "video.mkv|2" }
        SubtitleSync.readAheadProvider = { _, _ ->
            gate.await()
            5 to null
        }

        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "devserver-worker") }
        try {
            worker.submit { SubtitleSync.start(target) }.get()
            drainMain()
            assertEquals(SubtitleSync.State.Reading, SubtitleSync.state)

            worker.submit { SubtitleSync.cancel() }.get()
            gate.complete(Unit)
            SubtitleSync.currentJob()?.join()
            drainMain()

            assertEquals(SubtitleSync.State.Idle, SubtitleSync.state)
            assertEquals(0, target.setDelayCalls)
            kotlin.test.assertTrue(stateWriteThreads.isNotEmpty())
            kotlin.test.assertTrue(stateWriteThreads.all { it.startsWith("subsync-test-main") }, "Expected all state writes on main thread, got $stateWriteThreads")
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun startAppliesShiftToSampledBaselineDelayNotLiveDelay() = kotlinx.coroutines.runBlocking {
        val target = FakeSyncTarget(initialDelayMs = 500L)
        var observedBaseline: Long? = null
        SubtitleSync.activePlayerProvider = { Any() }
        SubtitleSync.keyProvider = { "movie.mkv|1" }
        SubtitleSync.readAheadProvider = { _, delayMs ->
            observedBaseline = delayMs
            // User manually nudges subtitle delay by -1000 ms while readAhead is running
            target.simulateManualEdit(-500L)
            15 to null
        }

        SubtitleSync.start(target)
        SubtitleSync.currentJob()?.join()
        drainMain()

        assertEquals(500L, observedBaseline)
        // targetDelayMs = 500 - 1500 = -1000 (not -500 - 1500 = -2000)
        assertEquals(-1000L, target.currentDelayMs())
        // appliedDeltaMs = -1000 - (-500) = -500
        assertEquals(SubtitleSync.State.Done(-500L), SubtitleSync.state)
        assertEquals("Moved by -0.5 s", SubtitleSync.label())
        assertEquals(listOf("Subtitles auto-synced · Moved by -0.5 s"), target.notes.toList())
        kotlin.test.assertTrue(stateWriteThreads.all { it.startsWith("subsync-test-main") }, "State writes: $stateWriteThreads")
        kotlin.test.assertTrue(target.delayReadThreads.all { it.startsWith("subsync-test-main") }, "Delay reads: ${target.delayReadThreads}")
        kotlin.test.assertTrue(target.delayWriteThreads.all { it.startsWith("subsync-test-main") }, "Delay writes: ${target.delayWriteThreads}")
    }

    @Test
    fun startReportsAlreadyInTimeWhenManualEditReachesTargetDelay() = kotlinx.coroutines.runBlocking {
        val target = FakeSyncTarget(initialDelayMs = 500L)
        SubtitleSync.activePlayerProvider = { Any() }
        SubtitleSync.keyProvider = { "movie.mkv|3" }
        SubtitleSync.readAheadProvider = { _, _ ->
            // User manually adjusted live delay all the way to the target (-1000 ms)
            target.simulateManualEdit(-1000L)
            15 to null
        }

        SubtitleSync.start(target)
        SubtitleSync.currentJob()?.join()
        drainMain()

        assertEquals(-1000L, target.currentDelayMs())
        assertEquals(SubtitleSync.State.Done(0L), SubtitleSync.state)
        assertEquals("Already in time", SubtitleSync.label())
        assertEquals(listOf("Subtitles auto-synced · Already in time"), target.notes.toList())
    }

    @Test
    fun startSkipsDelayAndDoneWhenReleasedDuringReadAhead() = kotlinx.coroutines.runBlocking {
        val target = FakeSyncTarget(initialDelayMs = 200L)
        SubtitleSync.activePlayerProvider = { Any() }
        SubtitleSync.keyProvider = { "movie.mkv|4" }
        SubtitleSync.readAheadProvider = { _, _ ->
            target.isReleased = true
            10 to null
        }

        SubtitleSync.start(target)
        SubtitleSync.currentJob()?.join()
        drainMain()

        assertEquals(0, target.setDelayCalls)
        kotlin.test.assertTrue(target.notes.isEmpty())
        kotlin.test.assertTrue(SubtitleSync.state !is SubtitleSync.State.Done)
        kotlin.test.assertTrue(stateWriteThreads.all { it.startsWith("subsync-test-main") }, "State writes: $stateWriteThreads")
    }

    @Test
    fun tickDefersAutomaticSyncDuringLowEndOverloadUnhealthyOrBuffering() = kotlinx.coroutines.runBlocking {
        val target = FakeSyncTarget(initialDelayMs = 0L)
        var readAheadCalls = 0
        var lowEnd = true
        var govLevel = 0
        var pausedForCache = false
        SubtitleSync.automatic = true
        SubtitleSync.activePlayerProvider = { Any() }
        SubtitleSync.keyProvider = { "movie.mkv|5" }
        SubtitleSync.lowEndActiveProvider = { lowEnd }
        SubtitleSync.governorLevelProvider = { govLevel }
        SubtitleSync.pausedForCacheProvider = { pausedForCache }
        SubtitleSync.readAheadProvider = { _, _ ->
            readAheadCalls++
            10 to null
        }

        // Low-end mode active -> deferred
        SubtitleSync.tick(target)
        assertEquals(0, readAheadCalls)

        // Governor overloaded -> deferred
        lowEnd = false
        govLevel = 1
        SubtitleSync.tick(target)
        assertEquals(0, readAheadCalls)

        // Main player unhealthy (not playing / loading / low buffer) -> deferred
        govLevel = 0
        target.isPlaybackHealthy = false
        SubtitleSync.tick(target)
        assertEquals(0, readAheadCalls)

        // Main player paused-for-cache -> deferred
        target.isPlaybackHealthy = true
        pausedForCache = true
        SubtitleSync.tick(target)
        assertEquals(0, readAheadCalls)

        // All healthy -> automatic sync runs
        pausedForCache = false
        SubtitleSync.tick(target)
        SubtitleSync.currentJob()?.join()
        drainMain()
        assertEquals(1, readAheadCalls)
        assertEquals(-1000L, target.currentDelayMs())
        assertEquals(SubtitleSync.State.Done(-1000L), SubtitleSync.state)
    }

    @Test
    fun manualStartStillRunsDuringLowEndAndGovernorOverload() = kotlinx.coroutines.runBlocking {
        val target = FakeSyncTarget(initialDelayMs = 200L)
        var readAheadCalls = 0
        SubtitleSync.automatic = false
        SubtitleSync.activePlayerProvider = { Any() }
        SubtitleSync.keyProvider = { "movie.mkv|6" }
        SubtitleSync.lowEndActiveProvider = { true }
        SubtitleSync.governorLevelProvider = { 2 }
        SubtitleSync.pausedForCacheProvider = { true }
        target.isPlaybackHealthy = false
        SubtitleSync.readAheadProvider = { _, _ ->
            readAheadCalls++
            5 to null
        }

        SubtitleSync.start(target)
        SubtitleSync.currentJob()?.join()
        drainMain()

        assertEquals(1, readAheadCalls)
        assertEquals(-300L, target.currentDelayMs())
        assertEquals(SubtitleSync.State.Done(-500L), SubtitleSync.state)
    }

    @Test
    fun readAheadScalesWindowSpeedAndUsesMinPriorityAudioAheadExecutor() = kotlinx.coroutines.runBlocking {
        val fakePlayer = object : com.lagradost.desktop.player.MpvPlayer() {
            override fun getMpvPropertyString(name: String): String? = when (name) {
                "duration" -> "3600.0"
                "seekable" -> "yes"
                "time-pos" -> "100.0"
                else -> null
            }
        }
        val fakeCues = (0 until 20).map { i -> (100.0 + i * 3.0) to (100.0 + i * 3.0 + 1.5) }
        var observedSeconds: Double? = null
        var observedPolicy: com.lagradost.desktop.player.PlaybackResourceBudget.Policy? = null
        var observedThreadPriority: Int? = null
        var observedThreadName: String? = null

        SubtitleSync.cuesLoader = { fakeCues }
        SubtitleSync.audioAheadReader = { _, _, seconds, _, policy, _ ->
            observedSeconds = seconds
            observedPolicy = policy
            observedThreadPriority = Thread.currentThread().priority
            observedThreadName = Thread.currentThread().name
            null
        }

        // Low-end mode: 60-second window, speed=30, executed on Thread.MIN_PRIORITY AudioAhead executor
        SubtitleSync.lowEndActiveProvider = { true }
        SubtitleSync.governorLevelProvider = { 0 }
        SubtitleSync.readAhead(fakePlayer, 0L)
        assertEquals(60.0, observedSeconds)
        assertEquals(30, observedPolicy?.subtitleSync?.aheadSpeed)
        assertEquals("8MiB", observedPolicy?.audioAhead?.demuxerMaxBytes)
        assertEquals("2", observedPolicy?.audioAhead?.demuxerReadaheadSecs)
        assertEquals(Thread.MIN_PRIORITY, observedThreadPriority)
        kotlin.test.assertTrue(observedThreadName?.startsWith("AudioAhead") == true, "Expected AudioAhead thread, got $observedThreadName")

        // Standard mode: 150-second window, speed=100, still on Thread.MIN_PRIORITY AudioAhead executor
        SubtitleSync.lowEndActiveProvider = { false }
        SubtitleSync.governorLevelProvider = { 0 }
        SubtitleSync.readAhead(fakePlayer, 0L)
        assertEquals(150.0, observedSeconds)
        assertEquals(100, observedPolicy?.subtitleSync?.aheadSpeed)
        assertEquals("16MiB", observedPolicy?.audioAhead?.demuxerMaxBytes)
        assertEquals("5", observedPolicy?.audioAhead?.demuxerReadaheadSecs)
        assertEquals(Thread.MIN_PRIORITY, observedThreadPriority)
        kotlin.test.assertTrue(observedThreadName.startsWith("AudioAhead"), "Expected AudioAhead thread, got $observedThreadName")
    }
}
