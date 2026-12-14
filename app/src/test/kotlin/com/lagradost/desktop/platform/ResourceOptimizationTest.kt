package com.lagradost.desktop.platform

import com.lagradost.desktop.iptv.Channels
import com.lagradost.desktop.player.MpvPlayer
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.desktop.ui.fluent.ImageRenderPolicy
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.shell.ProfileIconCatalog
import com.lagradost.desktop.ui.shell.ProfileIconLoader
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ResourceOptimizationTest {

    @Test
    fun profileIconLoaderBoundsCacheToLruAndClearsOnTrim() {
        ProfileIconLoader.clearCacheForTest()
        try {
            val sample = ProfileIconCatalog.all.take(ProfileIconLoader.MAX_CACHED_ICONS + 12)
            assertTrue(sample.size > ProfileIconLoader.MAX_CACHED_ICONS)
            for (icon in sample) {
                ProfileIconLoader.load(icon.id)
            }
            assertTrue(
                ProfileIconLoader.cachedCount() <= ProfileIconLoader.MAX_CACHED_ICONS,
                "expected LRU cache <= ${ProfileIconLoader.MAX_CACHED_ICONS}, got ${ProfileIconLoader.cachedCount()}",
            )
            ProfileIconLoader.clearCache()
            assertEquals(0, ProfileIconLoader.cachedCount())
        } finally {
            ProfileIconLoader.clearCacheForTest()
        }
    }

    @Test
    fun hangWatchdogSkipsEdtProbesWhileMinimizedAndResumesOnRestore() {
        var now = 10_000L
        val minimized = AtomicBoolean(true)
        var probes = 0
        val monitor = HangWatchdog.WatchdogMonitor(
            jankThresholdMs = 700L,
            hangThresholdMs = 8_000L,
            idleIntervalMs = 500L,
            overdueIntervalMs = 200L,
            clock = { now },
            isMinimized = { minimized.get() },
            postProbe = { probes++ },
            sampleEdtStack = { "" },
            onLogJank = { _, _, _ -> },
            onDumpHang = { _ -> },
        )

        assertEquals(HangWatchdog.MINIMIZED_INTERVAL_MS, monitor.prepareTick())
        assertEquals(0, probes, "minimized watchdog must not wake EDT with probes")

        minimized.set(false)
        assertEquals(500L, monitor.prepareTick())
        assertEquals(1, probes, "restored watchdog must resume normal EDT probes")
    }

    @Test
    fun imageRenderPolicyIsIndependentOfWindowFocusState() {
        val a = ImageRenderPolicy(motion = Motion.Full, light = false, softwareRenderer = false)
        val b = ImageRenderPolicy(motion = Motion.Full, light = false, softwareRenderer = false)
        assertEquals(a, b)
        assertEquals(160, a.imageCrossfadeMs)
        assertEquals(0, ImageRenderPolicy(motion = Motion.Off, light = false, softwareRenderer = false).imageCrossfadeMs)
        assertEquals(0, ImageRenderPolicy(motion = Motion.Full, light = true, softwareRenderer = false).imageCrossfadeMs)
        assertEquals(0, ImageRenderPolicy(motion = Motion.Full, light = false, softwareRenderer = true).imageCrossfadeMs)
    }

    @Test
    fun mpvSubtitleHttpClientReusesCachedClientForSameKey() {
        val c1 = MpvPlayer.subtitleHttpClient(15L, null)
        val c2 = MpvPlayer.subtitleHttpClient(15L, null)
        assertSame(c1, c2, "identical subtitle client config should reuse cached OkHttpClient")
    }

    @Test
    fun streamingSharedPreferencesWriteFileRoundTripsAllTypesAndEscapes() {
        val dir = java.nio.file.Files.createTempDirectory("cs3d-prefs-stream-test").toFile()
        try {
            val file = File(dir, "test_prefs.xml")
            val prefs = SharedPreferencesImpl(file)
            prefs.edit()
                .putString("str", "hello <world> & \"quotes\" 'apos'\r\nline2")
                .putBoolean("bool", true)
                .putInt("int", 42)
                .putLong("long", 9_876_543_210L)
                .putFloat("float", 1.5f)
                .putStringSet("set", setOf("a&b", "c<d"))
                .commit()
            SharedPreferencesImpl.flushAll()

            val reloaded = SharedPreferencesImpl(file)
            assertEquals("hello <world> & \"quotes\" 'apos'\r\nline2", reloaded.getString("str", null))
            assertEquals(true, reloaded.getBoolean("bool", false))
            assertEquals(42, reloaded.getInt("int", 0))
            assertEquals(9_876_543_210L, reloaded.getLong("long", 0L))
            assertEquals(1.5f, reloaded.getFloat("float", 0f))
            assertEquals(setOf("a&b", "c<d"), reloaded.getStringSet("set", null))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamingM3uParserHandlesUtf8BomAndChannels() {
        val lines = sequenceOf(
            "\uFEFF#EXTM3U",
            "#EXTINF:-1 tvg-id=\"ch1\" group-title=\"News\",Channel One",
            "https://example.invalid/live/ch1.m3u8",
        )
        val (channels, _) = Channels.parseM3u(lines, "https://example.invalid/list.m3u")
        assertEquals(1, channels.size)
        assertEquals("Channel One", channels[0].name)
        assertEquals("ch1", channels[0].tvgId)
        assertEquals("News", channels[0].group)
    }

    @Test
    fun desktopMemoryTrimExecutesCleanlyForMinimizedAndPlayback() {
        ProfileIconLoader.clearCacheForTest()
        val first = ProfileIconCatalog.all.first()
        ProfileIconLoader.load(first.id)
        assertTrue(ProfileIconLoader.cachedCount() > 0)

        DesktopMemoryTrim.trimForPlayback()
        assertEquals(0, ProfileIconLoader.cachedCount())

        ProfileIconLoader.load(first.id)
        assertTrue(ProfileIconLoader.cachedCount() > 0)
        DesktopMemoryTrim.trimForMinimized()
        assertEquals(0, ProfileIconLoader.cachedCount())
    }

    @Test
    fun accentPaletteAndFluentColorsHaveStructuralEqualityForFocusStability() {
        val a1 = AccentPalette(
            androidx.compose.ui.graphics.Color(0xFF99EBFF),
            androidx.compose.ui.graphics.Color(0xFF4CC2FF),
            androidx.compose.ui.graphics.Color(0xFF0091F8),
            androidx.compose.ui.graphics.Color(0xFF0078D4),
            androidx.compose.ui.graphics.Color(0xFF0067C0),
            androidx.compose.ui.graphics.Color(0xFF003E92),
            androidx.compose.ui.graphics.Color(0xFF001A68),
        )
        val a2 = AccentPalette(
            androidx.compose.ui.graphics.Color(0xFF99EBFF),
            androidx.compose.ui.graphics.Color(0xFF4CC2FF),
            androidx.compose.ui.graphics.Color(0xFF0091F8),
            androidx.compose.ui.graphics.Color(0xFF0078D4),
            androidx.compose.ui.graphics.Color(0xFF0067C0),
            androidx.compose.ui.graphics.Color(0xFF003E92),
            androidx.compose.ui.graphics.Color(0xFF001A68),
        )
        assertEquals(a1, a2)
        val c1 = com.lagradost.desktop.ui.fluent.fluentColors(dark = true, a = a1)
        val c2 = com.lagradost.desktop.ui.fluent.fluentColors(dark = true, a = a2)
        assertEquals(c1, c2)
    }

    @Test
    fun settingsSyncEpochGatingSkipsSnapshotsUntilMutationOccurs() = kotlinx.coroutines.runBlocking {
        var now = 0L
        var epoch = 1L
        var snapshots = 0
        val sync = com.lagradost.desktop.isolate.IsolatedHost.SettingsSync(
            nanoTime = { now },
            mutationEpoch = { epoch },
        )
        suspend fun runSync() = sync.sync(
            snapshot = {
                snapshots++
                com.lagradost.cloudstream3.mapper.createObjectNode().put("epoch", epoch)
            },
            send = {},
        )
        runSync()
        assertEquals(1, snapshots)
        // 10s later with unchanged epoch: must skip snapshot completely
        now += 10_000_000_000L
        runSync()
        assertEquals(1, snapshots, "unchanged mutationEpoch must skip redundant preference snapshot")
        // Mutation bumps epoch: must immediately snapshot even 1ms later
        epoch++
        now += 1_000_000L
        runSync()
        assertEquals(2, snapshots, "bumped mutationEpoch must trigger immediate snapshot")
    }

    @Test
    fun softImageUsesDistinctMemoryCacheKeyFromRemoteImage() {
        val url = "https://example.invalid/poster.jpg"
        val soft = com.lagradost.desktop.ui.components.buildSoftImageRequest(
            coil3.PlatformContext.INSTANCE,
            url,
            null,
            tiny = false,
            crossfadeMs = 0,
        )
        val tiny = com.lagradost.desktop.ui.components.buildSoftImageRequest(
            coil3.PlatformContext.INSTANCE,
            url,
            null,
            tiny = true,
            crossfadeMs = 0,
        )
        assertEquals("soft:$url", soft?.memoryCacheKey)
        assertEquals("tiny:$url", tiny?.memoryCacheKey)
    }

    @Test
    fun hangWatchdogBacksOffIntervalWhenUnfocused() {
        var now = 10_000L
        val monitor = HangWatchdog.WatchdogMonitor(
            jankThresholdMs = 700L,
            hangThresholdMs = 8_000L,
            idleIntervalMs = 500L,
            overdueIntervalMs = 200L,
            clock = { now },
            isMinimized = { false },
            isUnfocused = { true },
            postProbe = {},
            sampleEdtStack = { "" },
            onLogJank = { _, _, _ -> },
            onDumpHang = { _ -> },
        )
        assertEquals(HangWatchdog.UNFOCUSED_INTERVAL_MS, monitor.prepareTick())
    }

    @Test
    fun subtitleFilesSinglePassCleanParsesSrtAndAssTimingsAccurately() {
        val srt = """
            1
            00:00:02,500 --> 00:00:05,250
            Hello world

            2
            00:01:10,000 --> 00:01:14,750
            Second line
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val cleanSrt = com.lagradost.desktop.player.SubtitleFiles.normalize(srt)
        assertTrue(cleanSrt != null, "expected valid cleaned SRT")
        assertEquals(".srt", cleanSrt.extension)
        assertEquals(2, cleanSrt.cues)
        assertEquals(2_500L, cleanSrt.firstCueMs)
        assertEquals(74_750L, cleanSrt.lastCueMs)
        assertTrue(cleanSrt.profile.sum() == 2)

        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:02:00.00,0:02:05.50,Default,,0,0,0,,Later line
            Dialogue: 0,0:00:01.25,0:00:03.00,Default,,0,0,0,,Earlier line
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val cleanAss = com.lagradost.desktop.player.SubtitleFiles.normalize(ass)
        assertTrue(cleanAss != null, "expected valid cleaned ASS")
        assertEquals(".ass", cleanAss.extension)
        assertEquals(2, cleanAss.cues)
        assertEquals(1_250L, cleanAss.firstCueMs)
        assertEquals(125_500L, cleanAss.lastCueMs)
    }

    @Test
    fun imageQualityDecodeHandlesDirectAndIntermediateScaleWithoutCopyingTwice() {
        val bmp = org.jetbrains.skia.Bitmap().apply {
            allocN32Pixels(240, 360, false)
            erase(0xFF336699.toInt())
            setImmutable()
        }
        val encoded = try {
            org.jetbrains.skia.Image.makeFromBitmap(bmp).use { img ->
                img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes
            }
        } finally {
            bmp.close()
        }

        // Direct 1:1 path
        val direct = com.lagradost.desktop.ui.components.ImageQuality.decode(encoded) { w, h -> w to h }
        assertEquals(240, direct.image.width)
        assertEquals(360, direct.image.height)
        assertEquals(false, direct.isSampled)

        // Intermediate dominant scale path (w < srcW < 2*w)
        val scaled = com.lagradost.desktop.ui.components.ImageQuality.decode(encoded) { _, _ -> 180 to 270 }
        assertEquals(180, scaled.image.width)
        assertEquals(270, scaled.image.height)
        assertEquals(true, scaled.isSampled)
    }

    @Test
    fun m3uAttributeScannerHandlesMultipleAttributesAndPoolsGroups() {
        val lines = sequenceOf(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"id1\" tvg-name=\"Name 1\" tvg-logo=\"https://img.invalid/1.png\" group-title=\"Sports\",Channel 1",
            "https://example.invalid/1.m3u8",
            "#EXTINF:-1 tvg-id=\"id2\" group-title=\"Sports\",Channel 2",
            "https://example.invalid/2.m3u8",
        )
        val (channels, _) = Channels.parseM3u(lines, "https://example.invalid/list.m3u")
        assertEquals(2, channels.size)
        assertEquals("id1", channels[0].tvgId)
        assertEquals("https://img.invalid/1.png", channels[0].logo)
        assertEquals("Sports", channels[0].group)
        assertSame(channels[0].group, channels[1].group, "identical M3U group names should be interned/pooled")
    }

    @Test
    fun pageHostCacheKeysOnlyPrimaryTopLevelTabs() {
        assertEquals("tab:Home", com.lagradost.desktop.ui.shell.PageHostCache.cacheKeyFor(com.lagradost.desktop.core.Route.Home))
        assertEquals("tab:Library", com.lagradost.desktop.ui.shell.PageHostCache.cacheKeyFor(com.lagradost.desktop.core.Route.Library))
        assertEquals("tab:Search", com.lagradost.desktop.ui.shell.PageHostCache.cacheKeyFor(com.lagradost.desktop.core.Route.Search()))
        assertEquals("tab:Settings", com.lagradost.desktop.ui.shell.PageHostCache.cacheKeyFor(com.lagradost.desktop.core.Route.Settings()))
        assertEquals(null, com.lagradost.desktop.ui.shell.PageHostCache.cacheKeyFor(com.lagradost.desktop.core.Route.Search(query = "inception")))
        assertEquals(null, com.lagradost.desktop.ui.shell.PageHostCache.cacheKeyFor(com.lagradost.desktop.core.Route.Settings(page = "player")))
        assertEquals(null, com.lagradost.desktop.ui.shell.PageHostCache.cacheKeyFor(com.lagradost.desktop.core.Route.Details("https://example.invalid", "Api", "Title", null)))
    }
}
