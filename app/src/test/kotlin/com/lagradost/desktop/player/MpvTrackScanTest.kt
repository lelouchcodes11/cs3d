package com.lagradost.desktop.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvTrackScanTest {

    private class FakeMpvTrackList(initialTracks: List<MpvPlayer.MpvTrack> = emptyList()) {
        private val tracks = initialTracks.toMutableList()
        private var nextSubId = (initialTracks.filter { it.type == "sub" }.maxOfOrNull { it.id } ?: 0) + 1
        var propertyReads: Int = 0
            private set

        fun resetReadCount() {
            propertyReads = 0
        }

        fun addSub(file: String, title: String = "Sub", lang: String = "en"): Int {
            val id = nextSubId++
            tracks.add(
                MpvPlayer.MpvTrack(
                    type = "sub",
                    id = id,
                    title = title,
                    lang = lang,
                    codec = "webvtt",
                    selected = false,
                    external = true,
                    externalFile = file,
                )
            )
            return id
        }

        fun getProperty(name: String): String? {
            propertyReads++
            if (name == "track-list/count") return tracks.size.toString()
            if (!name.startsWith("track-list/")) return null
            val rest = name.removePrefix("track-list/")
            val slash = rest.indexOf('/')
            if (slash <= 0) return null
            val idx = rest.substring(0, slash).toIntOrNull() ?: return null
            val track = tracks.getOrNull(idx) ?: return null
            return when (rest.substring(slash + 1)) {
                "type" -> track.type
                "id" -> track.id.toString()
                "title" -> track.title
                "lang" -> track.lang
                "codec" -> track.codec
                "selected" -> if (track.selected) "yes" else "no"
                "external" -> if (track.external) "yes" else "no"
                "external-filename" -> track.externalFile
                else -> null
            }
        }
    }

    private fun baseTracks(): List<MpvPlayer.MpvTrack> = listOf(
        MpvPlayer.MpvTrack("video", 1, "Video", null, "h264", selected = true, external = false, externalFile = null),
        MpvPlayer.MpvTrack("audio", 1, "English", "en", "aac", selected = true, external = false, externalFile = null),
    )

    @Test
    fun streamSubtitleLoopScalesLinearlyFor62Subtitles() {
        val count = 62
        val files = (1..count).map { "/tmp/cache/streamsub-$it.vtt" }

        // Optimized path: seed once + reverse lookup on success
        val optimizedMpv = FakeMpvTrackList(baseTracks())
        val existingFiles = MpvPlayer.existingSubtitleFiles(optimizedMpv::getProperty)
        val streamTrackIds = mutableSetOf<Int>()
        for (file in files) {
            val added = MpvPlayer.addStreamSubtitleIfAbsent(
                file = file,
                existingFiles = existingFiles,
                streamSubtitleTracks = streamTrackIds,
                getProperty = optimizedMpv::getProperty,
                subAdd = {
                    optimizedMpv.addSub(it)
                    0
                },
            )
            assertTrue(added, "Expected $file to be added")
        }
        val optimizedReads = optimizedMpv.propertyReads

        // Baseline quadratic path for before/after benchmark comparison
        val baselineMpv = FakeMpvTrackList(baseTracks())
        val baselineTrackIds = mutableSetOf<Int>()
        for (file in files) {
            if (MpvPlayer.readMpvTracks(baselineMpv::getProperty).any { it.type == "sub" && it.externalFile == file }) continue
            baselineMpv.addSub(file)
            val track = MpvPlayer.readMpvTracks(baselineMpv::getProperty).lastOrNull { it.type == "sub" && it.externalFile == file }
            if (track != null) baselineTrackIds.add(track.id)
        }
        val baselineReads = baselineMpv.propertyReads

        println("MpvTrackScanTest N=$count: optimizedReads=$optimizedReads vs baselineReads=$baselineReads")

        assertEquals(count, streamTrackIds.size)
        assertEquals(baselineTrackIds, streamTrackIds)
        assertTrue(optimizedReads < 500, "Expected linear property reads (< 500) for N=$count, got $optimizedReads")
        assertTrue(baselineReads > 30_000, "Expected quadratic baseline reads (> 30,000) for N=$count, got $baselineReads")
    }

    @Test
    fun deduplicationAndFailureSkipTrackLookup() {
        val mpv = FakeMpvTrackList(baseTracks() + MpvPlayer.MpvTrack("sub", 1, "Pre", "en", "webvtt", false, true, "/tmp/existing.vtt"))
        val existingFiles = MpvPlayer.existingSubtitleFiles(mpv::getProperty)
        val streamTrackIds = mutableSetOf<Int>()
        mpv.resetReadCount()

        // Duplicate of already-present subtitle: 0 property reads, subAdd not called
        var subAddCalls = 0
        assertFalse(
            MpvPlayer.addStreamSubtitleIfAbsent(
                file = "/tmp/existing.vtt",
                existingFiles = existingFiles,
                streamSubtitleTracks = streamTrackIds,
                getProperty = mpv::getProperty,
                subAdd = { subAddCalls++; 0 },
            )
        )
        assertEquals(0, subAddCalls)
        assertEquals(0, mpv.propertyReads)

        // Failed sub-add (rc < 0): skips track lookup (0 property reads) and invokes onFailure
        var failureRc: Int? = null
        assertFalse(
            MpvPlayer.addStreamSubtitleIfAbsent(
                file = "/tmp/broken.vtt",
                existingFiles = existingFiles,
                streamSubtitleTracks = streamTrackIds,
                getProperty = mpv::getProperty,
                subAdd = { -1 },
                onFailure = { failureRc = it },
            )
        )
        assertEquals(-1, failureRc)
        assertEquals(0, mpv.propertyReads)
        assertFalse("/tmp/broken.vtt" in existingFiles)

        // Successful add followed by duplicate in same batch: duplicate takes 0 reads
        assertTrue(
            MpvPlayer.addStreamSubtitleIfAbsent(
                file = "/tmp/new.vtt",
                existingFiles = existingFiles,
                streamSubtitleTracks = streamTrackIds,
                getProperty = mpv::getProperty,
                subAdd = { mpv.addSub(it); 0 },
            )
        )
        val readsAfterAdd = mpv.propertyReads
        assertEquals(4, readsAfterAdd, "Appended subtitle lookup should read count, type, external-filename, id")
        assertFalse(
            MpvPlayer.addStreamSubtitleIfAbsent(
                file = "/tmp/new.vtt",
                existingFiles = existingFiles,
                streamSubtitleTracks = streamTrackIds,
                getProperty = mpv::getProperty,
                subAdd = { subAddCalls++; 0 },
            )
        )
        assertEquals(0, subAddCalls)
        assertEquals(readsAfterAdd, mpv.propertyReads)
    }

    @Test
    fun reverseLookupHandlesConcurrentTailAppend() {
        val mpv = FakeMpvTrackList(baseTracks())
        val targetId = mpv.addSub("/tmp/stream-sub.vtt")
        // Simulate concurrent addExternal() appending another subtitle before reverse lookup runs
        mpv.addSub("/tmp/external-sub.srt")
        mpv.resetReadCount()

        val found = MpvPlayer.findAddedSubtitleTrackId("/tmp/stream-sub.vtt", mpv::getProperty)
        assertEquals(targetId, found)
        // count (1) + tail sub (type + external-filename = 2) + target sub (type + external-filename + id = 3) = 6 reads
        assertEquals(6, mpv.propertyReads)

        // Missing file returns null
        assertNull(MpvPlayer.findAddedSubtitleTrackId("/tmp/nonexistent.vtt", mpv::getProperty))
    }

    @Test
    fun coalescingRunnerCollapsesBurstAndNeverDropsMidScanTrigger() {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-coalesce").apply { isDaemon = true } }
        try {
            val runs = AtomicInteger(0)
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val secondCompleted = CountDownLatch(1)

            val runner = MpvPlayer.CoalescingRunner(executor) {
                val n = runs.incrementAndGet()
                if (n == 1) {
                    firstStarted.countDown()
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                } else {
                    secondCompleted.countDown()
                }
            }

            // Trigger 1 starts the first scan and blocks inside it
            runner.trigger()
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

            // 61 more rapid triggers arrive mid-scan (simulating 62 total track-list/count events)
            repeat(61) { runner.trigger() }

            // Release the first scan; all 61 mid-scan triggers must coalesce into exactly one trailing scan
            releaseFirst.countDown()
            assertTrue(secondCompleted.await(5, TimeUnit.SECONDS))

            // Drain executor to confirm no extra queued runs remain
            val idle = CountDownLatch(1)
            executor.execute { idle.countDown() }
            assertTrue(idle.await(5, TimeUnit.SECONDS))

            assertEquals(2, runs.get(), "62 burst triggers should coalesce into 2 runs (initial + 1 trailing)")

            // A subsequent trigger after idle must still run cleanly
            val thirdCompleted = CountDownLatch(1)
            val secondRunner = MpvPlayer.CoalescingRunner(executor) {
                thirdCompleted.countDown()
            }
            secondRunner.trigger()
            assertTrue(thirdCompleted.await(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun coalescingRunnerRecoversAfterException() {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-coalesce-err").apply { isDaemon = true } }
        try {
            val attempts = AtomicInteger(0)
            val errors = AtomicInteger(0)
            val recovered = CountDownLatch(1)

            val runner = MpvPlayer.CoalescingRunner(
                executor = executor,
                onError = { errors.incrementAndGet() },
            ) {
                if (attempts.incrementAndGet() == 1) {
                    throw IllegalStateException("boom")
                }
                recovered.countDown()
            }

            runner.trigger()
            val flush = CountDownLatch(1)
            executor.execute { flush.countDown() }
            assertTrue(flush.await(5, TimeUnit.SECONDS))
            assertEquals(1, errors.get())

            runner.trigger()
            assertTrue(recovered.await(5, TimeUnit.SECONDS))
            assertEquals(2, attempts.get())
        } finally {
            executor.shutdownNow()
        }
    }
}
