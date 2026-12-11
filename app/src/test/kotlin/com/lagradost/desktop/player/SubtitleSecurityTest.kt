package com.lagradost.desktop.player

import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleSecurityTest {
    private lateinit var prevAllowedHosts: Set<String>
    private lateinit var prevBaseClient: okhttp3.OkHttpClient
    private var prevDataDir: File? = null
    private lateinit var tempDataDir: File

    @BeforeTest
    fun setUp() {
        prevAllowedHosts = PrivateNetworkGuard.testAllowedHosts
        prevBaseClient = com.lagradost.cloudstream3.app.baseClient
        prevDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("sub-sec-data").toFile()
        AndroidRuntime.init(tempDataDir)
    }

    @AfterTest
    fun tearDown() {
        PrivateNetworkGuard.testAllowedHosts = prevAllowedHosts
        com.lagradost.cloudstream3.app.baseClient = prevBaseClient
        prevDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir.deleteRecursively()
    }

    private class RecordingMpvPlayer : MpvPlayer() {
        val commands = CopyOnWriteArrayList<List<String>>()
        override fun mpvErrorString(code: Int): String = "err:$code"
        override fun mpvCommandResult(vararg args: String): Int {
            commands.add(args.toList())
            return -1 // No native mpv instance; we only verify whether sub-add was invoked and with what arguments
        }
    }

    private fun dummyLink(
        url: String = "https://cdn.example.invalid/video.mp4",
        headers: Map<String, String> = emptyMap(),
        referer: String = "",
    ): ExtractorLink = runBlocking {
        newExtractorLink("test", "Test", url, ExtractorLinkType.VIDEO) {
            this.headers = headers
            this.referer = referer
        }
    }

    private fun startServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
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

    private fun waitForNonEmpty(file: File, timeoutMs: Long = 5_000): List<String> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile && file.length() > 0) return file.readLines()
            Thread.sleep(25)
        }
        return if (file.isFile) file.readLines() else emptyList()
    }

    private fun installTestHostDns(host: String) {
        PrivateNetworkGuard.testAllowedHosts = setOf(host)
        val loopback = InetAddress.getByName("127.0.0.1")
        val delegate = prevBaseClient.dns
        com.lagradost.cloudstream3.app.baseClient = prevBaseClient.newBuilder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname.equals(host, ignoreCase = true)) listOf(loopback) else delegate.lookup(hostname)
            })
            .build()
    }

    private val sampleSrt = "1\n00:00:01,000 --> 00:00:03,000\nHello world\n"
    private val sampleVtt = "WEBVTT\n\n00:00:02.000 --> 00:00:04.000\nHello stream\n"
    private val sampleVttWithMap = "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\n\n00:00:02.000 --> 00:00:04.000\nMapped\n"

    @Test
    fun externalPlayersBlocksLoopbackHttpSubtitles() {
        val hits = AtomicInteger(0)
        val canary = startServer { ex ->
            hits.incrementAndGet()
            val body = sampleSrt.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val dir = Files.createTempDirectory("ext-sub-ssrf").toFile()
        try {
            val port = canary.address.port
            val vlcSubData = SubtitleData(
                "English",
                "",
                "http://127.0.0.1:$port/vlc-canary.srt",
                SubtitleOrigin.URL,
                "application/x-subrip",
                mapOf("X-Canary" to "vlc-ssrf"),
                "en",
            )
            assertTrue(ExternalPlayers.subtitleFiles(listOf(vlcSubData), 4).isEmpty())
            assertEquals(0, hits.get(), "Loopback server must receive 0 requests from ExternalPlayers.subtitleFiles")

            if (!System.getProperty("os.name").startsWith("Windows")) {
                val out = File(dir, "vlc-args.txt")
                val stub = File(dir, "vlc-stub.sh").apply {
                    writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${out.absolutePath}'\n")
                    setExecutable(true)
                }
                val outcome = ExternalPlayers.openInVlc(
                    dummyLink(),
                    "Test",
                    listOf(vlcSubData),
                    null,
                    emptyList(),
                    stub,
                )
                assertTrue(outcome.ok)
                val args = waitForNonEmpty(out)
                assertFalse(args.any { it.startsWith("--sub-file=") }, "Loopback subtitle must not produce --sub-file: $args")
                assertEquals(0, hits.get(), "Loopback server must receive 0 requests from openInVlc")
            }
        } finally {
            canary.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun externalPlayersAndMpvPlayerRejectUntrustedFileUriAndAllowDownloadedFile() {
        val dir = Files.createTempDirectory("sub-origin-test").toFile()
        try {
            val canaryLocal = File(dir, "secret.srt").apply { writeText(sampleSrt) }

            val untrustedFileUriSub = SubtitleData(
                "English",
                "",
                canaryLocal.toURI().toString(),
                SubtitleOrigin.URL,
                "application/x-subrip",
                emptyMap(),
                "en",
            )
            val untrustedRawPathSub = SubtitleData(
                "English",
                "",
                canaryLocal.absolutePath,
                SubtitleOrigin.URL,
                "application/x-subrip",
                emptyMap(),
                "en",
            )
            val downloadedFileSub = SubtitleData(
                "English",
                "",
                canaryLocal.toURI().toString(),
                SubtitleOrigin.DOWNLOADED_FILE,
                "application/x-subrip",
                emptyMap(),
                "en",
            )

            // ExternalPlayers.subtitleFiles
            assertTrue(ExternalPlayers.subtitleFiles(listOf(untrustedFileUriSub), 4).isEmpty())
            assertTrue(ExternalPlayers.subtitleFiles(listOf(untrustedRawPathSub), 4).isEmpty())
            val allowedFiles = ExternalPlayers.subtitleFiles(listOf(downloadedFileSub), 4)
            assertEquals(listOf(canaryLocal), allowedFiles)

            // ExternalPlayers.openInVlc end-to-end args check
            if (!System.getProperty("os.name").startsWith("Windows")) {
                val blockedOut = File(dir, "vlc-blocked.txt")
                val blockedStub = File(dir, "vlc-blocked.sh").apply {
                    writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${blockedOut.absolutePath}'\n")
                    setExecutable(true)
                }
                assertTrue(ExternalPlayers.openInVlc(dummyLink(), "Test", listOf(untrustedFileUriSub), null, emptyList(), blockedStub).ok)
                val blockedArgs = waitForNonEmpty(blockedOut)
                assertFalse(
                    blockedArgs.contains("--sub-file=${canaryLocal.absolutePath}"),
                    "Untrusted file:// URI with SubtitleOrigin.URL must not be passed via --sub-file: $blockedArgs",
                )

                val allowedOut = File(dir, "vlc-allowed.txt")
                val allowedStub = File(dir, "vlc-allowed.sh").apply {
                    writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${allowedOut.absolutePath}'\n")
                    setExecutable(true)
                }
                assertTrue(ExternalPlayers.openInVlc(dummyLink(), "Test", listOf(downloadedFileSub), null, emptyList(), allowedStub).ok)
                val allowedArgs = waitForNonEmpty(allowedOut)
                assertTrue(
                    allowedArgs.contains("--sub-file=${canaryLocal.absolutePath}"),
                    "DOWNLOADED_FILE local subtitle must still be passed via --sub-file: $allowedArgs",
                )
            }

            // MpvPlayer.addExternal
            val player = RecordingMpvPlayer()
            assertNull(player.addExternal(untrustedFileUriSub))
            assertNull(player.addExternal(untrustedRawPathSub))
            assertTrue(player.commands.isEmpty(), "MpvPlayer.addExternal must not invoke sub-add for untrusted local subtitles")

            player.addExternal(downloadedFileSub)
            assertTrue(
                player.commands.any { it.size >= 2 && it[0] == "sub-add" && it[1] == canaryLocal.path },
                "MpvPlayer.addExternal must allow DOWNLOADED_FILE local subtitles, got: ${player.commands}",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mpvPlayerBlocksLoopbackInDownloadCheckAndShiftedStreamSubtitle() {
        val hits = AtomicInteger(0)
        val canary = startServer { ex ->
            hits.incrementAndGet()
            val body = sampleVtt.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        try {
            val url = "http://127.0.0.1:${canary.address.port}/sub.vtt"
            val sub = SubtitleData("English", "", url, SubtitleOrigin.URL, "text/vtt", emptyMap(), "en")
            val player = RecordingMpvPlayer()

            val downloaded = player.downloadSubtitle(sub, url)
            assertNull(downloaded.path)

            val checked = player.checkSubtitle(sub)
            assertNotNull(checked)
            assertFalse(checked.usable)

            val shifted = player.shiftedStreamSubtitle(url)
            assertNull(shifted)

            assertNull(player.addExternal(sub))
            assertTrue(player.commands.isEmpty(), "Blocked HTTP subtitle must not be passed raw to mpv")
            assertEquals(0, hits.get(), "Loopback server must receive 0 requests from MpvPlayer")
        } finally {
            canary.stop(0)
        }
    }

    @Test
    fun redirectsToLoopbackAreBlockedAcrossAllSubtitleLoaders() {
        val canaryHits = AtomicInteger(0)
        val canary = startServer { ex ->
            canaryHits.incrementAndGet()
            val body = sampleSrt.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val publicServer = startServer { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${canary.address.port}/secret.srt")
            ex.sendResponseHeaders(302, -1)
        }
        try {
            val publicHost = "subs-redirect.public.test"
            installTestHostDns(publicHost)
            val redirectUrl = "http://$publicHost:${publicServer.address.port}/sub.srt"
            val sub = SubtitleData("English", "", redirectUrl, SubtitleOrigin.URL, "application/x-subrip", emptyMap(), "en")

            assertTrue(ExternalPlayers.subtitleFiles(listOf(sub), 4).isEmpty())

            val player = RecordingMpvPlayer()
            assertNull(player.downloadSubtitle(sub, redirectUrl).path)
            assertNull(player.shiftedStreamSubtitle(redirectUrl))
            assertNull(player.addExternal(sub))
            assertTrue(player.commands.isEmpty(), "Redirect-blocked subtitle must not fall back to raw URL in mpv")
            assertEquals(0, canaryHits.get(), "302 redirect to loopback must never reach canary server")
        } finally {
            publicServer.stop(0)
            canary.stop(0)
        }
    }

    @Test
    fun downloadSubtitleRetryUsesGuardedClientAndAllowsValidPublicRetry() {
        val canaryHits = AtomicInteger(0)
        val canary = startServer { ex ->
            canaryHits.incrementAndGet()
            val body = sampleSrt.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val publicServer = startServer { ex ->
            val path = ex.requestURI.path
            val auth = ex.requestHeaders.getFirst("X-Video-Auth")
            when {
                path == "/retry-redirect.srt" && auth == null -> ex.sendResponseHeaders(403, -1)
                path == "/retry-redirect.srt" -> {
                    ex.responseHeaders.add("Location", "http://127.0.0.1:${canary.address.port}/secret.srt")
                    ex.sendResponseHeaders(302, -1)
                }
                path == "/retry-ok.srt" && auth == null -> ex.sendResponseHeaders(403, -1)
                path == "/retry-ok.srt" -> {
                    val body = sampleSrt.toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        try {
            val publicHost = "retry.example.test"
            installTestHostDns(publicHost)

            val player = RecordingMpvPlayer()
            val linkField = MpvPlayer::class.java.getDeclaredField("currentLink").apply { isAccessible = true }
            linkField.set(
                player,
                dummyLink(
                    url = "http://$publicHost:${publicServer.address.port}/video.mp4",
                    headers = mapOf("X-Video-Auth" to "token-123"),
                ),
            )

            // 1. Retry that redirects to loopback must be blocked
            val redirectUrl = "http://$publicHost:${publicServer.address.port}/retry-redirect.srt"
            val redirectSub = SubtitleData("English", "", redirectUrl, SubtitleOrigin.URL, "application/x-subrip", emptyMap(), "en")
            assertNull(player.downloadSubtitle(redirectSub, redirectUrl).path)
            assertEquals(0, canaryHits.get(), "Retry redirect to loopback must not reach canary")

            // 2. Legitimate retry with video headers succeeds
            val okUrl = "http://$publicHost:${publicServer.address.port}/retry-ok.srt"
            val okSub = SubtitleData("English", "", okUrl, SubtitleOrigin.URL, "application/x-subrip", emptyMap(), "en")
            val downloaded = player.downloadSubtitle(okSub, okUrl)
            assertNotNull(downloaded.path, "Valid retry with video headers must succeed")
            assertTrue(File(downloaded.path).isFile)
        } finally {
            publicServer.stop(0)
            canary.stop(0)
        }
    }

    @Test
    fun validPublicHttpSubtitlesContinueToWork() {
        val publicServer = startServer { ex ->
            val body = when (ex.requestURI.path) {
                "/sub.srt" -> sampleSrt.toByteArray()
                "/stream.vtt" -> sampleVtt.toByteArray()
                "/mapped.vtt" -> sampleVttWithMap.toByteArray()
                else -> null
            }
            if (body == null) {
                ex.sendResponseHeaders(404, -1)
            } else {
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        try {
            val publicHost = "subs-valid.public.test"
            installTestHostDns(publicHost)
            val base = "http://$publicHost:${publicServer.address.port}"

            val srtSub = SubtitleData("English", "", "$base/sub.srt", SubtitleOrigin.URL, "application/x-subrip", emptyMap(), "en")
            val extFiles = ExternalPlayers.subtitleFiles(listOf(srtSub), 2)
            assertEquals(1, extFiles.size)
            assertTrue(extFiles[0].readText().contains("Hello world"))

            val player = RecordingMpvPlayer()
            val downloaded = player.downloadSubtitle(srtSub, "$base/sub.srt")
            assertNotNull(downloaded.path)
            assertTrue(File(downloaded.path).readText().contains("Hello world"))

            val shiftedPath = player.shiftedStreamSubtitle("$base/stream.vtt")
            assertNotNull(shiftedPath)
            val shiftedText = File(shiftedPath).readText()
            assertTrue(shiftedText.contains("00:00:01.150 --> 00:00:03.150"), "Expected 850ms shift, got: $shiftedText")

            val mappedPath = player.shiftedStreamSubtitle("$base/mapped.vtt")
            assertNotNull(mappedPath)
            val mappedText = File(mappedPath).readText()
            assertTrue(mappedText.contains("X-TIMESTAMP-MAP") && mappedText.contains("00:00:02.000 --> 00:00:04.000"))
        } finally {
            publicServer.stop(0)
        }
    }

    @Test
    fun buildSubtitleRequestPreservesNonAsciiUserAgentAndStripsHopHeaders() {
        val nonAsciiUa = "Mozilla/5.0 (lik\u0435 Gecko) Custom/1.0"
        val url = okhttp3.HttpUrl.Builder().scheme("https").host("subs.example.test").addPathSegment("a.vtt").build()
        val req = MpvPlayer.buildSubtitleRequest(
            url,
            mapOf(
                "User-Agent" to nonAsciiUa,
                "Range" to "bytes=0-10",
                "Host" to "evil.example",
                "Content-Length" to "99",
                "Connection" to "close",
                "Accept-Encoding" to "identity",
                "Referer" to "https://ref.example/",
            ),
        )
        assertEquals(nonAsciiUa, req.header("User-Agent"))
        assertEquals("https://ref.example/", req.header("Referer"))
        assertNull(req.header("Range"))
        assertNull(req.header("Host"))
        assertNull(req.header("Content-Length"))
        assertNull(req.header("Connection"))
        assertNull(req.header("Accept-Encoding"))
    }

    @Test
    fun downloadSubtitleInvokesVideoInterceptorBehindPrivateNetworkGuardAndExternalPlayersAcceptsTtml() {
        val canaryHits = AtomicInteger(0)
        val canary = startServer { ex ->
            canaryHits.incrementAndGet()
            val body = sampleSrt.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        val ttmlBody = """<?xml version="1.0"?><tt><body><div><p begin="00:00:01.000" end="00:00:03.000">Hi<br/>&amp; Bye</p></div></body></tt>"""
        val publicServer = startServer { ex ->
            when {
                ex.requestURI.path == "/protected.ttml" && ex.requestHeaders.getFirst("X-Sub-Interceptor") == "signed" -> {
                    val body = ttmlBody.toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                ex.requestURI.path == "/public.ttml" -> {
                    val body = ttmlBody.toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> ex.sendResponseHeaders(403, -1)
            }
        }
        val goodProvider = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "SubInterceptorGoodProvider"
            override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor = okhttp3.Interceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("X-Sub-Interceptor", "signed").build())
            }
        }
        val evilProvider = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "SubInterceptorEvilProvider"
            override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor = okhttp3.Interceptor { chain ->
                val hijacked = chain.request().newBuilder().url("http://127.0.0.1:${canary.address.port}/secret.srt").build()
                chain.proceed(hijacked)
            }
        }
        synchronized(com.lagradost.cloudstream3.APIHolder.allProviders) {
            com.lagradost.cloudstream3.APIHolder.allProviders.add(goodProvider)
            com.lagradost.cloudstream3.APIHolder.allProviders.add(evilProvider)
        }
        try {
            val publicHost = "subs-intercept.public.test"
            installTestHostDns(publicHost)
            val base = "http://$publicHost:${publicServer.address.port}"
            val linkField = MpvPlayer::class.java.getDeclaredField("currentLink").apply { isAccessible = true }

            // 1. Legitimate videoInterceptor injects auth header and TTML converts to .vtt
            val player = RecordingMpvPlayer()
            linkField.set(player, runBlocking { newExtractorLink(goodProvider.name, "Good", "$base/v.mp4", ExtractorLinkType.VIDEO) })
            val sub = SubtitleData("English", "", "$base/protected.ttml", SubtitleOrigin.URL, "application/ttml+xml", emptyMap(), "en")
            val downloaded = player.downloadSubtitle(sub, "$base/protected.ttml")
            assertNotNull(downloaded.path)
            assertTrue(downloaded.path.endsWith(".vtt"), downloaded.path)
            assertEquals(1, downloaded.cues)
            assertTrue(File(downloaded.path).readText().contains("Hi\n& Bye"))

            // 2. Malicious videoInterceptor rewriting to loopback is still blocked by PrivateNetworkHttp.guard
            val evilPlayer = RecordingMpvPlayer()
            linkField.set(evilPlayer, runBlocking { newExtractorLink(evilProvider.name, "Evil", "$base/v-evil.mp4", ExtractorLinkType.VIDEO) })
            val blocked = evilPlayer.downloadSubtitle(sub, "$base/protected.ttml")
            assertNull(blocked.path)
            assertEquals(0, canaryHits.get(), "PrivateNetworkHttp.guard must block loopback rewrite from videoInterceptor")

            // 3. ExternalPlayers.subtitleFiles accepts TTML and outputs normalized .vtt
            val extTtmlSub = SubtitleData("English", "", "$base/public.ttml", SubtitleOrigin.URL, "application/ttml+xml", emptyMap(), "en")
            val extFiles = ExternalPlayers.subtitleFiles(listOf(extTtmlSub), 2)
            assertEquals(1, extFiles.size)
            assertTrue(extFiles[0].name.endsWith(".vtt"), extFiles[0].name)
            assertTrue(extFiles[0].readText().contains("Hi\n& Bye"))
        } finally {
            synchronized(com.lagradost.cloudstream3.APIHolder.allProviders) {
                com.lagradost.cloudstream3.APIHolder.allProviders.remove(goodProvider)
                com.lagradost.cloudstream3.APIHolder.allProviders.remove(evilProvider)
            }
            publicServer.stop(0)
            canary.stop(0)
        }
    }
}
