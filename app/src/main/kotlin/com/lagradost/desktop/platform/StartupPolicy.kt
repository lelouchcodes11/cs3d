package com.lagradost.desktop.platform

import android.content.Context
import com.lagradost.cloudstream3.utils.BiometricAuthenticator
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Upscaler

/**
 * Pure, hardware-aware startup budget policy that coordinates background probes,
 * warmups, startup worker concurrency, and hang watchdog cadence.
 */
data class StartupPolicy(
    val lowEndDetected: Boolean,
    val light: Boolean,
    val warmWindowsHelloOnStartup: Boolean,
    val warmNativeVideo: Boolean,
    val prepareSubtitleFonts: Boolean,
    val effectiveUpscaler: Upscaler,
    val warmUpscalingShaders: Boolean,
    val deferResourceAndDataStoreWarmup: Boolean,
    val deferAniListRefresh: Boolean,
    val deferredWarmupDelayMs: Long,
    val deferredAniListRefreshDelayMs: Long,
    val startupWorkerCount: Int,
    val watchdogIdleIntervalMs: Long,
    val watchdogOverdueIntervalMs: Long,
) {
    companion object {
        const val LOW_END_MAX_WORKERS = 2
        const val STANDARD_MIN_WORKERS = 2
        const val STANDARD_MAX_WORKERS = 4
        const val STANDARD_WATCHDOG_IDLE_MS = 500L
        const val LOW_END_WATCHDOG_IDLE_MS = 1_000L
        const val WATCHDOG_OVERDUE_MS = 200L
        const val LOW_END_DEFERRED_WARMUP_DELAY_MS = 4_000L
        const val LOW_END_DEFERRED_ANILIST_DELAY_MS = 8_000L

        /** Pure evaluation of startup decisions from explicit hardware and preference flags. */
        fun evaluate(
            lowEndDetected: Boolean,
            light: Boolean,
            gpuVideoAllowed: Boolean,
            nativePlayer: Boolean,
            upscaler: Upscaler = Upscaler.Off,
            appLockEnabled: Boolean = false,
            isWindows: Boolean = DesktopPlatform.isWindows,
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): StartupPolicy {
            val effectiveUpscaler = upscaler.effectiveForLowEnd(light)
            return StartupPolicy(
                lowEndDetected = lowEndDetected,
                light = light,
                warmWindowsHelloOnStartup = appLockEnabled,
                warmNativeVideo = isWindows && !light && nativePlayer && gpuVideoAllowed,
                prepareSubtitleFonts = !light,
                effectiveUpscaler = effectiveUpscaler,
                warmUpscalingShaders = gpuVideoAllowed && effectiveUpscaler != Upscaler.Off,
                deferResourceAndDataStoreWarmup = light,
                deferAniListRefresh = light,
                deferredWarmupDelayMs = if (light) LOW_END_DEFERRED_WARMUP_DELAY_MS else 0L,
                deferredAniListRefreshDelayMs = if (light) LOW_END_DEFERRED_ANILIST_DELAY_MS else 0L,
                startupWorkerCount = startupWorkerCountFor(lowEndDetected, availableProcessors),
                watchdogIdleIntervalMs = if (lowEndDetected || light) LOW_END_WATCHDOG_IDLE_MS else STANDARD_WATCHDOG_IDLE_MS,
                watchdogOverdueIntervalMs = WATCHDOG_OVERDUE_MS,
            )
        }

        fun startupWorkerCountFor(
            lowEndDetected: Boolean = LowEnd.detected,
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): Int = if (lowEndDetected) {
            LOW_END_MAX_WORKERS
        } else {
            availableProcessors.coerceIn(STANDARD_MIN_WORKERS, STANDARD_MAX_WORKERS)
        }

        /**
         * Early startup snapshot before [Appearance.load] has run (reads [Appearance.lightFromPrefs]).
         */
        fun forEarlyStartup(context: Context? = if (AndroidRuntime.isInitialized) AndroidRuntime.context else null): StartupPolicy {
            val light = Appearance.lightFromPrefs()
            val appLockEnabled = context?.let { runCatching { BiometricAuthenticator.isAuthEnabled(it) }.getOrDefault(false) } ?: false
            return evaluate(
                lowEndDetected = LowEnd.detected,
                light = light,
                gpuVideoAllowed = Graphics.gpuVideoAllowed,
                nativePlayer = Appearance.nativePlayer,
                upscaler = Appearance.upscaler,
                appLockEnabled = appLockEnabled,
            )
        }

        /**
         * Post-load runtime snapshot using live [Appearance.light] and [Graphics.gpuVideoAllowed].
         */
        fun current(context: Context? = if (AndroidRuntime.isInitialized) AndroidRuntime.context else null): StartupPolicy {
            val appLockEnabled = context?.let { runCatching { BiometricAuthenticator.isAuthEnabled(it) }.getOrDefault(false) } ?: false
            return evaluate(
                lowEndDetected = LowEnd.detected,
                light = Appearance.light,
                gpuVideoAllowed = Graphics.gpuVideoAllowed,
                nativePlayer = Appearance.nativePlayer,
                upscaler = Appearance.upscaler,
                appLockEnabled = appLockEnabled,
            )
        }
    }
}
