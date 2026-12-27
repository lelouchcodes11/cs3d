package com.lagradost.desktop.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.ServerSocket
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamPingTest {
    private val previousHosts = PrivateNetworkGuard.testAllowedHosts

    @BeforeTest
    fun allowFixture() {
        PrivateNetworkGuard.testAllowedHosts = previousHosts + "127.0.0.1"
    }

    @AfterTest
    fun cleanup() {
        PrivateNetworkGuard.testAllowedHosts = previousHosts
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
    fun automaticProbesRespectThePrivateNetworkGuard() = runBlocking {
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val endpoint = StreamPing.Endpoint("127.0.0.1", server.localPort)
            assertEquals(StreamPing.Result.Unreachable, StreamPing.probeEndpoint(endpoint))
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

    @Test
    fun parsesUnescapedPathsUnderscoreHostsAndIpv6Endpoints() {
        assertEquals(
            StreamPing.Endpoint("cdn.example.com", 443),
            StreamPing.endpointOf("https://CDN.Example.com/Movie 2024 [1080p].mkv?token=a|b"),
        )
        assertEquals(
            StreamPing.Endpoint("cdn_1.example.com", 8080),
            StreamPing.endpointOf("http://cdn_1.example.com:8080/video.mp4"),
        )
        assertEquals(
            StreamPing.Endpoint("[::1]", 8443),
            StreamPing.endpointOf("https://[::1]:8443/stream 1.m3u8"),
        )
        assertNull(StreamPing.endpointOf("https://example.com:99999/video.mp4"))
        assertNull(StreamPing.endpointOf("http://bad host/video.mp4"))
    }

    @Test
    fun cancelledProbeDoesNotCacheUnreachable() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val ep = StreamPing.Endpoint("127.0.0.1", closedPort)
        val cancelled = Job().apply { cancel() }
        assertFailsWith<CancellationException> {
            withContext(cancelled) {
                StreamPing.probeEndpoint(ep, timeoutMs = 500, forceRefresh = true)
            }
        }
        assertNull(StreamPing.cachedByKey(ep.key))
    }

    @Test
    fun probeAllEmitsMonotonicSnapshotsForCachedAndUncachedHosts() = runBlocking {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { serverA ->
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { serverB ->
                val threadA = Thread { runCatching { serverA.accept().close() } }.apply { isDaemon = true; start() }
                val threadB = Thread { runCatching { serverB.accept().close() } }.apply { isDaemon = true; start() }

                val urlA = "http://127.0.0.1:${serverA.localPort}/a.mkv"
                val urlB = "http://127.0.0.1:${serverB.localPort}/b.mkv"
                // Seed host A in cache first
                StreamPing.probeAll(listOf(urlA), timeoutMs = 1500, forceRefresh = true)

                val updates = mutableListOf<Map<String, StreamPing.Result>>()
                val finalMap = StreamPing.probeAll(listOf(urlA, urlB), timeoutMs = 1500, forceRefresh = false) { snap ->
                    updates.add(snap)
                }

                assertEquals(2, finalMap.size)
                assertTrue(updates.isNotEmpty())
                // First update has cached host A, last update has both A and B, and sizes never shrink
                assertTrue("127.0.0.1:${serverA.localPort}" in updates.first())
                assertEquals(finalMap, updates.last())
                for (i in 1 until updates.size) {
                    assertTrue(updates[i].size >= updates[i - 1].size)
                }

                threadA.join(1000)
                threadB.join(1000)
            }
        }
    }
}
