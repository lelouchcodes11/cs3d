package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DashProxyTest {
    @Test
    fun testDashProxyWrapAndCancel() {
        val originalUrl = "https://example.com/live/manifest.mpd"
        val headers = mapOf("User-Agent" to "TestAgent")

        val wrapped = DashProxy.wrap(originalUrl, headers)
        assertNotNull(wrapped, "Wrapped URL should not be null")
        assertTrue(wrapped.startsWith("http://127.0.0.1:"), "Wrapped URL should be on loopback")
        assertTrue(wrapped.contains("/d/"), "Wrapped URL should contain /d/ path")

        // Test cancel
        DashProxy.cancel(wrapped)

        // Cancel with null or unknown should not throw
        DashProxy.cancel(null)
        DashProxy.cancel("http://127.0.0.1:1234/d/unknown-id/manifest.mpd")
    }

    @Test
    fun testDashProxyCancelAll() {
        val wrapped1 = DashProxy.wrap("https://example.com/live1.mpd", emptyMap())
        val wrapped2 = DashProxy.wrap("https://example.com/live2.mpd", emptyMap())

        DashProxy.cancelAll()

        // Cancel already cancelled entries should be no-op
        DashProxy.cancel(wrapped1)
        DashProxy.cancel(wrapped2)
    }

    /** A live segment asked for again is refused only at the live edge (the stale-manifest loop); well behind it the repeat is answered */
    @Test
    fun liveRepeatRefusedOnlyAtTheEdge() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = if (path.endsWith(".mpd")) """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT60S">
 <Period id="1" start="PT0S">
  <AdaptationSet mimeType="audio/mp4" contentType="audio">
   <SegmentTemplate timescale="1000" media="audio_${'$'}Time${'$'}.mp4" initialization="audio_init.mp4">
    <SegmentTimeline><S t="1000000000" d="2000" r="9"/></SegmentTimeline>
   </SegmentTemplate>
   <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray() else ByteArray(1000) { 1 }
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.write(body); ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val wrapped = DashProxy.wrap("http://127.0.0.1:${server.address.port}/live/cenc.mpd", emptyMap())
            val client = okhttp3.OkHttpClient()
            fun get(name: String) = client.newCall(okhttp3.Request.Builder().url(wrapped.substringBeforeLast('/') + "/" + name).build()).execute().use { it.code }
            assertEquals(200, get("cenc.mpd"))
            // 7 segments listed after this one: the player reading it again is answered every time
            val old = "audio_${1_000_000_000L + 2 * 2000}.mp4"
            assertEquals(listOf(200, 200, 200), List(3) { get(old) })
            // the newest listed segment, after the stream was read from before: the loop guard refuses a repeat
            val edge = "audio_${1_000_000_000L + 9 * 2000}.mp4"
            assertEquals(listOf(200, 404, 404), List(3) { get(edge) })
            DashProxy.cancel(wrapped)
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun testDashProxyInFlightCancellation() {
        val mockServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val startedLatch = java.util.concurrent.CountDownLatch(1)
        mockServer.createContext("/live.mpd") { ex ->
            val manifest = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"></MPD>"""
            val bytes = manifest.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.write(bytes)
            ex.close()
        }
        mockServer.createContext("/segment.m4s") { ex ->
            ex.sendResponseHeaders(200, 1_000_000L)
            startedLatch.countDown()
            val buf = ByteArray(1024)
            try {
                for (i in 0 until 500) {
                    ex.responseBody.write(buf)
                    Thread.sleep(50)
                }
            } catch (_: Throwable) {}
            ex.close()
        }
        mockServer.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val streamUrl = "http://127.0.0.1:${mockServer.address.port}/live.mpd"
            val wrapped = DashProxy.wrap(streamUrl, emptyMap())

            val client = okhttp3.OkHttpClient()
            val manifestReq = okhttp3.Request.Builder().url(wrapped).build()
            client.newCall(manifestReq).execute().use { r ->
                assertTrue(r.isSuccessful)
            }

            val segmentWrapped = wrapped.substringBeforeLast('/') + "/segment.m4s"
            val streamThread = Thread {
                val segReq = okhttp3.Request.Builder().url(segmentWrapped).build()
                runCatching {
                    client.newCall(segReq).execute().use { resp ->
                        val bytes = resp.body.byteStream()
                        val b = ByteArray(1024)
                        while (bytes.read(b) >= 0) {
                            // streaming
                        }
                    }
                }
            }
            streamThread.start()

            assertTrue(startedLatch.await(4, java.util.concurrent.TimeUnit.SECONDS), "Mock segment streaming should have started")

            val beganCancel = System.currentTimeMillis()
            DashProxy.cancel(wrapped)
            streamThread.join(2000)
            val cancelDuration = System.currentTimeMillis() - beganCancel

            assertFalse(streamThread.isAlive, "Streaming thread must terminate quickly when DashProxy is cancelled")
            assertTrue(cancelDuration < 2000, "Cancellation should complete well within 2 seconds")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            mockServer.stop(0)
        }
    }

    @Test
    fun testRangeProxyAndHlsProxyCancel() {
        val rangeWrapped = RangeProxy.wrap("https://example.com/video.mp4", emptyMap())
        RangeProxy.cancel(rangeWrapped)
        RangeProxy.cancel(null)
        RangeProxy.cancelAll()

        HlsProxy.cancel("http://127.0.0.1:1234/pl?h=test&u=test")
        HlsProxy.cancel(null)
        HlsProxy.cancelAll()
    }

    @Test
    fun testRangeProxyInFlightCancellation() {
        val mockServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val startedLatch = java.util.concurrent.CountDownLatch(1)
        mockServer.createContext("/video.mp4") { ex ->
            val rangeHeader = ex.requestHeaders.getFirst("Range")
            if (rangeHeader != null && rangeHeader.startsWith("bytes=0-0")) {
                ex.responseHeaders.add("Content-Range", "bytes 0-0/1000000")
                ex.sendResponseHeaders(206, 1)
                ex.responseBody.write(byteArrayOf(0))
                ex.close()
                return@createContext
            }
            ex.responseHeaders.add("Content-Range", "bytes 0-999999/1000000")
            ex.sendResponseHeaders(206, 1_000_000L)
            startedLatch.countDown()
            val buf = ByteArray(1024)
            try {
                for (i in 0 until 500) {
                    ex.responseBody.write(buf)
                    Thread.sleep(50)
                }
            } catch (_: Throwable) {}
            ex.close()
        }
        mockServer.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val streamUrl = "http://127.0.0.1:${mockServer.address.port}/video.mp4"
            val wrapped = RangeProxy.wrap(streamUrl, emptyMap())

            val client = okhttp3.OkHttpClient()
            val streamThread = Thread {
                val req = okhttp3.Request.Builder().url(wrapped).build()
                runCatching {
                    client.newCall(req).execute().use { resp ->
                        val bytes = resp.body.byteStream()
                        val b = ByteArray(1024)
                        while (bytes.read(b) >= 0) {
                            // streaming
                        }
                    }
                }
            }
            streamThread.start()

            assertTrue(startedLatch.await(4, java.util.concurrent.TimeUnit.SECONDS), "Mock video streaming should have started")

            val beganCancel = System.currentTimeMillis()
            RangeProxy.cancel(wrapped)
            streamThread.join(2000)
            val cancelDuration = System.currentTimeMillis() - beganCancel

            assertFalse(streamThread.isAlive, "Streaming thread must terminate quickly when RangeProxy is cancelled")
            assertTrue(cancelDuration < 2000, "Cancellation should complete well within 2 seconds")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            mockServer.stop(0)
        }
    }

    @Test
    fun testDashProxyInterceptorAppliedToManifestRefreshReadAheadAndAbsoluteBaseUrlSegments() {
        val manifestHits = java.util.concurrent.atomic.AtomicInteger(0)
        val segmentHits = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val missingAuth = java.util.concurrent.atomic.AtomicInteger(0)
        val cdnServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val manifestServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val cdnBase = "http://127.0.0.1:${cdnServer.address.port}/cdn/"
        // 0: 1000..1005 (initial); after refresh (>1s later), extends to 1007 so waitForListing succeeds
        val timelineCount = java.util.concurrent.atomic.AtomicInteger(5)

        manifestServer.createContext("/live.mpd") { ex ->
            if (ex.requestHeaders.getFirst("X-Test-Auth") != "signed") {
                missingAuth.incrementAndGet()
                ex.sendResponseHeaders(403, -1)
                ex.close()
                return@createContext
            }
            val n = manifestHits.incrementAndGet()
            if (n >= 2) timelineCount.set(7)
            val r = timelineCount.get()
            val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT1S" timeShiftBufferDepth="PT60S">
 <Period id="1" start="PT0S">
  <BaseURL>$cdnBase</BaseURL>
  <AdaptationSet mimeType="video/mp4" contentType="video">
   <SegmentTemplate timescale="1000" media="seg_${'$'}Time${'$'}.m4s" initialization="init.mp4">
    <SegmentTimeline><S t="1000000000" d="2000" r="$r"/></SegmentTimeline>
   </SegmentTemplate>
   <Representation id="v1" bandwidth="1000000" width="1280" height="720"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/dash+xml")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        cdnServer.createContext("/cdn/") { ex ->
            if (ex.requestHeaders.getFirst("X-Test-Auth") != "signed") {
                missingAuth.incrementAndGet()
                ex.sendResponseHeaders(403, -1)
                ex.close()
                return@createContext
            }
            val segName = ex.requestURI.path.removePrefix("/cdn/")
            segmentHits.computeIfAbsent(segName) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
            val body = "seg:$segName".toByteArray()
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        cdnServer.start()
        manifestServer.start()
        val interceptor = okhttp3.Interceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("X-Test-Auth", "signed").build())
        }
        var wrapped: String? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            wrapped = DashProxy.wrap("http://127.0.0.1:${manifestServer.address.port}/live.mpd", emptyMap(), interceptor = interceptor)
            val client = okhttp3.OkHttpClient()
            val base = wrapped.substringBeforeLast('/') + "/"

            // 1. Manifest fetch must go through the interceptor and rewrite absolute <BaseURL> to b0/
            val manifestXml = client.newCall(okhttp3.Request.Builder().url(wrapped).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.string()
            }
            assertTrue(manifestXml.contains("<BaseURL>b0/</BaseURL>"), "Absolute BaseURL should be rewritten to b0/: $manifestXml")
            assertFalse(manifestXml.contains(cdnBase), "Raw absolute BaseURL must not remain when interceptor is present")
            assertEquals(1, manifestHits.get())

            // 2. Segment fetch via b0/ routes through DashProxy.upstream with interceptor
            val seg0 = "seg_1000000000.m4s"
            client.newCall(okhttp3.Request.Builder().url("${base}b0/$seg0").build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("seg:$seg0", r.body.string())
            }

            // 3. Second segment triggers readAhead -> fetchWhole for following segments (1000004000, 1000006000)
            val seg1 = "seg_1000002000.m4s"
            client.newCall(okhttp3.Request.Builder().url("${base}b0/$seg1").build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("seg:$seg1", r.body.string())
            }
            val readAheadSeg = "seg_1000004000.m4s"
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline && (segmentHits[readAheadSeg]?.get() ?: 0) == 0) {
                Thread.sleep(50)
            }
            assertTrue((segmentHits[readAheadSeg]?.get() ?: 0) >= 1, "Read-ahead fetchWhole should have fetched $readAheadSeg through the interceptor")

            // 4. Requesting a segment past the initial timeline (>1s after initial manifest) triggers waitForListing -> refreshManifest with interceptor
            Thread.sleep(1100)
            val futureSeg = "seg_1000014000.m4s" // t = 1000000000 + 7 * 2000 (only listed after refreshManifest)
            client.newCall(okhttp3.Request.Builder().url("${base}b0/$futureSeg").build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("seg:$futureSeg", r.body.string())
            }
            assertTrue(manifestHits.get() >= 2, "refreshManifest should have re-fetched the manifest through the interceptor")
            assertEquals(0, missingAuth.get(), "Every upstream request must carry the interceptor header")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            DashProxy.cancel(wrapped)
            manifestServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun testLiveAbsoluteSegmentTemplateRoutedThroughProxyWithReadAheadAndTokenRotation() {
        val cdnHits = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val cdnServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val manifestServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val cdnDir = "http://127.0.0.1:${cdnServer.address.port}/bpk-tv/Channel/dash/"

        manifestServer.createContext("/channel.mpd") { ex ->
            val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT60S">
 <Period id="1" start="PT0S">
  <AdaptationSet mimeType="video/mp4" contentType="video">
   <SegmentTemplate timescale="600"
     initialization="${cdnDir}Chan-${'$'}RepresentationID${'$'}.dash?__hdnea__=st=100~hmac=aaa"
     media="${cdnDir}Chan-${'$'}RepresentationID${'$'}-${'$'}Time${'$'}.dash?__hdnea__=st=100~hmac=aaa">
    <SegmentTimeline><S t="1000000" d="1200" r="8"/></SegmentTimeline>
   </SegmentTemplate>
   <Representation id="video=2702400" bandwidth="2702400" width="1024" height="576"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/dash+xml")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        cdnServer.createContext("/bpk-tv/Channel/dash/") { ex ->
            val segName = ex.requestURI.path.substringAfterLast('/')
            cdnHits.computeIfAbsent(segName) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
            val body = "media:$segName".toByteArray()
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        cdnServer.start()
        manifestServer.start()
        var wrapped: String? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            wrapped = DashProxy.wrap("http://127.0.0.1:${manifestServer.address.port}/channel.mpd", emptyMap())
            val client = okhttp3.OkHttpClient()
            val base = wrapped.substringBeforeLast('/') + "/"

            // 1. Live manifest must rewrite absolute SegmentTemplate initialization & media URLs to b0/...
            val manifestXml = client.newCall(okhttp3.Request.Builder().url(wrapped).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.string()
            }
            assertTrue(manifestXml.contains("""initialization="b0/Chan-"""), "initialization should be proxied: $manifestXml")
            assertTrue(manifestXml.contains("""media="b0/Chan-"""), "media should be proxied: $manifestXml")
            assertFalse(manifestXml.contains(cdnDir), "Raw CDN URL must not leak into live manifest")

            // 2. First two segments trigger parallel readAhead for segments 2, 3, 4
            val seg0 = "Chan-video=2702400-1000000.dash"
            val seg1 = "Chan-video=2702400-1001200.dash"
            val seg2 = "Chan-video=2702400-1002400.dash"
            client.newCall(okhttp3.Request.Builder().url("${base}b0/$seg0?__hdnea__=st=100~hmac=aaa").build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("media:$seg0", it.body.string())
            }
            client.newCall(okhttp3.Request.Builder().url("${base}b0/$seg1?__hdnea__=st=100~hmac=aaa").build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("media:$seg1", it.body.string())
            }
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline && (cdnHits[seg2]?.get() ?: 0) == 0) {
                Thread.sleep(50)
            }
            assertEquals(1, cdnHits[seg2]?.get() ?: 0, "readAhead should prefetch $seg2 via DashProxy")

            // 3. Even when the query token rotates on manifest refresh, seg2 is served from readAhead memory (no extra CDN fetch)
            client.newCall(okhttp3.Request.Builder().url("${base}b0/$seg2?__hdnea__=st=200~hmac=bbb").build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("media:$seg2", it.body.string())
            }
            assertEquals(1, cdnHits[seg2]?.get() ?: 0, "seg2 with rotated token must be served from readAhead cache")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            DashProxy.cancel(wrapped)
            manifestServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun testManifestWithPrivateAbsoluteSegmentTemplateUrlIsBlocked() {
        val manifestServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        manifestServer.createContext("/evil.mpd") { ex ->
            val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic">
 <Period id="1">
  <AdaptationSet mimeType="video/mp4">
   <SegmentTemplate timescale="1000" media="http://169.254.169.254/latest/seg_${'$'}Time${'$'}.m4s">
    <SegmentTimeline><S t="0" d="2000" r="2"/></SegmentTimeline>
   </SegmentTemplate>
   <Representation id="v1" bandwidth="500000"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        manifestServer.start()
        var wrapped: String? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            wrapped = DashProxy.wrap("http://127.0.0.1:${manifestServer.address.port}/evil.mpd", emptyMap())
            val code = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(wrapped).build()).execute().use { it.code }
            assertEquals(403, code, "Private-network absolute SegmentTemplate URL must be rejected with 403")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            DashProxy.cancel(wrapped)
            manifestServer.stop(0)
        }
    }
}

