package com.lagradost.desktop.iptv

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M3U playlists as IPTV services and Kodi write them: names, groups, logos, headers, ClearKey keys and the guide address */
class IptvParseTest {
    private val playlist = """
        #EXTM3U url-tvg="https://epg.example/guide.xml.gz" x-tvg-url="https://b.example/g.xml"
        #EXTINF:-1 tvg-id="news.uk" tvg-logo="https://l.example/news.png" group-title="News, World",News 24, Live
        #EXTVLCOPT:http-user-agent=OTT Navigator/1.7
        #EXTVLCOPT:http-referrer=https://site.example/
        https://cdn.example/news/index.m3u8
        #EXTINF:-1 group-title="Sports",Sport One HD
        #KODIPROP:inputstream.adaptive.license_type=clearkey
        #KODIPROP:inputstream.adaptive.license_key=0123abcd:89efcdab
        #EXTHTTP:{"cookie":"hdntl=abc"}
        https://cdn.example/sport/manifest.mpd
        #EXTINF:-1,Plain Channel
        http://plain.example/stream.ts|User-Agent=Mozilla%2F5.0&Referer=https://r.example/
    """.trimIndent()

    @Test
    fun channelsGroupsAndHeaders() {
        val (channels, guides) = Channels.parseM3u(playlist)
        assertEquals(listOf("https://epg.example/guide.xml.gz", "https://b.example/g.xml"), guides)
        assertEquals(3, channels.size)

        val news = channels[0]
        assertEquals("News 24, Live", news.name)
        assertEquals("News, World", news.group)
        assertEquals("news.uk", news.tvgId)
        assertEquals("https://l.example/news.png", news.logo)
        assertEquals(mapOf("User-Agent" to "OTT Navigator/1.7", "Referer" to "https://site.example/"), news.headers)
        assertNull(news.licenseKey)

        val sport = channels[1]
        assertEquals("Sport One HD", sport.name)
        assertEquals("0123abcd:89efcdab", sport.licenseKey)
        assertEquals(mapOf("Cookie" to "hdntl=abc"), sport.headers)

        val plain = channels[2]
        assertEquals("Plain Channel", plain.name)
        assertEquals("Channels", plain.group)
        assertEquals("http://plain.example/stream.ts", plain.url)
        assertEquals(mapOf("User-Agent" to "Mozilla/5.0", "Referer" to "https://r.example/"), plain.headers)
    }

    /** JioTV-style lists put the key and the agent BEFORE #EXTINF; they were dropped when #EXTINF came */
    @Test
    fun optionsBeforeExtinfBelongToTheNextAddress() {
        val list = """
            #EXTM3U
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=https://keys.example/ck?id=7
            #EXTVLCOPT:http-user-agent=plaYtv/7.1.3
            #EXTINF:-1 tvg-id="1" group-title="Movies",Star Gold
            https://jio.example/gold/index.mpd
            #EXTINF:-1 group-title="Movies",Plain After
            https://plain.example/after.m3u8
        """.trimIndent()
        val (channels, _) = Channels.parseM3u(list)
        assertEquals(2, channels.size)
        assertEquals("https://keys.example/ck?id=7", channels[0].licenseUrl)
        assertEquals(mapOf("User-Agent" to "plaYtv/7.1.3"), channels[0].headers)
        // nothing carries over to the next channel
        assertNull(channels[1].licenseUrl)
        assertEquals(emptyMap(), channels[1].headers)
    }

    @Test
    fun channelSurvivesTheTripThroughLinkData() {
        val c = Channels.parseM3u(playlist).first[1]
        assertEquals(c, IptvChannel.fromJson(c.toJson()))
    }

    @Test
    fun quotesPercentSignsAndRelativeAddresses() {
        val list = """
            #EXTM3U
            #EXTINF:-1 tvg-name="News, 24" group-title="UK",BBC "HD"
            ch1/index.m3u8|User-Agent=Foo 100%
            #EXTINF:-1,Second
            /live/two.m3u8
        """.trimIndent()
        val (channels, _) = Channels.parseM3u(list, "https://host.example/lists/tv.m3u")
        assertEquals(2, channels.size)
        assertEquals("BBC \"HD\"", channels[0].name)
        assertEquals("UK", channels[0].group)
        assertEquals("https://host.example/lists/ch1/index.m3u8", channels[0].url)
        assertEquals("Foo 100%", channels[0].headers["User-Agent"])
        assertEquals("https://host.example/live/two.m3u8", channels[1].url)
    }

