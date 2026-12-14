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
}
