package com.lagradost.desktop.platform

import com.lagradost.desktop.ui.fluent.Upscaler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupPolicyTest {

    @Test
    fun lowEndPcSkipsHeavyWarmupsCapsWorkersAndSlowsWatchdog() {
        val policy = StartupPolicy.evaluate(
            lowEndDetected = true,
            light = true,
            gpuVideoAllowed = true,
            nativePlayer = true,
            upscaler = Upscaler.Anime4kAHq,
            appLockEnabled = false,
            isWindows = true,
            availableProcessors = 2,
        )

        assertFalse(policy.warmWindowsHelloOnStartup, "Windows Hello probe must be skipped when app lock is disabled")
        assertFalse(policy.warmNativeVideo, "NativeVideo.warmUp must be skipped in light mode")
        assertFalse(policy.prepareSubtitleFonts, "Eager subtitle font extraction must be skipped in light mode")
        assertEquals(Upscaler.Sharp, policy.effectiveUpscaler, "Heavy upscaler must be capped to Sharp on low-end")
        assertTrue(policy.warmUpscalingShaders, "Effective Sharp mode with GPU allowed still evaluates cleanly")
        assertTrue(policy.deferResourceAndDataStoreWarmup, "Resource and DataStore warmup must be deferred in light mode")
        assertTrue(policy.deferAniListRefresh, "AniList refresh must be deferred in light mode")
        assertTrue(policy.deferredWarmupDelayMs > 0L)
        assertTrue(policy.deferredAniListRefreshDelayMs > 0L)
        assertEquals(StartupPolicy.LOW_END_MAX_WORKERS, policy.startupWorkerCount)
        assertEquals(StartupPolicy.LOW_END_WATCHDOG_IDLE_MS, policy.watchdogIdleIntervalMs)
        assertEquals(StartupPolicy.WATCHDOG_OVERDUE_MS, policy.watchdogOverdueIntervalMs)
    }

    @Test
    fun capablePcPreservesWarmupsAndHigherConcurrency() {
        val policy = StartupPolicy.evaluate(
            lowEndDetected = false,
            light = false,
            gpuVideoAllowed = true,
            nativePlayer = true,
            upscaler = Upscaler.Anime4kA,
            appLockEnabled = true,
            isWindows = true,
            availableProcessors = 8,
        )

        assertTrue(policy.warmWindowsHelloOnStartup, "Windows Hello warmup must run when app lock is enabled")
        assertTrue(policy.warmNativeVideo, "NativeVideo.warmUp must run on capable Windows PC when nativePlayer and gpuVideoAllowed")
        assertTrue(policy.prepareSubtitleFonts, "Subtitle font warmup must run on capable PC")
        assertEquals(Upscaler.Anime4kA, policy.effectiveUpscaler)
        assertTrue(policy.warmUpscalingShaders)
        assertFalse(policy.deferResourceAndDataStoreWarmup)
        assertFalse(policy.deferAniListRefresh)
        assertEquals(0L, policy.deferredWarmupDelayMs)
        assertEquals(0L, policy.deferredAniListRefreshDelayMs)
        assertEquals(4, policy.startupWorkerCount)
        assertEquals(StartupPolicy.STANDARD_WATCHDOG_IDLE_MS, policy.watchdogIdleIntervalMs)
    }

    @Test
    fun nativeVideoAndShadersRespectGpuAndPlayerGates() {
        val noNativePlayer = StartupPolicy.evaluate(
            lowEndDetected = false,
            light = false,
            gpuVideoAllowed = true,
            nativePlayer = false,
            upscaler = Upscaler.Off,
            isWindows = true,
            availableProcessors = 4,
        )
        assertFalse(noNativePlayer.warmNativeVideo, "NativeVideo.warmUp must not run when nativePlayer is false")
        assertFalse(noNativePlayer.warmUpscalingShaders, "Shaders must not unpack when upscaler is Off")

        val noGpu = StartupPolicy.evaluate(
            lowEndDetected = false,
            light = false,
            gpuVideoAllowed = false,
            nativePlayer = true,
            upscaler = Upscaler.Fsr,
            isWindows = true,
            availableProcessors = 4,
        )
        assertFalse(noGpu.warmNativeVideo, "NativeVideo.warmUp must not run when gpuVideoAllowed is false")
        assertFalse(noGpu.warmUpscalingShaders, "Shaders must not unpack when gpuVideoAllowed is false")

        val nonWindows = StartupPolicy.evaluate(
            lowEndDetected = false,
            light = false,
            gpuVideoAllowed = true,
            nativePlayer = true,
            upscaler = Upscaler.Fsr,
            isWindows = false,
            availableProcessors = 4,
        )
        assertFalse(nonWindows.warmNativeVideo, "NativeVideo.warmUp is Windows-only")
    }

    @Test
    fun workerCountAlwaysCappedAtTwoOnLowEndEvenIfMoreCoresReported() {
        assertEquals(2, StartupPolicy.startupWorkerCountFor(lowEndDetected = true, availableProcessors = 8))
        assertEquals(2, StartupPolicy.startupWorkerCountFor(lowEndDetected = true, availableProcessors = 1))
        assertEquals(2, StartupPolicy.startupWorkerCountFor(lowEndDetected = false, availableProcessors = 1))
        assertEquals(3, StartupPolicy.startupWorkerCountFor(lowEndDetected = false, availableProcessors = 3))
        assertEquals(4, StartupPolicy.startupWorkerCountFor(lowEndDetected = false, availableProcessors = 16))
    }
}