    @Test
    fun extgrpGroupsAndKodiStreamHeaders() {
        val list = """
            #EXTM3U
            #EXTINF:-1,News One
            #EXTGRP:News
            #KODIPROP:inputstream.adaptive.stream_headers=User-Agent=Mozilla%2F5.0&Referer=https://r.example/
            https://cdn.example/one.mpd
            #EXTINF:-1 group-title="Sports",Sport One
            #EXTGRP:Ignored
            https://cdn.example/two.m3u8
            #EXTINF:-1,No Group
            https://cdn.example/three.m3u8
        """.trimIndent()
        val (channels, _) = Channels.parseM3u(list)
        assertEquals(listOf("News", "Sports", "Channels"), channels.map { it.group })
        assertEquals(mapOf("User-Agent" to "Mozilla/5.0", "Referer" to "https://r.example/"), channels[0].headers)
        assertEquals(emptyMap(), channels[1].headers)
    }

    @Test
    fun bareAddressesWithoutExtinfAreChannels() {
        val (channels, _) = Channels.parseM3u("#EXTM3U\nhttps://cdn.example/a.m3u8\r\nhttp://cdn.example/b.ts\nnot an address\n")
        assertEquals(listOf("https://cdn.example/a.m3u8", "http://cdn.example/b.ts"), channels.map { it.url })
        assertEquals(listOf("Channel 1", "Channel 2"), channels.map { it.name })
    }

    @Test
    fun exthttpWithANumberKeepsItsHeaders() {
        val (channels, _) = Channels.parseM3u("#EXTM3U\n#EXTINF:-1,One\n#EXTHTTP:{\"cookie\":\"a=b\",\"x-id\":42}\nhttps://cdn.example/a.m3u8\n")
        assertEquals(mapOf("Cookie" to "a=b", "x-id" to "42"), channels[0].headers)
    }

    @Test
    fun playlistsAreNamedByPublisherAndList() {
        assertEquals("iptv-org · isl", IptvPlaylists.defaultName("https://iptv-org.github.io/iptv/languages/isl.m3u", false))
        assertEquals("Free-TV · playlist2", IptvPlaylists.defaultName("https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist2.m3u8", false))
        assertEquals("tv.example.com", IptvPlaylists.defaultName("http://tv.example.com/get.php?username=a&password=b", true))
        assertEquals("provider.example", IptvPlaylists.defaultName("https://www.provider.example/playlist.m3u", false))
        assertEquals("host.example · my channels", IptvPlaylists.defaultName("https://host.example/my%20channels.m3u", false))
    }

    @Test
    fun parseM3uDropsPrivateLoopbackAndMalformedGuideUrls() {
        val list = """
            #EXTM3U url-tvg="http://127.0.0.1:8080/epg.xml, http://localhost/a.xml, https://epg.example/ok.xml" x-tvg-url="http://192.168.1.1/lan.xml, http://169.254.169.254/latest/meta-data/, http://[::1]/v6.xml, http://router.lan/g.xml" tvg-url="file:///etc/passwd, ftp://epg.example/g.xml, http://, http://public.example/guide.xml.gz"
            #EXTINF:-1 tvg-id="ch1",Channel One
            https://cdn.example/ch1.m3u8
        """.trimIndent()
        val (_, guides) = Channels.parseM3u(list)
        assertEquals(listOf("https://epg.example/ok.xml", "http://public.example/guide.xml.gz"), guides)
    }

