package com.lagradost.desktop.player

import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MediaProxySecurityTest {
    @AfterTest
    fun resetGuard() {
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        HlsProxy.cancelAll()
        DashProxy.cancelAll()
        RangeProxy.cancelAll()
    }

    private fun startCanary(): Pair<HttpServer, AtomicInteger> {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { ex ->
                hits.incrementAndGet()
                val body = "canary-secret".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        return server to hits
    }

    /** Sends a raw HTTP/1.1 GET with custom Host and optional Origin/Sec-Fetch-Site headers (bypasses HttpURLConnection/OkHttp header restrictions). */
    private fun rawHttpGetStatus(
        port: Int,
        pathAndQuery: String,
        hostHeader: String,
        originHeader: String? = null,
        secFetchSite: String? = null,
    ): Int {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val req = buildString {
                append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                if (originHeader != null) append("Origin: ").append(originHeader).append("\r\n")
                if (secFetchSite != null) append("Sec-Fetch-Site: ").append(secFetchSite).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            val statusLine = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII)).readLine()
                ?: error("No HTTP response line")
            return statusLine.split(" ").getOrNull(1)?.toIntOrNull()
                ?: error("Malformed status line: $statusLine")
        }
    }

    @Test
    fun acceptanceProofBlocksUnauthenticatedHlsEndpointsAndLoopbackWraps() {
        val (canary, hits) = startCanary()
        try {
            val canaryUrl = "http://127.0.0.1:${canary.address.port}/secret"
            val dummyWrapped = HlsProxy.wrap("http://example.invalid/dummy.m3u8", emptyMap(), null, 0.0, null)
            HlsProxy.cancel(dummyWrapped)
            val hlsPort = URI.create(dummyWrapped).port
            val encoded = URLEncoder.encode(canaryUrl, StandardCharsets.UTF_8)

            val segStatus = rawHttpGetStatus(hlsPort, "/seg?u=$encoded", "127.0.0.1:$hlsPort")
            assertTrue(segStatus == 403 || segStatus == 404, "Expected 403/404 for /seg without session, got $segStatus")

            val plStatus = rawHttpGetStatus(hlsPort, "/pl?u=$encoded", "127.0.0.1:$hlsPort")
            assertTrue(plStatus == 403 || plStatus == 404, "Expected 403/404 for /pl without session, got $plStatus")

            assertFailsWith<IllegalArgumentException> {
                DashProxy.wrap(canaryUrl, emptyMap(), 0L, 0.0, 0L)
            }
            assertFailsWith<IllegalArgumentException> {
                RangeProxy.wrap(canaryUrl, emptyMap(), null)
            }
            assertFailsWith<IllegalArgumentException> {
                HlsProxy.wrap(canaryUrl, emptyMap(), null, 0.0, null)
            }
            assertEquals(0, hits.get(), "Canary server must receive 0 hits")
        } finally {
            canary.stop(0)
        }
    }

    @Test
    fun wrapRejectsLoopbackLinkLocalAndPrivateNetworkUrls() {
        val blocked = listOf(
            "http://127.0.0.1:8080/stream.m3u8",
            "http://localhost:8080/stream.m3u8",
            "http://[::1]:8080/stream.m3u8",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/stream.m3u8",
            "http://172.16.0.1/stream.m3u8",
            "http://192.168.1.1/stream.m3u8",
            "file:///etc/passwd",
        )
        for (url in blocked) {
            assertFailsWith<IllegalArgumentException>("HlsProxy.wrap must reject $url") { HlsProxy.wrap(url, emptyMap()) }
            assertFailsWith<IllegalArgumentException>("DashProxy.wrap must reject $url") { DashProxy.wrap(url, emptyMap()) }
            assertFailsWith<IllegalArgumentException>("RangeProxy.wrap must reject $url") { RangeProxy.wrap(url, emptyMap()) }
        }
    }

    @Test
    fun hlsProxyBindsUrlsToActiveSessionId() {
        val (canary, hits) = startCanary()
        try {
            val wrapped = HlsProxy.wrap("http://example.invalid/master.m3u8", emptyMap())
            val uri = URI.create(wrapped)
            val id = uri.rawQuery.substringAfter("h=").substringBefore("&")
            val port = uri.port
            val otherUrl = URLEncoder.encode("http://example.invalid/other.m3u8", StandardCharsets.UTF_8)
            val canaryEncoded = URLEncoder.encode("http://127.0.0.1:${canary.address.port}/hit", StandardCharsets.UTF_8)

            // Valid session ID but unregistered playlist URL -> 403
            assertEquals(403, rawHttpGetStatus(port, "/pl?h=$id&u=$otherUrl", "127.0.0.1:$port"))
            // Valid session ID but unregistered segment URL -> 403
            assertEquals(403, rawHttpGetStatus(port, "/seg?h=$id&u=$otherUrl", "127.0.0.1:$port"))
            // Valid session ID with loopback canary URL -> 403
            assertEquals(403, rawHttpGetStatus(port, "/seg?h=$id&u=$canaryEncoded", "127.0.0.1:$port"))
            assertEquals(403, rawHttpGetStatus(port, "/pl?h=$id&u=$canaryEncoded", "127.0.0.1:$port"))
            // Unknown session ID -> 403
            assertEquals(403, rawHttpGetStatus(port, "/pl?h=deadbeef&u=$otherUrl", "127.0.0.1:$port"))
            assertEquals(403, rawHttpGetStatus(port, "/seg?h=deadbeef&u=$otherUrl", "127.0.0.1:$port"))
            assertEquals(0, hits.get())
        } finally {
            canary.stop(0)
        }
    }

    @Test
    fun allProxiesRejectNonLoopbackHostAndForeignOriginHeaders() {
        val hlsWrapped = HlsProxy.wrap("http://example.invalid/a.m3u8", emptyMap())
        val dashWrapped = DashProxy.wrap("http://example.invalid/a.mpd", emptyMap())
        val rangeWrapped = RangeProxy.wrap("http://example.invalid/a.mp4", emptyMap())

        for (wrapped in listOf(hlsWrapped, dashWrapped, rangeWrapped)) {
            val uri = URI.create(wrapped)
            val pathAndQuery = uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
            assertEquals(421, rawHttpGetStatus(uri.port, pathAndQuery, "evil.example.com"), "Non-loopback Host must return 421 for $wrapped")
            assertEquals(403, rawHttpGetStatus(uri.port, pathAndQuery, "127.0.0.1:${uri.port}", "https://evil.example.com"), "Foreign Origin must return 403 for $wrapped")
            assertEquals(403, rawHttpGetStatus(uri.port, pathAndQuery, "127.0.0.1:${uri.port}", "null"), "null Origin must return 403 for $wrapped")
        }
    }

    @Test
    fun proxiesBlockHttp302RedirectsToPrivateTargets() {
        val (canary, canaryHits) = startCanary()
        val redirectServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { ex ->
                // Redirect from allowed 127.0.0.1 test host to blocked localhost (not in testAllowedHosts)
                ex.responseHeaders.add("Location", "http://localhost:${canary.address.port}/redirected")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${redirectServer.address.port}"
            val client = OkHttpClient()

            val hlsWrapped = HlsProxy.wrap("$base/p.m3u8", emptyMap())
            val hlsCode = client.newCall(Request.Builder().url(hlsWrapped).build()).execute().use { it.code }
            assertEquals(403, hlsCode, "HlsProxy must reject 302 redirect to localhost")

            val dashWrapped = DashProxy.wrap("$base/m.mpd", emptyMap())
            val dashCode = client.newCall(Request.Builder().url(dashWrapped).build()).execute().use { it.code }
            assertEquals(403, dashCode, "DashProxy must reject 302 redirect to localhost")

            val rangeWrapped = RangeProxy.wrap("$base/v.mp4", emptyMap())
            val rangeCode = client.newCall(Request.Builder().url(rangeWrapped).build()).execute().use { it.code }
            assertEquals(403, rangeCode, "RangeProxy must reject 302 redirect to localhost")

            assertEquals(0, canaryHits.get(), "Canary must receive 0 hits via redirects")
        } finally {
            redirectServer.stop(0)
            canary.stop(0)
        }
    }

    @Test
    fun hlsManifestRejectsPrivateKeyAndSegmentEntries() {
        val (canary, canaryHits) = startCanary()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/evil-key.m3u8") { ex ->
                val body = """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:10
                    #EXT-X-KEY:METHOD=AES-128,URI="http://localhost:${canary.address.port}/key.bin"
                    #EXTINF:10.0,
                    seg0.ts
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/evil-seg.m3u8") { ex ->
                val body = """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:10
                    #EXTINF:10.0,
                    http://169.254.169.254/latest/meta-data/
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = OkHttpClient()

            val keyWrapped = HlsProxy.wrap("$base/evil-key.m3u8", emptyMap())
            assertEquals(403, client.newCall(Request.Builder().url(keyWrapped).build()).execute().use { it.code })

            val segWrapped = HlsProxy.wrap("$base/evil-seg.m3u8", emptyMap())
            assertEquals(403, client.newCall(Request.Builder().url(segWrapped).build()).execute().use { it.code })

            assertEquals(0, canaryHits.get())
        } finally {
            server.stop(0)
            canary.stop(0)
        }
    }

    @Test
    fun dashManifestRejectsPrivateBaseUrl() {
        val (canary, canaryHits) = startCanary()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/evil.mpd") { ex ->
                val body = """<?xml version="1.0"?>
                    <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
                      <BaseURL>http://localhost:${canary.address.port}/</BaseURL>
                      <Period><AdaptationSet><Representation id="1" bandwidth="1000"/></AdaptationSet></Period>
                    </MPD>
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/evil-hex.mpd") { ex ->
                val body = """<?xml version="1.0"?>
                    <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
                      <BaseURL>http://192.168.1.1/</BaseURL>
                      <Period><AdaptationSet><SegmentTemplate media="seg_${'$'}Number%08x${'$'}.m4s"/><Representation id="1" bandwidth="1000"/></AdaptationSet></Period>
                    </MPD>
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = OkHttpClient()

            val plainWrapped = DashProxy.wrap("$base/evil.mpd", emptyMap())
            assertEquals(403, client.newCall(Request.Builder().url(plainWrapped).build()).execute().use { it.code })

            val hexWrapped = DashProxy.wrap("$base/evil-hex.mpd", emptyMap())
            assertEquals(403, client.newCall(Request.Builder().url(hexWrapped).build()).execute().use { it.code })

            assertEquals(0, canaryHits.get())
        } finally {
            server.stop(0)
            canary.stop(0)
        }
    }

    @Test
    fun guardedDnsBlocksPrivateResolvedIps() {
        val rebindingDns = Dns { listOf(InetAddress.getByName("127.0.0.1")) }
        val guarded = PrivateNetworkHttp.GuardedDns(rebindingDns)
        assertFailsWith<PrivateNetworkBlockedException> {
            guarded.lookup("rebind.example.com")
        }
        val metadataDns = Dns { listOf(InetAddress.getByName("169.254.169.254")) }
        assertFailsWith<PrivateNetworkBlockedException> {
            PrivateNetworkHttp.GuardedDns(metadataDns).lookup("meta.example.com")
        }
    }

    @Test
    fun sessionIdsAreUnpredictableRandomHex() {
        val url = "http://example.invalid/stream.m3u8"
        val h1 = URI.create(HlsProxy.wrap(url, emptyMap())).rawQuery.substringAfter("h=").substringBefore("&")
        val h2 = URI.create(HlsProxy.wrap(url, emptyMap())).rawQuery.substringAfter("h=").substringBefore("&")
        assertNotEquals(h1, h2)
        assertTrue(h1.matches(Regex("[0-9a-f]{32}")), "HlsProxy session ID should be 32 hex chars: $h1")

        val d1 = URI.create(DashProxy.wrap(url, emptyMap())).path.removePrefix("/d/").substringBefore("/")
        assertTrue(d1.matches(Regex("[0-9a-f]{32}")), "DashProxy session ID should be 32 hex chars: $d1")

        val r1 = URI.create(RangeProxy.wrap(url, emptyMap())).path.removePrefix("/m/").substringBefore("/")
        assertTrue(r1.matches(Regex("[0-9a-f]{32}")), "RangeProxy session ID should be 32 hex chars: $r1")
    }

    @Test
    fun mpvPlayerLoadPlayerRefusesDisallowedLinksAndAudioTracksWithoutLoading() {
        val (canary, hits) = startCanary()
        val prevHeadless = MpvPlayer.headless
        MpvPlayer.headless = true
        val player = MpvPlayer()
        val errors = java.util.concurrent.CopyOnWriteArrayList<com.lagradost.cloudstream3.ui.player.ErrorEvent>()
        val latchRef = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch>()
        player.initCallbacks(eventHandler = { ev ->
            if (ev is com.lagradost.cloudstream3.ui.player.ErrorEvent) {
                errors.add(ev)
                latchRef.get()?.countDown()
            }
        })
        try {
            val ctx = com.lagradost.desktop.runtime.ContextImpl.create()
            val blockedUrls = listOf(
                "http://127.0.0.1:${canary.address.port}/canary.mp4",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/internal.mp4",
                "file:///etc/passwd",
            )
            for (bad in blockedUrls) {
                val latch = java.util.concurrent.CountDownLatch(1)
                latchRef.set(latch)
                val link = kotlinx.coroutines.runBlocking {
                    com.lagradost.cloudstream3.utils.newExtractorLink(
                        "test", "Blocked", bad, com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO,
                    )
                }
                player.loadPlayer(ctx, sameEpisode = false, link = link, data = null, startPosition = null, subtitles = emptySet(), subtitle = null)
                assertTrue(latch.await(3, java.util.concurrent.TimeUnit.SECONDS), "Expected ErrorEvent for blocked URL: $bad")
            }

            // Public video URL with a disallowed audio track must also be refused
            val audioLatch = java.util.concurrent.CountDownLatch(1)
            latchRef.set(audioLatch)
            val linkWithBadAudio = kotlinx.coroutines.runBlocking {
                com.lagradost.cloudstream3.utils.newExtractorLink(
                    "test", "BadAudio", "https://cdn.example.invalid/video.mp4", com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO,
                ) {
                    audioTracks = listOf(
                        com.lagradost.cloudstream3.newAudioFile("http://127.0.0.1:${canary.address.port}/audio.m4a"),
                    )
                }
            }
            player.loadPlayer(ctx, sameEpisode = false, link = linkWithBadAudio, data = null, startPosition = null, subtitles = emptySet(), subtitle = null)
            assertTrue(audioLatch.await(3, java.util.concurrent.TimeUnit.SECONDS), "Expected ErrorEvent for disallowed audio track URL")

            assertEquals(blockedUrls.size + 1, errors.size, "Every disallowed load should post an ErrorEvent")
            assertEquals(0, hits.get(), "Canary server must receive 0 hits from MpvPlayer.loadPlayer")
        } finally {
            player.release()
            MpvPlayer.headless = prevHeadless
            canary.stop(0)
        }
    }

    @Test
    fun hlsProxyAllowsSessionRegisteredSecFetchSiteCrossSiteWhileBlockingUnregisteredAndForeignOrigin() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/ok.m3u8") { ex ->
                val body = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val withCrossSite = HlsProxy.wrap(
                "$base/ok.m3u8",
                mapOf("Origin" to "https://atlantic.bz", "Sec-Fetch-Site" to "cross-site"),
            )
            val uriWith = URI.create(withCrossSite)
            val pathWith = uriWith.rawPath + "?" + uriWith.rawQuery
            // mpv forwarding the session's own Origin + Sec-Fetch-Site: cross-site must succeed
            assertEquals(200, rawHttpGetStatus(uriWith.port, pathWith, "127.0.0.1:${uriWith.port}", "https://atlantic.bz", "cross-site"))
            // foreign Origin must still be rejected even with Sec-Fetch-Site: cross-site
            assertEquals(403, rawHttpGetStatus(uriWith.port, pathWith, "127.0.0.1:${uriWith.port}", "https://evil.example", "cross-site"))

            // session that did NOT register Sec-Fetch-Site: cross-site must still reject cross-site fetches
            val withoutCrossSite = HlsProxy.wrap("$base/ok.m3u8", mapOf("Origin" to "https://atlantic.bz"))
            val uriWithout = URI.create(withoutCrossSite)
            val pathWithout = uriWithout.rawPath + "?" + uriWithout.rawQuery
            assertEquals(403, rawHttpGetStatus(uriWithout.port, pathWithout, "127.0.0.1:${uriWithout.port}", "https://atlantic.bz", "cross-site"))
        } finally {
            server.stop(0)
        }
    }
}
