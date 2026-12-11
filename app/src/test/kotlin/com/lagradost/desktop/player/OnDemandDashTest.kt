package com.lagradost.desktop.player

import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnDemandDashTest {
    private val authInterceptor = Interceptor { chain ->
        chain.proceed(chain.request().newBuilder().header("X-Ext-Token", "secret").build())
    }

    @Test
    fun segmentBaseAppliesInterceptorToManifestAndWrapsVideoAndAudioInRangeProxy() {
        val missingAuth = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val videoBytes = "VIDEO-PAYLOAD-1234567890".toByteArray()
        val audioBytes = "AUDIO-PAYLOAD-0987654321".toByteArray()

        server.createContext("/") { ex ->
            if (ex.requestHeaders.getFirst("X-Ext-Token") != "secret") {
                missingAuth.incrementAndGet()
                ex.sendResponseHeaders(403, -1)
                ex.close()
                return@createContext
            }
            when (ex.requestURI.path) {
                "/manifest.mpd" -> {
                    val xml = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <Representation id="v1" bandwidth="2000000" height="720" codecs="avc1.64001f">
    <BaseURL>video.mp4</BaseURL>
    <SegmentBase indexRange="0-10"/>
   </Representation>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4">
   <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2">
    <BaseURL>audio.mp4</BaseURL>
    <SegmentBase indexRange="0-10"/>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                    ex.sendResponseHeaders(200, xml.size.toLong())
                    ex.responseBody.write(xml)
                }
                "/video.mp4", "/audio.mp4" -> {
                    val data = if (ex.requestURI.path == "/video.mp4") videoBytes else audioBytes
                    val range = ex.requestHeaders.getFirst("Range")
                    if (range != null && range.startsWith("bytes=")) {
                        val (s, e) = range.removePrefix("bytes=").split('-').let {
                            it[0].toInt() to (it[1].toIntOrNull()?.coerceAtMost(data.lastIndex) ?: data.lastIndex)
                        }
                        val slice = data.copyOfRange(s, e + 1)
                        ex.responseHeaders.add("Content-Range", "bytes $s-$e/${data.size}")
                        ex.sendResponseHeaders(206, slice.size.toLong())
                        ex.responseBody.write(slice)
                    } else {
                        ex.sendResponseHeaders(200, data.size.toLong())
                        ex.responseBody.write(data)
                    }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
            ex.close()
        }
        server.start()
        var files: OnDemandDash.Files? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val url = "http://127.0.0.1:${server.address.port}/manifest.mpd"
            // Without interceptor, manifest fetch is rejected (403 -> null)
            assertEquals(null, OnDemandDash.resolve(url, emptyMap()))

            files = OnDemandDash.resolve(url, emptyMap(), authInterceptor)
            assertNotNull(files)
            assertTrue(files.video.contains("/m/"), "SegmentBase video should be wrapped in RangeProxy: ${files.video}")
            val audioUrl = assertNotNull(files.audio)
            assertTrue(audioUrl.contains("/m/"), "SegmentBase audio should be wrapped in RangeProxy: $audioUrl")

            val client = OkHttpClient()
            val fetchedVideo = client.newCall(Request.Builder().url(files.video).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.bytes()
            }
            val fetchedAudio = client.newCall(Request.Builder().url(audioUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.bytes()
            }
            assertEquals(String(videoBytes), String(fetchedVideo))
            assertEquals(String(audioBytes), String(fetchedAudio))
            // Only the unintercepted call above should have missed auth
            assertEquals(1, missingAuth.get())
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            files?.let { RangeProxy.cancel(it.video); RangeProxy.cancel(it.audio) }
            server.stop(0)
        }
    }

    @Test
    fun segmentTemplateRoutesInitAndMediaSegmentsThroughHlsProxyWithInterceptor() {
        val missingAuth = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            if (ex.requestHeaders.getFirst("X-Ext-Token") != "secret") {
                missingAuth.incrementAndGet()
                ex.sendResponseHeaders(403, -1)
                ex.close()
                return@createContext
            }
            val body = when (ex.requestURI.path) {
                "/template.mpd" -> """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1000" initialization="v_init.mp4" media="v_seg_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="v1" bandwidth="2000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4">
   <SegmentTemplate timescale="1000" initialization="a_init.mp4" media="a_seg_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                else -> "body:${ex.requestURI.path}".toByteArray()
            }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        server.start()
        var files: OnDemandDash.Files? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val url = "http://127.0.0.1:${server.address.port}/template.mpd"
            files = OnDemandDash.resolve(url, emptyMap(), authInterceptor)
            assertNotNull(files)
            assertTrue(files.video.contains("/gen/"), "Video playlist should be served via HlsProxy.serve: ${files.video}")
            val audioUrl = assertNotNull(files.audio)
            assertTrue(audioUrl.contains("/gen/"), "Audio playlist should be served via HlsProxy.serve: $audioUrl")

            val client = OkHttpClient()
            val videoPlaylist = client.newCall(Request.Builder().url(files.video).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.string()
            }
            val mapLine = videoPlaylist.lineSequence().first { it.startsWith("#EXT-X-MAP:") }
            val initProxyUrl = Regex("""URI="([^"]+)"""").find(mapLine)!!.groupValues[1]
            val segProxyUrl = videoPlaylist.lineSequence().first { !it.startsWith("#") && it.isNotBlank() }
            assertTrue(initProxyUrl.contains("/seg?h="), "Init segment must route through /seg: $initProxyUrl")
            assertTrue(segProxyUrl.contains("/seg?h="), "Media segment must route through /seg: $segProxyUrl")

            // Fetching init and media segments through HlsProxy /seg applies the interceptor
            client.newCall(Request.Builder().url(initProxyUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("body:/v_init.mp4", r.body.string())
            }
            client.newCall(Request.Builder().url(segProxyUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("body:/v_seg_1.m4s", r.body.string())
            }
            assertEquals(0, missingAuth.get(), "Every manifest, init, and media fetch must include interceptor header")

            // Cancelling /gen/ URLs removes generated playlist and interceptor state
            HlsProxy.cancel(files.video)
            HlsProxy.cancel(files.audio)
            client.newCall(Request.Builder().url(files.video).build()).execute().use { r ->
                assertEquals(404, r.code)
            }
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            files?.let { HlsProxy.cancel(it.video); HlsProxy.cancel(it.audio) }
            server.stop(0)
        }
    }

    private fun mockMpdInterceptor(mpd: String): Interceptor = Interceptor { chain ->
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(mpd.toResponseBody("application/dash+xml".toMediaType()))
            .build()
    }

    private fun staticTimelineMpd(
        timelineBody: String,
        mediaPresentationDuration: String = "PT10S",
        timescale: Long = 1L,
    ): String = """
        <MPD type="static" mediaPresentationDuration="$mediaPresentationDuration">
          <Period>
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <Representation id="1" bandwidth="1000000" height="720">
                <SegmentTemplate media="seg-${'$'}Time${'$'}.m4s" timescale="$timescale">
                  <SegmentTimeline>$timelineBody</SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    @Test
    fun segmentTimelineNormalManifestResolves() {
        val mpd = staticTimelineMpd("""<S t="0" d="2" r="4"/>""")
        val files = OnDemandDash.resolve("https://example.com/manifest.mpd", emptyMap(), mockMpdInterceptor(mpd))
        try {
            assertNotNull(files)
            assertTrue(files.video.contains("/gen/"))
        } finally {
            files?.let { HlsProxy.cancel(it.video); HlsProxy.cancel(it.audio) }
        }
    }

    @Test
    fun segmentTemplateRejectsBlockedBaseUrlInitMediaAndInjectionsWithAndWithoutInterceptor() {
        val manifests = mapOf(
            "/base-loopback.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <BaseURL>http://127.0.0.2:18080/</BaseURL>
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="canary-init.mp4" media="canary-${'$'}Number${'$'}.m4s"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/base-metadata.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <BaseURL>http://169.254.169.254/latest/</BaseURL>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="meta-data/init.mp4" media="meta-data/${'$'}Number${'$'}.m4s"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/base-file.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <BaseURL>file:///etc/</BaseURL>
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="passwd" media="hosts-${'$'}Number${'$'}"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/init-loopback.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="http://127.0.0.2:18080/init.mp4" media="seg-${'$'}Number${'$'}.m4s"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/init-file.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="file:///etc/passwd" media="seg-${'$'}Number${'$'}.m4s"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/media-metadata.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="init.mp4" media="http://169.254.169.254/latest/meta-data/${'$'}Number${'$'}"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/media-file.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="init.mp4" media="file:///etc/passwd"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/init-quote-newline.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="init.mp4&quot;&#10;#EXT-X-KEY:METHOD=AES-128,URI=&quot;http://127.0.0.2/k" media="seg-${'$'}Number${'$'}.m4s"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
            "/media-newline.mpd" to """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1" duration="4" initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s&#10;http://127.0.0.2/secret"/>
   <Representation id="v1" bandwidth="1000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""",
        )
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            val xml = manifests[ex.requestURI.path]?.toByteArray()
            if (xml == null) {
                ex.sendResponseHeaders(404, -1)
            } else {
                ex.sendResponseHeaders(200, xml.size.toLong())
                ex.responseBody.write(xml)
            }
            ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        // Allow only 127.0.0.1 to simulate a public manifest host; 127.0.0.2 and 169.254.169.254 remain blocked.
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            for (path in manifests.keys) {
                val url = "$base$path"
                val withoutInterceptor = OnDemandDash.resolve(url, emptyMap(), null)
                assertNull(withoutInterceptor, "Expected null without interceptor for $path")
                val withInterceptor = OnDemandDash.resolve(url, emptyMap(), authInterceptor)
                assertNull(withInterceptor, "Expected null with interceptor for $path")
            }
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun segmentTemplateWithoutInterceptorRoutesRelativeSegmentsThroughHlsProxy() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            val body = when (ex.requestURI.path) {
                "/template.mpd" -> """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <BaseURL>media/</BaseURL>
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1000" initialization="v_init.mp4" media="v_seg_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="v1" bandwidth="2000000" height="720" codecs="avc1.64001f"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                else -> "body:${ex.requestURI.path}".toByteArray()
            }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        server.start()
        var files: OnDemandDash.Files? = null
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val url = "http://127.0.0.1:${server.address.port}/template.mpd"
            files = OnDemandDash.resolve(url, emptyMap(), null)
            assertNotNull(files)
            assertTrue(files.video.contains("/gen/"), "Video playlist should be served via HlsProxy.serve: ${files.video}")

            val client = OkHttpClient()
            val playlist = client.newCall(Request.Builder().url(files.video).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.string()
            }
            val mapLine = playlist.lineSequence().first { it.startsWith("#EXT-X-MAP:") }
            val initProxyUrl = Regex("""URI="([^"]+)"""").find(mapLine)!!.groupValues[1]
            val segProxyUrl = playlist.lineSequence().first { !it.startsWith("#") && it.isNotBlank() }
            assertTrue(initProxyUrl.contains("/seg?h="), "Init segment must route through /seg even without interceptor: $initProxyUrl")
            assertTrue(segProxyUrl.contains("/seg?h="), "Media segment must route through /seg even without interceptor: $segProxyUrl")

            client.newCall(Request.Builder().url(initProxyUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("body:/media/v_init.mp4", r.body.string())
            }
            client.newCall(Request.Builder().url(segProxyUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("body:/media/v_seg_1.m4s", r.body.string())
            }
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            files?.let { HlsProxy.cancel(it.video); HlsProxy.cancel(it.audio) }
            server.stop(0)
        }
    }

    @Test
    fun segmentTimelineRejectsRepeatAboveMaxSegments() {
        val cases = listOf(
            staticTimelineMpd("""<S d="1" r="${OnDemandDash.MAX_SEGMENTS}"/>"""),
            staticTimelineMpd("""<S d="1" r="50000000"/>"""),
            staticTimelineMpd("""<S d="1" r="${Long.MAX_VALUE}"/>"""),
            staticTimelineMpd("""<S d="1" r="4294967296"/>"""),
            staticTimelineMpd("""<S d="1" r="${OnDemandDash.MAX_SEGMENTS / 2}"/><S d="1" r="${OnDemandDash.MAX_SEGMENTS / 2}"/>"""),
        )
        for (mpd in cases) {
            val files = OnDemandDash.resolve("https://example.com/manifest.mpd", emptyMap(), mockMpdInterceptor(mpd))
            try {
                assertNull(files, "Expected oversized SegmentTimeline manifest to return null")
            } finally {
                files?.let { HlsProxy.cancel(it.video); HlsProxy.cancel(it.audio) }
            }
        }
    }

    @Test
    fun segmentTimelineRejectsNegativeRepeatWithHugeDurationOrInvalidEnd() {
        val cases = listOf(
            staticTimelineMpd("""<S t="0" d="1" r="-1"/>""", mediaPresentationDuration = "PT100000000S"),
            staticTimelineMpd("""<S t="0" d="1" r="-1"/>""", mediaPresentationDuration = "P999999999999999D"),
            staticTimelineMpd("""<S t="100" d="1" r="-1"/>""", mediaPresentationDuration = "PT10S"),
            staticTimelineMpd("""<S t="100" d="1" r="-1"/><S t="50" d="1" r="0"/>""", mediaPresentationDuration = "PT1000S"),
        )
        for (mpd in cases) {
            val files = OnDemandDash.resolve("https://example.com/manifest.mpd", emptyMap(), mockMpdInterceptor(mpd))
            try {
                assertNull(files, "Expected invalid or oversized negative-repeat manifest to return null")
            } finally {
                files?.let { HlsProxy.cancel(it.video); HlsProxy.cancel(it.audio) }
            }
        }
    }

    @Test
    fun fixedDurationRejectsHugeDurationTimescaleRatio() {
        val mpd = """
            <MPD type="static" mediaPresentationDuration="PT100000S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="1" bandwidth="1000000" height="720">
                    <SegmentTemplate media="seg-${'$'}Number${'$'}.m4s" timescale="1000" duration="1"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val files = OnDemandDash.resolve("https://example.com/manifest.mpd", emptyMap(), mockMpdInterceptor(mpd))
        try {
            assertNull(files)
        } finally {
            files?.let { HlsProxy.cancel(it.video); HlsProxy.cancel(it.audio) }
        }
    }

    @Test
    fun hlsProxyServeWithoutInterceptorRejectsBlockedUrisAndPreservesDataKeyUri() {
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var servedUrl: String? = null
        try {
            val blockedPlaylists = listOf(
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXTINF:4.000,
                http://127.0.0.2:18080/seg1.m4s
                #EXT-X-ENDLIST
                """.trimIndent(),
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-MAP:URI="http://169.254.169.254/latest/meta-data/"
                #EXTINF:4.000,
                http://127.0.0.1:18080/seg1.m4s
                #EXT-X-ENDLIST
                """.trimIndent(),
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-KEY:METHOD=AES-128,URI="file:///etc/passwd"
                #EXTINF:4.000,
                http://127.0.0.1:18080/seg1.m4s
                #EXT-X-ENDLIST
                """.trimIndent(),
            )
            for (playlist in blockedPlaylists) {
                assertFailsWith<PrivateNetworkBlockedException> {
                    HlsProxy.serve(playlist, emptyMap(), null)
                }
            }

            val dataKeyPlaylist = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXT-X-KEY:METHOD=AES-128,URI="data:text/plain;base64,QUFBQUFBQUFBQUFBQUFBQQ=="
                #EXTINF:4.000,
                http://127.0.0.1:18080/seg1.m4s
                #EXT-X-ENDLIST
            """.trimIndent()
            servedUrl = HlsProxy.serve(dataKeyPlaylist, emptyMap(), null)
            val fetched = OkHttpClient().newCall(Request.Builder().url(servedUrl).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.string()
            }
            assertTrue(fetched.contains("""URI="data:text/plain;base64,QUFBQUFBQUFBQUFBQUFBQQ==""""), "data: key URI must be preserved")
            val segLine = fetched.lineSequence().first { !it.startsWith("#") && it.isNotBlank() }
            assertTrue(segLine.contains("/seg?h="), "Segment URI must be rewritten through /seg: $segLine")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            HlsProxy.cancel(servedUrl)
        }
    }

    @Test
    fun staticDashPreservesAllDistinctAudioLanguagesAndParsesVttAndTtmlSubtitles() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            val body = when (ex.requestURI.path) {
                "/multi.mpd" -> """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1000" initialization="v_init.mp4" media="v_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="v1" bandwidth="2000000" height="1080" codecs="avc1.64001f"/>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en" label="English">
   <SegmentTemplate timescale="1000" initialization="en_init_${'$'}RepresentationID${'$'}.mp4" media="en_${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="en_low" bandwidth="64000" codecs="mp4a.40.2"/>
   <Representation id="en_high" bandwidth="192000" codecs="mp4a.40.2"/>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="es">
   <Label>Spanish</Label>
   <SegmentTemplate timescale="1000" initialization="es_init.mp4" media="es_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="es1" bandwidth="128000" codecs="mp4a.40.2"/>
  </AdaptationSet>
  <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="ja" label="Japanese">
   <SegmentTemplate timescale="1000" initialization="ja_init.mp4" media="ja_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="ja1" bandwidth="96000" codecs="mp4a.40.2"/>
  </AdaptationSet>
  <AdaptationSet contentType="text" mimeType="text/vtt" lang="en" label="English CC">
   <Representation id="sub_en" bandwidth="1000">
    <BaseURL>subs/en.vtt</BaseURL>
   </Representation>
  </AdaptationSet>
  <AdaptationSet contentType="text" mimeType="application/ttml+xml" lang="de">
   <Label>German</Label>
   <Representation id="sub_de" bandwidth="1000">
    <BaseURL>subs/de.ttml</BaseURL>
   </Representation>
  </AdaptationSet>
  <AdaptationSet contentType="text" mimeType="text/vtt" lang="xx" label="Evil">
   <Representation id="sub_evil" bandwidth="1000">
    <BaseURL>http://169.254.169.254/latest/meta-data/</BaseURL>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                "/subs/en.vtt" -> "WEBVTT\n\n00:00:02.000 --> 00:00:04.000\nHello\n".toByteArray()
                "/subs/de.ttml" -> """<?xml version="1.0" encoding="UTF-8"?><tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="00:00:01.000" end="00:00:03.000">Hallo</p></div></body></tt>""".toByteArray()
                else -> "seg:${ex.requestURI.path}".toByteArray()
            }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var files: OnDemandDash.Files? = null
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            files = OnDemandDash.resolve("$base/multi.mpd", emptyMap())
            assertNotNull(files)
            assertEquals(1080, files.height)
            assertEquals(3, files.audioTracks.size, "Expected 3 distinct audio languages, got: ${files.audioTracks}")
            assertEquals(listOf("en", "es", "ja"), files.audioTracks.map { it.language })
            assertEquals(listOf("English", "Spanish", "Japanese"), files.audioTracks.map { it.label })
            assertEquals(files.audioTracks.first().url, files.audio)

            // Best bitrate rung (192k) chosen for English
            val client = OkHttpClient()
            val enPl = client.newCall(Request.Builder().url(files.audioTracks[0].url).build()).execute().use { it.body.string() }
            assertTrue(enPl.contains("en_en_high"), "Expected highest bandwidth English representation: $enPl")

            // Embedded WebVTT and TTML subtitles parsed; private-IP subtitle blocked
            assertEquals(2, files.subtitles.size, "Expected 2 allowed subtitles (private IP skipped): ${files.subtitles}")
            assertEquals("English CC", files.subtitles[0].name)
            assertEquals("en", files.subtitles[0].language)
            assertEquals("$base/subs/en.vtt", files.subtitles[0].url)
            assertEquals("German", files.subtitles[1].name)
            assertEquals("de", files.subtitles[1].language)
            assertEquals("$base/subs/de.ttml", files.subtitles[1].url)

            // Registered in HlsProxy.streamSubtitles for MpvPlayer.addStreamSubtitles
            val registeredSubs = HlsProxy.streamSubtitles(files.video)
            assertEquals(2, registeredSubs.size)
            assertNotNull(HlsProxy.fetchSessionResource(files.video, "$base/subs/en.vtt", 1024 * 1024))
            assertNotNull(HlsProxy.fetchSessionResource(files.video, "$base/subs/de.ttml", 1024 * 1024))

            // cancelAll cancels video and all 3 audio proxy sessions
            files.cancelAll()
            for (addr in listOf(files.video) + files.audioTracks.map { it.url }) {
                val code = client.newCall(Request.Builder().url(addr).build()).execute().use { it.code }
                assertEquals(404, code, "Expected 404 after cancelAll() for $addr")
            }
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            files?.cancelAll()
            server.stop(0)
        }
    }
}
