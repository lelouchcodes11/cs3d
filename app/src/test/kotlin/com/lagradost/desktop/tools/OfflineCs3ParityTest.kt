package com.lagradost.desktop.tools

import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.isolate.AppContainerLauncher
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.isolate.RemoteMainAPI
import com.lagradost.desktop.player.ClearKeyLicense
import com.lagradost.desktop.player.Mpv
import com.lagradost.desktop.player.MpvPlayer
import com.lagradost.desktop.player.VideoProxyRouter
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.runtime.web.WebRuntime
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deterministic offline PR parity gate exercising synthetic in-repo .cs3 fixtures:
 * - Plugin and BasePlugin loading via PluginManager
 * - Windows AppContainer isolation (Where.Sandbox + RemoteMainAPI IPC) without in-app fallback
 * - PluginManager.settingsOnlyInstanceResult classifying BasePlugin as Skipped (zero false positives)
 * - WebView construction without HeadlessException
 * - VideoProxyRouter (HlsProxy, DashProxy, RangeProxy), ClearKeyLicense, and headless MpvPlayer against local loopback HTTP servers
 */
class OfflineCs3ParityTest {
    private lateinit var tempDataDir: File
    private var prevAllowedHosts: Set<String> = emptySet()
    private var prevMpvHeadless: Boolean = false
    private val loadedPaths = mutableListOf<String>()

    private fun fixturesDir(): File {
        val prop = System.getProperty("cloudstream.offline.fixtures.dir")
        val dir = if (!prop.isNullOrBlank()) File(prop) else File("build/offline-cs3-fixtures")
        assertTrue(dir.isDirectory, "Expected compiled offline .cs3 fixtures directory at ${dir.absolutePath}")
        return dir
    }

    private fun fixtureFile(name: String): File {
        val f = File(fixturesDir(), "$name.cs3")
        assertTrue(f.isFile && f.length() > 0L, "Expected compiled fixture ${f.absolutePath}")
        return f
    }

    @BeforeTest
    fun setUp() {
        prevAllowedHosts = PrivateNetworkGuard.testAllowedHosts
        prevMpvHeadless = MpvPlayer.headless
        tempDataDir = File.createTempFile("offline-parity-", "").apply {
            delete()
            mkdirs()
        }
        val activity = DesktopBootstrap.init(tempDataDir)
        DesktopBootstrap.onCreate(activity, loadPlugins = false, activityLifecycle = false)
    }

    @AfterTest
    fun tearDown() {
        for (path in loadedPaths.reversed()) {
            runCatching { PluginManager.unloadPlugin(path) }
            runCatching { PluginManager.dropSettingsOnly(path) }
        }
        loadedPaths.clear()
        MpvPlayer.headless = prevMpvHeadless
        PrivateNetworkGuard.testAllowedHosts = prevAllowedHosts
        if (::tempDataDir.isInitialized) tempDataDir.deleteRecursively()
    }