    private fun sampleXmltv(title: String = "Evening News", paddingBytes: Int = 0): ByteArray {
        val fmt = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)
        val now = Instant.now()
        val start = fmt.format(now.minusSeconds(300)) + " +0000"
        val stop = fmt.format(now.plusSeconds(3600)) + " +0000"
        val pad = if (paddingBytes > 0) "<!-- " + "A".repeat(paddingBytes) + " -->" else ""
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="ch1"><display-name>Test Channel</display-name></channel>
              <programme channel="ch1" start="$start" stop="$stop">
                <title>$title</title>
                <desc>Live broadcast</desc>
              </programme>
              $pad
            </tv>
        """.trimIndent().toByteArray(Charsets.UTF_8)
    }

    private fun gzip(data: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(data) }
        out.toByteArray()
    }

    @Test
    fun guideReadBlocksLoopbackTarget() = runBlocking {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val port = server.address.port
        server.createContext("/epg.xml") { ex ->
            hits.incrementAndGet()
            val body = sampleXmltv()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        try {
            PrivateNetworkGuard.testAllowedHosts = emptySet()
            val p = IptvPlaylist("test-loopback", "Loopback", "https://example.invalid/list.m3u")
            val loaded = Guide.readFromUrls(p, listOf("http://127.0.0.1:$port/epg.xml"))
            assertEquals(0, hits.get(), "Loopback guide URL must not be contacted")
            assertTrue(loaded.byId.isEmpty())
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun guideReadBlocksRedirectToPrivateTarget() = runBlocking {
        val secretHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val port = server.address.port
        server.createContext("/redirect") { ex ->
            ex.responseHeaders.add("Location", "http://localhost:$port/secret.xml")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/secret.xml") { ex ->
            secretHits.incrementAndGet()
            val body = sampleXmltv("Secret Show")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        try {
            // Allow 127.0.0.1 as the initial hop, while localhost remains blocked by PrivateNetworkGuard.
            PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
            val p = IptvPlaylist("test-redirect", "Redirect", "https://example.invalid/list.m3u")
            val loaded = Guide.readFromUrls(p, listOf("http://127.0.0.1:$port/redirect"))
            assertEquals(0, secretHits.get(), "Redirect to private/loopback target must be blocked")
            assertTrue(loaded.byId.isEmpty())
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun guideReadEnforcesRawAndGzipSizeLimits() = runBlocking {
        val smallXml = sampleXmltv("Small Show")
        val smallGzip = gzip(smallXml)
        val oversizedRaw = sampleXmltv("Oversized Raw", paddingBytes = 8_192)
        // Highly compressible XMLTV payload: compressed size is well under 4 KiB, uncompressed is > 32 KiB.
        val gzipBomb = gzip(sampleXmltv("Gzip Bomb", paddingBytes = 64_000))
        assertTrue(gzipBomb.size < 4_096, "Compressed test payload should be small (was ${gzipBomb.size} bytes)")

        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val port = server.address.port
        server.createContext("/small.xml") { ex ->
            ex.sendResponseHeaders(200, smallXml.size.toLong())
            ex.responseBody.use { it.write(smallXml) }
        }
        server.createContext("/small.xml.gz") { ex ->
            ex.sendResponseHeaders(200, smallGzip.size.toLong())
            ex.responseBody.use { it.write(smallGzip) }
        }
        server.createContext("/big-length.xml") { ex ->
            ex.sendResponseHeaders(200, oversizedRaw.size.toLong())
            ex.responseBody.use { it.write(oversizedRaw) }
        }
        server.createContext("/big-chunked.xml") { ex ->
            ex.sendResponseHeaders(200, 0) // chunked transfer encoding (no Content-Length)
            ex.responseBody.use { it.write(oversizedRaw) }
        }
        server.createContext("/bomb.xml.gz") { ex ->
            ex.sendResponseHeaders(200, gzipBomb.size.toLong())
            ex.responseBody.use { it.write(gzipBomb) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        try {
            PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
            val p = IptvPlaylist("test-limits", "Limits", "https://example.invalid/list.m3u")

            val okPlain = Guide.readFromUrls(p, listOf("http://127.0.0.1:$port/small.xml"), maxRawBytes = 4_096, maxUncompressedBytes = 8_192)
            assertEquals(listOf("Small Show"), okPlain.byId["ch1"]?.map { it.title })

            val okGzip = Guide.readFromUrls(p, listOf("http://127.0.0.1:$port/small.xml.gz"), maxRawBytes = 4_096, maxUncompressedBytes = 8_192)
            assertEquals(listOf("Small Show"), okGzip.byId["ch1"]?.map { it.title })

            val rejectedLength = Guide.readFromUrls(p, listOf("http://127.0.0.1:$port/big-length.xml"), maxRawBytes = 4_096, maxUncompressedBytes = 8_192)
            assertTrue(rejectedLength.byId.isEmpty(), "Oversized response with Content-Length must fail safely")

            val rejectedChunked = Guide.readFromUrls(p, listOf("http://127.0.0.1:$port/big-chunked.xml"), maxRawBytes = 4_096, maxUncompressedBytes = 8_192)
            assertTrue(rejectedChunked.byId.isEmpty(), "Oversized chunked response must fail safely")

            val rejectedBomb = Guide.readFromUrls(p, listOf("http://127.0.0.1:$port/bomb.xml.gz"), maxRawBytes = 4_096, maxUncompressedBytes = 8_192)
            assertTrue(rejectedBomb.byId.isEmpty(), "Oversized GZIP decompression must fail safely")
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun iptvAddAndLoadDoNotHitLoopbackCanary() = runBlocking {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("iptv-canary-data", "").also {
            it.delete(); it.mkdirs(); it.deleteOnExit()
        }
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
        }

        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val port = server.address.port
        server.createContext("/canary-epg.xml") { ex ->
            hits.incrementAndGet()
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.start()

        val m3uFile = File.createTempFile("canary-playlist", ".m3u")
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        var addedId: String? = null
        try {
            PrivateNetworkGuard.testAllowedHosts = emptySet()
            val m3u = "#EXTM3U url-tvg=\"http://127.0.0.1:$port/canary-epg.xml\"\n#EXTINF:-1 tvg-id=\"ch1\",Test\nhttps://example.invalid/stream.m3u8\n"
            m3uFile.writeText(m3u, Charsets.UTF_8)

            val added = IptvPlaylists.add(m3uFile.absolutePath, "CanaryList").getOrThrow().first
            addedId = added.id
            IptvApi(added.id, added.name).load("https://example.invalid/stream.m3u8")
            assertEquals(0, hits.get(), "Loopback canary XMLTV endpoint must receive zero hits")
        } finally {
            addedId?.let { IptvPlaylists.remove(it) }
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            m3uFile.delete()
            server.stop(0)
        }
    }

    @Test
    fun guideReadAllowsSameOriginLanXtreamAndBlocksCrossOriginRedirect() = runBlocking {
        val secretHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val port = server.address.port
        server.createContext("/xmltv.php") { ex ->
            val body = sampleXmltv("LAN Xtream Show")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/redirect.php") { ex ->
            ex.responseHeaders.add("Location", "http://localhost:$port/secret.xml")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/secret.xml") { ex ->
            secretHits.incrementAndGet()
            val body = sampleXmltv("Secret Show")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        try {
            PrivateNetworkGuard.testAllowedHosts = emptySet()
            val xtream = IptvPlaylist("test-lan-xtream", "LAN Xtream", "http://127.0.0.1:$port", user = "u", pass = "p")
            val ok = Guide.readFromUrls(xtream, listOf("http://127.0.0.1:$port/xmltv.php?username=u&password=p"))
            assertEquals(listOf("LAN Xtream Show"), ok.byId["ch1"]?.map { it.title })

            val blockedRedirect = Guide.readFromUrls(xtream, listOf("http://127.0.0.1:$port/redirect.php"))
            assertEquals(0, secretHits.get(), "Cross-origin redirect from LAN Xtream guide must be blocked")
            assertTrue(blockedRedirect.byId.isEmpty())

            val blockedOtherHost = Guide.readFromUrls(xtream, listOf("http://localhost:$port/secret.xml"))
            assertEquals(0, secretHits.get(), "Different-origin guide URL on LAN Xtream playlist must be blocked")
            assertTrue(blockedOtherHost.byId.isEmpty())
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }
}
