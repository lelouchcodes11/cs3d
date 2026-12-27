package com.lagradost.desktop.net

import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamPingTest {
    @AfterTest
    fun cleanup() {
        StreamPing.clearCache()
    }

    @Test
    fun extractsHttpAndHttpsEndpointsAndSkipsNonNetworkSchemes() {
        val https = StreamPing.endpointOf("https://CDN.Example.com/video/1080p.m3u8?token=secret")
        assertEquals(StreamPing.Endpoint("cdn.example.com", 443), https)

        val httpCustom = StreamPing.endpointOf("http://mirror.test:8080/file.mkv")
        assertEquals(StreamPing.Endpoint("mirror.test", 8080), httpCustom)

        assertNull(StreamPing.endpointOf("magnet:?xt=urn:btih:abc"))
        assertNull(StreamPing.endpointOf("file:///C:/video.mp4"))
        assertNull(StreamPing.endpointOf("av://lavfi:testsrc2"))
        assertNull(StreamPing.endpointOf(""))
    }

    @Test
    fun probesLocalSocketLatencyAndDeduplicatesUrlsByHost() = runBlocking {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptThread = Thread {
                runCatching { server.accept().close() }
            }.apply { isDaemon = true; start() }

            val port = server.localPort
            val urls = listOf(
                "http://127.0.0.1:$port/stream/token-1.m3u8",
                "http://127.0.0.1:$port/stream/token-2.m3u8",
                "http://127.0.0.1:$port/stream/token-3.mkv",
            )
            val results = StreamPing.probeAll(urls, timeoutMs = 1500, forceRefresh = true)
            assertEquals(1, results.size)
            val res = results["127.0.0.1:$port"]
            assertIs<StreamPing.Result.Ok>(res)
            assertTrue(res.ms in 1..1500)
            assertEquals(StreamPing.SpeedTier.Good, StreamPing.tierOf(res))
            assertEquals("${res.ms} ms", StreamPing.format(res))

            // Cached lookup works immediately for another URL on the same host
            assertEquals(res, StreamPing.cached("http://127.0.0.1:$port/other/path"))
            acceptThread.join(1000)
        }
    }

    @Test
    fun returnsUnreachableForClosedPort() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val res = StreamPing.probeEndpoint(StreamPing.Endpoint("127.0.0.1", closedPort), timeoutMs = 500, forceRefresh = true)
        assertEquals(StreamPing.Result.Unreachable, res)
        assertEquals(StreamPing.SpeedTier.Unreachable, StreamPing.tierOf(res))
        assertEquals("Timeout", StreamPing.format(res))
    }
}
