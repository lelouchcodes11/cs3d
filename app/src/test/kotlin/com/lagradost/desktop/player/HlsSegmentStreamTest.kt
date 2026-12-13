package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HlsSegmentStreamTest {
    private var prevAllowedHosts: Set<String> = emptySet()

    @BeforeTest
    fun allowLoopbackTestServer() {
        prevAllowedHosts = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
    }

    @AfterTest
    fun restoreAllowedHosts() {
        PrivateNetworkGuard.testAllowedHosts = prevAllowedHosts
    }

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(62) { 1 }

    private fun ts(packets: Int) = ByteArray(packets * 188).also { b -> for (p in 0 until packets) { b[p * 188] = 0x47; b[p * 188 + 1] = (p and 0x1F).toByte() } }

    @Test
    fun growingProbeHandlesFragmentationAndTheLastAllowedSyncOffset() {
        for (prefix in listOf(0, 1, 8191, 192 * 1024, 256 * 1024, 256 * 1024 + 1)) {
            val data = ByteArray(prefix) + ts(5)
            val probe = HlsProxy.SegmentProbe()
            val expected = if (prefix <= 256 * 1024) prefix else 0
            val needed = minOf(prefix, 256 * 1024) + 4 * 188 + 1
            for (n in 0 until needed step 8192) assertNull(probe.scan(data.copyOf(n), n, false))
            assertNull(probe.scan(data, needed - 1, false))
            assertEquals(expected, probe.scan(data, needed, false))
        }
    }

    @Test
    fun probeKeepsEarlierTransportSyncAndChecksShortMp4TailAtEof() {
        val data = png + ts(6)
        "moof".encodeToByteArray().copyInto(data, png.size + 24)
        val probe = HlsProxy.SegmentProbe()
        assertNull(probe.scan(data, png.size + 100, false))
        assertEquals(png.size, probe.scan(data, data.size, false))
        for (box in listOf("ftyp", "styp", "moof", "sidx")) {
            val short = ByteArray(1004) + box.encodeToByteArray()
            val fragmented = HlsProxy.SegmentProbe()
            for (n in 1..short.size) assertNull(fragmented.scan(short, n, false))
            assertEquals(1000, fragmented.scan(short, short.size, true))
        }
    }

    @Test
    fun fakeHeaderIsFoundFromTheFirstBytes() {
        val body = png + ts(20)
        assertNull(HlsProxy.videoStart(body, 300, false), "too few bytes to tell")
        assertEquals(png.size, HlsProxy.videoStart(body, png.size + 5 * 188, false))
        assertEquals(0, HlsProxy.videoStart(ts(20), 5 * 188, false))
        assertEquals(body.size - png.size, HlsProxy.withoutDisguise(body).size)
        assertEquals(0x47.toByte(), HlsProxy.withoutDisguise(body)[0])
    }

    @Test
    fun aShortBodyIsNeverCut() {
        // a 16-byte key with 0x47 in it: before, it lost the bytes in front of that one
        val key = ByteArray(16) { (it * 7).toByte() }.also { it[5] = 0x47 }
        assertEquals(0, HlsProxy.videoStart(key, key.size, true))
        assertTrue(HlsProxy.withoutDisguise(key).contentEquals(key))
    }

    @Test
    fun thePlayersFromTheStartRequestUsesTheSegmentFetchedAhead() {
        val segment = png + ts(50)
        val gets = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/v.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10.0,\nseg-0.png\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
            }
            createContext("/seg-0.png") { ex ->
                gets.incrementAndGet()
                ex.sendResponseHeaders(200, segment.size.toLong()); ex.responseBody.use { it.write(segment) }
            }
            start()
        }
        try {
            val playlist = URI(HlsProxy.wrap("http://127.0.0.1:${server.address.port}/v.m3u8", emptyMap())).toURL().readText()
            val seg = playlist.lineSequence().first { it.contains("/seg?") }
            Thread.sleep(300) // the segment fetched ahead is on its way or in
            // mpv asks for every segment like this: before, that went to the range path (a second download, no header cut)
            val conn = URI(seg).toURL().openConnection().apply { setRequestProperty("Range", "bytes=0-") }
            val body = conn.getInputStream().use { it.readBytes() }
            assertEquals(segment.size - png.size, body.size)
            assertEquals(0x47.toByte(), body[0])
            assertEquals(1, gets.get(), "downloaded ${gets.get()} times")
        } finally {
            server.stop(0)
        }
    }

    private fun serveMaster(text: String, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/") { ex ->
                val body = (if (ex.requestURI.path == "/master.m3u8") text else "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg-0.ts\n#EXT-X-ENDLIST\n").toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
            }
            start()
        }
        try { block("http://127.0.0.1:${server.address.port}/master.m3u8") } finally { server.stop(0) }
    }

    @Test
    fun aStreamWithSeveralAudioLanguagesGetsTheOneChosenBefore() {
        val master = "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,AUTOSELECT=YES,URI=\"en.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"Hindi\",LANGUAGE=\"hin\",DEFAULT=NO,AUTOSELECT=YES,URI=\"hi.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"Tamil\",LANGUAGE=\"ta\",DEFAULT=NO,AUTOSELECT=YES,URI=\"ta.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720,AUDIO=\"aud\"\nv.m3u8\n"
        serveMaster(master) { url ->
            val address = HlsProxy.wrap(url, emptyMap(), audioLanguage = "hi")
            val text = URI(address).toURL().readText()
            val audio = text.lineSequence().filter { it.contains("TYPE=AUDIO") }.toList()
            assertEquals(1, audio.size, text)
            assertTrue(audio[0].contains("NAME=\"Hindi\"") && audio[0].contains("DEFAULT=YES"), audio[0])
            val (all, picked) = HlsProxy.audioRenditions(address)!!
            assertEquals(listOf("English", "Hindi", "Tamil"), all.map { it.name })
            assertEquals(1, picked)
            // picked in the menu: the next open of the same master gets that one, whatever was chosen before
            HlsProxy.chooseAudio(address, 2)
            val again = URI(HlsProxy.wrap(url, emptyMap(), audioLanguage = "hi")).toURL().readText()
            assertTrue(again.lineSequence().single { it.contains("TYPE=AUDIO") }.contains("NAME=\"Tamil\""), again)
        }
    }

    @Test
    fun audioInSeveralGroupsIsLeftAsItIs() {
        val master = "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"lo\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,URI=\"en-lo.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"hi\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,URI=\"en-hi.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,AUDIO=\"lo\"\nlow.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720,AUDIO=\"hi\"\nhigh.m3u8\n"
        serveMaster(master) { url ->
            val address = HlsProxy.wrap(url, emptyMap(), audioLanguage = "en")
            val text = URI(address).toURL().readText()
            assertEquals(2, text.lineSequence().count { it.contains("TYPE=AUDIO") }, text)
            assertNull(HlsProxy.audioRenditions(address))
        }
    }

    @Test
    fun aStalledPlaylistIsAskedForAgain() {
        val asked = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/a.m3u8") { ex ->
                // the first request is never answered (a stalled stream), the second one is
                if (asked.incrementAndGet() == 1) { Thread.sleep(15_000); ex.close(); return@createContext }
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg-0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
            }
            start()
        }
        try {
            val started = System.currentTimeMillis()
            val text = URI(HlsProxy.wrap("http://127.0.0.1:${server.address.port}/a.m3u8", emptyMap())).toURL().readText()
            val ms = System.currentTimeMillis() - started
            assertTrue(text.startsWith("#EXTM3U"), text)
            assertTrue(ms < 6_000, "playlist after $ms ms")
            assertEquals(2, asked.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun theFirstBytesReachThePlayerBeforeTheWholeSegment() {
        val segment = png + ts(4000) // ~750 KB
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/v.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10.0,\nseg-0.png\n#EXT-X-ENDLIST\n".toByteArray()
                ex.responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl")
                ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
            }
            createContext("/seg-0.png") { ex ->
                ex.sendResponseHeaders(200, segment.size.toLong())
                ex.responseBody.use { out ->
                    out.write(segment, 0, 64 * 1024); out.flush()
                    Thread.sleep(2500) // a slow server: the rest comes later
                    out.write(segment, 64 * 1024, segment.size - 64 * 1024)
                }
            }
            start()
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val playlist = URI(HlsProxy.wrap("$base/v.m3u8", emptyMap())).toURL().readText()
            val seg = playlist.lineSequence().first { it.startsWith("http://127.0.0.1") && it.contains("/seg?") }
            val started = System.currentTimeMillis()
            val conn = URI(seg).toURL().openConnection()
            conn.getInputStream().use { input ->
                val first = ByteArray(5 * 188)
                var got = 0
                while (got < first.size) { val n = input.read(first, got, first.size - got); if (n < 0) break; got += n }
                val firstMs = System.currentTimeMillis() - started
                assertTrue(firstMs < 1500, "first bytes after $firstMs ms")
                assertEquals(0x47.toByte(), first[0], "the fake header is cut off")
                val rest = input.readBytes()
                assertEquals(segment.size - png.size, got + rest.size)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun upstreamHttpErrorIsRecordedAndClearedOnCancel() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/bad.m3u8") { ex ->
                ex.sendResponseHeaders(502, -1)
                ex.close()
            }
            start()
        }
        try {
            val address = HlsProxy.wrap("http://127.0.0.1:${server.address.port}/bad.m3u8", emptyMap())
            val conn = URI(address).toURL().openConnection() as java.net.HttpURLConnection
            assertEquals(502, conn.responseCode)
            assertEquals(502, HlsProxy.upstreamStatus(address))
            HlsProxy.cancel(address)
            assertNull(HlsProxy.upstreamStatus(address))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun proxiedSegmentRetriesTransientUpstreamError() {
        val segment = png + ts(30)
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/v.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10.0,\nseg-0.png\n#EXTINF:10.0,\nseg-1.png\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
            }
            createContext("/seg-0.png") { ex ->
                ex.sendResponseHeaders(200, segment.size.toLong()); ex.responseBody.use { it.write(segment) }
            }
            createContext("/seg-1.png") { ex ->
                if (attempts.incrementAndGet() == 1) {
                    ex.sendResponseHeaders(503, -1); ex.close()
                } else {
                    ex.sendResponseHeaders(200, segment.size.toLong()); ex.responseBody.use { it.write(segment) }
                }
            }
            start()
        }
        try {
            val playlist = URI(HlsProxy.wrap("http://127.0.0.1:${server.address.port}/v.m3u8", emptyMap())).toURL().readText()
            val seg1 = playlist.lineSequence().first { it.contains("/seg?") && it.contains("seg-1.png") }
            val body = URI(seg1).toURL().openStream().use { it.readBytes() }
            assertEquals(segment.size - png.size, body.size)
            assertEquals(0x47.toByte(), body[0])
            assertEquals(2, attempts.get(), "should retry once after transient 503")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rangeSegmentRetriesTransientUpstreamError() {
        val payload = ts(10)
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/v.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10.0,\nseg-0.png\n#EXTINF:10.0,\nseg-1.png\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
            }
            createContext("/seg-0.png") { ex ->
                ex.sendResponseHeaders(200, payload.size.toLong()); ex.responseBody.use { it.write(payload) }
            }
            createContext("/seg-1.png") { ex ->
                if (attempts.incrementAndGet() == 1) {
                    ex.sendResponseHeaders(502, -1); ex.close()
                } else {
                    ex.responseHeaders.add("Content-Range", "bytes 0-${payload.size - 1}/${payload.size}")
                    ex.sendResponseHeaders(206, payload.size.toLong()); ex.responseBody.use { it.write(payload) }
                }
            }
            start()
        }
        try {
            val playlist = URI(HlsProxy.wrap("http://127.0.0.1:${server.address.port}/v.m3u8", emptyMap())).toURL().readText()
            val seg1 = playlist.lineSequence().first { it.contains("/seg?") && it.contains("seg-1.png") }
            val conn = URI(seg1).toURL().openConnection().apply { setRequestProperty("Range", "bytes=0-${payload.size - 1}") }
            val body = conn.getInputStream().use { it.readBytes() }
            assertEquals(payload.size, body.size)
            assertEquals(0x47.toByte(), body[0])
            assertEquals(2, attempts.get(), "should retry once after transient 502 on ranged segment")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun incomingCapFallsBackToPassThroughForKnownAndChunkedOversizedSegments() {
        assertEquals(16 * 1024 * 1024, HlsProxy.MAX_INCOMING_BYTES)
        assertEquals(16, HlsProxy.MAX_FIRST_SEGMENTS)
        assertEquals(64L * 1024 * 1024, HlsProxy.MAX_FIRST_SEGMENTS_TOTAL_BYTES)

        val payload = ts(200) // 37,600 bytes > 16 KiB test cap
        val disguised = png + payload
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/known.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10.0,\nbig-known.png\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
            }
            createContext("/big-known.png") { ex ->
                ex.sendResponseHeaders(200, disguised.size.toLong())
                ex.responseBody.use { it.write(disguised) }
            }
            createContext("/chunked.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10.0,\nbig-chunked.png\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
            }
            createContext("/big-chunked.png") { ex ->
                ex.sendResponseHeaders(200, 0) // chunked transfer (Content-Length = -1)
                ex.responseBody.use { out ->
                    var offset = 0
                    while (offset < disguised.size) {
                        val len = minOf(4096, disguised.size - offset)
                        out.write(disguised, offset, len)
                        out.flush()
                        offset += len
                    }
                }
            }
            start()
        }
        val prevCap = HlsProxy.maxIncomingBytes
        HlsProxy.cancelAll()
        HlsProxy.maxIncomingBytes = 16 * 1024
        try {
            // 1. Known Content-Length > cap: prefetch overflows immediately, /seg falls back to direct pass-through with disguise stripped
            val knownAddr = HlsProxy.wrap("http://127.0.0.1:${server.address.port}/known.m3u8", emptyMap())
            val knownPlaylist = URI(knownAddr).toURL().readText()
            val knownSeg = knownPlaylist.lineSequence().first { it.contains("/seg?") }
            Thread.sleep(200)
            assertTrue(HlsProxy.firstSegmentTotalBytes() <= HlsProxy.maxIncomingBytes.toLong(), "Known-length overflow must not buffer past cap")
            val knownBody = URI(knownSeg).toURL().openStream().use { it.readBytes() }
            assertEquals(payload.size, knownBody.size, "Known-length pass-through must deliver complete stripped payload")
            assertEquals(0x47.toByte(), knownBody[0])
            HlsProxy.cancel(knownAddr)

            // 2. Chunked / unknown Content-Length > cap: prefetch stops at cap, /seg falls back to direct pass-through with disguise stripped
            val chunkedAddr = HlsProxy.wrap("http://127.0.0.1:${server.address.port}/chunked.m3u8", emptyMap())
            val chunkedPlaylist = URI(chunkedAddr).toURL().readText()
            val chunkedSeg = chunkedPlaylist.lineSequence().first { it.contains("/seg?") }
            Thread.sleep(250)
            assertTrue(HlsProxy.firstSegmentTotalBytes() <= HlsProxy.maxIncomingBytes.toLong(), "Chunked overflow must not buffer past cap")
            val chunkedBody = URI(chunkedSeg).toURL().openStream().use { it.readBytes() }
            assertEquals(payload.size, chunkedBody.size, "Chunked pass-through must deliver complete stripped payload")
            assertEquals(0x47.toByte(), chunkedBody[0])
            HlsProxy.cancel(chunkedAddr)
        } finally {
            HlsProxy.maxIncomingBytes = prevCap
            HlsProxy.cancelAll()
            server.stop(0)
        }
    }

    @Test
    fun firstSegmentsCapsEntriesAndTotalBytesWithOldestEviction() {
        val segmentBytes = ByteArray(20 * 1024) { 0x47 }
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/") { ex ->
                val path = ex.requestURI.path
                if (path.endsWith(".m3u8")) {
                    val idx = path.removePrefix("/p").removeSuffix(".m3u8")
                    val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10.0,\nseg-$idx.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.sendResponseHeaders(200, text.size.toLong()); ex.responseBody.use { it.write(text) }
                } else {
                    ex.sendResponseHeaders(200, segmentBytes.size.toLong()); ex.responseBody.use { it.write(segmentBytes) }
                }
            }
            start()
        }
        val prevMaxEntries = HlsProxy.maxFirstSegments
        val prevMaxTotal = HlsProxy.maxFirstSegmentsTotalBytes
        HlsProxy.cancelAll()
        HlsProxy.maxFirstSegments = 4
        HlsProxy.maxFirstSegmentsTotalBytes = 50L * 1024 // fits at most 2 segments of 20 KiB
        try {
            repeat(6) { i ->
                val wrapped = HlsProxy.wrap("http://127.0.0.1:${server.address.port}/p$i.m3u8", emptyMap())
                URI(wrapped).toURL().readText()
                Thread.sleep(50)
            }
            Thread.sleep(250)
            assertTrue(HlsProxy.firstSegmentCount() <= 4, "firstSegments count (${HlsProxy.firstSegmentCount()}) must stay <= maxFirstSegments")
            assertTrue(
                HlsProxy.firstSegmentTotalBytes() <= HlsProxy.maxFirstSegmentsTotalBytes,
                "firstSegments total bytes (${HlsProxy.firstSegmentTotalBytes()}) must stay <= maxFirstSegmentsTotalBytes (${HlsProxy.maxFirstSegmentsTotalBytes})",
            )
        } finally {
            HlsProxy.maxFirstSegments = prevMaxEntries
            HlsProxy.maxFirstSegmentsTotalBytes = prevMaxTotal
            HlsProxy.cancelAll()
            server.stop(0)
        }
    }

    @Test
    fun concurrentMasterProbesDoNotDeadlockSidePool() {
        val concurrentMasters = 10
        val inFlightVariants = java.util.concurrent.CountDownLatch(8)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val body = if (path.startsWith("/master-")) {
                    val idx = path.removePrefix("/master-").removeSuffix(".m3u8")
                    (
                        "#EXTM3U\n" +
                            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\nlow-$idx.m3u8\n" +
                            "#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720\nhigh-$idx.m3u8\n"
                        ).toByteArray()
                } else {
                    inFlightVariants.countDown()
                    inFlightVariants.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg-0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                }
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        val callers = java.util.concurrent.Executors.newFixedThreadPool(concurrentMasters)
        HlsProxy.cancelAll()
        try {
            val started = System.currentTimeMillis()
            val futures = (0 until concurrentMasters).map { i ->
                callers.submit(
                    java.util.concurrent.Callable {
                        val wrapped = HlsProxy.wrap("http://127.0.0.1:${server.address.port}/master-$i.m3u8", emptyMap())
                        val text = URI(wrapped).toURL().readText()
                        wrapped to text
                    },
                )
            }
            val results = futures.map { it.get(15, java.util.concurrent.TimeUnit.SECONDS) }
            val elapsedMs = System.currentTimeMillis() - started
            assertTrue(inFlightVariants.count == 0L, "all 8 sidePool variant probes must reach upstream concurrently without deadlocking")
            assertTrue(elapsedMs < 4_000, "concurrent master probes took ${elapsedMs} ms (expected no 4s deadlock)")
            for ((wrapped, text) in results) {
                assertTrue(text.startsWith("#EXTM3U"), text)
                assertEquals(1, text.lineSequence().count { it.startsWith("#EXT-X-STREAM-INF") }, "master should be trimmed to 1 variant:\n$text")
                assertTrue(HlsProxy.liveVariant(wrapped) != null, "trimmed variant index should be recorded")
            }
        } finally {
            callers.shutdownNow()
            HlsProxy.cancelAll()
            server.stop(0)
        }
    }

    @Test
    fun timedOutSubtitleProbesAreCancelledAndFreeSidePool() {
        val hangLatch = java.util.concurrent.CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/master.m3u8") { ex ->
                val text = buildString {
                    append("#EXTM3U\n")
                    append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"Fast\",LANGUAGE=\"en\",URI=\"sub-fast.m3u8\"\n")
                    for (i in 1..5) {
                        append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"Slow$i\",LANGUAGE=\"fr\",URI=\"sub-slow-$i.m3u8\"\n")
                    }
                    append("#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720,SUBTITLES=\"subs\"\nv.m3u8\n")
                }.toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong())
                ex.responseBody.use { it.write(text) }
            }
            createContext("/sub-fast.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nfull.vtt\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong())
                ex.responseBody.use { it.write(text) }
            }
            createContext("/") { ex ->
                val path = ex.requestURI.path
                if (path.startsWith("/sub-slow-")) {
                    hangLatch.await(15, java.util.concurrent.TimeUnit.SECONDS)
                    ex.close()
                } else {
                    val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg-0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.sendResponseHeaders(200, text.size.toLong())
                    ex.responseBody.use { it.write(text) }
                }
            }
            start()
        }
        val prevTimeout = HlsProxy.subtitleProbeTimeoutMs
        HlsProxy.cancelAll()
        HlsProxy.subtitleProbeTimeoutMs = 400L
        try {
            val started = System.currentTimeMillis()
            val wrapped = HlsProxy.wrap("http://127.0.0.1:${server.address.port}/master.m3u8", emptyMap())
            val text = URI(wrapped).toURL().readText()
            val elapsedMs = System.currentTimeMillis() - started
            assertTrue(text.startsWith("#EXTM3U"), text)
            assertTrue(elapsedMs < 3_000, "master rewrite waited ${elapsedMs} ms past subtitle probe deadline")
            val extracted = HlsProxy.streamSubtitles(wrapped)
            assertEquals(1, extracted.size, "fast single-file subtitle should still be extracted")
            assertTrue(extracted[0].url.endsWith("/full.vtt"), extracted[0].url)
            assertEquals(5, text.lineSequence().count { it.contains("TYPE=SUBTITLES") }, "timed-out subtitles should remain in master")

            // Timed-out OkHttp calls must be cancelled so sidePool workers exit promptly (well before the 15s server hang)
            val waitUntil = System.currentTimeMillis() + 2_000
            while (HlsProxy.sidePoolActiveCount() > 0 && System.currentTimeMillis() < waitUntil) {
                Thread.sleep(50)
            }
            assertEquals(0, HlsProxy.sidePoolActiveCount(), "sidePool workers should be released after subtitle probe timeout")
        } finally {
            hangLatch.countDown()
            HlsProxy.subtitleProbeTimeoutMs = prevTimeout
            HlsProxy.cancelAll()
            server.stop(0)
        }
    }

    @Test
    fun fetchRecoversCacheAfterRejectedExecutionException() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/recover.m3u8") { ex ->
                val text = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg-0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, text.size.toLong())
                ex.responseBody.use { it.write(text) }
            }
            start()
        }
        HlsProxy.cancelAll()
        try {
            val url = "http://127.0.0.1:${server.address.port}/recover.m3u8"
            val id = "test-reject-recovery"
            val rejectingExecutor = java.util.concurrent.Executor {
                throw java.util.concurrent.RejectedExecutionException("pool saturated")
            }
            // Must return a failed future rather than throwing synchronously or leaving an incomplete future in cache
            val rejected = HlsProxy.fetch(url, id, emptyMap(), forPlayer = true, runner = rejectingExecutor)
            assertTrue(rejected.isCompletedExceptionally, "rejected fetch must complete exceptionally")
            val failure = runCatching { rejected.get(1, java.util.concurrent.TimeUnit.SECONDS) }.exceptionOrNull()
            assertTrue(
                failure is java.util.concurrent.ExecutionException && failure.cause is java.util.concurrent.RejectedExecutionException,
                "expected ExecutionException(RejectedExecutionException), got $failure",
            )

            // Retry with a healthy executor must not reuse the failed/orphaned cache entry
            val recovered = HlsProxy.fetch(url, id, emptyMap(), forPlayer = true).get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(200, recovered.status)
            assertTrue(String(recovered.body, Charsets.UTF_8).startsWith("#EXTM3U"))
        } finally {
            HlsProxy.cancelAll()
            server.stop(0)
        }
    }

    @Test
    fun chunkedIncomingPreservesPriorChunksProbesAcrossChunkBoundaryAndDetectsOverflow() {
        val chunkSize = HlsProxy.INCOMING_CHUNK_SIZE
        // Place the disguised PNG prefix so MPEG-TS sync straddles the 64 KiB boundary
        val prefixLen = chunkSize - 10
        val payload = ts(400) // 75,200 bytes -> spans 2nd and 3rd 64 KiB chunks
        val disguised = ByteArray(prefixLen) { 0x22 } + payload
        val maxBytes = 200 * 1024
        val incoming = HlsProxy.Incoming(System.currentTimeMillis(), maxBytes = maxBytes)
        incoming.answered(200, disguised.size.toLong())

        // Feed in 16 KiB slices and verify the first chunk array reference is never replaced or copied
        var firstChunkRef: ByteArray? = null
        val probe = HlsProxy.SegmentProbe()
        var foundStart: Int? = null
        var off = 0
        while (off < disguised.size) {
            val len = minOf(16 * 1024, disguised.size - off)
            assertTrue(incoming.append(disguised.copyOfRange(off, off + len), len))
            if (firstChunkRef == null) {
                firstChunkRef = incoming.chunkReference(0)
            } else {
                assertTrue(firstChunkRef === incoming.chunkReference(0), "Prior 64 KiB chunk must never be copied or replaced")
            }
            val snap = incoming.await(-1, 0)
            if (foundStart == null) {
                foundStart = probe.scanChunks(snap.chunks, chunkSize, snap.size, snap.done)
            }
            off += len
        }
        incoming.finish()

        assertEquals(3, incoming.chunkCount())
        assertEquals(prefixLen, foundStart, "SegmentProbe.scanChunks must locate sync across 64 KiB chunk boundary")

        val finalSnap = incoming.await(-1, 0)
        val streamed = java.io.ByteArrayOutputStream()
        finalSnap.writeTo(streamed, foundStart!!, finalSnap.size)
        val outBytes = streamed.toByteArray()
        assertEquals(payload.size, outBytes.size)
        assertTrue(outBytes.contentEquals(payload), "Streamed bytes across chunk boundaries must match payload exactly")

        // Overflow detection across chunk boundary
        val overflowIncoming = HlsProxy.Incoming(System.currentTimeMillis(), maxBytes = chunkSize + 1024)
        assertTrue(overflowIncoming.append(ByteArray(chunkSize) { 1 }, chunkSize))
        assertTrue(!overflowIncoming.overflowed)
        assertTrue(!overflowIncoming.append(ByteArray(2048) { 2 }, 2048))
        assertTrue(overflowIncoming.overflowed)
        assertEquals(chunkSize, overflowIncoming.currentSize())
    }
}
