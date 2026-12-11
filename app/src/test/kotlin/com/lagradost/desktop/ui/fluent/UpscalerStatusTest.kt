package com.lagradost.desktop.ui.fluent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpscalerStatusTest {

    @Test
    fun safeGraphicsBlocksUpscalingRegardlessOfPreferences() {
        val fallback = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = false,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = false,
            fellBack = true,
        )
        assertEquals(UpscalerEffectiveState.BlockedBySafeGraphics, fallback.state)
        assertEquals("Off (safe graphics)", fallback.playerMenuSummary())
        assertFalse(fallback.canApplyLive)
        assertTrue(fallback.performanceLinkSummary().contains("safe graphics fallback"))

        val explicitSoftware = UpscalerStatus.evaluate(
            upscaler = Upscaler.Fsr,
            gpuVideoAllowed = false,
            nativePlayerPref = true,
            activeSessionNative = null,
            lowEndActive = false,
            fellBack = false,
        )
        assertEquals(UpscalerEffectiveState.BlockedBySafeGraphics, explicitSoftware.state)
        assertEquals("Off (safe graphics)", explicitSoftware.playerMenuSummary())
        assertFalse(explicitSoftware.canApplyLive)
        assertTrue(explicitSoftware.performanceLinkSummary().contains("safe graphics mode"))
    }

    @Test
    fun nativePlayerOffMarksNonOffUpscalerInactiveAndNeverClaimsActive() {
        val inSettings = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = true,
            nativePlayerPref = false,
            activeSessionNative = null,
            lowEndActive = false,
        )
        assertEquals(UpscalerEffectiveState.InactiveNativePlayerOff, inSettings.state)
        assertEquals("Off (GPU player off)", inSettings.playerMenuSummary())
        assertFalse(inSettings.canApplyLive)

        val onStandardPlayer = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = true,
            nativePlayerPref = false,
            activeSessionNative = false,
            lowEndActive = false,
        )
        assertEquals(UpscalerEffectiveState.InactiveNativePlayerOff, onStandardPlayer.state)
        assertEquals("Off (GPU player off)", onStandardPlayer.playerMenuSummary())
        assertFalse(onStandardPlayer.canApplyLive)
    }

    @Test
    fun enabledPreferenceOnStandardSessionReportsPendingNextVideo() {
        val pending = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = false,
            lowEndActive = false,
        )
        assertEquals(UpscalerEffectiveState.PendingNextVideo, pending.state)
        assertEquals("Next video · Anime4K · Mode A", pending.playerMenuSummary())
        assertFalse(pending.canApplyLive)
    }

    @Test
    fun nativeSessionWithGpuAllowedReportsActiveAndCanApplyLive() {
        val active = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = false,
        )
        assertEquals(UpscalerEffectiveState.Active, active.state)
        assertEquals("Anime4K · Mode A", active.playerMenuSummary())
        assertTrue(active.canApplyLive)

        val turningOffOnNative = UpscalerStatus.evaluate(
            upscaler = Upscaler.Off,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = false,
        )
        assertEquals(UpscalerEffectiveState.Off, turningOffOnNative.state)
        assertEquals("Off", turningOffOnNative.playerMenuSummary())
        assertTrue(turningOffOnNative.canApplyLive, "Switching to Off on a live native session must still clear shaders")
    }

    @Test
    fun lowEndPcModeFlagsHeavyUpscalersWithLoadAtLeastTwo() {
        for (mode in Upscaler.entries) {
            assertFalse(mode.isHeavyOnLowEnd(lowEndActive = false), "${mode.name} should not warn when Low-end PC mode is off")
            assertEquals(mode.load >= 2, mode.isHeavyOnLowEnd(lowEndActive = true), "Mismatch for ${mode.name} (load=${mode.load})")
        }

        val heavyStatus = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kAHq,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = true,
        )
        assertTrue(heavyStatus.heavyOnLowEnd)

        val lightStatus = UpscalerStatus.evaluate(
            upscaler = Upscaler.Fsr,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = true,
        )
        assertFalse(lightStatus.heavyOnLowEnd)
    }
}
