package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RangeProxyTest {
    private fun httpClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

    @Test
    fun chunkedUnknownLengthStreamsAllBytesWithSingleUpstreamGetAfterProbe() {
        val payload = ByteArray(150_000) { i -> ((i * 31) and 0xFF).toByte() }
        val probeHits = AtomicInteger(0)
        val fullGetHits = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/stream.mp4") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (range == "bytes=0-511") {
                probeHits.incrementAndGet()
            } else {
                fullGetHits.incrementAndGet()
            }
            ex.responseHeaders.add("Content-Type", "video/mp4")
            // responseLength == 0 sends HTTP 200 with Transfer-Encoding: chunked and no Content-Length
            ex.sendResponseHeaders(200, 0)
            runCatching {
                ex.responseBody.use { out ->
                    var offset = 0
                    while (offset < payload.size) {
                        val len = minOf(16_384, payload.size - offset)
                        out.write(payload, offset, len)
                        offset += len
                    }
                }
            }
            ex.close()
        }
        server.start()

        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var wrapped: String? = null
        try {
            wrapped = RangeProxy.wrap("http://127.0.0.1:${server.address.port}/stream.mp4", emptyMap())
            val req = Request.Builder().url(wrapped).build()
            httpClient().newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("video/mp4", resp.header("Content-Type"))
                assertEquals("none", resp.header("Accept-Ranges"))
                val received = resp.body.bytes()
                assertContentEquals(payload, received)
            }
            assertEquals(1, probeHits.get(), "Expected exactly one probe request")
            assertEquals(1, fullGetHits.get(), "Expected exactly one full upstream GET after probe")
        } finally {
            RangeProxy.cancel(wrapped)
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun headOmitsContentLengthWhenUnknownAndIncludesItWhenKnown() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/unknown.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, 0)
            runCatching { ex.responseBody.write(byteArrayOf(1, 2, 3)) }
            ex.close()
        }
        server.createContext("/known.mp4") { ex ->
            val data = ByteArray(1234) { 7 }
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, data.size.toLong())
            runCatching { ex.responseBody.write(data) }
            ex.close()
        }
        server.start()

        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var wrappedUnknown: String? = null
        var wrappedKnown: String? = null
        try {
            val client = httpClient()

            wrappedUnknown = RangeProxy.wrap("http://127.0.0.1:${server.address.port}/unknown.mp4", emptyMap())
            client.newCall(Request.Builder().url(wrappedUnknown).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("video/mp4", resp.header("Content-Type"))
                assertEquals("none", resp.header("Accept-Ranges"))
                assertNull(resp.header("Content-Length"), "HEAD must omit Content-Length when upstream length is unknown")
            }

            wrappedKnown = RangeProxy.wrap("http://127.0.0.1:${server.address.port}/known.mp4", emptyMap())
            client.newCall(Request.Builder().url(wrappedKnown).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("1234", resp.header("Content-Length"))
            }
        } finally {
            RangeProxy.cancel(wrappedUnknown)
            RangeProxy.cancel(wrappedKnown)
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun emptyUnknownLengthBodyFinishesCleanlyAfterSingleUpstreamGet() {
        val probeHits = AtomicInteger(0)
        val fullGetHits = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/empty.mp4") { ex ->
            if (ex.requestHeaders.getFirst("Range") == "bytes=0-511") {
                probeHits.incrementAndGet()
            } else {
                fullGetHits.incrementAndGet()
            }
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, 0)
            ex.close()
        }
        server.start()

        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var wrapped: String? = null
        try {
            wrapped = RangeProxy.wrap("http://127.0.0.1:${server.address.port}/empty.mp4", emptyMap())
            httpClient().newCall(Request.Builder().url(wrapped).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertContentEquals(ByteArray(0), resp.body.bytes())
            }
            assertEquals(1, probeHits.get(), "Expected exactly one probe request")
            assertEquals(1, fullGetHits.get(), "Expected exactly one full upstream GET after probe")
        } finally {
            RangeProxy.cancel(wrapped)
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun midStreamDisconnectOnUnknownLengthRetriesAndResumesCleanly() {
        val payload = ByteArray(100_000) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val splitPoint = 37_500
        val probeHits = AtomicInteger(0)
        val fullGetHits = AtomicInteger(0)

        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val requestLine = reader.readLine() ?: return@use
                        if (!requestLine.startsWith("GET ")) return@use
                        var rangeHeader: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHeader = line.substringAfter(':').trim()
                            }
                        }

                        val out = s.getOutputStream()
                        val headers = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: video/mp4\r\n")
                            append("Transfer-Encoding: chunked\r\n")
                            append("Connection: close\r\n")
                            append("\r\n")
                        }
                        out.write(headers.toByteArray(Charsets.US_ASCII))

                        if (rangeHeader == "bytes=0-511") {
                            probeHits.incrementAndGet()
                            writeChunk(out, payload, 0, 16)
                            writeEndChunk(out)
                        } else {
                            val attempt = fullGetHits.incrementAndGet()
                            if (attempt == 1) {
                                // Send partial payload then abruptly close TCP without terminating chunk
                                writeChunk(out, payload, 0, splitPoint)
                                out.flush()
                            } else {
                                // Send complete payload with proper chunked terminator
                                writeChunk(out, payload, 0, payload.size)
                                writeEndChunk(out)
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var wrapped: String? = null
        try {
            wrapped = RangeProxy.wrap("http://127.0.0.1:${serverSocket.localPort}/flaky.mp4", emptyMap())
            httpClient().newCall(Request.Builder().url(wrapped).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val received = resp.body.bytes()
                assertContentEquals(payload, received)
            }
            assertEquals(1, probeHits.get(), "Expected exactly one probe request")
            assertEquals(2, fullGetHits.get(), "Expected initial interrupted GET plus one clean retry GET")
        } finally {
            RangeProxy.cancel(wrapped)
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            runCatching { serverSocket.close() }
            acceptThread.join(2000)
        }
    }

    @Test
    fun http206WithOctetStreamSniffsExtM3uDuringProbe() {
        val m3u8 = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
        var probeRange: String? = null
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/extensionless-stream") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (probeRange == null) probeRange = range
            val (s, e) = if (range != null && range.startsWith("bytes=")) {
                range.removePrefix("bytes=").split('-').let {
                    it[0].toInt() to (it[1].toIntOrNull()?.coerceAtMost(m3u8.lastIndex) ?: m3u8.lastIndex)
                }
            } else {
                0 to m3u8.lastIndex
            }
            val slice = m3u8.copyOfRange(s, e + 1)
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.responseHeaders.add("Content-Range", "bytes $s-$e/${m3u8.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var wrapped: String? = null
        try {
            wrapped = RangeProxy.wrap("http://127.0.0.1:${server.address.port}/extensionless-stream", emptyMap())
            httpClient().newCall(Request.Builder().url(wrapped).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("application/vnd.apple.mpegurl", resp.header("Content-Type"))
            }
            assertEquals("bytes=0-511", probeRange, "Probe must request bytes=0-511")
            assertEquals(com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8, RangeProxy.detectedType(wrapped))
        } finally {
            RangeProxy.cancel(wrapped)
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    private fun writeChunk(out: OutputStream, data: ByteArray, offset: Int, length: Int) {
        out.write("${Integer.toHexString(length)}\r\n".toByteArray(Charsets.US_ASCII))
        out.write(data, offset, length)
        out.write("\r\n".toByteArray(Charsets.US_ASCII))
    }

    private fun writeEndChunk(out: OutputStream) {
        out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()
    }
}
