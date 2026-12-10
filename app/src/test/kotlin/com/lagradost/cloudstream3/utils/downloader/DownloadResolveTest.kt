package com.lagradost.cloudstream3.utils.downloader

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DownloadResolveTest {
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

    private fun withRawServer(
        handler: (attempt: Int, rangeHeader: String?, out: OutputStream) -> Unit,
        block: (url: String, attempts: AtomicInteger) -> Unit,
    ) {
        val attempts = AtomicInteger(0)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newCachedThreadPool()
        val acceptThread = Thread {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                }
                pool.execute {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        var rangeHeader: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHeader = line.substringAfter(':').trim()
                            }
                        }
                        val attempt = attempts.incrementAndGet()
                        handler(attempt, rangeHeader, s.getOutputStream())
                        s.getOutputStream().flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            block("http://127.0.0.1:${server.localPort}/video.mp4", attempts)
        } finally {
            runCatching { server.close() }
            acceptThread.join(2_000)
            pool.shutdownNow()
        }
    }

    private fun parseRangeStart(rangeHeader: String?): Int {
        if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) return 0
        return rangeHeader.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
    }

    @Test
    fun openEndedChunkRetriesFromPartialOffsetWithoutDuplicateBytes() {
        val payload = ByteArray(1024) { (it % 251).toByte() }
        val firstDropAt = 400
        val receivedRanges = CopyOnWriteArrayList<LongRange>()
        val receivedBytes = ByteArrayOutputStream()

        withRawServer(
            handler = { attempt, rangeHeader, out ->
                val start = parseRangeStart(rangeHeader)
                if (attempt == 1) {
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.write(payload, 0, firstDropAt)
                } else {
                    val remaining = payload.size - start
                    val headers = "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Range: bytes $start-${payload.size - 1}/${payload.size}\r\n" +
                        "Content-Length: $remaining\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.write(payload, start, remaining)
                }
            }
        ) { url, attempts ->
            val data = VideoDownloadManager.LazyStreamDownloadData(
                url = url,
                headers = emptyMap(),
                referer = "",
                chuckStartByte = longArrayOf(0L),
                totalLength = payload.size.toLong(),
                downloadLength = payload.size.toLong(),
                chuckSize = 10_000L,
                bufferSize = 128,
                isResumed = false,
            )

            val ok = runBlocking {
                data.resolveSafe(index = 0, retries = 3, buffer = ByteArray(data.bufferSize)) { response ->
                    receivedRanges.add(response.startByte until response.endByte)
                    receivedBytes.write(response.bytes, 0, response.size.toInt())
                }
            }

            assertTrue(ok, "Expected open-ended chunk to succeed on retry")
            assertEquals(2, attempts.get(), "Expected exactly 2 requests (1 drop + 1 retry)")
            assertContentEquals(payload, receivedBytes.toByteArray())

            // Verify delivered byte ranges are strictly contiguous with no overlaps or gaps
            var expectedStart = 0L
            for (range in receivedRanges) {
                assertEquals(expectedStart, range.first, "Unexpected range start (overlap or gap)")
                expectedStart = range.last + 1
            }
            assertEquals(payload.size.toLong(), expectedStart)
        }
    }

    @Test
    fun openEndedChunkFailsAndSetsLastErrorWhenAllRetriesDrop() {
        val payload = ByteArray(1024) { (it % 199).toByte() }

        withRawServer(
            handler = { _, rangeHeader, out ->
                val start = parseRangeStart(rangeHeader)
                val remaining = payload.size - start
                val headers = if (start == 0) {
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                } else {
                    "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Range: bytes $start-${payload.size - 1}/${payload.size}\r\n" +
                        "Content-Length: $remaining\r\n" +
                        "Connection: close\r\n\r\n"
                }
                out.write(headers.toByteArray())
                // Always send fewer bytes than declared and close the socket
                out.write(payload, start, minOf(128, remaining - 1))
            }
        ) { url, attempts ->
            val data = VideoDownloadManager.LazyStreamDownloadData(
                url = url,
                headers = emptyMap(),
                referer = "",
                chuckStartByte = longArrayOf(0L),
                totalLength = null,
                downloadLength = null,
                chuckSize = 10_000L,
                bufferSize = 128,
                isResumed = false,
            )

            val ok = runBlocking {
                data.resolveSafe(index = 0, retries = 3, buffer = ByteArray(data.bufferSize)) { _ -> }
            }

            assertFalse(ok, "Expected open-ended chunk to fail after exhausting retries")
            assertEquals(3, attempts.get(), "Expected all 3 retry attempts to run")
            assertNotNull(data.lastError, "Expected lastError to be recorded on failure")
        }
    }

    @Test
    fun http200SkipLoopEarlyEofRetriesAndFailsInsteadOfReturningTrue() {
        val shortBody = ByteArray(100) { 0x2A }
        val callbackInvocations = AtomicInteger(0)

        withRawServer(
            handler = { _, _, out ->
                // Server ignores Range header, returns 200 OK with fewer bytes than startByte (512)
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Length: ${shortBody.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(shortBody)
            }
        ) { url, attempts ->
            val data = VideoDownloadManager.LazyStreamDownloadData(
                url = url,
                headers = emptyMap(),
                referer = "",
                chuckStartByte = longArrayOf(512L),
                totalLength = 1024L,
                downloadLength = 512L,
                chuckSize = 10_000L,
                bufferSize = 128,
                isResumed = true,
            )

            val ok = runBlocking {
                data.resolveSafe(index = 0, retries = 3, buffer = ByteArray(data.bufferSize)) { _ ->
                    callbackInvocations.incrementAndGet()
                }
            }

            assertFalse(ok, "Expected HTTP 200 skip-loop early EOF to fail instead of returning true")
            assertEquals(3, attempts.get(), "Expected all 3 retry attempts to run")
            assertEquals(0, callbackInvocations.get(), "Expected no bytes delivered when skip never completed")
            assertNotNull(data.lastError, "Expected lastError to be set after skip-loop EOF")
        }
    }

    @Test
    fun boundedChunkSetsLastErrorWhenRetriesExhaustOnReadErrors() {
        val payload = ByteArray(2048) { (it % 173).toByte() }

        withRawServer(
            handler = { _, rangeHeader, out ->
                val start = parseRangeStart(rangeHeader)
                val remaining = payload.size - start
                val headers = if (start == 0) {
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                } else {
                    "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Range: bytes $start-${payload.size - 1}/${payload.size}\r\n" +
                        "Content-Length: $remaining\r\n" +
                        "Connection: close\r\n\r\n"
                }
                out.write(headers.toByteArray())
                // Drop connection after 150 bytes each attempt so bounded chunk [0, 1024) never finishes
                out.write(payload, start, minOf(150, remaining - 1))
            }
        ) { url, attempts ->
            val data = VideoDownloadManager.LazyStreamDownloadData(
                url = url,
                headers = emptyMap(),
                referer = "",
                chuckStartByte = longArrayOf(0L, 1024L),
                totalLength = payload.size.toLong(),
                downloadLength = payload.size.toLong(),
                chuckSize = 1024L,
                bufferSize = 128,
                isResumed = false,
            )

            val ok = runBlocking {
                data.resolveSafe(index = 0, retries = 3, buffer = ByteArray(data.bufferSize)) { _ -> }
            }

            assertFalse(ok, "Expected bounded chunk to fail after exhausting retries")
            assertEquals(3, attempts.get(), "Expected all 3 retry attempts to run")
            assertNotNull(data.lastError, "Expected lastError to be set when bounded chunk exhausts retries")
        }
    }
}