    @Test
    fun loadsPluginAndBasePluginWithWindowsAppContainerIpcAndSettingsClassification() = runBlocking {
        // Guardrail: isolation must stay enabled and in-app fallback must remain disabled
        assertTrue(Isolation.enabledSetting(), "Isolation.enabledSetting() must remain true")
        assertFalse(Isolation.fallbackAllowed(), "Isolation.fallbackAllowed() must remain false")

        val activity = DesktopBootstrap.activity
        val fullCs3 = fixtureFile("SyntheticFullPlugin")
        val baseCs3 = fixtureFile("SyntheticBasePlugin")
        val noSettingsCs3 = fixtureFile("SyntheticNoSettingsPlugin")

        if (DesktopPlatform.isWindows) {
            assertTrue(AppContainerLauncher.available, "Windows CI must have AppContainer available")
        }

        val fullLoaded = PluginManager.loadPluginFile(
            activity,
            fullCs3,
            PluginData("SyntheticFullPlugin", "local://SyntheticFullPlugin", true, fullCs3.absolutePath, 1),
        )
        assertTrue(fullLoaded, "SyntheticFullPlugin.cs3 should load cleanly")
        loadedPaths += fullCs3.absolutePath

        val baseLoaded = PluginManager.loadPluginFile(
            activity,
            baseCs3,
            PluginData("SyntheticBasePlugin", "local://SyntheticBasePlugin", true, baseCs3.absolutePath, 1),
        )
        assertTrue(baseLoaded, "SyntheticBasePlugin.cs3 should load cleanly")
        loadedPaths += baseCs3.absolutePath

        val noSettingsLoaded = PluginManager.loadPluginFile(
            activity,
            noSettingsCs3,
            PluginData("SyntheticNoSettingsPlugin", "local://SyntheticNoSettingsPlugin", true, noSettingsCs3.absolutePath, 1),
        )
        assertTrue(noSettingsLoaded, "SyntheticNoSettingsPlugin.cs3 should load cleanly")
        loadedPaths += noSettingsCs3.absolutePath

        val mediaApi = APIHolder.getApiFromNameNull("SyntheticMediaProvider")
        assertNotNull(mediaApi, "SyntheticMediaProvider should be registered in APIHolder")
        val baseApi = APIHolder.getApiFromNameNull("SyntheticBaseProvider")
        assertNotNull(baseApi, "SyntheticBaseProvider should be registered in APIHolder")

        if (DesktopPlatform.isWindows) {
            assertEquals(
                Isolation.Where.Sandbox,
                Isolation.whereIs(fullCs3.absolutePath),
                "SyntheticFullPlugin must execute inside Windows AppContainer (Where.Sandbox)",
            )
            assertEquals(
                Isolation.Where.Sandbox,
                Isolation.whereIs(baseCs3.absolutePath),
                "SyntheticBasePlugin must execute inside Windows AppContainer (Where.Sandbox)",
            )
            assertIs<RemoteMainAPI>(mediaApi, "Windows provider must communicate through RemoteMainAPI IPC")
            assertIs<RemoteMainAPI>(baseApi, "Windows BasePlugin provider must communicate through RemoteMainAPI IPC")
        }

        // Exercise MainAPI contract (in-app on Linux, over RemoteMainAPI AppContainer IPC on Windows)
        val home = mediaApi.getMainPage(1, MainPageRequest("Featured", "featured", false))
        assertNotNull(home)
        assertTrue(home.items.flatMap { it.list }.isNotEmpty(), "getMainPage should return fixture items")

        val searchHits = mediaApi.search("http://127.0.0.1:9999")
        assertTrue(!searchHits.isNullOrEmpty(), "search should return fixture results")

        val loadedTitle = mediaApi.load("http://127.0.0.1:9999")
        assertIs<MovieLoadResponse>(loadedTitle, "load should return MovieLoadResponse")
        assertEquals("http://127.0.0.1:9999", loadedTitle.dataUrl)

        // Settings-only classification: Plugin with settings -> Loaded(openSettings != null),
        // Plugin without settings -> Loaded(openSettings == null), BasePlugin -> Skipped (zero false positives)
        val fullSettings = PluginManager.settingsOnlyInstanceResult(activity, fullCs3)
        assertIs<PluginManager.SettingsOnlyResult.Loaded>(fullSettings)
        assertNotNull(fullSettings.plugin.openSettings, "SyntheticFullPlugin should declare openSettings")

        val noSettingsResult = PluginManager.settingsOnlyInstanceResult(activity, noSettingsCs3)
        assertIs<PluginManager.SettingsOnlyResult.Loaded>(noSettingsResult)
        assertNull(noSettingsResult.plugin.openSettings, "SyntheticNoSettingsPlugin should have null openSettings")

        val baseSettings = PluginManager.settingsOnlyInstanceResult(activity, baseCs3)
        assertIs<PluginManager.SettingsOnlyResult.Skipped>(
            baseSettings,
            "BasePlugin without settings page must be classified as Skipped, not Failed",
        )
        assertNull(
            PluginManager.settingsOnlyInstance(activity, baseCs3),
            "settingsOnlyInstance compatibility wrapper should return null for BasePlugin",
        )
    }

