package com.lagradost.desktop.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExternalMpvTest {
    private val exe = File("C:\\Tools\\mpv\\mpv.exe")
    private val vlcExe = File("C:\\Program Files\\VideoLAN\\VLC\\vlc.exe")

    private fun link(url: String, type: ExtractorLinkType = ExtractorLinkType.VIDEO, referer: String = "", headers: Map<String, String> = emptyMap()): ExtractorLink =
        runBlocking {
            newExtractorLink("test", "Test", url, type) {
                this.referer = referer
                this.headers = headers
            }
        }

    private fun waitForNonEmpty(file: File, timeoutMs: Long = 5_000): List<String> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile && file.length() > 0) return file.readLines()
            Thread.sleep(25)
        }
        return if (file.isFile) file.readLines() else emptyList()
    }

    @Test
    fun optionsPrecedeEndOfOptionsSeparatorAndUrlComesLast() {
        val command = ExternalPlayers.mpvCommand(
            exe, link("https://cdn.example.invalid/v.m3u8", ExtractorLinkType.M3U8, headers = mapOf("User-Agent" to "UA/1", "Referer" to "https://site.invalid/", "Cookie" to "a=b", "Origin" to "https://site.invalid")),
            "Show - Episode 3",
            extraArgs = listOf("--mute=yes", "--length=4"),
        )
        assertEquals(exe.absolutePath, command[0])
        assertEquals("--", command[command.size - 2])
        assertEquals("https://cdn.example.invalid/v.m3u8", command.last())
        val sep = command.indexOf("--")
        assertTrue(command.indexOf("--user-agent=UA/1") in 1 until sep)
        assertTrue(command.indexOf("--referrer=https://site.invalid/") in 1 until sep)
        assertTrue(command.indexOf("--http-header-fields-append=Cookie: a=b") in 1 until sep)
        assertTrue(command.indexOf("--http-header-fields-append=Origin: https://site.invalid") in 1 until sep)
        // the user agent and the referer have options of their own: not sent twice as header fields
        assertFalse(command.any { it.startsWith("--http-header-fields-append=User-Agent") || it.startsWith("--http-header-fields-append=Referer") })
        assertTrue(command.indexOf("--force-media-title=Show - Episode 3") in 1 until sep)
        assertTrue(command.indexOf("--no-terminal") in 1 until sep)
        assertTrue(command.indexOf("--ytdl=no") in 1 until sep)
        assertTrue(command.indexOf("--mute=yes") in 1 until sep)
        assertTrue(command.indexOf("--length=4") in 1 until sep)
    }

    @Test
    fun theRefererOfTheLinkIsUsedWhenThereIsNoRefererHeader() {
        val command = ExternalPlayers.mpvCommand(exe, link("https://cdn.example.invalid/v.mp4", referer = "https://embed.invalid/"), null)
        assertTrue("--referrer=https://embed.invalid/" in command)
        assertFalse(command.any { it.startsWith("--force-media-title") })
        assertEquals("--", command[command.size - 2])
        assertEquals("https://cdn.example.invalid/v.mp4", command.last())
    }

    @Test
    fun subtitlesAndTheStartPositionAreGiven() {
        val subs = listOf(File("C:\\Temp\\a.srt"), File("C:\\Temp\\b.vtt"))
        val command = ExternalPlayers.mpvCommand(exe, link("https://cdn.example.invalid/v.mp4"), "T", subs, 125.7)
        assertTrue("--sub-file=${subs[0].absolutePath}" in command)
        assertTrue("--sub-file=${subs[1].absolutePath}" in command)
        assertTrue("--start=125" in command)
        // the first seconds are not worth a jump
        assertFalse(ExternalPlayers.mpvCommand(exe, link("https://cdn.example.invalid/v.mp4"), "T", emptyList(), 3.0).any { it.startsWith("--start") })
    }

    @Test
    fun quotesInTheTitleAreReplaced() {
        val command = ExternalPlayers.mpvCommand(exe, link("https://cdn.example.invalid/v.mp4"), "He said \"hi\"")
        assertTrue("--force-media-title=He said 'hi'" in command)
    }

    @Test
    fun mpvPlaysFilesHlsAndDash() {
        assertTrue(ExternalPlayers.mpvCanPlay(link("https://x.invalid/v.mp4")))
        assertTrue(ExternalPlayers.mpvCanPlay(link("http://x.invalid/v.mp4")))
        assertTrue(ExternalPlayers.mpvCanPlay(link("HTTPS://x.invalid/v.m3u8", ExtractorLinkType.M3U8)))
        assertTrue(ExternalPlayers.mpvCanPlay(link("https://x.invalid/v.mpd", ExtractorLinkType.DASH)))
        assertFalse(ExternalPlayers.mpvCanPlay(link("magnet:?xt=urn:btih:abc", ExtractorLinkType.MAGNET)))
    }

    @Test
    fun vlcPlaysFilesAndHlsOnlyWithHttpOrHttpsUrls() {
        assertTrue(ExternalPlayers.vlcCanPlay(link("https://x.invalid/v.mp4")))
        assertTrue(ExternalPlayers.vlcCanPlay(link("http://x.invalid/v.m3u8", ExtractorLinkType.M3U8)))
        assertFalse(ExternalPlayers.vlcCanPlay(link("https://x.invalid/v.mpd", ExtractorLinkType.DASH)))
    }

    @Test
    fun optionLikeAndNonHttpUrlsAreRejectedByCanPlayAndLaunchers() {
        val invalidUrls = listOf(
            "--option-injection-marker=1",
            "--script=/tmp/evil.lua",
            "-v",
            "file:///etc/passwd",
            "ftp://cdn.example.invalid/v.mp4",
            "rtsp://cdn.example.invalid/live",
            "javascript:alert(1)",
            "http://",
            "https:///",
            "http:cdn.example.invalid/v.mp4",
            "",
            "   ",
            "https://cdn.example.invalid/v.mp4\n--evil=1",
            "https://cdn.example.invalid/v.mp4\r--evil=1",
            "https://cdn.example.invalid/v.mp4\u0000--evil=1",
        )
        for (bad in invalidUrls) {
            val badLink = link(bad, headers = mapOf("Cookie" to "a=b"))
            assertFalse(ExternalPlayers.isAllowedPlaybackUrl(bad), "Expected isAllowedPlaybackUrl to reject: $bad")
            assertFalse(ExternalPlayers.mpvCanPlay(badLink), "Expected mpvCanPlay to reject: $bad")
            assertFalse(ExternalPlayers.vlcCanPlay(badLink), "Expected vlcCanPlay to reject: $bad")
            assertFailsWith<IllegalArgumentException>("Expected mpvCommand to reject: $bad") {
                ExternalPlayers.mpvCommand(exe, badLink, "Test", emptyList(), null)
            }
            assertFalse(ExternalPlayers.openInMpv(badLink, "Test", exe = exe).ok, "Expected openInMpv to reject: $bad")
            assertFalse(ExternalPlayers.openInVlc(badLink, "Test", exe = vlcExe).ok, "Expected openInVlc to reject: $bad")
        }
    }

    @Test
    fun vlcCommandPlacesAllFlagsAndExtraArgsBeforeSeparatorAndAddressLast() {
        val sub = File("C:\\Temp\\sub.srt")
        val command = ExternalPlayers.vlcCommand(
            exe = vlcExe,
            address = "https://cdn.example.invalid/v.mp4",
            ua = "UA/1",
            referer = "https://site.invalid/",
            title = "Episode \"1\"",
            subtitleFile = sub,
            startSeconds = 42.0,
            extraArgs = listOf("--play-and-exit", "--no-audio"),
        )
        assertEquals(vlcExe.absolutePath, command[0])
        assertEquals("--", command[command.size - 2])
        assertEquals("https://cdn.example.invalid/v.mp4", command.last())
        val sep = command.indexOf("--")
        assertTrue(command.indexOf("--http-user-agent=UA/1") in 1 until sep)
        assertTrue(command.indexOf("--http-referrer=https://site.invalid/") in 1 until sep)
        assertTrue(command.indexOf("--meta-title=Episode '1'") in 1 until sep)
        assertTrue(command.indexOf("--sub-file=${sub.absolutePath}") in 1 until sep)
        assertTrue(command.indexOf("--start-time=42") in 1 until sep)
        assertTrue(command.indexOf("--play-and-exit") in 1 until sep)
        assertTrue(command.indexOf("--no-audio") in 1 until sep)
    }

    @Test
    fun openInMpvAndOpenInVlcPassExtraArgsBeforeSeparatorAndUrlAfter() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        val dir = Files.createTempDirectory("ext-player-test").toFile()
        try {
            val mpvOut = File(dir, "mpv-args.txt")
            val mpvStub = File(dir, "mpv-stub.sh").apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${mpvOut.absolutePath}'\n")
                setExecutable(true)
            }
            val validLink = link("https://cdn.example.invalid/Show [720p].mp4")
            val mpvOutcome = ExternalPlayers.openInMpv(validLink, "Show", exe = mpvStub, extraArgs = listOf("--mute=yes"))
            assertTrue(mpvOutcome.ok)
            val mpvArgs = waitForNonEmpty(mpvOut)
            assertTrue(mpvArgs.size >= 3, "Expected mpv stub args, got: $mpvArgs")
            assertEquals("--", mpvArgs[mpvArgs.size - 2])
            assertEquals("https://cdn.example.invalid/Show%20%5B720p%5D.mp4", mpvArgs.last())
            assertTrue(mpvArgs.indexOf("--mute=yes") in 0 until mpvArgs.indexOf("--"))

            val vlcOut = File(dir, "vlc-args.txt")
            val vlcStub = File(dir, "vlc-stub.sh").apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${vlcOut.absolutePath}'\n")
                setExecutable(true)
            }
            val vlcOutcome = ExternalPlayers.openInVlc(validLink, "Show", extraArgs = listOf("--play-and-exit", "--no-audio"), exe = vlcStub)
            assertTrue(vlcOutcome.ok)
            val vlcArgs = waitForNonEmpty(vlcOut)
            assertTrue(vlcArgs.size >= 3, "Expected vlc stub args, got: $vlcArgs")
            assertEquals("--", vlcArgs[vlcArgs.size - 2])
            assertEquals("https://cdn.example.invalid/Show%20%5B720p%5D.mp4", vlcArgs.last())
            assertTrue(vlcArgs.indexOf("--play-and-exit") in 0 until vlcArgs.indexOf("--"))
            assertTrue(vlcArgs.indexOf("--no-audio") in 0 until vlcArgs.indexOf("--"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun withInterceptedProvider(sourceName: String, block: () -> Unit) {
        val provider = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = sourceName
            override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor =
                okhttp3.Interceptor { chain -> chain.proceed(chain.request()) }
        }
        synchronized(com.lagradost.cloudstream3.APIHolder.allProviders) {
            com.lagradost.cloudstream3.APIHolder.allProviders.add(provider)
        }
        try {
            block()
        } finally {
            synchronized(com.lagradost.cloudstream3.APIHolder.allProviders) {
                com.lagradost.cloudstream3.APIHolder.allProviders.remove(provider)
            }
        }
    }

    private fun linkForSource(source: String, url: String, type: ExtractorLinkType): ExtractorLink =
        runBlocking { newExtractorLink(source, "Test", url, type) }

    @Test
    fun interceptedMpvLinksWrapInMatchingLoopbackProxy() {
        val source = "ExternalMpvInterceptedProvider"
        withInterceptedProvider(source) {
            val videoCmd = ExternalPlayers.mpvCommand(exe, linkForSource(source, "https://cdn.example.invalid/v.mp4", ExtractorLinkType.VIDEO), "V")
            val hlsCmd = ExternalPlayers.mpvCommand(exe, linkForSource(source, "https://cdn.example.invalid/v.m3u8", ExtractorLinkType.M3U8), "H")
            val dashCmd = ExternalPlayers.mpvCommand(exe, linkForSource(source, "https://cdn.example.invalid/v.mpd", ExtractorLinkType.DASH), "D")
            try {
                assertEquals("--", videoCmd[videoCmd.size - 2])
                assertEquals("--", hlsCmd[hlsCmd.size - 2])
                assertEquals("--", dashCmd[dashCmd.size - 2])
                assertTrue(videoCmd.last().startsWith("http://127.0.0.1:") && videoCmd.last().contains("/m/"), "VIDEO should use RangeProxy: ${videoCmd.last()}")
                assertTrue(hlsCmd.last().startsWith("http://127.0.0.1:") && hlsCmd.last().contains("/pl?"), "M3U8 should use HlsProxy: ${hlsCmd.last()}")
                assertTrue(dashCmd.last().startsWith("http://127.0.0.1:") && dashCmd.last().contains("/d/"), "DASH should use DashProxy: ${dashCmd.last()}")
            } finally {
                VideoProxyRouter.cancel(videoCmd.last())
                VideoProxyRouter.cancel(hlsCmd.last())
                VideoProxyRouter.cancel(dashCmd.last())
            }
        }
    }

    @Test
    fun interceptedVlcLinksWrapInMatchingLoopbackProxy() {
        val source = "ExternalVlcInterceptedProvider"
        withInterceptedProvider(source) {
            val videoCmd = ExternalPlayers.vlcCommand(vlcExe, linkForSource(source, "https://cdn.example.invalid/v.mp4", ExtractorLinkType.VIDEO), "V")
            val hlsCmd = ExternalPlayers.vlcCommand(vlcExe, linkForSource(source, "https://cdn.example.invalid/v.m3u8", ExtractorLinkType.M3U8), "H")
            try {
                assertEquals("--", videoCmd[videoCmd.size - 2])
                assertEquals("--", hlsCmd[hlsCmd.size - 2])
                assertTrue(videoCmd.last().startsWith("http://127.0.0.1:") && videoCmd.last().contains("/m/"), "VLC VIDEO should use RangeProxy: ${videoCmd.last()}")
                assertTrue(hlsCmd.last().startsWith("http://127.0.0.1:") && hlsCmd.last().contains("/pl?"), "VLC M3U8 should use HlsProxy: ${hlsCmd.last()}")
            } finally {
                VideoProxyRouter.cancel(videoCmd.last())
                VideoProxyRouter.cancel(hlsCmd.last())
            }
        }
    }

    @Test
    fun openInEnergyRequiresLoopbackForInterceptedLinksAndProxiesWhenAllowed() {
        val source = "ExternalEnergyInterceptedProvider"
        val origInstalled = ExternalPlayers.energyInstalledCheck
        val origLoopback = ExternalPlayers.energyLoopbackCheck
        val origActivator = ExternalPlayers.energyActivator
        withInterceptedProvider(source) {
            try {
                ExternalPlayers.energyInstalledCheck = { true }
                // 1. Missing loopback exemption -> ENERGY_LOOPBACK even without custom headers
                ExternalPlayers.energyLoopbackCheck = { false }
                val videoLink = linkForSource(source, "https://cdn.example.invalid/v.mp4", ExtractorLinkType.VIDEO)
                val blocked = ExternalPlayers.openInEnergy(videoLink, "Episode 1")
                assertFalse(blocked.ok)
                assertEquals(ExternalPlayers.ENERGY_LOOPBACK, blocked.message)

                // 2. Loopback allowed -> wraps VIDEO in RangeProxy and M3U8 in HlsProxy
                ExternalPlayers.energyLoopbackCheck = { true }
                var playlistText = ""
                ExternalPlayers.energyActivator = { _, path -> playlistText = File(path).readText() }

                val videoOutcome = ExternalPlayers.openInEnergy(videoLink, "Episode 1")
                assertTrue(videoOutcome.ok)
                val videoUrl = playlistText.lineSequence().last { it.isNotBlank() }
                assertTrue(videoUrl.startsWith("http://127.0.0.1:") && videoUrl.contains("/m/"), "Energy VIDEO should use RangeProxy: $videoUrl")
                VideoProxyRouter.cancel(videoUrl)

                val hlsLink = linkForSource(source, "https://cdn.example.invalid/v.m3u8", ExtractorLinkType.M3U8)
                val hlsOutcome = ExternalPlayers.openInEnergy(hlsLink, "Episode 1")
                assertTrue(hlsOutcome.ok)
                val hlsUrl = playlistText.lineSequence().last { it.isNotBlank() }
                assertTrue(hlsUrl.startsWith("http://127.0.0.1:") && hlsUrl.contains("/pl?"), "Energy M3U8 should use HlsProxy: $hlsUrl")
                VideoProxyRouter.cancel(hlsUrl)
            } finally {
                ExternalPlayers.energyInstalledCheck = origInstalled
                ExternalPlayers.energyLoopbackCheck = origLoopback
                ExternalPlayers.energyActivator = origActivator
            }
        }
    }

    @Test
    fun privateNetworkLoopbackUncFileAndCrlfUrlsAreRejectedAcrossAllExternalPlayers() {
        val dummyInterceptor = okhttp3.Interceptor { chain -> chain.proceed(chain.request()) }
        val origInstalled = ExternalPlayers.energyInstalledCheck
        val origLoopback = ExternalPlayers.energyLoopbackCheck
        val origActivator = ExternalPlayers.energyActivator
        var energyActivated = false
        try {
            ExternalPlayers.energyInstalledCheck = { true }
            ExternalPlayers.energyLoopbackCheck = { true }
            ExternalPlayers.energyActivator = { _, _ -> energyActivated = true }

            val blockedUrls = listOf(
                "http://127.0.0.1:18080/canary.mp4",
                "http://localhost:8080/canary.mp4",
                "http://[::1]:8080/canary.mp4",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/internal.mp4",
                "http://172.16.0.1/internal.mp4",
                "http://192.168.1.1/internal.mp4",
                "\\\\server\\share\\video.mp4",
                "file:///tmp/canary-marker\r\n#EXTINF:-1,injected\r\nhttp://127.0.0.1:18080/injected.mp4",
                "http://127.0.0.1:${com.lagradost.desktop.torrent.TorrentEngine.port}/torrents",
                "http://127.0.0.1:${com.lagradost.desktop.torrent.TorrentEngine.port}/stream/../torrents",
            )
            for (bad in blockedUrls) {
                val badLink = link(bad, headers = mapOf("Cookie" to "a=b"))
                assertFalse(ExternalPlayers.isAllowedPlaybackUrl(bad), "isAllowedPlaybackUrl must reject: $bad")
                assertFalse(ExternalPlayers.mpvCanPlay(badLink), "mpvCanPlay must reject: $bad")
                assertFalse(ExternalPlayers.vlcCanPlay(badLink), "vlcCanPlay must reject: $bad")
                assertFalse(ExternalPlayers.energyCanPlay(badLink), "energyCanPlay must reject: $bad")
                assertFailsWith<IllegalArgumentException>("mpvCommand must reject: $bad") {
                    ExternalPlayers.mpvCommand(exe, badLink, "CanaryTitle", emptyList(), null, emptyList(), dummyInterceptor)
                }
                assertFailsWith<IllegalArgumentException>("vlcCommand must reject: $bad") {
                    ExternalPlayers.vlcCommand(vlcExe, badLink, "CanaryTitle", null, null, emptyList(), dummyInterceptor)
                }
                assertFalse(ExternalPlayers.openInMpv(badLink, "CanaryTitle", exe = exe).ok, "openInMpv must reject: $bad")
                assertFalse(ExternalPlayers.openInVlc(badLink, "CanaryTitle", exe = vlcExe).ok, "openInVlc must reject: $bad")
                assertFalse(ExternalPlayers.openInEnergy(badLink, "CanaryTitle").ok, "openInEnergy must reject: $bad")
            }
            assertFalse(energyActivated, "energyActivator must never be invoked for rejected URLs")

            // Own TorrentEngine stream URL remains allowed
            val torrentUrl = "http://127.0.0.1:${com.lagradost.desktop.torrent.TorrentEngine.port}/stream/movie.mkv"
            assertTrue(ExternalPlayers.isAllowedPlaybackUrl(torrentUrl), "Own TorrentEngine stream URL should be allowed")
        } finally {
            ExternalPlayers.energyInstalledCheck = origInstalled
            ExternalPlayers.energyLoopbackCheck = origLoopback
            ExternalPlayers.energyActivator = origActivator
        }
    }

    @Test
    fun findUnixMpvFindsExecutableOnPathAndSkipsNonExecutableAndDirectories() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        val dir = Files.createTempDirectory("unix-mpv-path-test").toFile()
        try {
            val dirWithSubdir = File(dir, "bin1").apply { mkdirs() }
            File(dirWithSubdir, "mpv").mkdirs() // directory named mpv must be skipped

            val dirWithNonExec = File(dir, "bin2").apply { mkdirs() }
            val nonExec = File(dirWithNonExec, "mpv").apply {
                writeText("#!/bin/sh\n")
                setExecutable(false, false)
            }

            val dirWithExec = File(dir, "bin3").apply { mkdirs() }
            val execMpv = File(dirWithExec, "mpv").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }

            val pathEnv = listOf(dirWithSubdir.absolutePath, dirWithNonExec.absolutePath, dirWithExec.absolutePath)
                .joinToString(File.pathSeparator)

            val found = ExternalPlayers.findUnixMpv(pathEnv = pathEnv, home = dir.absolutePath, standardDirs = emptyList())
            assertEquals(execMpv.absolutePath, found?.absolutePath)

            // Non-executable file is rejected by ExternalPlayerHints.isValidMpvBinary on non-Windows, accepted as file on Windows
            assertFalse(com.lagradost.desktop.ui.ExternalPlayerHints.isValidMpvBinary(nonExec, isWindows = false))
            assertTrue(com.lagradost.desktop.ui.ExternalPlayerHints.isValidMpvBinary(execMpv, isWindows = false))
            assertTrue(com.lagradost.desktop.ui.ExternalPlayerHints.isValidMpvBinary(nonExec, isWindows = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun findUnixMpvFallsBackToHomeLocalBinAndStandardDirs() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        val dir = Files.createTempDirectory("unix-mpv-fallback-test").toFile()
        try {
            val fakeHome = File(dir, "home").apply { mkdirs() }
            val stdDir = File(dir, "usr-bin").apply { mkdirs() }

            // Nothing exists yet
            assertEquals(null, ExternalPlayers.findUnixMpv(pathEnv = "", home = fakeHome.absolutePath, standardDirs = listOf(stdDir.absolutePath)))

            // Standard dir fallback
            val stdMpv = File(stdDir, "mpv").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }
            assertEquals(
                stdMpv.absolutePath,
                ExternalPlayers.findUnixMpv(pathEnv = "", home = fakeHome.absolutePath, standardDirs = listOf(stdDir.absolutePath))?.absolutePath,
            )

            // ~/.local/bin takes precedence over standardDirs
            val localBin = File(fakeHome, ".local/bin").apply { mkdirs() }
            val localMpv = File(localBin, "mpv").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }
            assertEquals(
                localMpv.absolutePath,
                ExternalPlayers.findUnixMpv(pathEnv = "", home = fakeHome.absolutePath, standardDirs = listOf(stdDir.absolutePath))?.absolutePath,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mpvAndVlcCommandsSanitizeCrLfAndNulInHeadersAndValidateHeaderNames() {
        val headers = linkedMapOf(
            "User-Agent" to "TestUA\r\nX-Canary-UA: 1\u0000tail",
            "X-Custom" to "val\rX-Canary-CR: 2\nline\u0000end",
            "X-Bad\r\nName" to "ok",
            "X-Bad\u0000Name" to "ok",
            "X-Bad:Name" to "ok",
            "X-Bad Name" to "ok",
            "X-Bad\tName" to "ok",
            "" to "ok",
            "X-Valid_Token.1" to "clean-value",
        )
        val referer = "https://ref.example.invalid/\r\nX-Canary-Ref: 1\u0000"
        val testLink = link("https://cdn.example.invalid/v.mp4", referer = referer, headers = headers)

        val mpvCmd = ExternalPlayers.mpvCommand(exe, testLink, "Title")
        for (arg in mpvCmd) {
            assertFalse(arg.contains('\r'), "mpv arg must not contain CR: $arg")
            assertFalse(arg.contains('\n'), "mpv arg must not contain LF: $arg")
            assertFalse(arg.contains('\u0000'), "mpv arg must not contain NUL: $arg")
        }
        assertTrue("--user-agent=TestUAX-Canary-UA: 1tail" in mpvCmd)
        assertTrue("--referrer=https://ref.example.invalid/X-Canary-Ref: 1" in mpvCmd)
        assertTrue("--http-header-fields-append=X-Custom: valX-Canary-CR: 2lineend" in mpvCmd)
        assertTrue("--http-header-fields-append=X-Valid_Token.1: clean-value" in mpvCmd)
        assertFalse(mpvCmd.any { it.startsWith("--http-header-fields-append=X-Bad") })
        assertFalse(mpvCmd.any { it.startsWith("--http-header-fields-append=: ") })

        val vlcCmd = ExternalPlayers.vlcCommand(vlcExe, testLink, "Title")
        try {
            for (arg in vlcCmd) {
                assertFalse(arg.contains('\r'), "vlc arg must not contain CR: $arg")
                assertFalse(arg.contains('\n'), "vlc arg must not contain LF: $arg")
                assertFalse(arg.contains('\u0000'), "vlc arg must not contain NUL: $arg")
            }
            assertTrue("--http-user-agent=TestUAX-Canary-UA: 1tail" in vlcCmd)
            assertTrue("--http-referrer=https://ref.example.invalid/X-Canary-Ref: 1" in vlcCmd)
        } finally {
            if (vlcCmd.last().startsWith("http://127.0.0.1:")) {
                VideoProxyRouter.cancel(vlcCmd.last())
            }
        }

        val directVlcCmd = ExternalPlayers.vlcCommand(
            exe = vlcExe,
            address = "https://cdn.example.invalid/v.mp4",
            ua = "DirectUA\r\nX-Injected: 1\u0000",
            referer = "https://ref.example.invalid/\r\nX-Injected-Ref: 1\u0000",
            title = "Title",
            subtitleFile = null,
            startSeconds = null,
        )
        for (arg in directVlcCmd) {
            assertFalse(arg.contains('\r'), "direct vlc arg must not contain CR: $arg")
            assertFalse(arg.contains('\n'), "direct vlc arg must not contain LF: $arg")
            assertFalse(arg.contains('\u0000'), "direct vlc arg must not contain NUL: $arg")
        }
        assertTrue("--http-user-agent=DirectUAX-Injected: 1" in directVlcCmd)
        assertTrue("--http-referrer=https://ref.example.invalid/X-Injected-Ref: 1" in directVlcCmd)
    }

    @Test
    fun blankSanitizedHeadersFallbackOrAreOmitted() {
        val blankHeaders = mapOf(
            "User-Agent" to " \r\n\u0000 ",
            "Referer" to "\r\n\u0000",
            "X-Empty-After-Strip" to "\r\n\u0000   ",
        )
        val linkWithBlankReferer = link("https://cdn.example.invalid/v.mp4", referer = "\r\n\u0000", headers = blankHeaders)

        val mpvCmd = ExternalPlayers.mpvCommand(exe, linkWithBlankReferer, "Title")
        assertTrue("--user-agent=${com.lagradost.cloudstream3.USER_AGENT}" in mpvCmd)
        assertFalse(mpvCmd.any { it.startsWith("--referrer=") })
        assertFalse(mpvCmd.any { it.startsWith("--http-header-fields-append=X-Empty-After-Strip") })

        val vlcCmd = ExternalPlayers.vlcCommand(vlcExe, linkWithBlankReferer, "Title")
        try {
            assertTrue("--http-user-agent=${com.lagradost.cloudstream3.USER_AGENT}" in vlcCmd)
            assertFalse(vlcCmd.any { it.startsWith("--http-referrer=") })
        } finally {
            if (vlcCmd.last().startsWith("http://127.0.0.1:")) {
                VideoProxyRouter.cancel(vlcCmd.last())
            }
        }

        val directVlcCmd = ExternalPlayers.vlcCommand(
            exe = vlcExe,
            address = "https://cdn.example.invalid/v.mp4",
            ua = "\r\n\u0000  ",
            referer = "\r\n\u0000  ",
            title = "Title",
            subtitleFile = null,
            startSeconds = null,
        )
        assertTrue("--http-user-agent=${com.lagradost.cloudstream3.USER_AGENT}" in directVlcCmd)
        assertFalse(directVlcCmd.any { it.startsWith("--http-referrer=") })

        // If header Referer becomes blank after stripping, fall back to sanitized link.referer
        val fallbackRefererLink = link(
            "https://cdn.example.invalid/v.mp4",
            referer = "https://fallback.example.invalid/",
            headers = mapOf("Referer" to "\r\n\u0000"),
        )
        val mpvFallbackCmd = ExternalPlayers.mpvCommand(exe, fallbackRefererLink, "Title")
        assertTrue("--referrer=https://fallback.example.invalid/" in mpvFallbackCmd)
        val vlcFallbackCmd = ExternalPlayers.vlcCommand(vlcExe, fallbackRefererLink, "Title")
        assertTrue("--http-referrer=https://fallback.example.invalid/" in vlcFallbackCmd)
    }

    @Test
    fun findUnixVlcFindsExecutableOnPathAndFallsBackToHomeLocalBinAndStandardDirs() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        val dir = Files.createTempDirectory("unix-vlc-test").toFile()
        try {
            val dirWithSubdir = File(dir, "bin1").apply { mkdirs() }
            File(dirWithSubdir, "vlc").mkdirs()

            val dirWithNonExec = File(dir, "bin2").apply { mkdirs() }
            File(dirWithNonExec, "vlc").apply {
                writeText("#!/bin/sh\n")
                setExecutable(false, false)
            }

            val dirWithExec = File(dir, "bin3").apply { mkdirs() }
            val execVlc = File(dirWithExec, "vlc").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }

            val pathEnv = listOf(dirWithSubdir.absolutePath, dirWithNonExec.absolutePath, dirWithExec.absolutePath)
                .joinToString(File.pathSeparator)
            assertEquals(
                execVlc.absolutePath,
                ExternalPlayers.findUnixVlc(pathEnv = pathEnv, home = dir.absolutePath, standardDirs = emptyList())?.absolutePath,
            )

            val fakeHome = File(dir, "home").apply { mkdirs() }
            val stdDir = File(dir, "usr-bin").apply { mkdirs() }
            assertEquals(null, ExternalPlayers.findUnixVlc(pathEnv = "", home = fakeHome.absolutePath, standardDirs = listOf(stdDir.absolutePath)))

            val stdVlc = File(stdDir, "vlc").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }
            assertEquals(
                stdVlc.absolutePath,
                ExternalPlayers.findUnixVlc(pathEnv = "", home = fakeHome.absolutePath, standardDirs = listOf(stdDir.absolutePath))?.absolutePath,
            )

            val localBin = File(fakeHome, ".local/bin").apply { mkdirs() }
            val localVlc = File(localBin, "vlc").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }
            assertEquals(
                localVlc.absolutePath,
                ExternalPlayers.findUnixVlc(pathEnv = "", home = fakeHome.absolutePath, standardDirs = listOf(stdDir.absolutePath))?.absolutePath,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mpvCommandForwardsAllowedAudioTracksAndSkipsBlockedUrls() {
        val plainLink = runBlocking {
            newExtractorLink("test", "Test", "https://cdn.example.invalid/video.mp4", ExtractorLinkType.VIDEO) {
                this.audioTracks = listOf(
                    com.lagradost.cloudstream3.newAudioFile("https://cdn.example.invalid/audio-en.m4a"),
                    com.lagradost.cloudstream3.newAudioFile("http://127.0.0.1:8080/private.m4a"),
                    com.lagradost.cloudstream3.newAudioFile("file:///etc/passwd"),
                    com.lagradost.cloudstream3.newAudioFile("--script=/tmp/evil.lua"),
                )
            }
        }
        val plainCmd = ExternalPlayers.mpvCommand(exe, plainLink, "Show")
        val sep = plainCmd.indexOf("--")
        val audioArgs = plainCmd.filter { it.startsWith("--audio-file=") }
        assertEquals(listOf("--audio-file=https://cdn.example.invalid/audio-en.m4a"), audioArgs)
        assertTrue(plainCmd.indexOf(audioArgs.first()) in 1 until sep)

        val interceptedLink = runBlocking {
            newExtractorLink("test", "Test", "https://cdn.example.invalid/video.mp4", ExtractorLinkType.VIDEO) {
                this.headers = mapOf("Authorization" to "Bearer secret")
                this.audioTracks = listOf(
                    com.lagradost.cloudstream3.newAudioFile("https://cdn.example.invalid/audio-ja.m4a") {
                        this.headers = mapOf("X-Track-Token" to "abc")
                    }
                )
            }
        }
        val dummyInterceptor = okhttp3.Interceptor { chain -> chain.proceed(chain.request()) }
        val wrappedCmd = ExternalPlayers.mpvCommand(exe, interceptedLink, "Show", interceptor = dummyInterceptor)
        val wrappedAudio = wrappedCmd.firstOrNull { it.startsWith("--audio-file=") }?.removePrefix("--audio-file=")
        try {
            assertTrue(wrappedAudio != null && wrappedAudio.startsWith("http://127.0.0.1:"), "Intercepted audio track should be wrapped via loopback proxy: $wrappedAudio")
        } finally {
            VideoProxyRouter.cancel(wrappedCmd.last())
            VideoProxyRouter.cancel(wrappedAudio)
        }
    }
}
