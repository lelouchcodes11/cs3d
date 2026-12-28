package com.lagradost.desktop.player

import com.lagradost.desktop.ui.fluent.Upscaler
import com.lagradost.desktop.ui.fluent.UpscalerEffectiveState
import com.lagradost.desktop.ui.fluent.UpscalerStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VideoEffectsAndDiskCacheTest {

    @Test
    fun matchingPresetRecognizesAllCuratedLooksAndCustom() {
        for (preset in VideoLookPreset.entries) {
            assertEquals(
                preset,
                VideoEffects.matchingPreset(
                    brightness = preset.brightness,
                    contrast = preset.contrast,
                    saturation = preset.saturation,
                    gamma = preset.gamma,
                ),
            )
        }
        assertNull(VideoEffects.matchingPreset(brightness = 13, contrast = -7, saturation = 5, gamma = 2))
    }

    @Test
    fun summaryCombinesUpscalerAndLookPresetCleanly() {
        val activeUpscaler = UpscalerStatus(
            state = UpscalerEffectiveState.Active,
            mode = Upscaler.Anime4kA,
            heavyOnLowEnd = false,
            fellBack = false,
            canApplyLive = true,
            nativePlayerPref = true,
            effectiveMode = Upscaler.Anime4kA,
        )
        val offUpscaler = UpscalerStatus(
            state = UpscalerEffectiveState.Off,
            mode = Upscaler.Off,
            heavyOnLowEnd = false,
            fellBack = false,
            canApplyLive = false,
        )

        assertEquals("Default", VideoEffects.summary(offUpscaler, 0, 0, 0, 0))
        assertEquals("Anime colors", VideoEffects.summary(offUpscaler, 2, 6, 18, 2))
        assertEquals("Custom", VideoEffects.summary(offUpscaler, 11, 0, 0, 0))
        assertEquals("Anime4K · Mode A", VideoEffects.summary(activeUpscaler, 0, 0, 0, 0))
        assertEquals(
            "Anime4K · Mode A · Deep black",
            VideoEffects.summary(activeUpscaler, -4, 10, 4, -4),
        )
    }

    @Test
    fun diskCacheResolveConfigRespectsLowEndHeadlessAndSizeBounds() {
        val tempRoot = Files.createTempDirectory("cs3d-vcache-test").toFile()
        try {
            val enabledCfg = VideoDiskCache.resolveConfig(
                enabled = true,
                sizeMb = 2048,
                light = false,
                cacheRoot = tempRoot,
            )
            assertTrue(enabledCfg.onDisk)
            assertEquals(File(tempRoot, VideoDiskCache.SUBDIR_NAME), enabledCfg.cacheDir)
            assertEquals("2048MiB", enabledCfg.maxBytes)
            assertEquals("1024MiB", enabledCfg.maxBackBytes)
            assertEquals("180", enabledCfg.cacheSecs)
            assertEquals("120", enabledCfg.readaheadSecs)

            val lowEndCfg = VideoDiskCache.resolveConfig(
                enabled = true,
                sizeMb = 2048,
                light = true,
                cacheRoot = tempRoot,
            )
            assertFalse(lowEndCfg.onDisk)
            assertNull(lowEndCfg.cacheDir)
            assertEquals("48MiB", lowEndCfg.maxBytes)

            val headlessCfg = VideoDiskCache.resolveConfig(
                enabled = true,
                sizeMb = 2048,
                light = false,
                cacheRoot = tempRoot,
                headless = true,
            )
            assertFalse(headlessCfg.onDisk)
            assertEquals("150MiB", headlessCfg.maxBytes)
            assertEquals("32MiB", headlessCfg.maxBackBytes)

            val disabledCfg = VideoDiskCache.resolveConfig(
                enabled = false,
                sizeMb = 2048,
                light = false,
                cacheRoot = tempRoot,
            )
            assertFalse(disabledCfg.onDisk)
            assertEquals("150MiB", disabledCfg.maxBytes)
            assertEquals("32MiB", disabledCfg.maxBackBytes)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun diskCachePruneAndClearManageFilesSafely() {
        val tempRoot = Files.createTempDirectory("cs3d-vcache-prune").toFile()
        try {
            val dir = VideoDiskCache.cacheDir(tempRoot)!!
            dir.mkdirs()
            val fresh = File(dir, "fresh.tmp").apply { writeBytes(ByteArray(2048)) }
            val stale = File(dir, "stale.tmp").apply {
                writeBytes(ByteArray(4096))
                setLastModified(System.currentTimeMillis() - VideoDiskCache.STALE_AGE_MS - 60_000L)
            }
            val empty = File(dir, "empty.tmp").apply { writeBytes(ByteArray(0)) }

            assertEquals(6144L, VideoDiskCache.diskUsageBytes(tempRoot))
            val removed = VideoDiskCache.pruneStale(tempRoot)
            assertEquals(2, removed)
            assertTrue(fresh.exists())
            assertFalse(stale.exists())
            assertFalse(empty.exists())

            val freed = VideoDiskCache.clear(tempRoot)
            assertEquals(2048L, freed)
            assertEquals(0L, VideoDiskCache.diskUsageBytes(tempRoot))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun diskCacheSizeFormattingAndNormalization() {
        assertEquals(512, VideoDiskCache.normalizeSizeMb(200))
        assertEquals(1024, VideoDiskCache.normalizeSizeMb(1000))
        assertEquals(5120, VideoDiskCache.normalizeSizeMb(9999))
        assertEquals("512 MB", VideoDiskCache.formatSizeOption(512))
        assertEquals("1 GB", VideoDiskCache.formatSizeOption(1024))
        assertEquals("5 GB", VideoDiskCache.formatSizeOption(5120))
        assertEquals("0 MB", VideoDiskCache.formatBytes(0L))
        assertEquals("1.5 MB", VideoDiskCache.formatBytes((1.5 * 1024 * 1024).toLong()))
        assertEquals("1.50 GB", VideoDiskCache.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }
}
