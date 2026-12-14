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

    private fun mp4Box(type: String, vararg parts: ByteArray): ByteArray {
        val total = 8 + parts.sumOf { it.size }
        val out = java.io.ByteArrayOutputStream(total)
        out.write((total ushr 24) and 0xFF)
        out.write((total ushr 16) and 0xFF)
        out.write((total ushr 8) and 0xFF)
        out.write(total and 0xFF)
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    private fun mp4FullBox(type: String, version: Int, flags: Int, vararg parts: ByteArray): ByteArray {
        val hdr = byteArrayOf(
            version.toByte(),
            ((flags ushr 16) and 0xFF).toByte(),
            ((flags ushr 8) and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
        )
        return mp4Box(type, hdr, *parts)
    }

    private fun u32Bytes(v: Int) = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun buildEncryptedInit(trackId: Int, encType: String, origFourcc: String, kidHex: String): ByteArray {
        val ftyp = mp4Box("ftyp", "isom".toByteArray(Charsets.ISO_8859_1), u32Bytes(0x200))
        val tkhdPayload = ByteArray(80)
        System.arraycopy(u32Bytes(trackId), 0, tkhdPayload, 8, 4)
        val tkhd = mp4FullBox("tkhd", 0, 3, tkhdPayload)
        val frma = mp4Box("frma", origFourcc.toByteArray(Charsets.ISO_8859_1))
        val schm = mp4FullBox("schm", 0, 0, "cenc".toByteArray(Charsets.ISO_8859_1), u32Bytes(0x00010000))
        val tencPayload = java.io.ByteArrayOutputStream().apply {
            write(0); write(0); write(1); write(8)
            write(CencDecryptor.hexToBytes(kidHex)!!)
        }.toByteArray()
        val sinf = mp4Box("sinf", frma, schm, mp4Box("schi", mp4FullBox("tenc", 0, 0, tencPayload)))
        val fixedHeader = if (encType == "encv") ByteArray(78) else ByteArray(28)
        val sampleEntry = mp4Box(encType, fixedHeader, mp4Box("avcC", byteArrayOf(1, 2, 3, 4)), sinf)
        val stsd = mp4FullBox("stsd", 0, 0, u32Bytes(1), sampleEntry)
        val trak = mp4Box("trak", tkhd, mp4Box("mdia", mp4Box("minf", mp4Box("stbl", stsd))))
        val pssh = mp4FullBox("pssh", 0, 0, ByteArray(20))
        return ftyp + mp4Box("moov", trak, pssh)
    }

    private fun buildEncryptedMedia(trackId: Int, plain: ByteArray, keyHex: String, iv: ByteArray): ByteArray {
        val iv16 = ByteArray(16).also { System.arraycopy(iv, 0, it, 0, iv.size) }
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(CencDecryptor.hexToBytes(keyHex)!!, "AES"), javax.crypto.spec.IvParameterSpec(iv16))
        }
        val enc = cipher.doFinal(plain)
        val mfhd = mp4FullBox("mfhd", 0, 0, u32Bytes(1))
        val tfhd = mp4FullBox("tfhd", 0, 0x020000, u32Bytes(trackId))
        val senc = mp4FullBox("senc", 0, 0, u32Bytes(1), iv)
        fun makeMoof(dataOffset: Int): ByteArray {
            val trun = mp4FullBox("trun", 0, 0x000201, u32Bytes(1), u32Bytes(dataOffset), u32Bytes(enc.size))
            return mp4Box("moof", mfhd, mp4Box("traf", tfhd, trun, senc))
        }
        val moof = makeMoof(makeMoof(0).size + 8)
        return moof + mp4Box("mdat", enc)
    }

    private fun extractMdat(bytes: ByteArray): ByteArray {
        val needle = "mdat".toByteArray(Charsets.ISO_8859_1)
        for (i in 4..bytes.size - 4) {
            if (bytes[i] == needle[0] && bytes[i + 1] == needle[1] && bytes[i + 2] == needle[2] && bytes[i + 3] == needle[3]) {
                val size = ((bytes[i - 4].toInt() and 0xFF) shl 24) or
                    ((bytes[i - 3].toInt() and 0xFF) shl 16) or
                    ((bytes[i - 2].toInt() and 0xFF) shl 8) or
                    (bytes[i - 1].toInt() and 0xFF)
                return bytes.copyOfRange(i + 4, i - 4 + size)
            }
        }
        error("mdat not found")
    }

    @Test
    fun testPrefetchedRoutedSegmentsWithCollidingTrackIdDecryptWithOwnKeys() {
        val videoKid = "11223344556677889900aabbccddeeff"
        val videoKey = "00112233445566778899aabbccddeeff"
        val audioKid = "ffeeddccbbaa00998877665544332211"
        val audioKey = "ffeeddccbbaa99887766554433221100"

        val videoPlain = ByteArray(32) { (0x10 + it).toByte() }
        val audioPlain = ByteArray(32) { (0x80 + it).toByte() }
        val videoInit = buildEncryptedInit(trackId = 1, encType = "encv", origFourcc = "avc1", kidHex = videoKid)
        val audioInit = buildEncryptedInit(trackId = 1, encType = "enca", origFourcc = "mp4a", kidHex = audioKid)
        val videoSeg = buildEncryptedMedia(trackId = 1, plain = videoPlain, keyHex = videoKey, iv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val audioSeg = buildEncryptedMedia(trackId = 1, plain = audioPlain, keyHex = audioKey, iv = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2))

        val cdnHits = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val cdnServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val manifestServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val videoBase = "http://127.0.0.1:${cdnServer.address.port}/vcdn/"
        val audioBase = "http://127.0.0.1:${cdnServer.address.port}/acdn/"

        manifestServer.createContext("/live.mpd") { ex ->
            val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT60S">
 <Period id="1" start="PT0S">
  <AdaptationSet mimeType="video/mp4" contentType="video">
   <BaseURL>$videoBase</BaseURL>
   <SegmentTemplate timescale="1000" initialization="init.mp4" media="seg_${'$'}Time${'$'}.m4s">
    <SegmentTimeline><S t="1000000" d="2000" r="6"/></SegmentTimeline>
   </SegmentTemplate>
   <Representation id="v1" bandwidth="1500000"/>
  </AdaptationSet>
  <AdaptationSet mimeType="audio/mp4" contentType="audio">
   <BaseURL>$audioBase</BaseURL>
   <SegmentTemplate timescale="1000" initialization="init.mp4" media="seg_${'$'}Time${'$'}.m4s">
    <SegmentTimeline><S t="1000000" d="2000" r="6"/></SegmentTimeline>
   </SegmentTemplate>
   <Representation id="a1" bandwidth="128000"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/dash+xml")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        cdnServer.createContext("/") { ex ->
            val path = ex.requestURI.path
            cdnHits.computeIfAbsent(path) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
            val body = when {
                path == "/vcdn/init.mp4" -> videoInit
                path == "/acdn/init.mp4" -> audioInit
                path.startsWith("/vcdn/seg_") -> videoSeg
                path.startsWith("/acdn/seg_") -> audioSeg
                else -> null
            }
            if (body == null) {
                ex.sendResponseHeaders(404, -1)
            } else {
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.write(body)
            }
            ex.close()
        }
        cdnServer.start()
        manifestServer.start()
        var wrapped: String? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            wrapped = DashProxy.wrap(
                url = "http://127.0.0.1:${manifestServer.address.port}/live.mpd",
                headers = emptyMap(),
                clearKeys = mapOf(videoKid to videoKey, audioKid to audioKey),
            )
            val base = wrapped.substringBeforeLast('/') + "/"
            val client = okhttp3.OkHttpClient()

            // 1. Fetch manifest and both init segments (both have track_ID=1)
            client.newCall(okhttp3.Request.Builder().url(wrapped).build()).execute().use { assertEquals(200, it.code) }
            client.newCall(okhttp3.Request.Builder().url("${base}b0/init.mp4").build()).execute().use { assertEquals(200, it.code) }
            client.newCall(okhttp3.Request.Builder().url("${base}b1/init.mp4").build()).execute().use { assertEquals(200, it.code) }

            // 2. Fetch first two segments for video (b0/) and audio (b1/) to trigger readAhead prefetch for seg_1004000.m4s
            for (prefix in listOf("b0/", "b1/")) {
                client.newCall(okhttp3.Request.Builder().url("${base}${prefix}seg_1000000.m4s").build()).execute().use { assertEquals(200, it.code) }
                client.newCall(okhttp3.Request.Builder().url("${base}${prefix}seg_1002000.m4s").build()).execute().use { assertEquals(200, it.code) }
            }

            // Wait for readAhead to prefetch both b0/seg_1004000.m4s and b1/seg_1004000.m4s
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline &&
                ((cdnHits["/vcdn/seg_1004000.m4s"]?.get() ?: 0) == 0 || (cdnHits["/acdn/seg_1004000.m4s"]?.get() ?: 0) == 0)
            ) {
                Thread.sleep(50)
            }
            assertEquals(1, cdnHits["/vcdn/seg_1004000.m4s"]?.get() ?: 0, "video seg_1004000 should be prefetched")
            assertEquals(1, cdnHits["/acdn/seg_1004000.m4s"]?.get() ?: 0, "audio seg_1004000 should be prefetched")

            // 3. Fetch prefetched segments from proxy; each must be served from cache and decrypted with its own key
            val decVideo = client.newCall(okhttp3.Request.Builder().url("${base}b0/seg_1004000.m4s").build()).execute().use { it.body.bytes() }
            val decAudio = client.newCall(okhttp3.Request.Builder().url("${base}b1/seg_1004000.m4s").build()).execute().use { it.body.bytes() }
            kotlin.test.assertContentEquals(videoPlain, extractMdat(decVideo))
            kotlin.test.assertContentEquals(audioPlain, extractMdat(decAudio))
            assertEquals(1, cdnHits["/vcdn/seg_1004000.m4s"]?.get() ?: 0, "prefetched video segment must be served from memory")
            assertEquals(1, cdnHits["/acdn/seg_1004000.m4s"]?.get() ?: 0, "prefetched audio segment must be served from memory")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            DashProxy.cancel(wrapped)
            manifestServer.stop(0)
            cdnServer.stop(0)
        }
    }

    @Test
    fun testParseTrackPatternsHandlesPerRepresentationOverridesAndCombinedBaseUrlWithAbsoluteMedia() {
        val xml = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
 <Period id="1">
  <BaseURL>b0/</BaseURL>
  <AdaptationSet mimeType="video/mp4">
   <BaseURL>tracks/</BaseURL>
   <SegmentTemplate initialization="init_${'$'}RepresentationID${'$'}.mp4" media="seg_${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.m4s"/>
   <Representation id="v1" bandwidth="800000"/>
   <Representation id="v2" bandwidth="2400000">
    <SegmentTemplate initialization="/d/sess123/b1/high_init.mp4" media="/d/sess123/b1/high_${'$'}Number${'$'}.m4s"/>
   </Representation>
  </AdaptationSet>
  <AdaptationSet mimeType="audio/mp4">
   <Representation id="a1" bandwidth="128000">
    <BaseURL>b2</BaseURL>
    <SegmentBase indexRange="0-999"><Initialization range="0-500"/></SegmentBase>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>"""
        val patterns = DashProxy.parseTrackPatterns(xml)
        assertEquals("p0:as0:v1", DashProxy.streamKeyFor(patterns, "b0/tracks/init_v1.mp4"))
        assertEquals("p0:as0:v1", DashProxy.streamKeyFor(patterns, "b0/tracks/seg_v1_42.m4s"))
        // Per-Representation override with /d/{id}/ prefix stripped consistently
        assertEquals("p0:as0:v2", DashProxy.streamKeyFor(patterns, "b1/high_init.mp4"))
        assertEquals("p0:as0:v2", DashProxy.streamKeyFor(patterns, "b1/high_99.m4s"))
        assertEquals("p0:as0:v2", DashProxy.streamKeyFor(patterns, "/d/sess123/b1/high_99.m4s"))
        // SegmentBase BaseURL-only representation
        assertEquals("p0:as1:a1", DashProxy.streamKeyFor(patterns, "b2"))

        // XXE / DOCTYPE must be safely rejected
        val xxeXml = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><MPD><Period><AdaptationSet><Representation id="&xxe;"/></AdaptationSet></Period></MPD>"""
        assertTrue(DashProxy.parseTrackPatterns(xxeXml).isEmpty(), "DOCTYPE/XXE manifest must be rejected")
    }

    @Test
    fun testSegmentBaseForwardsRangeHeadersPreservesByteLengthsAndEnforcesMemoryCap() {
        val kid = "11223344556677889900aabbccddeeff"
        val key = "00112233445566778899aabbccddeeff"
        val plain = ByteArray(64) { (0x30 + it).toByte() }
        val init = buildEncryptedInit(trackId = 1, encType = "encv", origFourcc = "avc1", kidHex = kid)
        val sidx = mp4FullBox("sidx", 0, 0, u32Bytes(1), u32Bytes(1000))
        val media = buildEncryptedMedia(trackId = 1, plain = plain, keyHex = key, iv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        val fullFile = init + sidx + media

        val receivedRanges = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        val fileUrl = "http://127.0.0.1:${server.address.port}/movie.mp4"
        server.createContext("/vod.mpd") { ex ->
            val mpd = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
 <Period id="1">
  <AdaptationSet mimeType="video/mp4">
   <Representation id="v1" bandwidth="2000000">
    <BaseURL>$fileUrl</BaseURL>
    <SegmentBase indexRange="${init.size}-${init.size + sidx.size - 1}">
     <Initialization range="0-${init.size - 1}"/>
    </SegmentBase>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/dash+xml")
            ex.sendResponseHeaders(200, mpd.size.toLong())
            ex.responseBody.write(mpd)
            ex.close()
        }
        server.createContext("/movie.mp4") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            receivedRanges.add(range)
            if (range != null) {
                val m = Regex("""bytes=(\d+)-(\d+)""").find(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                val slice = fullFile.copyOfRange(start, end + 1)
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${fullFile.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.write(slice)
            } else {
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.sendResponseHeaders(200, fullFile.size.toLong())
                ex.responseBody.write(fullFile)
            }
            ex.close()
        }
        server.start()
        var wrapped: String? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        val prevCap = DashProxy.maxDecryptSegmentBytes
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            wrapped = DashProxy.wrap(
                url = "http://127.0.0.1:${server.address.port}/vod.mpd",
                headers = emptyMap(),
                clearKeys = mapOf(kid to key),
            )
            val base = wrapped.substringBeforeLast('/') + "/"
            val client = okhttp3.OkHttpClient()

            // 1. Manifest
            client.newCall(okhttp3.Request.Builder().url(wrapped).build()).execute().use { assertEquals(200, it.code) }

            // 2. Init range request
            val initRange = "bytes=0-${init.size - 1}"
            val decInit = client.newCall(
                okhttp3.Request.Builder().url("${base}b0").header("Range", initRange).build(),
            ).execute().use { r ->
                assertEquals(206, r.code)
                assertEquals("bytes 0-${init.size - 1}/${fullFile.size}", r.header("Content-Range"))
                r.body.bytes()
            }
            assertEquals(init.size, decInit.size, "Decrypted init range must preserve exact byte length via free padding")

            // 3. Media range request
            val mediaStart = init.size + sidx.size
            val mediaEnd = fullFile.size - 1
            val mediaRange = "bytes=$mediaStart-$mediaEnd"
            val decMedia = client.newCall(
                okhttp3.Request.Builder().url("${base}b0").header("Range", mediaRange).build(),
            ).execute().use { r ->
                assertEquals(206, r.code)
                assertEquals("bytes $mediaStart-$mediaEnd/${fullFile.size}", r.header("Content-Range"))
                r.body.bytes()
            }
            assertEquals(media.size, decMedia.size)
            kotlin.test.assertContentEquals(plain, extractMdat(decMedia))
            assertEquals(listOf(initRange, mediaRange), receivedRanges.toList(), "Upstream must receive forwarded Range headers")

            // 4. Bounded memory cap rejects oversized non-ranged encrypted segments with 413
            DashProxy.maxDecryptSegmentBytes = 32L
            client.newCall(okhttp3.Request.Builder().url("${base}b0").build()).execute().use { r ->
                assertEquals(413, r.code, "Oversized encrypted segment must be rejected with 413")
            }
        } finally {
            DashProxy.maxDecryptSegmentBytes = prevCap
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            DashProxy.cancel(wrapped)
            server.stop(0)
        }
    }

    @Test
    fun prefetchEvictsOldestEntriesUnderByteBudget() {
        assertEquals(10, DashProxy.AHEAD_LIMIT)
        assertEquals(8L * 1024 * 1024, DashProxy.AHEAD_MAX_BYTES)
        assertEquals(48L * 1024 * 1024, DashProxy.AHEAD_BUDGET_BYTES)

        val segSize = 40 * 1024
        val segBody = ByteArray(segSize) { (it and 0xFF).toByte() }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = if (path.endsWith(".mpd")) {
                """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT60S">
 <Period id="1" start="PT0S">
  <AdaptationSet mimeType="video/mp4" contentType="video">
   <SegmentTemplate timescale="1000" media="seg_${'$'}Time${'$'}.m4s" initialization="init.mp4">
    <SegmentTimeline><S t="1000000000" d="2000" r="12"/></SegmentTimeline>
   </SegmentTemplate>
   <Representation id="v1" bandwidth="2000000" codecs="avc1.4d401f"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
            } else {
                segBody
            }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        val prevBudget = DashProxy.aheadBudgetBytes
        val prevMax = DashProxy.aheadMaxBytes
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        // Budget fits at most 2 segments of 40 KiB (85 KiB < 3 * 40 KiB = 120 KiB)
        DashProxy.aheadBudgetBytes = 85L * 1024
        DashProxy.aheadMaxBytes = 64L * 1024
        val wrapped = DashProxy.wrap("http://127.0.0.1:${server.address.port}/live/budget.mpd", emptyMap())
        try {
            val client = okhttp3.OkHttpClient()
            val base = wrapped.substringBeforeLast('/') + "/"
            fun getBytes(name: String): ByteArray = client.newCall(okhttp3.Request.Builder().url(base + name).build()).execute().use { r ->
                assertEquals(200, r.code, "Unexpected status for $name")
                r.body.bytes()
            }

            // Load manifest and first two segments to trigger readAhead (AHEAD=3 => fetches 3 following segments = 120 KiB)
            assertTrue(getBytes("budget.mpd").isNotEmpty())
            assertEquals(segSize, getBytes("seg_1000000000.m4s").size)
            assertEquals(segSize, getBytes("seg_1000002000.m4s").size)

            // Wait for background readAhead tasks to settle and apply budget eviction
            val deadline = System.currentTimeMillis() + 5_000L
            while (DashProxy.aheadCachedBytes(wrapped) == 0L && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            Thread.sleep(250)

            val cachedBytes = DashProxy.aheadCachedBytes(wrapped)
            val cachedCount = DashProxy.aheadCachedCount(wrapped)
            assertTrue(cachedBytes in 1L..DashProxy.aheadBudgetBytes, "Cached bytes ($cachedBytes) must stay within budget (${DashProxy.aheadBudgetBytes})")
            assertTrue(cachedCount <= 2, "Oldest prefetched entries should be evicted to fit budget (count=$cachedCount)")

            // Requesting the next segment still succeeds (either from cache or fallback upstream)
            assertEquals(segSize, getBytes("seg_1000004000.m4s").size)
        } finally {
            DashProxy.aheadBudgetBytes = prevBudget
            DashProxy.aheadMaxBytes = prevMax
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            DashProxy.cancel(wrapped)
            server.stop(0)
        }
    }

    @Test
    fun readBoundedBytesHandlesExactLengthUnknownLengthChunksAndOverflow() {
        // 1. Known-length multi-chunk body read directly into one exact-sized ByteArray
        val knownData = ByteArray(150 * 1024) { (it * 31).toByte() }
        val knownRead = DashProxy.readBoundedBytes(
            java.io.ByteArrayInputStream(knownData),
            declaredLength = knownData.size.toLong(),
            maxBytes = 200L * 1024,
        )
        assertNotNull(knownRead)
        assertTrue(knownRead.contentEquals(knownData))

        // 2. Known-length exceeding maxBytes rejected immediately without reading
        val knownOver = DashProxy.readBoundedBytes(
            java.io.ByteArrayInputStream(knownData),
            declaredLength = knownData.size.toLong(),
            maxBytes = 100L * 1024,
        )
        kotlin.test.assertNull(knownOver)

        // 3. Unknown-length multi-chunk (> 64 KiB) assembled across fixed 64 KiB chunks
        val chunkedData = ByteArray(DashProxy.READ_CHUNK_SIZE * 2 + 12345) { (it * 17 + 3).toByte() }
        val chunkedRead = DashProxy.readBoundedBytes(
            java.io.ByteArrayInputStream(chunkedData),
            declaredLength = -1L,
            maxBytes = chunkedData.size.toLong(),
        )
        assertNotNull(chunkedRead)
        assertTrue(chunkedRead.contentEquals(chunkedData))

        // 4. Unknown-length 1 byte over maxBytes returns null
        val chunkedOver = DashProxy.readBoundedBytes(
            java.io.ByteArrayInputStream(chunkedData),
            declaredLength = -1L,
            maxBytes = chunkedData.size.toLong() - 1L,
        )
        kotlin.test.assertNull(chunkedOver)

        // 5. Unknown-length single small chunk (< 64 KiB)
        val smallData = ByteArray(1024) { it.toByte() }
        val smallRead = DashProxy.readBoundedBytes(
            java.io.ByteArrayInputStream(smallData),
            declaredLength = -1L,
            maxBytes = 4096L,
        )
        assertNotNull(smallRead)
        assertTrue(smallRead.contentEquals(smallData))
    }
}