    @Test
    fun webViewConstructsWithoutHeadlessException() {
        if (DesktopPlatform.isWindows) {
            assertTrue(WebRuntime.usesWebView2, "Windows parity requires the native WebView2 runtime")
        }
        val webView = WebView(DesktopBootstrap.activity)
        try {
            webView.getSettings().setJavaScriptEnabled(true)
            webView.setWebViewClient(WebViewClient())
            assertTrue(webView.getSettings().getJavaScriptEnabled(), "WebView settings should remain configurable")
            if (DesktopPlatform.isWindows) {
                val finished = CountDownLatch(1)
                webView.setWebViewClient(object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (url?.startsWith("data:") == true) finished.countDown()
                    }
                })
                webView.loadData("<title>CloudStream WebView2 parity</title>", "text/html", null)
                assertTrue(finished.await(30, TimeUnit.SECONDS), "WebView2 must finish loading a local page")
            }
        } finally {
            runCatching { webView.destroy() }
        }
    }

    @Test
    fun loopbackPlaybackExercisesVideoProxyRouterClearKeyAndHeadlessMpv() = runBlocking {
        val activity = DesktopBootstrap.activity
        val fullCs3 = fixtureFile("SyntheticFullPlugin")
        assertTrue(
            PluginManager.loadPluginFile(
                activity,
                fullCs3,
                PluginData("SyntheticFullPlugin", "local://SyntheticFullPlugin", true, fullCs3.absolutePath, 1),
            )
        )
        loadedPaths += fullCs3.absolutePath

        val mediaApi = assertNotNull(APIHolder.getApiFromNameNull("SyntheticMediaProvider"))

        val kidHex = "c94a85da7e44563f8f3a687b5bef641c"
        val keyHex = "445450834250887830adbde7c75caa2b"
        fun b64(hex: String) = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })

        val wavPayload = createSilentWav(durationSeconds = 2, sampleRate = 8000)
        val tsSegment = createSyntheticTs(packets = 40)
        val seenHlsInterceptorHeader = AtomicReference<String?>(null)
        val seenRangeInterceptorHeader = AtomicReference<String?>(null)

        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/vod.m3u8") { ex ->
                seenHlsInterceptorHeader.set(ex.requestHeaders.getFirst("X-Offline-Gate"))
                val body = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/seg0.ts") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp2t")
                ex.sendResponseHeaders(200, tsSegment.size.toLong())
                ex.responseBody.use { it.write(tsSegment) }
            }
            createContext("/manifest.mpd") { ex ->
                val mpd = """<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:cenc="urn:mpeg:cenc:2013" type="static" mediaPresentationDuration="PT4S">
  <Period id="1" start="PT0S">
    <AdaptationSet mimeType="audio/mp4" contentType="audio">
      <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="C94A85DA-7E44-563F-8F3A-687B5BEF641C"/>
      <SegmentTemplate timescale="1000" media="seg_${'$'}Number${'$'}.m4s" initialization="init.mp4" startNumber="1">
        <SegmentTimeline><S t="0" d="4000"/></SegmentTimeline>
      </SegmentTemplate>
      <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2"/>
    </AdaptationSet>
  </Period>
</MPD>""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/dash+xml")
                ex.sendResponseHeaders(200, mpd.size.toLong())
                ex.responseBody.use { it.write(mpd) }
            }
            createContext("/init.mp4") { ex ->
                val data = ByteArray(256) { 0x11 }
                ex.responseHeaders.add("Content-Type", "audio/mp4")
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.use { it.write(data) }
            }
            createContext("/seg_1.m4s") { ex ->
                val data = ByteArray(512) { 0x22 }
                ex.responseHeaders.add("Content-Type", "audio/mp4")
                ex.sendResponseHeaders(200, data.size.toLong())
                ex.responseBody.use { it.write(data) }
            }
            createContext("/clearkey") { ex ->
                ex.requestBody.readBytes()
                val json = """{"keys":[{"kty":"oct","k":"${b64(keyHex)}","kid":"${b64(kidHex)}"}],"type":"temporary"}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, json.size.toLong())
                ex.responseBody.use { it.write(json) }
            }
            createContext("/stream.wav") { ex ->
                seenRangeInterceptorHeader.set(ex.requestHeaders.getFirst("X-Offline-Gate"))
                ex.responseHeaders.add("Content-Type", "audio/wav")
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                val rangeHeader = ex.requestHeaders.getFirst("Range")
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val spec = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
                    val start = spec[0].toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(wavPayload.lastIndex) ?: wavPayload.lastIndex
                    val slice = wavPayload.copyOfRange(start, end + 1)
                    ex.responseHeaders.add("Content-Range", "bytes $start-$end/${wavPayload.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    ex.responseBody.use { it.write(slice) }
                } else {
                    ex.sendResponseHeaders(200, wavPayload.size.toLong())
                    ex.responseBody.use { it.write(wavPayload) }
                }
            }
            start()
        }

        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        val base = "http://127.0.0.1:${server.address.port}"
        val client = OkHttpClient()
        val headerInterceptor = Interceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("X-Offline-Gate", "verified").build())
        }

        try {
            val links = mutableListOf<ExtractorLink>()
            assertTrue(mediaApi.loadLinks(base, false, {}, { links += it }))
            val hlsLink = assertNotNull(links.firstOrNull { it.type == ExtractorLinkType.M3U8 })
            val dashLink = assertNotNull(links.firstOrNull { it.type == ExtractorLinkType.DASH && it !is DrmExtractorLink })
            val rangeLink = assertNotNull(links.firstOrNull { it.type == ExtractorLinkType.VIDEO })
            val clearKeyLink = assertNotNull(links.filterIsInstance<DrmExtractorLink>().firstOrNull { it.uuid == CLEARKEY_DRM_UUID })

            // 1. HlsProxy via VideoProxyRouter
            val wrappedHls = VideoProxyRouter.wrap(hlsLink, interceptor = headerInterceptor)
            try {
                assertTrue(wrappedHls.startsWith("http://127.0.0.1:"), "HLS should be wrapped on loopback: $wrappedHls")
                val playlist = client.newCall(Request.Builder().url(wrappedHls).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    resp.body.string()
                }
                assertTrue(playlist.startsWith("#EXTM3U"), "HlsProxy should serve rewritten m3u8")
                assertEquals("verified", seenHlsInterceptorHeader.get(), "HlsProxy should apply interceptor header")
                val segLine = assertNotNull(playlist.lineSequence().firstOrNull { it.isNotBlank() && !it.startsWith("#") })
                val segUrl = URI.create(wrappedHls).resolve(segLine).toString()
                client.newCall(Request.Builder().url(segUrl).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    val bytes = resp.body.bytes()
                    assertTrue(bytes.isNotEmpty() && bytes[0] == 0x47.toByte(), "HlsProxy segment should contain MPEG-TS sync byte")
                }
            } finally {
                VideoProxyRouter.cancel(wrappedHls)
            }

            // 2. DashProxy via VideoProxyRouter
            val wrappedDash = VideoProxyRouter.wrap(dashLink)
            try {
                assertTrue(wrappedDash.contains("/d/"), "DASH should be wrapped via DashProxy: $wrappedDash")
                client.newCall(Request.Builder().url(wrappedDash).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertTrue(resp.body.string().contains("<MPD"), "DashProxy should serve MPD manifest")
                }
                val initUrl = wrappedDash.substringBeforeLast('/') + "/init.mp4"
                client.newCall(Request.Builder().url(initUrl).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals(256, resp.body.bytes().size)
                }
            } finally {
                VideoProxyRouter.cancel(wrappedDash)
            }

            // 3. RangeProxy via VideoProxyRouter
            val wrappedRange = VideoProxyRouter.wrap(rangeLink, interceptor = headerInterceptor)
            try {
                assertTrue(wrappedRange.startsWith("http://127.0.0.1:"), "VIDEO should be wrapped via RangeProxy: $wrappedRange")
                client.newCall(Request.Builder().url(wrappedRange).header("Range", "bytes=0-127").build()).execute().use { resp ->
                    assertTrue(resp.code in listOf(200, 206), "RangeProxy should answer 200/206, got ${resp.code}")
                    assertEquals(128, resp.body.bytes().size)
                }
                assertEquals("verified", seenRangeInterceptorHeader.get(), "RangeProxy should apply interceptor header")
            } finally {
                VideoProxyRouter.cancel(wrappedRange)
            }

            // 4. ClearKeyLicense against local mock license server
            val keys = ClearKeyLicense.fetch(
                licenseUrl = assertNotNull(clearKeyLink.licenseUrl),
                manifestUrl = clearKeyLink.url,
                headers = mapOf("Referer" to clearKeyLink.referer),
                client = client,
            )
            assertEquals(listOf(kidHex to keyHex), keys, "ClearKeyLicense should fetch and parse local JWK keys")

            // 5. ExtensionHarness.probe via VideoProxyRouter
            assertTrue(ExtensionHarness.probe(hlsLink).startsWith("m3u8 ok"), "ExtensionHarness.probe should pass HLS via VideoProxyRouter")
            assertEquals("dash ok", ExtensionHarness.probe(dashLink), "ExtensionHarness.probe should pass DASH via VideoProxyRouter")
            assertTrue(ExtensionHarness.probe(rangeLink).startsWith("media"), "ExtensionHarness.probe should pass Range via VideoProxyRouter")

            // 6. Headless MpvPlayer playback through VideoProxyRouter against local mock server
            val mpvUnavailable = Mpv.unavailableReason
            if (mpvUnavailable != null && !DesktopPlatform.isWindows && System.getenv("CI") == null) {
                assumeTrue("libmpv not available locally: $mpvUnavailable", false)
            }
            val mpvStatus = ExtensionHarness.mpvProbe(rangeLink, openTimeoutMs = 15_000L, playWaitMs = 800L)
            assertTrue(
                mpvStatus.startsWith("PLAY") || mpvStatus.startsWith("OPENED"),
                "Headless MpvPlayer should open and play local stream via VideoProxyRouter, got: $mpvStatus",
            )
        } finally {
            server.stop(0)
        }
    }

    private fun createSyntheticTs(packets: Int): ByteArray =
        ByteArray(packets * 188).also { buf ->
            for (p in 0 until packets) {
                buf[p * 188] = 0x47
                buf[p * 188 + 1] = (p and 0x1F).toByte()
            }
        }

    private fun createSilentWav(durationSeconds: Int, sampleRate: Int): ByteArray {
        val dataSize = durationSeconds * sampleRate
        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // PCM format
        header.putShort(1) // mono
        header.putInt(sampleRate)
        header.putInt(sampleRate) // byte rate (8-bit mono)
        header.putShort(1) // block align
        header.putShort(8) // bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        out.write(header.array())
        out.write(ByteArray(dataSize) { 0x80.toByte() }) // 8-bit unsigned PCM silence
        return out.toByteArray()
    }
}
