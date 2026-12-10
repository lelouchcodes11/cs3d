package com.lagradost.desktop.net

import com.lagradost.desktop.player.RangeProxy
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RawHeadersTest {
    private fun newBuilder(): Request.Builder = Request.Builder().url("http://example.com/video.mp4")

    @Test
    fun setsStandardAsciiHeaderAndOverwritesExisting() {
        val builder = newBuilder()
        RawHeaders.set(builder, "X-Test", "first")
        RawHeaders.set(builder, "X-Test", "second\twith-tab")
        val req = builder.build()
        assertEquals(listOf("second\twith-tab"), req.headers("X-Test"))
    }

    @Test
    fun preservesValidNonAsciiUtf8HeaderValues() {
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, lik\u0435 Gecko)"
        val builder = newBuilder()
        RawHeaders.set(builder, "User-Agent", "initial")
        RawHeaders.set(builder, "User-Agent", ua)
        val req = builder.build()
        assertEquals(listOf(ua), req.headers("User-Agent"))
    }

    @Test
    fun dropsValuesContainingCrLfLoneCrLoneLfOrNul() {
        val payloads = listOf(
            "val\r\nX-Injected: marker",
            "val\rX-Injected: marker",
            "val\nX-Injected: marker",
            "val\u0000suffix",
            "lik\u0435 Gecko\r\nX-Injected: marker",
            "lik\u0435 Gecko\u0000",
        )
        for (payload in payloads) {
            val builder = newBuilder()
            RawHeaders.set(builder, "X-Test", payload)
            val req = builder.build()
            assertNull(req.header("X-Test"), "Expected header to be dropped for payload: ${payload.encodeToByteArray().contentToString()}")
            assertNull(req.header("X-Injected"))
        }
    }

    @Test
    fun dropsValuesContainingForbiddenAsciiControlBytes() {
        val forbidden = (0x00..0x08).toList() + (0x0A..0x1F).toList() + listOf(0x7F)
        for (code in forbidden) {
            val builder = newBuilder()
            RawHeaders.set(builder, "X-Control", "prefix${code.toChar()}suffix")
            val req = builder.build()
            assertNull(req.header("X-Control"), "Expected control char 0x${code.toString(16)} to be dropped")
        }
    }

    @Test
    fun dropsInvalidHeaderNamesWithoutThrowing() {
        val badNames = listOf(
            "",
            "Bad Name",
            "Bad\r\nName",
            "Bad\nName",
            "Bad\u0000Name",
            "Bad\u007fName",
            "X-NonAscii-\u0435",
        )
        for (badName in badNames) {
            val builder = newBuilder()
            RawHeaders.set(builder, badName, "value")
            val req = builder.build()
            assertEquals(0, req.headers.size, "Expected invalid header name to be dropped")
        }
    }

    @Test
    fun rangeProxyDoesNotEmitInjectedHeaderLinesOnWire() {
        val capturedLines = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        capturedLines.add(line)
                    }
                    val resp = "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Range: bytes 0-0/10\r\n" +
                        "Content-Type: video/mp4\r\n" +
                        "Content-Length: 1\r\n" +
                        "Connection: close\r\n\r\nx"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                    sock.getOutputStream().flush()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var proxyUrl: String? = null
        try {
            val upstreamUrl = "http://127.0.0.1:${server.localPort}/video.mp4"
            val cyrillicUa = "Mozilla/5.0 (KHTML, lik\u0435 Gecko)"
            val headers = mapOf(
                "X-Test" to "val\r\nX-Injected: marker",
                "User-Agent" to cyrillicUa,
            )
            proxyUrl = RangeProxy.wrap(upstreamUrl, headers, null)
            val conn = URI.create(proxyUrl).toURL().openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            val status = conn.responseCode
            conn.disconnect()
            serverThread.join(5_000)

            assertEquals(200, status)
            assertTrue(capturedLines.isNotEmpty(), "Expected upstream server to capture request lines")
            assertFalse(
                capturedLines.any { it.contains("X-Injected", ignoreCase = true) },
                "Captured wire headers must not contain injected header: $capturedLines",
            )
            assertFalse(
                capturedLines.any { it.startsWith("X-Test:", ignoreCase = true) },
                "Malformed X-Test header must be dropped: $capturedLines",
            )
            assertTrue(
                capturedLines.any { it.equals("User-Agent: $cyrillicUa", ignoreCase = true) },
                "Legitimate non-ASCII UTF-8 User-Agent should still be sent: $capturedLines",
            )
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            RangeProxy.cancel(proxyUrl)
            runCatching { server.close() }
        }
    }
}
