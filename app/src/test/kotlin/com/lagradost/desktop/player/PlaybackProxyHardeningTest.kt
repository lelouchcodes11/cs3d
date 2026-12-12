package com.lagradost.desktop.player

import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackProxyHardeningTest {
    private var prevAllowedHosts: Set<String> = emptySet()
    private var prevDataDir: File? = null
    private lateinit var tempDataDir: File

    @BeforeTest
    fun setUp() {
        prevAllowedHosts = PrivateNetworkGuard.testAllowedHosts
        prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("proxy-hardening-test").toFile()
        AndroidRuntime.init(tempDataDir)
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(android.app.Application())
        }
        ClearKeyLicense.clearCache()
    }

    @AfterTest
    fun tearDown() {
        PrivateNetworkGuard.testAllowedHosts = prevAllowedHosts
        HlsProxy.cancelAll()
        DashProxy.cancelAll()
        RangeProxy.cancelAll()
        ClearKeyLicense.clearCache()
        prevDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir.deleteRecursively()
    }

    private fun startServer(handler: (HttpExchange) -> Unit): HttpServer =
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

    // ---- AC1: Bare '%' escaping, RFC 3986 query-only refs, and SSRF/malformed blocking ----

    @Test
    fun hlsProxyEscapesBarePercentsResolvesQueryOnlyRefsAndBlocksPrivateOrMalformedUrls() {
        // Bare '%' in path and query escapes to %25 while preserving valid %XX escapes
        val escaped = HlsProxy.requireAllowedUrl("https://cdn.example.com/100%off/video%20test.ts?q=50%&tail=%")
        assertEquals("https://cdn.example.com/100%25off/video%20test.ts?q=50%25&tail=%25", escaped)

        // RFC 3986: query-only reference preserves the base path segment (unlike java.net.URI.resolve)
        val queryOnly = HlsProxy.resolve("https://cdn.example.com/a/b/master.m3u8?old=1", "?token=abc&pct=50%")
        assertEquals("https://cdn.example.com/a/b/master.m3u8?token=abc&pct=50%25", queryOnly)

        // End-to-end playlist rewrite with bare '%' and query-only ref
        val server = startServer { ex ->
            val body = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:6
                #EXTINF:6.0,
                seg-100%pure.ts?sig=50%
                #EXTINF:6.0,
                ?chunk=2&rate=100%
                #EXT-X-ENDLIST
            """.trimIndent().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val wrapped = HlsProxy.wrap("$base/stream/play.m3u8", emptyMap())
            val rewritten = URI(wrapped).toURL().readText()
            assertTrue(rewritten.contains("seg-100%25pure.ts?sig=50%25") || rewritten.contains("seg-100%2525pure.ts"), rewritten)
            assertTrue(rewritten.contains("$base/stream/play.m3u8?chunk=2&rate=100%25"), rewritten)
        } finally {
            server.stop(0)
        }

        // Private-network and malformed non-HTTP URLs must still throw PrivateNetworkBlockedException
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        for (blocked in listOf(
            "http://127.0.0.1/secret.m3u8",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/internal.ts",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "not a valid url",
            "http://",
        )) {
            assertFailsWith<PrivateNetworkBlockedException>("Expected block for $blocked") {
                HlsProxy.requireAllowedUrl(blocked)
            }
        }
    }

    // ---- AC2: Disguised #EXT-X-MAP init segments route through /seg and strip fake headers ----

    @Test
    fun disguisedExtXMapInitSegmentRoutesThroughSegAndStripsFakeHeaderBeforeFtyp() {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(56) { 0x11 }
        val ftypBox = byteArrayOf(0x00, 0x00, 0x00, 0x18) + "ftypisom".toByteArray() + ByteArray(12) { 0x00 }
        val moovBox = byteArrayOf(0x00, 0x00, 0x00, 0x10) + "moov".toByteArray() + ByteArray(8) { 0x22 }
        val disguisedInit = fakePng + ftypBox + moovBox
        val fakeScript = "/* fake js */".toByteArray()
        val moofBox = byteArrayOf(0x00, 0x00, 0x00, 0x18) + "moof".toByteArray() + ByteArray(16) { 0x33 }
        val disguisedSeg = fakeScript + moofBox

        val server = startServer { ex ->
            when (ex.requestURI.path) {
                "/disguised.m3u8" -> {
                    val m3u8 = """
                        #EXTM3U
                        #EXT-X-VERSION:7
                        #EXT-X-TARGETDURATION:6
                        #EXT-X-MAP:URI="init.png"
                        #EXTINF:6.0,
                        seg-0.js
                        #EXTINF:6.0,
                        seg-1.js
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                    ex.sendResponseHeaders(200, m3u8.size.toLong())
                    ex.responseBody.use { it.write(m3u8) }
                }
                "/init.png" -> {
                    ex.sendResponseHeaders(200, disguisedInit.size.toLong())
                    ex.responseBody.use { it.write(disguisedInit) }
                }
                "/seg-0.js", "/seg-1.js" -> {
                    ex.sendResponseHeaders(200, disguisedSeg.size.toLong())
                    ex.responseBody.use { it.write(disguisedSeg) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val wrapped = HlsProxy.wrap("$base/disguised.m3u8", emptyMap())
            val playlist = URI(wrapped).toURL().readText()
            val mapLine = playlist.lineSequence().first { it.startsWith("#EXT-X-MAP:") }
            val initProxyUrl = Regex("""URI="([^"]+)"""").find(mapLine)!!.groupValues[1]
            assertTrue(initProxyUrl.contains("/seg?h="), "Disguised #EXT-X-MAP must route through /seg: $initProxyUrl")

            val client = OkHttpClient()
            val initBytes = client.newCall(Request.Builder().url(initProxyUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.bytes()
            }
            assertEquals(ftypBox.size + moovBox.size, initBytes.size, "Fake PNG header before ftyp must be stripped")
            assertEquals("ftyp", String(initBytes, 4, 4, Charsets.US_ASCII))
        } finally {
            server.stop(0)
        }
    }

    // ---- AC3: HlsProxy.wrap(proxyMedia = true) routes segments, EXT-X-MAP, EXT-X-KEY with headers ----

    @Test
    fun proxyMediaRoutesSegmentsMapAndKeyThroughSegWithUpstreamHeadersWhilePlainStaysUnproxied() {
        val seenAuth = ConcurrentHashMap<String, String>()
        val seenReferer = ConcurrentHashMap<String, String>()
        val server = startServer { ex ->
            val path = ex.requestURI.path
            seenAuth[path] = ex.requestHeaders.getFirst("Authorization").orEmpty()
            seenReferer[path] = ex.requestHeaders.getFirst("Referer").orEmpty()
            val body = when (path) {
                "/media.m3u8" -> """
                    #EXTM3U
                    #EXT-X-VERSION:7
                    #EXT-X-TARGETDURATION:6
                    #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
                    #EXT-X-MAP:URI="init.mp4"
                    #EXTINF:6.0,
                    seg-0.m4s
                    #EXTINF:6.0,
                    seg-1.m4s
                    #EXT-X-ENDLIST
                """.trimIndent().toByteArray()
                "/enc.key" -> ByteArray(16) { it.toByte() }
                else -> "payload:$path".toByteArray()
            }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        val prevNoPrefetch = System.getProperty("cloudstream.noprefetch")
        System.setProperty("cloudstream.noprefetch", "1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = OkHttpClient()

            // Plain in-app HLS (proxyMedia = false) leaves segments, EXT-X-MAP, and EXT-X-KEY unproxied
            val plainWrapped = HlsProxy.wrap("$base/media.m3u8", mapOf("Authorization" to "Bearer plain"))
            val plainPlaylist = client.newCall(Request.Builder().url(plainWrapped).build()).execute().use { it.body.string() }
            assertTrue(plainPlaylist.contains("""URI="$base/enc.key""""), plainPlaylist)
            assertTrue(plainPlaylist.contains("""URI="$base/init.mp4""""), plainPlaylist)
            assertTrue(plainPlaylist.lineSequence().any { it == "$base/seg-0.m4s" }, plainPlaylist)
            assertTrue(plainPlaylist.lineSequence().any { it == "$base/seg-1.m4s" }, plainPlaylist)

            // proxyMedia = true routes EXT-X-KEY, EXT-X-MAP, and every segment through /seg with headers
            val proxiedWrapped = HlsProxy.wrap(
                url = "$base/media.m3u8",
                headers = mapOf("Authorization" to "Bearer ext-token", "Referer" to "https://ref.example/"),
                proxyMedia = true,
            )
            val proxiedPlaylist = client.newCall(Request.Builder().url(proxiedWrapped).build()).execute().use { it.body.string() }
            val keyUrl = Regex("""#EXT-X-KEY:.*URI="([^"]+)"""").find(proxiedPlaylist)!!.groupValues[1]
            val mapUrl = Regex("""#EXT-X-MAP:.*URI="([^"]+)"""").find(proxiedPlaylist)!!.groupValues[1]
            val segUrls = proxiedPlaylist.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
            assertTrue(keyUrl.contains("/seg?h="), "EXT-X-KEY must route through /seg: $keyUrl")
            assertTrue(mapUrl.contains("/seg?h="), "EXT-X-MAP must route through /seg: $mapUrl")
            assertEquals(2, segUrls.size)
            assertTrue(segUrls.all { it.contains("/seg?h=") }, "All segments must route through /seg: $segUrls")

            for (u in listOf(keyUrl, mapUrl) + segUrls) {
                client.newCall(Request.Builder().url(u).build()).execute().use { r ->
                    assertEquals(200, r.code, "Failed fetching proxied $u")
                }
            }
            for (p in listOf("/enc.key", "/init.mp4", "/seg-0.m4s", "/seg-1.m4s")) {
                assertEquals("Bearer ext-token", seenAuth[p], "Missing Authorization on $p")
                assertEquals("https://ref.example/", seenReferer[p], "Missing Referer on $p")
            }

            // ExternalPlayers VLC and VideoProxyRouter.wrapAudioTrack enable proxyMedia for custom headers
            val link = runBlocking {
                newExtractorLink("test", "VlcHls", "$base/media.m3u8", ExtractorLinkType.M3U8) {
                    headers = mapOf("Authorization" to "Bearer vlc-token", "Referer" to "https://vlc.example/")
                    audioTracks = listOf(
                        newAudioFile("$base/media.m3u8") {
                            headers = mapOf("Authorization" to "Bearer audio-token")
                        },
                    )
                }
            }
            val vlcCmd = ExternalPlayers.vlcCommand(File("/usr/bin/vlc"), link, "Ep 1", interceptor = null)
            val vlcAddr = vlcCmd.last()
            assertTrue(vlcAddr.contains("/pl?"), "VLC must wrap header-protected HLS: $vlcAddr")
            val vlcPlaylist = client.newCall(Request.Builder().url(vlcAddr).build()).execute().use { it.body.string() }
            val vlcSeg = vlcPlaylist.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }
            assertTrue(vlcSeg.contains("/seg?h="), "VLC HLS segments must route through /seg: $vlcSeg")
            client.newCall(Request.Builder().url(vlcSeg).build()).execute().use { assertEquals(200, it.code) }
            assertEquals("Bearer vlc-token", seenAuth["/seg-0.m4s"])

            val audioWrapped = VideoProxyRouter.wrapAudioTrack(link, link.audioTracks.first(), interceptor = null)
            assertTrue(audioWrapped.contains("/pl?"), "HLS audio track must wrap in HlsProxy: $audioWrapped")
            val audioPlaylist = client.newCall(Request.Builder().url(audioWrapped).build()).execute().use { it.body.string() }
            val audioSeg = audioPlaylist.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }
            assertTrue(audioSeg.contains("/seg?h="), "Per-track HLS audio segments must route through /seg: $audioSeg")
            client.newCall(Request.Builder().url(audioSeg).build()).execute().use { assertEquals(200, it.code) }
            assertEquals("Bearer audio-token", seenAuth["/seg-0.m4s"])
        } finally {
            if (prevNoPrefetch == null) System.clearProperty("cloudstream.noprefetch") else System.setProperty("cloudstream.noprefetch", prevNoPrefetch)
            server.stop(0)
        }
    }

    // ---- AC4: Pre-routing manifest probing across MpvPlayer, MpvRecorder, ExternalPlayers, wrapAudioTrack, and ClearKey ----

    @Test
    fun videoProxyRouterProbesExtensionlessHlsAndDashAcrossPlayerRecorderExternalAndAudioTracks() {
        val kidHex = "00112233445566778899aabbccddeeff"
        val keyHex = "0123456789abcdef0123456789abcdef"
        val kidUuid = "00112233-4455-6677-8899-aabbccddeeff"
        val kidB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(kidHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        val keyB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(keyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

        val licenseBody = AtomicReference<String>("")
        val licenseHits = AtomicInteger(0)
        val probeRanges = ConcurrentHashMap<String, String?>()

        val hlsManifest = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
        val dashManifest = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013" type="dynamic" minimumUpdatePeriod="PT5S">
 <Period>
  <AdaptationSet mimeType="video/mp4">
   <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="$kidUuid"/>
   <Representation id="v1" bandwidth="1000000" height="720">
    <SegmentTemplate timescale="1000" initialization="init.mp4" media="seg_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>"""

        val server = startServer { ex ->
            val path = ex.requestURI.path
            ex.requestHeaders.getFirst("Range")?.let { probeRanges[path] = it }
            when (path) {
                "/extless-hls", "/extless-audio-hls" -> {
                    val bytes = hlsManifest.toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                "/extless-dash", "/extless-audio-dash" -> {
                    val bytes = dashManifest.toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                "/license" -> {
                    licenseHits.incrementAndGet()
                    licenseBody.set(ex.requestBody.readBytes().toString(Charsets.UTF_8))
                    val json = """{"keys":[{"kty":"oct","kid":"$kidB64","k":"$keyB64"}]}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, json.size.toLong())
                    ex.responseBody.use { it.write(json) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        // First verify private-network probe targets are blocked fail-closed when not allowlisted
        PrivateNetworkGuard.testAllowedHosts = emptySet()
        assertNull(VideoProxyRouter.probeManifestType("http://127.0.0.1:${server.address.port}/extless-hls"))
        assertTrue(probeRanges.isEmpty(), "Disallowed probe target must never be contacted")

        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        val prevHeadless = MpvPlayer.headless
        MpvPlayer.headless = true
        val player = MpvPlayer()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val hlsLink = runBlocking {
                newExtractorLink("test", "ExtlessHLS", "$base/extless-hls", ExtractorLinkType.VIDEO) {
                    audioTracks = listOf(
                        newAudioFile("$base/extless-audio-hls"),
                        newAudioFile("$base/extless-audio-dash"),
                    )
                }
            }
            val dashDrmLink = runBlocking {
                newDrmExtractorLink(
                    "test",
                    "ExtlessClearKeyDash",
                    "$base/extless-dash",
                    ExtractorLinkType.VIDEO,
                    CLEARKEY_DRM_UUID,
                ) {
                    this.key = ""
                    this.kid = null // must be extracted from probed DASH manifest!
                    this.licenseUrl = "$base/license?t=${System.nanoTime()}"
                }
            }

            // 1. Direct probe uses Range: bytes=0-511 and classifies both types
            assertEquals(ExtractorLinkType.M3U8, VideoProxyRouter.probeManifestType(hlsLink))
            assertEquals(ExtractorLinkType.DASH, VideoProxyRouter.probeManifestType(dashDrmLink))
            assertEquals("bytes=0-511", probeRanges["/extless-hls"])
            assertEquals("bytes=0-511", probeRanges["/extless-dash"])

            // 2. wrapAudioTrack probes extensionless HLS and DASH audio tracks even without custom headers
            val wrappedAudioHls = VideoProxyRouter.wrapAudioTrack(hlsLink, hlsLink.audioTracks[0], interceptor = null)
            val wrappedAudioDash = VideoProxyRouter.wrapAudioTrack(hlsLink, hlsLink.audioTracks[1], interceptor = null)
            assertTrue(wrappedAudioHls.contains("/pl?"), "Extensionless HLS audio must route to HlsProxy: $wrappedAudioHls")
            assertTrue(wrappedAudioDash.contains("/d/"), "Extensionless DASH audio must route to DashProxy: $wrappedAudioDash")

            // 3. ExternalPlayers routes extensionless HLS/DASH to matching proxies
            val mpvCmd = ExternalPlayers.mpvCommand(File("/usr/bin/mpv"), hlsLink, "Extless", interceptor = null)
            assertTrue(mpvCmd.last().contains("/pl?"), "External mpv must route extensionless HLS to HlsProxy: ${mpvCmd.last()}")
            val vlcCmd = ExternalPlayers.vlcCommand(File("/usr/bin/vlc"), hlsLink, "Extless", interceptor = null)
            assertTrue(vlcCmd.last().contains("/pl?"), "External VLC must route extensionless HLS to HlsProxy: ${vlcCmd.last()}")

            // 4. MpvRecorder probes extensionless ClearKey DASH, fetches license using manifest KID, and enables proxyDecrypt on Linux
            val recPrep = MpvRecorder.prepareRecording(dashDrmLink, isWindows = false)
            assertNull(recPrep.error, "Unexpected recorder error: ${recPrep.error}")
            assertTrue(licenseHits.get() >= 1, "Extensionless DASH ClearKey must fetch license")
            assertTrue(licenseBody.get().contains(kidB64), "License request must include KID extracted from probed DASH manifest: ${licenseBody.get()}")
            assertTrue(recPrep.proxied?.contains("/d/") == true, "Extensionless DASH recording must route to DashProxy: ${recPrep.proxied}")
            assertFalse(recPrep.demuxerLavfOptions.orEmpty().contains("decryption_key"), "Linux proxyDecrypt must omit decryption_key*: ${recPrep.demuxerLavfOptions}")

            // 5. MpvPlayer probes extensionless HLS before routing to HlsProxy
            val ctx = ContextImpl.create()
            player.loadPlayer(ctx, sameEpisode = false, link = hlsLink, data = null, startPosition = null, subtitles = emptySet(), subtitle = null, autoPlay = false)
            val playingAddr = MpvPlayer::class.java.getDeclaredField("playingAddress").apply { isAccessible = true }.get(player) as? String
            assertNotNull(playingAddr)
            assertTrue(playingAddr.contains("/pl?"), "MpvPlayer must route extensionless HLS to HlsProxy: $playingAddr")
        } finally {
            player.release()
            MpvPlayer.headless = prevHeadless
            server.stop(0)
        }
    }

    // ---- AC5: MpvPlayer.shiftedStreamSubtitle sends link headers when sessionAddress is null ----

    @Test
    fun shiftedStreamSubtitleForwardsNormalizedLinkHeadersWhenSessionAddressIsNull() {
        val seenAuth = AtomicReference<String?>(null)
        val seenReferer = AtomicReference<String?>(null)
        val vtt = "WEBVTT\n\n00:00:02.000 --> 00:00:04.000\nProtected DASH Sub\n"
        val server = startServer { ex ->
            seenAuth.set(ex.requestHeaders.getFirst("Authorization"))
            seenReferer.set(ex.requestHeaders.getFirst("Referer"))
            if (ex.requestHeaders.getFirst("Authorization") != "Bearer sub-secret" ||
                ex.requestHeaders.getFirst("Referer") != "https://dash.example/"
            ) {
                ex.sendResponseHeaders(403, -1)
                return@startServer
            }
            val bytes = vtt.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/vtt")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        val player = MpvPlayer()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val link = runBlocking {
                newExtractorLink("test", "StaticDash", "$base/movie.mpd", ExtractorLinkType.DASH) {
                    referer = "https://dash.example/"
                    headers = mapOf("Authorization" to "Bearer sub-secret")
                }
            }
            // Simulate static non-templated OnDemandDash playback where currentOnDemandSessionAddress is null
            MpvPlayer::class.java.getDeclaredField("currentLink").apply { isAccessible = true }.set(player, link)
            val localFile = player.shiftedStreamSubtitle("$base/en.vtt", sessionAddress = null)
            assertNotNull(localFile, "shiftedStreamSubtitle must succeed when link headers are forwarded")
            assertEquals("Bearer sub-secret", seenAuth.get())
            assertEquals("https://dash.example/", seenReferer.get())
            assertTrue(File(localFile).readText().contains("Protected DASH Sub"))
        } finally {
            player.release()
            server.stop(0)
        }
    }

    // ---- AC6: OnDemandDash ISO/IEC 23009-1 format tags and multi-period static MPDs ----

    @Test
    fun onDemandDashFormatsIsoTemplateTagsAndConcatenatesMultiPeriodStaticMpd() {
        val mpdFormatTags = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1000" initialization="init_${'$'}Number%d${'$'}.mp4" media="seg_${'$'}Number%5d${'$'}_${'$'}Number%05u${'$'}_${'$'}Time%08x${'$'}_${'$'}Time%08X${'$'}.m4s" duration="4000" startNumber="7"/>
   <Representation id="v1" bandwidth="2000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>"""

        val mpdMultiPeriod = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
 <Period id="p1" start="PT0S" duration="PT6S">
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1000" initialization="p1_init.mp4" media="p1_seg_${'$'}Number%d${'$'}.m4s" duration="3000" startNumber="1"/>
   <Representation id="v1" bandwidth="2000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
   <SegmentTemplate timescale="1000" initialization="p1_a_init.mp4" media="p1_a_${'$'}Number%d${'$'}.m4s" duration="3000" startNumber="1"/>
   <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2"/>
  </AdaptationSet>
 </Period>
 <Period id="p2" start="PT6S" duration="PT6S">
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1000" initialization="p2_init.mp4" media="p2_seg_${'$'}Number%d${'$'}.m4s" duration="3000" startNumber="1"/>
   <Representation id="v1" bandwidth="2000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
   <SegmentTemplate timescale="1000" initialization="p2_a_init.mp4" media="p2_a_${'$'}Number%d${'$'}.m4s" duration="3000" startNumber="1"/>
   <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2"/>
  </AdaptationSet>
 </Period>
</MPD>"""

        val server = startServer { ex ->
            val xml = when (ex.requestURI.path) {
                "/tags.mpd" -> mpdFormatTags
                "/multi.mpd" -> mpdMultiPeriod
                else -> {
                    ex.sendResponseHeaders(404, -1)
                    return@startServer
                }
            }.toByteArray()
            ex.sendResponseHeaders(200, xml.size.toLong())
            ex.responseBody.use { it.write(xml) }
        }
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var tagFiles: OnDemandDash.Files? = null
        var multiFiles: OnDemandDash.Files? = null
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = OkHttpClient()

            // 1. Format tags: %d, %5d, %05u, %08x, %08X
            tagFiles = OnDemandDash.resolve("$base/tags.mpd", emptyMap())
            assertNotNull(tagFiles)
            val tagPlaylist = client.newCall(Request.Builder().url(tagFiles.video).build()).execute().use { it.body.string() }
            assertTrue(tagPlaylist.contains("init_7.mp4"), tagPlaylist)
            // seg 1: number=7, time=0 -> 00007_00007_00000000_00000000
            assertTrue(tagPlaylist.contains("seg_00007_00007_00000000_00000000.m4s"), tagPlaylist)
            // seg 2: number=8, time=4000 (0xfa0) -> 00008_00008_00000fa0_00000FA0
            assertTrue(tagPlaylist.contains("seg_00008_00008_00000fa0_00000FA0.m4s"), tagPlaylist)

            // 2. Multi-period static MPD preserves both periods with #EXT-X-DISCONTINUITY and both init maps
            multiFiles = OnDemandDash.resolve("$base/multi.mpd", emptyMap())
            assertNotNull(multiFiles)
            val multiVideoPlaylist = client.newCall(Request.Builder().url(multiFiles.video).build()).execute().use { it.body.string() }
            assertTrue(multiVideoPlaylist.contains("p1_init.mp4"), multiVideoPlaylist)
            assertTrue(multiVideoPlaylist.contains("p1_seg_1.m4s"), multiVideoPlaylist)
            assertTrue(multiVideoPlaylist.contains("p1_seg_2.m4s"), multiVideoPlaylist)
            assertTrue(multiVideoPlaylist.contains("#EXT-X-DISCONTINUITY"), multiVideoPlaylist)
            assertTrue(multiVideoPlaylist.contains("p2_init.mp4"), multiVideoPlaylist)
            assertTrue(multiVideoPlaylist.contains("p2_seg_1.m4s"), multiVideoPlaylist)
            assertTrue(multiVideoPlaylist.contains("p2_seg_2.m4s"), multiVideoPlaylist)

            val multiAudioUrl = assertNotNull(multiFiles.audio)
            val multiAudioPlaylist = client.newCall(Request.Builder().url(multiAudioUrl).build()).execute().use { it.body.string() }
            assertTrue(multiAudioPlaylist.contains("p1_a_1.m4s"), multiAudioPlaylist)
            assertTrue(multiAudioPlaylist.contains("#EXT-X-DISCONTINUITY"), multiAudioPlaylist)
            assertTrue(multiAudioPlaylist.contains("p2_a_2.m4s"), multiAudioPlaylist)
        } finally {
            tagFiles?.cancelAll()
            multiFiles?.cancelAll()
            server.stop(0)
        }
    }
}
