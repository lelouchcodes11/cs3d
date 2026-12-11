package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyCookieStoreTest {
    private var prevAllowedHosts: Set<String> = emptySet()

    @BeforeTest
    fun setUp() {
        prevAllowedHosts = PrivateNetworkGuard.testAllowedHosts
    }

    @AfterTest
    fun tearDown() {
        PrivateNetworkGuard.testAllowedHosts = prevAllowedHosts
        HlsProxy.cancelAll()
        DashProxy.cancelAll()
        RangeProxy.cancelAll()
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

    @Test
    fun enforcesDomainPathExpirySecureAndDeduplicatesRotatedCookies() {
        val now = AtomicLong(1_700_000_000_000L)
        val store = ProxyCookieStore(nowMs = { now.get() })

        val httpsApi = "https://cdn.example.com/media/stream/master.m3u8".toHttpUrl()
        val httpApi = "http://cdn.example.com/media/stream/master.m3u8".toHttpUrl()
        val subHost = "https://edge.cdn.example.com/media/stream/seg0.ts".toHttpUrl()
        val otherHost = "https://other.example.org/media/stream/seg0.ts".toHttpUrl()
        val otherPath = "https://cdn.example.com/other/seg0.ts".toHttpUrl()

        store.remember(httpsApi, "token=new; Domain=cdn.example.com; Path=/media; Secure; Max-Age=300")
        store.remember(httpsApi, "hostonly=1; Path=/media")

        // Rotated token replaces stale token=old while preserving unrelated initial cookies
        val merged = store.cookieFor(httpsApi, "keep=yes; token=old; tail=2")
        assertNotNull(merged)
        assertTrue(merged.contains("keep=yes"))
        assertTrue(merged.contains("tail=2"))
        assertTrue(merged.contains("token=new"))
        assertTrue(merged.contains("hostonly=1"))
        assertFalse(merged.contains("token=old"), "Stale token=old must be omitted: $merged")

        // Secure cookie is omitted over plain HTTP; host-only non-secure cookie still matches
        val httpCookie = store.cookieFor(httpApi, "token=old")
        assertNotNull(httpCookie)
        assertFalse(httpCookie.contains("token=new"), "Secure cookie must not be sent over HTTP: $httpCookie")
        assertTrue(httpCookie.contains("token=old"), "Non-matching Secure cookie must not suppress initial cookie over HTTP")
        assertTrue(httpCookie.contains("hostonly=1"))

        // Subdomain receives Domain=cdn.example.com cookie, not host-only cookie
        val subCookie = store.cookieFor(subHost, "token=old")
        assertEquals("token=new", subCookie)

        // Different domain and non-matching path do not receive cookies
        assertEquals("token=old", store.cookieFor(otherHost, "token=old"))
        assertEquals("token=old", store.cookieFor(otherPath, "token=old"))

        // Max-Age=0 deletion suppresses stale initial cookie on matching URL
        store.remember(httpsApi, "token=; Domain=cdn.example.com; Path=/media; Max-Age=0")
        val afterDelete = store.cookieFor(httpsApi, "keep=yes; token=old")
        assertNotNull(afterDelete)
        assertTrue(afterDelete.contains("keep=yes"))
        assertFalse(afterDelete.contains("token="), "Deleted cookie must not send stale or empty token: $afterDelete")
    }

    @Test
    fun rotatedCookieReplacesStaleInitialCookieAcrossHlsDashRangeAndOnDemandDash() {
        val hlsSegCookies = CopyOnWriteArrayList<String>()
        val dashSegCookies = CopyOnWriteArrayList<String>()
        val rangeChunkCookies = CopyOnWriteArrayList<String>()
        val onDemandHlsSegCookies = CopyOnWriteArrayList<String>()
        val onDemandRangeCookies = CopyOnWriteArrayList<String>()

        val server = startServer { ex ->
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            when (ex.requestURI.path) {
                "/hls/master.m3u8" -> {
                    ex.responseHeaders.add("Set-Cookie", "token=new; Path=/")
                    val body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/hls/seg0.ts" -> {
                    hlsSegCookies.add(cookie)
                    val body = ByteArray(188) { 0x47 }
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/dash/manifest.mpd" -> {
                    ex.responseHeaders.add("Set-Cookie", "token=new; Path=/")
                    val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
 <Period id="1">
  <AdaptationSet mimeType="video/mp4">
   <SegmentBase><Initialization sourceURL="init.mp4"/></SegmentBase>
   <Representation id="v1" bandwidth="1000000"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/dash/init.mp4" -> {
                    dashSegCookies.add(cookie)
                    val body = "dash-init".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/range/video.mp4" -> {
                    val data = "0123456789ABCDEF".toByteArray()
                    val range = ex.requestHeaders.getFirst("Range")
                    if (range == "bytes=0-511") {
                        ex.responseHeaders.add("Set-Cookie", "token=new; Path=/")
                    } else {
                        rangeChunkCookies.add(cookie)
                    }
                    ex.responseHeaders.add("Content-Range", "bytes 0-${data.lastIndex}/${data.size}")
                    ex.sendResponseHeaders(206, data.size.toLong())
                    ex.responseBody.use { it.write(data) }
                }
                "/od/template.mpd" -> {
                    ex.responseHeaders.add("Set-Cookie", "token=new; Path=/")
                    val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <SegmentTemplate timescale="1000" initialization="v_init.mp4" media="v_${'$'}Number${'$'}.m4s" duration="4000" startNumber="1"/>
   <Representation id="v1" bandwidth="1000000" height="720"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/od/v_init.mp4", "/od/v_1.m4s" -> {
                    onDemandHlsSegCookies.add(cookie)
                    val body = "seg".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/od/base.mpd" -> {
                    ex.responseHeaders.add("Set-Cookie", "token=new; Path=/")
                    val body = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <Representation id="v1" bandwidth="1000000" height="720">
    <BaseURL>file.mp4</BaseURL>
    <SegmentBase indexRange="0-10"/>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                "/od/file.mp4" -> {
                    onDemandRangeCookies.add(cookie)
                    val body = "file-bytes".toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        val client = OkHttpClient()
        val initialHeaders = mapOf("Cookie" to "token=old; stay=1")
        try {
            val base = "http://127.0.0.1:${server.address.port}"

            // 1. HlsProxy
            val hlsWrapped = HlsProxy.wrap("$base/hls/master.m3u8", initialHeaders)
            val hlsPl = client.newCall(Request.Builder().url(hlsWrapped).build()).execute().use { it.body.string() }
            val hlsSeg = hlsPl.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }
            client.newCall(Request.Builder().url(hlsSeg).build()).execute().use { assertEquals(200, it.code) }
            assertTrue(hlsSegCookies.isNotEmpty())
            assertTrue(hlsSegCookies.all { it.contains("token=new") && it.contains("stay=1") && !it.contains("token=old") }, "HlsProxy cookies: $hlsSegCookies")

            // 2. DashProxy
            val dashWrapped = DashProxy.wrap("$base/dash/manifest.mpd", initialHeaders)
            val dashXml = client.newCall(Request.Builder().url(dashWrapped).build()).execute().use { it.body.string() }
            val initRef = Regex("""sourceURL="([^"]+)"""").find(dashXml)!!.groupValues[1]
            val dashBase = Regex("""<BaseURL>([^<]+)</BaseURL>""").find(dashXml)?.groupValues?.get(1)
                ?: (dashWrapped.substringBeforeLast('/') + "/")
            val dashInitUrl = dashBase.toHttpUrl().resolve(initRef)!!.toString()
            client.newCall(Request.Builder().url(dashInitUrl).build()).execute().use { assertEquals(200, it.code) }
            assertTrue(dashSegCookies.isNotEmpty())
            assertTrue(dashSegCookies.all { it.contains("token=new") && it.contains("stay=1") && !it.contains("token=old") }, "DashProxy cookies: $dashSegCookies")

            // 3. RangeProxy
            val rangeWrapped = RangeProxy.wrap("$base/range/video.mp4", initialHeaders)
            client.newCall(Request.Builder().url(rangeWrapped).build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("0123456789ABCDEF", it.body.string())
            }
            assertTrue(rangeChunkCookies.isNotEmpty())
            assertTrue(rangeChunkCookies.all { it.contains("token=new") && it.contains("stay=1") && !it.contains("token=old") }, "RangeProxy cookies: $rangeChunkCookies")

            // 4. OnDemandDash (templated -> HlsProxy.serve)
            val odTemplated = assertNotNull(OnDemandDash.resolve("$base/od/template.mpd", initialHeaders))
            val odPl = client.newCall(Request.Builder().url(odTemplated.video).build()).execute().use { it.body.string() }
            val odSeg = odPl.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }
            client.newCall(Request.Builder().url(odSeg).build()).execute().use { assertEquals(200, it.code) }
            assertTrue(onDemandHlsSegCookies.isNotEmpty())
            assertTrue(onDemandHlsSegCookies.all { it.contains("token=new") && it.contains("stay=1") && !it.contains("token=old") }, "OnDemandDash HLS cookies: $onDemandHlsSegCookies")
            odTemplated.cancelAll()

            // 5. OnDemandDash (SegmentBase -> RangeProxy.wrap when cookies captured)
            val odBase = assertNotNull(OnDemandDash.resolve("$base/od/base.mpd", initialHeaders))
            assertTrue(odBase.video.contains("/m/"), "OnDemandDash SegmentBase with captured cookies should wrap in RangeProxy: ${odBase.video}")
            client.newCall(Request.Builder().url(odBase.video).build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("file-bytes", it.body.string())
            }
            assertTrue(onDemandRangeCookies.isNotEmpty())
            assertTrue(onDemandRangeCookies.all { it.contains("token=new") && it.contains("stay=1") && !it.contains("token=old") }, "OnDemandDash RangeProxy cookies: $onDemandRangeCookies")
            odBase.cancelAll()
        } finally {
            server.stop(0)
        }
    }
}
