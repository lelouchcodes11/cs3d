package com.lagradost.desktop.player

import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.lagradost.desktop.ui.fluent.Appearance
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SoftwarePlaybackPolicyTest {
    private lateinit var prevPerformance: PerformanceMode
    private lateinit var prevApi: String
    private var prevFellBack = false
    private lateinit var prevNote: String

    @BeforeTest
    fun setUp() {
        prevPerformance = Appearance.performance
        prevApi = Graphics.api
        prevFellBack = Graphics.fellBack
        prevNote = Graphics.note
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
        PlaybackGovernor.force(0)
    }

    @AfterTest
    fun tearDown() {
        PlaybackGovernor.force(0)
        Appearance.performance = prevPerformance
        Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
    }

    @Test
    fun capableDesktopWithHwdecPreservesFullAutoSelectionAndDefaults() {
        val policy = Graphics.CapabilityPolicy(gpuVideoAllowed = true, hwdecAllowed = true)
        val budget = SoftwarePlaybackPolicy.compute(
            light = false,
            graphicsPolicy = policy,
            governorLevel = 0,
            hwdec = "auto-copy-safe",
            logicalCpus = 8,
            displayHeight = 2160,
        )

        assertFalse(budget.constrained)
        assertFalse(budget.softwareDecode)
        assertEquals(0, budget.effectiveGovernorLevel)
        assertEquals(2160, budget.autoHeightCap)
        assertEquals(0L, budget.qualityCapPixels)
        assertTrue(budget.smoothAllowed)
        assertTrue(budget.allowSeekThumbs)
        assertNull(budget.zimgScaler)
        assertNull(budget.swsScaler)
        assertNull(budget.vdLavcThreads)
        assertEquals("vo", budget.framedrop)
        assertFalse(budget.vdLavcFast)
        assertEquals("default", budget.vdLavcSkipLoopFilter)
        assertEquals(emptyList(), MpvPlayer.resolveSoftwareVoOptions(budget))
    }

    @Test
    fun lowEndModeComputesProactiveConstrainedBudget() {
        val policy = Graphics.CapabilityPolicy(gpuVideoAllowed = true, hwdecAllowed = true)
        val budget = SoftwarePlaybackPolicy.compute(
            light = true,
            graphicsPolicy = policy,
            governorLevel = 0,
            hwdec = "auto-copy-safe",
            logicalCpus = 2,
            displayHeight = 2160,
        )

        assertTrue(budget.constrained)
        assertFalse(budget.softwareDecode)
        assertEquals(1, budget.effectiveGovernorLevel)
        assertEquals(720, budget.autoHeightCap)
        assertEquals(SoftwarePlaybackPolicy.PROACTIVE_QUALITY_CAP_PIXELS, budget.qualityCapPixels)
        assertFalse(budget.smoothAllowed)
        assertFalse(budget.allowSeekThumbs)
        assertEquals("bilinear", budget.zimgScaler)
        assertEquals("fast-bilinear", budget.swsScaler)
        assertEquals(2, budget.vdLavcThreads)
        assertEquals("decoder+vo", budget.framedrop)
        assertFalse(budget.vdLavcFast)
        assertEquals("default", budget.vdLavcSkipLoopFilter)

        val opts = MpvPlayer.resolveSoftwareVoOptions(budget).toMap()
        assertEquals("bilinear", opts["zimg-scaler"])
        assertEquals("fast-bilinear", opts["sws-scaler"])
        assertEquals("2", opts["vd-lavc-threads"])
        assertEquals("decoder+vo", opts["framedrop"])
    }

    @Test
    fun restrictedGraphicsComputesProactiveSoftwareDecodeBudget() {
        val policy = Graphics.CapabilityPolicy(
            gpuVideoAllowed = false,
            hwdecAllowed = false,
            reason = "safe graphics / software renderer",
        )
        val budget = SoftwarePlaybackPolicy.compute(
            light = false,
            graphicsPolicy = policy,
            governorLevel = 0,
            hwdec = "no",
            logicalCpus = 8,
            displayHeight = 1440,
        )

        assertTrue(budget.constrained)
        assertTrue(budget.softwareDecode)
        assertEquals(1, budget.effectiveGovernorLevel)
        assertEquals(720, budget.autoHeightCap)
        assertEquals(SoftwarePlaybackPolicy.PROACTIVE_QUALITY_CAP_PIXELS, budget.qualityCapPixels)
        assertFalse(budget.smoothAllowed)
        assertFalse(budget.allowSeekThumbs)
        assertEquals("bilinear", budget.zimgScaler)
        assertEquals("fast-bilinear", budget.swsScaler)
        assertEquals(4, budget.vdLavcThreads)
        assertEquals("decoder+vo", budget.framedrop)
        assertTrue(budget.vdLavcFast)
        assertEquals("default", budget.vdLavcSkipLoopFilter)

        val opts = MpvPlayer.resolveSoftwareVoOptions(budget).toMap()
        assertEquals("bilinear", opts["zimg-scaler"])
        assertEquals("fast-bilinear", opts["sws-scaler"])
        assertEquals("4", opts["vd-lavc-threads"])
        assertEquals("decoder+vo", opts["framedrop"])
        assertEquals("yes", opts["vd-lavc-fast"])
    }

    @Test
    fun combinedGovernorStepDownsTightenBudgetProgressively() {
        val unrestricted = Graphics.CapabilityPolicy(gpuVideoAllowed = true, hwdecAllowed = true)
        val level1 = SoftwarePlaybackPolicy.compute(
            light = false,
            graphicsPolicy = unrestricted,
            governorLevel = 1,
            hwdec = "auto-copy-safe",
            logicalCpus = 8,
            displayHeight = 2160,
        )
        assertEquals(1080, level1.autoHeightCap)
        assertEquals(0L, level1.qualityCapPixels)
        assertFalse(level1.smoothAllowed)
        assertFalse(level1.vdLavcFast)

        val level2 = SoftwarePlaybackPolicy.compute(
            light = false,
            graphicsPolicy = unrestricted,
            governorLevel = 2,
            hwdec = "auto-copy-safe",
            logicalCpus = 8,
            displayHeight = 2160,
        )
        assertEquals(720, level2.autoHeightCap)
        assertEquals(1_100_000L, level2.qualityCapPixels)
        assertTrue(level2.vdLavcFast)
        assertEquals("default", level2.vdLavcSkipLoopFilter)

        val level3 = SoftwarePlaybackPolicy.compute(
            light = true,
            graphicsPolicy = Graphics.CapabilityPolicy(gpuVideoAllowed = false, hwdecAllowed = false),
            governorLevel = 3,
            hwdec = "no",
            logicalCpus = 2,
            displayHeight = 2160,
        )
        assertEquals(720, level3.autoHeightCap)
        assertEquals(560_000L, level3.qualityCapPixels)
        assertEquals(2, level3.vdLavcThreads)
        assertTrue(level3.vdLavcFast)
        assertEquals("nonref", level3.vdLavcSkipLoopFilter)
    }

    @Test
    fun hlsProxyAndMpvPlayerEditionSelectionRespectPolicyCapAndPreserveManualOverride() {
        val variants = listOf(
            HlsProxy.Variant(width = 1280, height = 720, bandwidth = 2_500_000L),
            HlsProxy.Variant(width = 1920, height = 1080, bandwidth = 5_000_000L),
            HlsProxy.Variant(width = 3840, height = 2160, bandwidth = 15_000_000L),
        )

        // Capable 4K display picks 2160p
        val capableCap = SoftwarePlaybackPolicy.autoHeightCap(
            light = false,
            graphicsPolicy = Graphics.CapabilityPolicy(gpuVideoAllowed = true, hwdecAllowed = true),
            governorLevel = 0,
            hwdec = "auto-copy-safe",
            displayHeight = 2160,
        )
        assertEquals(2, HlsProxy.bestFor(variants, cap = capableCap))
        assertEquals(2, MpvPlayer.selectEditionIndex(variants, videoChosen = false, cap = capableCap))

        // Low-end mode caps automatic selection to 720p
        Appearance.performance = PerformanceMode.Light
        assertEquals(0, HlsProxy.bestFor(variants))
        assertEquals(0, MpvPlayer.selectEditionIndex(variants, videoChosen = false))

        // Safe graphics mode also caps automatic selection to 720p
        Appearance.performance = PerformanceMode.Full
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        assertEquals(0, HlsProxy.bestFor(variants))
        assertEquals(0, MpvPlayer.selectEditionIndex(variants, videoChosen = false))

        // Manual quality selection (videoChosen = true) bypasses automatic edition selection
        assertNull(MpvPlayer.selectEditionIndex(variants, videoChosen = true))
    }

    @Test
    fun dashQualityAndDashProxyRespectPolicyCapAndManualExactOverride() {
        val reps = listOf(
            DashQuality.Rep(bandwidth = 2_000_000L, height = 720),
            DashQuality.Rep(bandwidth = 5_000_000L, height = 1080),
            DashQuality.Rep(bandwidth = 14_000_000L, height = 2160),
        )

        // Safe graphics auto selection picks 720p
        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        val autoPick = DashQuality.pick(reps, SoftwarePlaybackPolicy.autoHeightCap(), cap = 0L, exact = 0L)
        assertEquals(720, autoPick?.height)

        // Manual exact bandwidth still overrides height cap even in safe graphics mode
        val manualPick = DashQuality.pick(reps, SoftwarePlaybackPolicy.autoHeightCap(), cap = 0L, exact = 14_000_000L)
        assertEquals(2160, manualPick?.height)

        // End-to-end check through DashProxy live manifest trimming
        val liveMpd = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" minimumUpdatePeriod="PT4S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <Representation id="v720" bandwidth="2000000" height="720"/>
   <Representation id="v1080" bandwidth="5000000" height="1080"/>
   <Representation id="v2160" bandwidth="14000000" height="2160"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/live.mpd") { ex ->
            ex.sendResponseHeaders(200, liveMpd.size.toLong())
            ex.responseBody.write(liveMpd)
            ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var wrapped: String? = null
        try {
            wrapped = DashProxy.wrap("http://127.0.0.1:${server.address.port}/live.mpd", emptyMap())
            val client = OkHttpClient()
            val body = client.newCall(Request.Builder().url(wrapped).build()).execute().use { r ->
                assertEquals(200, r.code)
                r.body.string()
            }
            assertTrue(body.contains("""id="v720""""), "Safe graphics live DASH must trim to 720p: $body")
            assertFalse(body.contains("""id="v1080""""), "Safe graphics live DASH must drop 1080p: $body")
            assertFalse(body.contains("""id="v2160""""), "Safe graphics live DASH must drop 2160p: $body")
        } finally {
            wrapped?.let { DashProxy.cancel(it) }
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }

    @Test
    fun onDemandDashRespectsPolicyHeightCapUnderLowEndAndSafeGraphics() {
        val xml = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S">
 <Period>
  <AdaptationSet contentType="video" mimeType="video/mp4">
   <Representation id="v720" bandwidth="2000000" height="720" codecs="avc1.64001f">
    <BaseURL>video720.mp4</BaseURL>
    <SegmentBase indexRange="0-10"/>
   </Representation>
   <Representation id="v1080" bandwidth="5000000" height="1080" codecs="avc1.640028">
    <BaseURL>video1080.mp4</BaseURL>
    <SegmentBase indexRange="0-10"/>
   </Representation>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/manifest.mpd") { ex ->
            ex.sendResponseHeaders(200, xml.size.toLong())
            ex.responseBody.write(xml)
            ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        try {
            val url = "http://127.0.0.1:${server.address.port}/manifest.mpd"

            // Capable PC selects 1080p
            val capable = OnDemandDash.resolve(url, emptyMap())
            assertNotNull(capable)
            assertEquals(1080, capable.height)
            capable.cancelAll()

            // Low-end PC mode caps to 720p
            Appearance.performance = PerformanceMode.Light
            val lowEnd = OnDemandDash.resolve(url, emptyMap())
            assertNotNull(lowEnd)
            assertEquals(720, lowEnd.height)
            lowEnd.cancelAll()

            // Safe graphics mode caps to 720p
            Appearance.performance = PerformanceMode.Full
            Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
            val safeGfx = OnDemandDash.resolve(url, emptyMap())
            assertNotNull(safeGfx)
            assertEquals(720, safeGfx.height)
            safeGfx.cancelAll()
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            server.stop(0)
        }
    }
}
