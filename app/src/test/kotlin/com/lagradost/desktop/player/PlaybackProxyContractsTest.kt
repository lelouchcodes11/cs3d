package com.lagradost.desktop.player

import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackProxyContractsTest {
    private var prevAllowedHosts: Set<String> = emptySet()
    private var prevDataDir: File? = null
    private lateinit var tempDataDir: File

    @BeforeTest
    fun setUp() {
        prevAllowedHosts = PrivateNetworkGuard.testAllowedHosts
        prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("proxy-contracts-test").toFile()
        AndroidRuntime.init(tempDataDir)
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(android.app.Application())
        }
        ClearKeyLicense.clearCache()
        ClearKeyLicense.cacheTtlMs = ClearKeyLicense.DEFAULT_CACHE_TTL_MS
        ClearKeyLicense.nowMs = System::currentTimeMillis
    }

    @AfterTest
    fun tearDown() {
        PrivateNetworkGuard.testAllowedHosts = prevAllowedHosts
        HlsProxy.cancelAll()
        DashProxy.cancelAll()
        RangeProxy.cancelAll()
        ClearKeyLicense.clearCache()
        ClearKeyLicense.cacheTtlMs = ClearKeyLicense.DEFAULT_CACHE_TTL_MS
        ClearKeyLicense.nowMs = System::currentTimeMillis
        prevDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir.deleteRecursively()
    }

    private fun startServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { ex ->
                try {
                    handler(ex)
                } finally {
                    ex.close()
                }
            }
            start()
        }

    // ---- AC1: Multi-audio tracks with distinct headers, VideoInterceptor, and session cleanup ----

    @Test
    fun videoProxyRouterWrapsAllAudioTracksWithPerTrackHeadersInterceptorAndCancelsAll() {
        val seenAuth = ConcurrentHashMap<String, String?>()
        val seenReferer = ConcurrentHashMap<String, String?>()
        val seenIntercepted = ConcurrentHashMap<String, String?>()
        val server = startServer { ex ->
            val path = ex.requestURI.path
            seenAuth[path] = ex.requestHeaders.getFirst("Authorization")
            seenReferer[path] = ex.requestHeaders.getFirst("Referer")
            seenIntercepted[path] = ex.requestHeaders.getFirst("X-Ext-Intercept")
            val body = "audio:$path".toByteArray()
            ex.responseHeaders.add("Content-Type", "audio/mp4")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val link = runBlocking {
                newExtractorLink("test", "MultiAudio", "$base/video.mp4", ExtractorLinkType.VIDEO) {
                    referer = "https://stream.example/"
                    headers = mapOf("Authorization" to "Bearer stream-default", "Range" to "bytes=0-10")
                    audioTracks = listOf(
                        newAudioFile("$base/en.m4a") {
                            headers = mapOf("authorization" to "Bearer en-token", "Referer" to "https://en.example/")
                        },
                        newAudioFile("$base/es.m4a") {
                            headers = mapOf("Authorization" to "Bearer es-token")
                        },
                        newAudioFile("$base/fr.m4a") {
                            headers = mapOf("Referer" to "https://fr.example/")
                        },
                    )
                }
            }
            val interceptor = Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Ext-Intercept", "yes").build())
            }
            val client = OkHttpClient()
            val wrappedAddresses = link.audioTracks.map { track ->
                VideoProxyRouter.wrapAudioTrack(link, track, interceptor = interceptor)
            }
            assertEquals(3, wrappedAddresses.size)
            assertTrue(wrappedAddresses.all { it.startsWith("http://127.0.0.1:") && it.contains("/m/") })

            for ((idx, addr) in wrappedAddresses.withIndex()) {
                val expectedPath = listOf("/en.m4a", "/es.m4a", "/fr.m4a")[idx]
                client.newCall(Request.Builder().url(addr).build()).execute().use { r ->
                    assertEquals(200, r.code)
                    assertEquals("audio:$expectedPath", r.body.string())
                }
            }

            assertEquals("Bearer en-token", seenAuth["/en.m4a"])
            assertEquals("https://en.example/", seenReferer["/en.m4a"])
            assertEquals("Bearer es-token", seenAuth["/es.m4a"])
            assertEquals("https://stream.example/", seenReferer["/es.m4a"])
            assertEquals("Bearer stream-default", seenAuth["/fr.m4a"])
            assertEquals("https://fr.example/", seenReferer["/fr.m4a"])
            assertEquals(listOf("yes", "yes", "yes"), listOf("/en.m4a", "/es.m4a", "/fr.m4a").map { seenIntercepted[it] })

            // Cancelling all three proxy addresses makes subsequent requests return 404
            for (addr in wrappedAddresses) VideoProxyRouter.cancel(addr)
            for (addr in wrappedAddresses) {
                val code = client.newCall(Request.Builder().url(addr).build()).execute().use { it.code }
                assertEquals(404, code, "Cancelled audio proxy session must return 404 for $addr")
            }

            // Verify MpvPlayer.loadPlayer wraps and tracks all 3 audioTracks and cancels all 3 on release()
            val prevHeadless = MpvPlayer.headless
            MpvPlayer.headless = true
            val player = MpvPlayer()
            try {
                val ctx = com.lagradost.desktop.runtime.ContextImpl.create()
                player.loadPlayer(ctx, sameEpisode = false, link = link, data = null, startPosition = null, subtitles = emptySet(), subtitle = null, autoPlay = false)
                val audioField = MpvPlayer::class.java.getDeclaredField("playingAudioAddresses").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val tracked = audioField.get(player) as List<String>
                assertEquals(3, tracked.size, "MpvPlayer must track all 3 active audio proxy addresses")
                assertTrue(tracked.all { it.startsWith("http://127.0.0.1:") && it.contains("/m/") })
                player.release()
                for (addr in tracked) {
                    val code = client.newCall(Request.Builder().url(addr).build()).execute().use { it.code }
                    assertEquals(404, code, "MpvPlayer.release() must cancel every audio proxy session")
                }
            } finally {
                player.release()
                MpvPlayer.headless = prevHeadless
            }
        } finally {
            server.stop(0)
        }
    }

    // ---- AC2: HLS whole-file subtitles behind header auth, cookies, and VideoInterceptor ----

    @Test
    fun hlsWholeFileSubtitleFetchesWithStreamHeadersCookiesAndInterceptorAndCachesBySession() {
        val vtt1 = "WEBVTT\n\n00:00:02.000 --> 00:00:04.000\nSession One\n"
        val vtt2 = "WEBVTT\n\n00:00:05.000 --> 00:00:07.000\nSession Two\n"
        val server = startServer { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            val intercepted = ex.requestHeaders.getFirst("X-Sub-Intercept")
            val cookie = ex.requestHeaders.getFirst("Cookie")
            when (ex.requestURI.path) {
                "/master.m3u8" -> {
                    if (auth == null || intercepted != "ok") {
                        ex.sendResponseHeaders(403, -1); return@startServer
                    }
                    ex.responseHeaders.add("Set-Cookie", "sub_session=tok123; Path=/")
                    val body = """
                        #EXTM3U
                        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="en",URI="sub.m3u8"
                        #EXT-X-STREAM-INF:BANDWIDTH=1000000,SUBTITLES="subs"
                        video.m3u8
                    """.trimIndent().toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/sub.m3u8" -> {
                    if (auth == null || intercepted != "ok" || cookie?.contains("sub_session=tok123") != true) {
                        ex.sendResponseHeaders(403, -1); return@startServer
                    }
                    val body = "#EXTM3U\n#EXT-X-TARGETDURATION:99999\n#EXTINF:99999.0,\nwhole.vtt\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/whole.vtt" -> {
                    if (auth == null || intercepted != "ok" || cookie?.contains("sub_session=tok123") != true) {
                        ex.sendResponseHeaders(403, -1); return@startServer
                    }
                    val body = (if (auth == "Bearer one") vtt1 else vtt2).toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> {
                    val body = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val interceptor = Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Sub-Intercept", "ok").build())
            }
            val wrapped1 = HlsProxy.wrap("$base/master.m3u8", mapOf("Authorization" to "Bearer one"), interceptor = interceptor)
            URI(wrapped1).toURL().readText()
            val subs1 = HlsProxy.streamSubtitles(wrapped1)
            assertEquals(1, subs1.size)

            val player = MpvPlayer()
            val file1 = player.shiftedStreamSubtitle(subs1[0].url, wrapped1)
            assertNotNull(file1, "Whole-file subtitle should fetch using session headers, cookies, and interceptor")
            val text1 = File(file1).readText()
            assertTrue(text1.contains("Session One") && text1.contains("00:00:01.150 --> 00:00:03.150"), "Expected shifted VTT: $text1")

            // A second session with the exact same subtitle URL but different auth must not reuse session 1's cached file
            val wrapped2 = HlsProxy.wrap("$base/master.m3u8", mapOf("Authorization" to "Bearer two"), interceptor = interceptor)
            URI(wrapped2).toURL().readText()
            val subs2 = HlsProxy.streamSubtitles(wrapped2)
            assertEquals(1, subs2.size)
            assertEquals(subs1[0].url, subs2[0].url)

            val file2 = player.shiftedStreamSubtitle(subs2[0].url, wrapped2)
            assertNotNull(file2)
            assertNotEquals(file1, file2, "shiftedStreamSubs must be keyed by session and URL")
            val text2 = File(file2).readText()
            assertTrue(text2.contains("Session Two") && text2.contains("00:00:04.150 --> 00:00:06.150"), "Expected session 2 shifted VTT: $text2")

            // Unauthorized URL on an active session must be refused
            assertNull(HlsProxy.fetchSessionResource(wrapped1, "$base/unauthorized.vtt", 1024 * 1024))
        } finally {
            server.stop(0)
        }
    }

    // ---- AC3: HLS #EXT-X-SESSION-KEY intercepted rewrite & Set-Cookie forwarding to segments ----

    @Test
    fun hlsSessionKeyIsRewrittenThroughSegWithInterceptorAndCookiesForwardToSegments() {
        val keyIntercepted = AtomicInteger(0)
        val segCookieSeen = AtomicInteger(0)
        val server = startServer { ex ->
            when (ex.requestURI.path) {
                "/intercepted.m3u8" -> {
                    val body = """
                        #EXTM3U
                        #EXT-X-SESSION-KEY:METHOD=AES-128,URI="session.key"
                        #EXT-X-TARGETDURATION:10
                        #EXTINF:10.0,
                        seg0.ts
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/session.key" -> {
                    if (ex.requestHeaders.getFirst("X-Key-Intercept") != "applied") {
                        ex.sendResponseHeaders(403, -1); return@startServer
                    }
                    keyIntercepted.incrementAndGet()
                    val key = ByteArray(16) { 0x42 }
                    ex.sendResponseHeaders(200, key.size.toLong())
                    ex.responseBody.use { it.write(key) }
                }
                "/cookie.m3u8" -> {
                    ex.responseHeaders.add("Set-Cookie", "cdn_auth=xyz789; Path=/")
                    val body = """
                        #EXTM3U
                        #EXT-X-TARGETDURATION:10
                        #EXTINF:10.0,
                        c0.ts
                        #EXTINF:10.0,
                        c1.ts
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/c0.ts", "/c1.ts", "/seg0.ts" -> {
                    if (ex.requestURI.path.startsWith("/c")) {
                        if (ex.requestHeaders.getFirst("Cookie")?.contains("cdn_auth=xyz789") != true) {
                            ex.sendResponseHeaders(403, -1); return@startServer
                        }
                        segCookieSeen.incrementAndGet()
                    }
                    val ts = ByteArray(188 * 5) { i -> if (i % 188 == 0) 0x47 else 1 }
                    ex.sendResponseHeaders(200, ts.size.toLong())
                    ex.responseBody.use { it.write(ts) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val interceptor = Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Key-Intercept", "applied").build())
            }
            val wrappedKey = HlsProxy.wrap("$base/intercepted.m3u8", emptyMap(), interceptor = interceptor)
            val rewrittenKey = URI(wrappedKey).toURL().readText()
            val sessionKeyUri = Regex("""#EXT-X-SESSION-KEY:.*URI="([^"]+)"""").find(rewrittenKey)?.groupValues?.get(1)
            assertNotNull(sessionKeyUri, "Expected rewritten #EXT-X-SESSION-KEY URI in: $rewrittenKey")
            assertTrue(sessionKeyUri.contains("/seg?"), "Session key must route through /seg: $sessionKeyUri")
            val keyBytes = URI(sessionKeyUri).toURL().openStream().use { it.readBytes() }
            assertEquals(16, keyBytes.size)
            assertEquals(1, keyIntercepted.get(), "Session key fetch must pass through VideoInterceptor")

            // Non-intercepted playlist with Set-Cookie routes all segments through /seg and forwards cookies
            val wrappedCookie = HlsProxy.wrap("$base/cookie.m3u8", emptyMap())
            val rewrittenCookie = URI(wrappedCookie).toURL().readText()
            val segLines = rewrittenCookie.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
            assertEquals(2, segLines.size)
            assertTrue(segLines.all { it.contains("/seg?") }, "All segments must route through /seg when session holds CDN cookies: $segLines")
            for (seg in segLines) {
                val data = URI(seg).toURL().openStream().use { it.readBytes() }
                assertEquals(188 * 5, data.size)
            }
            assertTrue(segCookieSeen.get() >= 2, "CDN cookies must be forwarded to every segment fetch")
        } finally {
            server.stop(0)
        }
    }

    // ---- AC4: Static DASH <Initialization sourceURL="...">, absolute <BaseURL>, cookies, and SSRF ----

    @Test
    fun staticDashRewritesAbsoluteBaseUrlAndSourceUrlWithCookiesAndBlocksPrivateSourceUrl() {
        val cdnCookieSeen = AtomicInteger(0)
        val cdnHeaderSeen = AtomicInteger(0)
        val cdnServer = startServer { ex ->
            if (ex.requestHeaders.getFirst("X-Stream-Token") == "secret") cdnHeaderSeen.incrementAndGet()
            if (ex.requestHeaders.getFirst("Cookie")?.contains("dash_c=ok") == true) cdnCookieSeen.incrementAndGet()
            val body = "dash:${ex.requestURI.path}".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val cdnBase = "http://127.0.0.1:${cdnServer.address.port}/cdn/"
        val manifestServer = startServer { ex ->
            when (ex.requestURI.path) {
                "/static.mpd" -> {
                    ex.responseHeaders.add("Set-Cookie", "dash_c=ok; Path=/")
                    val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
 <Period id="1">
  <BaseURL>$cdnBase</BaseURL>
  <AdaptationSet mimeType="video/mp4">
   <SegmentBase>
    <Initialization sourceURL="${cdnBase}init.mp4"/>
   </SegmentBase>
   <Representation id="v1" bandwidth="1000000"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/evil-sourceurl.mpd" -> {
                    val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
 <Period id="1">
  <AdaptationSet mimeType="video/mp4">
   <SegmentBase>
    <Initialization sourceURL="http://169.254.169.254/latest/init.mp4"/>
   </SegmentBase>
   <Representation id="v1" bandwidth="1000000"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val client = OkHttpClient()
            val wrapped = DashProxy.wrap(
                "http://127.0.0.1:${manifestServer.address.port}/static.mpd",
                mapOf("X-Stream-Token" to "secret"),
            )
            val xml = client.newCall(Request.Builder().url(wrapped).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.string()
            }
            assertTrue(xml.contains("<BaseURL>b0/</BaseURL>"), "Static manifest absolute BaseURL must be rewritten: $xml")
            assertFalse(xml.contains(cdnBase), "Raw CDN URL must not leak in static manifest: $xml")
            val sourceUrl = Regex("""sourceURL="([^"]+)"""").find(xml)?.groupValues?.get(1)
            assertNotNull(sourceUrl, "Expected rewritten sourceURL in: $xml")
            assertTrue(sourceUrl.startsWith("/d/") && sourceUrl.endsWith("/init.mp4"), "sourceURL should route via DashProxy: $sourceUrl")

            val proxyOrigin = wrapped.substringBefore("/d/")
            client.newCall(Request.Builder().url(proxyOrigin + sourceUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("dash:/cdn/init.mp4", r.body.string())
            }
            assertEquals(1, cdnHeaderSeen.get(), "Proxy headers must be sent on sourceURL fetch")
            assertEquals(1, cdnCookieSeen.get(), "Session cookies must be sent on sourceURL fetch")

            // Private-network sourceURL must be rejected with HTTP 403
            val evilWrapped = DashProxy.wrap("http://127.0.0.1:${manifestServer.address.port}/evil-sourceurl.mpd", emptyMap())
            val evilCode = client.newCall(Request.Builder().url(evilWrapped).build()).execute().use { it.code }
            assertEquals(403, evilCode, "Private-network Initialization sourceURL must be rejected with 403")

            // Verify MpvPlayer.setPreferredAudioTrack treats an inferred-type .mpd link as DASH
            val prevHeadless = MpvPlayer.headless
            MpvPlayer.headless = true
            val player = MpvPlayer()
            try {
                val inferredDashLink = runBlocking {
                    newExtractorLink("test", "InferredDash", "https://cdn.example.invalid/stream.mpd", ExtractorLinkType.VIDEO)
                }
                MpvPlayer::class.java.getDeclaredField("currentLink").apply { isAccessible = true }.set(player, inferredDashLink)
                MpvPlayer::class.java.getDeclaredField("currentContext").apply { isAccessible = true }.set(player, com.lagradost.desktop.runtime.ContextImpl.create())
                MpvPlayer::class.java.getDeclaredField("fileLoaded").apply { isAccessible = true }.setBoolean(player, true)
                player.setPreferredAudioTrack(null, "2", null)
                val dashAudioField = MpvPlayer::class.java.getDeclaredField("dashAudio").apply { isAccessible = true }
                assertEquals(inferredDashLink.url to "2", dashAudioField.get(player), "Inferred DASH link must use DASH track-switch path")
            } finally {
                player.release()
                MpvPlayer.headless = prevHeadless
            }
        } finally {
            manifestServer.stop(0)
            cdnServer.stop(0)
        }
    }

    // ---- AC5: ClearKeyLicense header separation, guarded VideoInterceptor, TTL expiry, and invalidate ----

    @Test
    fun clearKeySeparatesManifestAndLicenseHeadersAppliesGuardedInterceptorAndExpiresOrInvalidatesCache() {
        val kidHex = "c94a85da7e44563f8f3a687b5bef641c"
        val keyHex = "445450834250887830adbde7c75caa2b"
        val b64 = { hex: String ->
            java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        }
        var manifestSawLicenseParam: String? = null
        var manifestSawIntercept: String? = null
        var licenseSawLicenseParam: String? = null
        var licenseSawIntercept: String? = null

        val server = startServer { ex ->
            when (ex.requestURI.path) {
                "/channel.mpd" -> {
                    manifestSawLicenseParam = ex.requestHeaders.getFirst("X-Key-Param")
                    manifestSawIntercept = ex.requestHeaders.getFirst("X-Ext-Intercept")
                    val body = """<MPD><ContentProtection cenc:default_KID="C94A85DA-7E44-563F-8F3A-687B5BEF641C"/></MPD>""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/license" -> {
                    licenseSawLicenseParam = ex.requestHeaders.getFirst("X-Key-Param")
                    licenseSawIntercept = ex.requestHeaders.getFirst("X-Ext-Intercept")
                    val body = """{"keys":[{"kty":"oct","k":"${b64(keyHex)}","kid":"${b64(kidHex)}"}],"type":"temporary"}""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val interceptor = Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Ext-Intercept", "yes").build())
            }
            val keys = ClearKeyLicense.fetch(
                licenseUrl = "$base/license",
                manifestUrl = "$base/channel.mpd",
                manifestHeaders = mapOf("Referer" to "https://watch.example/"),
                licenseHeaders = mapOf("Referer" to "https://watch.example/", "X-Key-Param" to "lic-only"),
                interceptor = interceptor,
                client = OkHttpClient(),
            )
            assertEquals(listOf(kidHex to keyHex), keys)
            assertNull(manifestSawLicenseParam, "keyRequestParameters must NEVER be sent to the manifest URL")
            assertEquals("lic-only", licenseSawLicenseParam, "keyRequestParameters must be sent to the license URL")
            assertEquals("yes", manifestSawIntercept, "VideoInterceptor must run on manifest fetch")
            assertEquals("yes", licenseSawIntercept, "VideoInterceptor must run on license fetch")

            // GuardAppInterceptor must still block an interceptor that tries to rewrite the URL to a private IP
            val evilInterceptor = Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().url("http://169.254.169.254/latest/meta-data/").build())
            }
            val blockedKeys = ClearKeyLicense.fetch(
                licenseUrl = "$base/license",
                manifestUrl = "$base/channel.mpd",
                manifestHeaders = emptyMap(),
                licenseHeaders = emptyMap(),
                interceptor = evilInterceptor,
                client = OkHttpClient(),
            )
            assertTrue(blockedKeys.isEmpty(), "GuardAppInterceptor must run after VideoInterceptor and block private-network rewrites")

            // TTL expiry, invalidate(), and bounded cache eviction
            val clock = AtomicLong(1_000_000L)
            ClearKeyLicense.nowMs = { clock.get() }
            ClearKeyLicense.cacheTtlMs = 5_000L
            ClearKeyLicense.remember("$base/license", keys)
            assertEquals(keys, ClearKeyLicense.cached("$base/license"))

            clock.addAndGet(5_000L)
            assertNull(ClearKeyLicense.cached("$base/license"), "Cached keys must expire after TTL")

            ClearKeyLicense.remember("$base/license", keys)
            assertNotNull(ClearKeyLicense.cached("$base/license"))
            ClearKeyLicense.invalidate("$base/license")
            assertNull(ClearKeyLicense.cached("$base/license"), "invalidate() must evict cached keys")

            for (i in 0 until ClearKeyLicense.MAX_CACHE_ENTRIES + 10) {
                ClearKeyLicense.remember("https://lic.example/$i", keys)
            }
            assertNull(ClearKeyLicense.cached("https://lic.example/0"), "Oldest entries must be evicted when cache exceeds MAX_CACHE_ENTRIES")
            assertNotNull(ClearKeyLicense.cached("https://lic.example/${ClearKeyLicense.MAX_CACHE_ENTRIES + 9}"))
        } finally {
            server.stop(0)
        }
    }

    // ---- AC6: Case-insensitive inferTypeFromUrl & RangeProxy extensionless manifest relative resolution + SSRF ----

    @Test
    fun inferTypeFromUrlMatchesExtensionsCaseInsensitively() = runBlocking {
        val hls = newExtractorLink("s", "n", "https://cdn.example/PLAYLIST.M3U8?tok=1", INFER_TYPE)
        val dash = newExtractorLink("s", "n", "https://cdn.example/MANIFEST.MPD?tok=1", INFER_TYPE)
        val torrent = newExtractorLink("s", "n", "https://cdn.example/FILE.TORRENT", INFER_TYPE)
        val magnet = newExtractorLink("s", "n", "MAGNET:?xt=urn:btih:1234", INFER_TYPE)
        assertEquals(ExtractorLinkType.M3U8, hls.type)
        assertEquals(ExtractorLinkType.DASH, dash.type)
        assertEquals(ExtractorLinkType.TORRENT, torrent.type)
        assertEquals(ExtractorLinkType.MAGNET, magnet.type)
    }

    @Test
    fun rangeProxySniffsExtensionlessManifestResolvesRelativeSegmentsAndBlocksPrivatePaths() {
        val rootHits = AtomicInteger(0)
        val segHits = AtomicInteger(0)
        var segQuerySeen: String? = null
        var segInterceptSeen: String? = null

        val server = startServer { ex ->
            when (ex.requestURI.path) {
                "/api/stream/123" -> {
                    ex.responseHeaders.add("Location", "/edge/live/master")
                    ex.sendResponseHeaders(302, -1)
                }
                "/edge/live/master" -> {
                    rootHits.incrementAndGet()
                    val body = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg0.ts?sig=abc\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/edge/live/seg0.ts" -> {
                    segHits.incrementAndGet()
                    segQuerySeen = ex.requestURI.rawQuery
                    segInterceptSeen = ex.requestHeaders.getFirst("X-Range-Intercept")
                    val body = "segment-data".toByteArray()
                    ex.responseHeaders.add("Content-Type", "video/mp2t")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/edge/live/redirect-private" -> {
                    ex.responseHeaders.add("Location", "http://169.254.169.254/latest/meta-data/")
                    ex.sendResponseHeaders(302, -1)
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val interceptor = Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Range-Intercept", "yes").build())
            }
            val wrapped = RangeProxy.wrap("$base/api/stream/123", emptyMap(), interceptor = interceptor)
            val client = OkHttpClient()

            // 1. Fetch root extensionless manifest -> sniffed as M3U8 with apple.mpegurl Content-Type
            client.newCall(Request.Builder().url(wrapped).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("application/vnd.apple.mpegurl", r.header("Content-Type"))
                assertTrue(r.body.string().startsWith("#EXTM3U"))
            }
            assertEquals(ExtractorLinkType.M3U8, RangeProxy.detectedType(wrapped))
            val rootHitsAfterMaster = rootHits.get()

            // 2. Fetch relative segment with query -> resolves against redirected /edge/live/ directory, NOT re-fetching root
            val proxyBase = wrapped.substringBeforeLast('/') + "/"
            client.newCall(Request.Builder().url("${proxyBase}seg0.ts?sig=abc").build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("segment-data", r.body.string())
            }
            assertEquals(1, segHits.get(), "Relative segment must be resolved against redirected upstream base directory")
            assertEquals(rootHitsAfterMaster, rootHits.get(), "Relative segment request must NOT re-fetch entry.url")
            assertEquals("sig=abc", segQuerySeen, "Query parameters must be preserved on relative requests")
            assertEquals("yes", segInterceptSeen, "VideoInterceptor must run on relative RangeProxy requests")

            // 3. Relative path resolving to a private/loopback host (protocol-relative or redirect) must return HTTP 403
            val blockedCode1 = client.newCall(Request.Builder().url("${proxyBase}//169.254.169.254/latest/meta-data/").build()).execute().use { it.code }
            assertEquals(403, blockedCode1, "Protocol-relative private IP path must be blocked with 403")
            val blockedCode2 = client.newCall(Request.Builder().url("${proxyBase}//localhost:8080/secret").build()).execute().use { it.code }
            assertEquals(403, blockedCode2, "Protocol-relative localhost path must be blocked with 403")
            val blockedCode3 = client.newCall(Request.Builder().url("${proxyBase}redirect-private").build()).execute().use { it.code }
            assertEquals(403, blockedCode3, "Relative path redirecting to private IP must be blocked with 403")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun extractorLinkPlayListPlaysInMpvAndExternalPlayersAndBlocksDisallowedItems() {
        val seenHeaders = ConcurrentHashMap<String, String?>()
        val server = startServer { ex ->
            seenHeaders[ex.requestURI.path] = ex.requestHeaders.getFirst("X-Pl-Auth")
            val body = "seg:${ex.requestURI.path}".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            PrivateNetworkGuard.testAllowedHosts = emptySet()

            val emptyPlaylist = com.lagradost.cloudstream3.utils.ExtractorLinkPlayList(
                source = "test",
                name = "Empty",
                playlist = emptyList(),
                referer = "",
                quality = 720,
                type = ExtractorLinkType.VIDEO,
            )
            val privateItemPlaylist = com.lagradost.cloudstream3.utils.ExtractorLinkPlayList(
                source = "test",
                name = "PrivateItem",
                playlist = listOf(
                    com.lagradost.cloudstream3.utils.PlayListItem("https://cdn.example.com/a.ts", 5_000_000L),
                    com.lagradost.cloudstream3.utils.PlayListItem("http://127.0.0.1:${server.address.port}/b.ts", 5_000_000L),
                ),
                referer = "",
                quality = 720,
                type = ExtractorLinkType.VIDEO,
            )

            assertFalse(VideoProxyRouter.isAllowedLink(emptyPlaylist))
            assertFalse(VideoProxyRouter.isAllowedLink(privateItemPlaylist))
            assertFalse(ExternalPlayers.mpvCanPlay(emptyPlaylist))
            assertFalse(ExternalPlayers.vlcCanPlay(privateItemPlaylist))
            assertFalse(ExternalPlayers.energyCanPlay(privateItemPlaylist))

            // MpvPlayer rejects empty and disallowed playlists with PlaybackException("Blocked disallowed playback URL")
            val prevHeadless = MpvPlayer.headless
            MpvPlayer.headless = true
            val player = MpvPlayer()
            val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
            val errorLatch = java.util.concurrent.CountDownLatch(2)
            player.initCallbacks(
                eventHandler = { event ->
                    if (event is com.lagradost.cloudstream3.ui.player.ErrorEvent) {
                        errors.add(event.error.message.orEmpty())
                        errorLatch.countDown()
                    }
                },
                requestedListeningPercentages = null,
            )
            try {
                val ctx = com.lagradost.desktop.runtime.ContextImpl.create()
                // A session releases its previous core before validating links for the next episode.
                player.release()
                player.loadPlayer(ctx, false, emptyPlaylist, null, null, emptySet(), null, false)
                player.loadPlayer(ctx, false, privateItemPlaylist, null, null, emptySet(), null, false)
                assertTrue(errorLatch.await(5, java.util.concurrent.TimeUnit.SECONDS), "Timed out waiting for ErrorEvent callbacks: $errors")
                assertEquals(listOf("Blocked disallowed playback URL", "Blocked disallowed playback URL"), errors)

                // Valid playlist works in MpvPlayer and ExternalPlayers
                PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
                val validPlaylist = com.lagradost.cloudstream3.utils.ExtractorLinkPlayList(
                    source = "test",
                    name = "ValidPlaylist",
                    playlist = listOf(
                        com.lagradost.cloudstream3.utils.PlayListItem("$base/part1.ts", 5_000_000L),
                        com.lagradost.cloudstream3.utils.PlayListItem("$base/part2.ts", 7_000_000L),
                    ),
                    referer = "https://site.example/",
                    quality = 1080,
                    headers = mapOf("X-Pl-Auth" to "secret-pl"),
                    type = ExtractorLinkType.VIDEO,
                )
                assertTrue(ExternalPlayers.mpvCanPlay(validPlaylist))
                assertTrue(ExternalPlayers.vlcCanPlay(validPlaylist))
                assertTrue(ExternalPlayers.energyCanPlay(validPlaylist))

                val mpvCmd = ExternalPlayers.mpvCommand(File("/usr/bin/mpv"), validPlaylist, "Ep 1")
                val mpvTarget = mpvCmd.last()
                assertTrue(mpvTarget.contains("/gen/"), "External mpv must receive /gen/ playlist: $mpvTarget")
                val client = OkHttpClient()
                val m3u8 = client.newCall(Request.Builder().url(mpvTarget).build()).execute().use { it.body.string() }
                assertTrue(m3u8.contains("#EXT-X-DISCONTINUITY"), m3u8)
                val segs = m3u8.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
                assertEquals(2, segs.size)
                for (seg in segs) {
                    client.newCall(Request.Builder().url(seg).build()).execute().use { assertEquals(200, it.code) }
                }
                assertEquals("secret-pl", seenHeaders["/part1.ts"])
                assertEquals("secret-pl", seenHeaders["/part2.ts"])
                VideoProxyRouter.cancel(mpvTarget)

                // MpvPlayer wraps and cancels playlist session on release()
                player.loadPlayer(ctx, false, validPlaylist, null, null, emptySet(), null, false)
                val addrField = MpvPlayer::class.java.getDeclaredField("playingAddress").apply { isAccessible = true }
                val playing = addrField.get(player) as? String
                assertNotNull(playing)
                assertTrue(playing.contains("/gen/"), "MpvPlayer must route ExtractorLinkPlayList through HlsProxy.serve: $playing")
                player.release()
                val afterReleaseCode = client.newCall(Request.Builder().url(playing).build()).execute().use { it.code }
                assertEquals(404, afterReleaseCode, "MpvPlayer.release() must cancel synthesized playlist session")
            } finally {
                player.release()
                MpvPlayer.headless = prevHeadless
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun mpvPlayerDetectsExtensionlessHlsFromRangeProxyAndForcedTypeRoutesToHlsOrDashProxy() {
        val server = startServer { ex ->
            val m3u8 = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.responseHeaders.add("Content-Range", "bytes 0-${m3u8.lastIndex}/${m3u8.size}")
            ex.sendResponseHeaders(206, m3u8.size.toLong())
            ex.responseBody.use { it.write(m3u8) }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        val prevHeadless = MpvPlayer.headless
        MpvPlayer.headless = true
        val player = MpvPlayer()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val link = runBlocking {
                newExtractorLink("test", "Extensionless", "$base/stream/42", ExtractorLinkType.VIDEO)
            }
            val rangeUrl = RangeProxy.wrap(link.url, emptyMap())
            OkHttpClient().newCall(Request.Builder().url(rangeUrl).head().build()).execute().use {
                assertEquals(200, it.code)
            }
            assertEquals(ExtractorLinkType.M3U8, RangeProxy.detectedType(rangeUrl))

            MpvPlayer::class.java.getDeclaredField("playingAddress").apply { isAccessible = true }.set(player, rangeUrl)
            val isHlsMethod = MpvPlayer::class.java.getDeclaredMethod("isHls", com.lagradost.cloudstream3.utils.ExtractorLink::class.java).apply { isAccessible = true }
            assertTrue(isHlsMethod.invoke(player, link) as Boolean, "MpvPlayer.isHls must return true when RangeProxy detected M3U8")

            // Forced escalation routes extensionless link to HlsProxy or DashProxy
            val hlsEscalated = VideoProxyRouter.wrap(link, forcedType = ExtractorLinkType.M3U8)
            assertTrue(hlsEscalated.contains("/pl?"), "Escalated M3U8 must route through HlsProxy: $hlsEscalated")
            val dashEscalated = VideoProxyRouter.wrap(link, forcedType = ExtractorLinkType.DASH)
            assertTrue(dashEscalated.contains("/d/"), "Escalated DASH must route through DashProxy: $dashEscalated")
        } finally {
            player.release()
            MpvPlayer.headless = prevHeadless
            server.stop(0)
        }
    }
}
