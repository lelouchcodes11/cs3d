package com.lagradost.desktop.torrent

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.runtime.AndroidRuntime
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TorrentEngineConcurrencyTest {
    private var server: HttpServer? = null
    private var dummyProcess: Process? = null

    private fun ensureRuntime() {
        if (!AndroidRuntime.isInitialized) {
            AndroidRuntime.init(Files.createTempDirectory("torrent-engine-test").toFile())
        }
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(android.app.Application())
        }
        TorrentEngine.binary.parentFile.mkdirs()
        if (!TorrentEngine.binary.isFile || TorrentEngine.binary.length() <= 30L * 1024 * 1024) {
            RandomAccessFile(TorrentEngine.binary, "rw").use { it.setLength(31L * 1024 * 1024) }
        }
        TorrentEngine.chooseEnabled(true)
    }

    private fun startDummyProcess(): Process {
        val cmd = if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            listOf("cmd", "/c", "ping", "-n", "60", "127.0.0.1")
        } else {
            listOf("sleep", "60")
        }
        return ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().also {
            dummyProcess = it
        }
    }

    private suspend fun magnetLink(hash: String, name: String = "Torrent $hash"): ExtractorLink =
        newExtractorLink("Test", name, "magnet:?xt=urn:btih:$hash", ExtractorLinkType.MAGNET)

    private suspend fun torrentUrlLink(url: String, name: String = "Torrent URL"): ExtractorLink =
        newExtractorLink("Test", name, url, ExtractorLinkType.TORRENT)

    private fun statsResponse(hash: String): ByteArray =
        JSONObject()
            .put("hash", hash)
            .put("total_peers", 8)
            .put("active_peers", 4)
            .put("connected_seeders", 3)
            .put("loaded_size", 10_000_000L)
            .put("torrent_size", 10_000_000L)
            .put("file_stats", JSONArray().put(JSONObject().put("id", 1).put("path", "video.mkv").put("length", 10_000_000L)))
            .toString()
            .toByteArray()

    @BeforeTest
    fun setUp() {
        ensureRuntime()
        TorrentEngine.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        TorrentEngine.resetForTest()
        dummyProcess?.destroyForcibly()
        dummyProcess = null
        server?.stop(0)
        server = null
    }

    @Test
    fun slowDropAndListDoNotBlockConcurrentOpenOrDownloadLink() = runBlocking {
        val hashA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val hashB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val hashC = "cccccccccccccccccccccccccccccccccccccccc"

        val dropStarted = CountDownLatch(1)
        val listStarted = CountDownLatch(1)
        val dropDelayMs = AtomicLong(3_000L)
        val listDelayMs = AtomicLong(3_000L)

        val srv = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32)
        srv.executor = Executors.newCachedThreadPool()
        srv.createContext("/echo") { ex ->
            val bytes = "MatriX.150".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.createContext("/torrents") { ex ->
            val body = JSONObject(ex.requestBody.bufferedReader().readText())
            when (body.optString("action")) {
                "add" -> {
                    val link = body.optString("link")
                    val h = when {
                        link.contains(hashA) -> hashA
                        link.contains(hashB) -> hashB
                        else -> hashC
                    }
                    val resp = JSONObject().put("hash", h).toString().toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                "get" -> {
                    val resp = statsResponse(body.optString("hash"))
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                "drop" -> {
                    dropStarted.countDown()
                    Thread.sleep(dropDelayMs.get())
                    val resp = "{}".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                "list" -> {
                    listStarted.countDown()
                    Thread.sleep(listDelayMs.get())
                    val resp = "[]".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                else -> {
                    val resp = "{}".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
            }
        }
        srv.start()
        server = srv
        TorrentEngine.dropReaperIntervalMs = 150L
        TorrentEngine.attachRunningForTest(srv.address.port, startDummyProcess(), applied = true)

        // Start a download on hashA and finish it to trigger a 3 s drop + 3 s reaper list poll
        val dlA = TorrentEngine.downloadLink(magnetLink(hashA, "A"))
        TorrentEngine.downloadDone(dlA)

        assertTrue(dropStarted.await(5, TimeUnit.SECONDS), "expected slow drop to start")
        assertTrue(listStarted.await(5, TimeUnit.SECONDS), "expected slow list poll to start")

        // Measure open(hashB) while BOTH 3 s drop(hashA) and 3 s list are in flight
        val t0 = System.nanoTime()
        val openedB = TorrentEngine.open(magnetLink(hashB, "B"), resumeMs = 120_000L) {}
        val openElapsedMs = (System.nanoTime() - t0) / 1_000_000L
        println("BENCHMARK_AFTER_OPEN_UNDER_3S_DROP_MS=$openElapsedMs")

        assertTrue(openedB.link.url.contains(hashB), "open() should return stream URL for hashB")
        assertTrue(
            openElapsedMs < 1_500L,
            "open() stalled behind slow drop/list: took ${openElapsedMs}ms (expected < 1500ms)"
        )

        // Also verify downloadLink(hashC) does not stall behind slow drop/list
        val t1 = System.nanoTime()
        val dlC = TorrentEngine.downloadLink(magnetLink(hashC, "C"))
        val dlElapsedMs = (System.nanoTime() - t1) / 1_000_000L
        assertTrue(dlC.url.contains(hashC), "downloadLink() should return stream URL for hashC")
        assertTrue(
            dlElapsedMs < 1_500L,
            "downloadLink() stalled behind slow drop/list: took ${dlElapsedMs}ms (expected < 1500ms)"
        )

        // Speed up teardown
        dropDelayMs.set(0L)
        listDelayMs.set(0L)
    }

    @Test
    fun droppingFiveTorrentsUsesSingleCoalescedReaperAndOneListPerFiveSecondTick() = runBlocking {
        val hashes = (1..5).map { i -> i.toString().repeat(40) }
        val heldHashes = ConcurrentHashMap.newKeySet<String>().apply { addAll(hashes) }
        val listRequests = AtomicInteger(0)
        val dropRequests = CopyOnWriteArrayList<String>()

        val srv = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32)
        srv.executor = Executors.newCachedThreadPool()
        srv.createContext("/echo") { ex ->
            val bytes = "MatriX.150".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.createContext("/torrents") { ex ->
            val body = JSONObject(ex.requestBody.bufferedReader().readText())
            when (body.optString("action")) {
                "drop" -> {
                    val h = body.optString("hash")
                    dropRequests.add(h)
                    // Keep hashes in list on initial drop so reaper has work on tick 1;
                    // clear them once reaper re-drops them after tick 1
                    if (listRequests.get() >= 1) {
                        heldHashes.remove(h)
                    }
                    val resp = "{}".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                "list" -> {
                    listRequests.incrementAndGet()
                    val arr = JSONArray()
                    heldHashes.forEach { arr.put(JSONObject().put("hash", it)) }
                    val resp = arr.toString().toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                else -> {
                    val resp = "{}".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
            }
        }
        srv.start()
        server = srv
        // Use the real 5 s reaper tick interval
        TorrentEngine.dropReaperIntervalMs = 5_000L
        TorrentEngine.attachRunningForTest(srv.address.port, startDummyProcess(), applied = true)

        val observedJobs = mutableSetOf<kotlinx.coroutines.Job>()
        for (h in hashes) {
            TorrentEngine.scheduleDropForTest(h)
            val job = TorrentEngine.activeReaperJobForTest()
            assertNotNull(job, "expected dropReaperJob to be active after scheduling drop for $h")
            observedJobs.add(job)
        }
        // All 5 drops must share the exact same single reaper coroutine
        assertEquals(1, observedJobs.size, "expected at most one active reaper coroutine for 5 dropped torrents")
        assertEquals(5, TorrentEngine.pendingDropsSnapshotForTest().size)

        // Before the 5 s tick, zero list polls should have run
        delay(500)
        assertEquals(0, listRequests.get(), "no list poll should run before 5 s tick")

        // Wait just past the first 5 s tick
        delay(5_200)
        assertEquals(1, listRequests.get(), "expected exactly one coalesced action=list request on the 5 s tick for all 5 hashes")

        // Wait for second tick where all 5 hashes are gone and reaper exits
        delay(5_500)
        assertEquals(2, listRequests.get(), "expected one list request on the second 5 s tick")
        assertTrue(TorrentEngine.pendingDropsSnapshotForTest().isEmpty(), "pendingDrops should be empty once all hashes are gone")
        assertNull(TorrentEngine.activeReaperJobForTest(), "reaper job should exit when pendingDrops is empty")
    }

    @Test
    fun sameHashSafetyAcrossOpenPrepareExpiryDownloadDoneAndReaperAndTorrentUrlRace() = runBlocking {
        val hashSame = "1111111111111111111111111111111111111111"
        val hashOther = "2222222222222222222222222222222222222222"
        val hashUrl = "3333333333333333333333333333333333333333"

        val droppedHashes = CopyOnWriteArrayList<String>()
        val urlAddCount = AtomicInteger(0)
        val openAddStarted = CountDownLatch(1)
        val allowOpenAddFinish = CountDownLatch(1)
        val urlAddStarted = CountDownLatch(1)
        val allowUrlAddFinish = CountDownLatch(1)

        val srv = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32)
        srv.executor = Executors.newCachedThreadPool()
        srv.createContext("/echo") { ex ->
            val bytes = "MatriX.150".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.createContext("/torrents") { ex ->
            val body = JSONObject(ex.requestBody.bufferedReader().readText())
            when (body.optString("action")) {
                "add" -> {
                    val link = body.optString("link")
                    val h = when {
                        link.contains(hashSame) -> {
                            // Hold the second add of hashSame (the open() racing with prepare() expiry)
                            if (body.optString("title").contains("RaceOpen")) {
                                openAddStarted.countDown()
                                allowOpenAddFinish.await(5, TimeUnit.SECONDS)
                            }
                            hashSame
                        }
                        link.contains(hashOther) -> hashOther
                        link.endsWith(".torrent") -> {
                            val n = urlAddCount.incrementAndGet()
                            if (n == 1) {
                                urlAddStarted.countDown()
                                allowUrlAddFinish.await(5, TimeUnit.SECONDS)
                            }
                            hashUrl
                        }
                        else -> hashOther
                    }
                    val resp = JSONObject().put("hash", h).toString().toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                "get" -> {
                    val resp = statsResponse(body.optString("hash"))
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                "drop" -> {
                    val h = body.optString("hash")
                    droppedHashes.add(h)
                    val resp = "{}".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                "list" -> {
                    val resp = JSONArray().put(JSONObject().put("hash", hashSame)).toString().toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                else -> {
                    val resp = "{}".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
            }
        }
        srv.start()
        server = srv
        TorrentEngine.preparedTtlMs = 200L
        TorrentEngine.dropReaperIntervalMs = 100L
        TorrentEngine.attachRunningForTest(srv.address.port, startDummyProcess(), applied = true)

        // 1. Open hashOther with next = hashSame so hashSame is prepared with 200 ms TTL
        TorrentEngine.open(
            magnetLink(hashOther, "Other"),
            hasAlternative = true,
            resumeMs = 120_000L,
            next = magnetLink(hashSame, "PreparedSame")
        ) {}
        delay(60) // let prepare(hashSame) register in prepared

        // 2. Start open(hashSame) whose add blocks across prepare()'s 200 ms TTL expiry.
        // Because hashSame is pinned in inFlightAdds, prepare() expiry MUST NOT drop hashSame!
        val openDeferred = async(Dispatchers.IO) {
            TorrentEngine.open(magnetLink(hashSame, "RaceOpen"), resumeMs = 120_000L) {}
        }
        assertTrue(openAddStarted.await(5, TimeUnit.SECONDS), "open(hashSame) add did not start")
        delay(350) // past preparedTtlMs (200 ms) while open(hashSame) is still in add!
        assertFalse(droppedHashes.contains(hashSame), "prepare() expiry must not drop hashSame while pinned in inFlightAdds")
        allowOpenAddFinish.countDown()
        openDeferred.await()
        assertEquals(hashSame, TorrentEngine.currentHashForTest())

        // 3. Start a download on hashSame, then switch playback away to hashOther.
        // Switching away must NOT drop hashSame because downloading holds it.
        val dlSame = TorrentEngine.downloadLink(magnetLink(hashSame, "DownloadSame"))
        TorrentEngine.open(magnetLink(hashOther, "SwitchAway"), resumeMs = 120_000L) {}
        delay(200)
        assertFalse(droppedHashes.contains(hashSame), "playback switching away must not drop hashSame while downloading")

        // 4. Reopen hashSame as playback, then call downloadDone(dlSame).
        // downloadDone must NOT drop hashSame because currentHash == hashSame.
        TorrentEngine.open(magnetLink(hashSame, "ReopenSame"), resumeMs = 120_000L) {}
        TorrentEngine.downloadDone(dlSame)
        delay(250)
        assertFalse(droppedHashes.contains(hashSame), "downloadDone() must not drop hashSame while active in playback")

        // 5. Also schedule drop on hashSame while active; reaper must skip and remove it from pendingDrops
        TorrentEngine.scheduleDropForTest(hashSame)
        delay(250)
        assertFalse(droppedHashes.contains(hashSame), "dropReaperJob must skip active hashSame")
        assertFalse(TorrentEngine.pendingDropsSnapshotForTest().containsKey(hashSame))

        // 6. Test .torrent URL (hashOf(link) == null) racing with a drop of hashUrl:
        // must re-issue action="add" once when drop epoch advances during initial add.
        val urlLink = torrentUrlLink("https://example.invalid/movie.torrent", "DotTorrent")
        assertNull(TorrentEngine.hashOf(urlLink))
        val urlOpen = async(Dispatchers.IO) {
            TorrentEngine.open(urlLink, resumeMs = 120_000L) {}
        }
        assertTrue(urlAddStarted.await(5, TimeUnit.SECONDS), ".torrent initial add did not start")
        // Trigger a drop of hashUrl while initial .torrent add is in flight
        TorrentEngine.scheduleDropForTest(hashUrl)
        delay(150) // let drop(hashUrl) execute and advance drop epoch
        allowUrlAddFinish.countDown()
        urlOpen.await()
        assertEquals(2, urlAddCount.get(), ".torrent URL add should re-issue add once when a drop raced with initial add")
        assertEquals(hashUrl, TorrentEngine.currentHashForTest())
    }

    @Test
    fun ensureRunningSingleFlightSharesOneStartupAndAllowsCallerCancellation() = runBlocking {
        val startInvocations = AtomicInteger(0)
        val startupEntered = CompletableDeferred<Unit>()
        val allowStartupComplete = CompletableDeferred<Unit>()
        val startupCompleted = CompletableDeferred<Unit>()

        TorrentEngine.startEngineHook = {
            startInvocations.incrementAndGet()
            startupEntered.complete(Unit)
            allowStartupComplete.await()
            startupCompleted.complete(Unit)
        }

        // Launch two concurrent ensureRunning() callers
        val caller1 = launch(Dispatchers.IO) { TorrentEngine.ensureRunning() }
        val caller2 = async(Dispatchers.IO) { TorrentEngine.ensureRunning() }

        startupEntered.await()
        delay(100) // give caller2 time to attach to the same single-flight deferred
        assertEquals(1, startInvocations.get(), "concurrent ensureRunning() callers must share one startup task")

        // Cancel caller1 while startup is still suspended
        caller1.cancel(CancellationException("caller1 cancelled"))
        caller1.join()
        assertTrue(caller1.isCancelled)

        // Release startup: caller2 must still succeed cleanly without startup being aborted
        allowStartupComplete.complete(Unit)
        caller2.await()
        assertTrue(startupCompleted.isCompleted, "cancelling one waiting caller must not abort shared startup")
        assertEquals(1, startInvocations.get(), "startup must still have run exactly once")
    }
}
