package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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
}
