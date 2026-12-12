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

    @Test
    fun nonWindowsReportsUnsupportedPlatformAcrossAllInputs() {
        val nonWindows = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = false,
            isWindows = false,
            nativeBroken = false,
        )
        assertEquals(UpscalerEffectiveState.UnsupportedPlatform, nonWindows.state)
        assertEquals("Windows only", nonWindows.playerMenuSummary())
        assertTrue(nonWindows.performanceLinkSummary().contains("Windows"))
        assertFalse(nonWindows.canApplyLive)

        val nonWindowsEvenWhenSafeGraphicsAndBroken = UpscalerStatus.evaluate(
            upscaler = Upscaler.Off,
            gpuVideoAllowed = false,
            nativePlayerPref = false,
            activeSessionNative = false,
            lowEndActive = true,
            fellBack = true,
            isWindows = false,
            nativeBroken = true,
        )
        assertEquals(UpscalerEffectiveState.UnsupportedPlatform, nonWindowsEvenWhenSafeGraphicsAndBroken.state)
        assertFalse(nonWindowsEvenWhenSafeGraphicsAndBroken.canApplyLive)
    }

    @Test
    fun brokenNativePlayerBlocksUpscalingAfterSafeGraphicsAndBeforeModeStates() {
        val brokenActive = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = false,
            isWindows = true,
            nativeBroken = true,
        )
        assertEquals(UpscalerEffectiveState.BlockedByNativeFailure, brokenActive.state)
        assertEquals("Off (GPU player failed)", brokenActive.playerMenuSummary())
        assertTrue(brokenActive.performanceLinkSummary().contains("paused for this run"))
        assertFalse(brokenActive.canApplyLive)

        val brokenWhenOff = UpscalerStatus.evaluate(
            upscaler = Upscaler.Off,
            gpuVideoAllowed = true,
            nativePlayerPref = false,
            activeSessionNative = false,
            lowEndActive = false,
            isWindows = true,
            nativeBroken = true,
        )
        assertEquals(UpscalerEffectiveState.BlockedByNativeFailure, brokenWhenOff.state)
        assertFalse(brokenWhenOff.canApplyLive)

        val safeGraphicsStillTakesPrecedenceOverBroken = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = false,
            nativePlayerPref = true,
            activeSessionNative = false,
            lowEndActive = false,
            isWindows = true,
            nativeBroken = true,
        )
        assertEquals(UpscalerEffectiveState.BlockedBySafeGraphics, safeGraphicsStillTakesPrecedenceOverBroken.state)
    }

    @Test
    fun performanceLinkSummaryUsesEvaluatedNativePlayerPrefForOffState() {
        val prevNative = Appearance.nativePlayer
        try {
            Appearance.nativePlayer = false
            val withPrefOn = UpscalerStatus.evaluate(
                upscaler = Upscaler.Off,
                gpuVideoAllowed = true,
                nativePlayerPref = true,
                activeSessionNative = null,
                lowEndActive = false,
            )
            assertEquals("Native GPU player is on · Upscaling is off", withPrefOn.performanceLinkSummary())

            Appearance.nativePlayer = true
            val withPrefOff = UpscalerStatus.evaluate(
                upscaler = Upscaler.Off,
                gpuVideoAllowed = true,
                nativePlayerPref = false,
                activeSessionNative = null,
                lowEndActive = false,
            )
            assertEquals("Standard player · Upscaling is off", withPrefOff.performanceLinkSummary())
        } finally {
            Appearance.nativePlayer = prevNative
        }
    }

    @Test
    fun lowEndAndGovernorCapsAreReportedInStatusSummaries() {
        val lowEndCapped = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kA,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = true,
        )
        assertEquals(UpscalerEffectiveState.Active, lowEndCapped.state)
        assertEquals(Upscaler.Sharp, lowEndCapped.effectiveMode)
        assertTrue(lowEndCapped.cappedByLowEnd)
        assertFalse(lowEndCapped.cappedByGovernor)
        assertEquals("Sharp (Low-end PC)", lowEndCapped.playerMenuSummary())
        assertEquals("Sharp active · Anime4K · Mode A capped in Low-end PC mode", lowEndCapped.performanceLinkSummary())

        val governorCapped = UpscalerStatus.evaluate(
            upscaler = Upscaler.Anime4kAHq,
            gpuVideoAllowed = true,
            nativePlayerPref = true,
            activeSessionNative = true,
            lowEndActive = false,
            governorCap = Upscaler.Fsr,
        )
        assertEquals(UpscalerEffectiveState.Active, governorCapped.state)
        assertEquals(Upscaler.Fsr, governorCapped.effectiveMode)
        assertFalse(governorCapped.cappedByLowEnd)
        assertTrue(governorCapped.cappedByGovernor)
        assertEquals("FSR + CAS (GPU load)", governorCapped.playerMenuSummary())
        assertEquals("FSR + CAS active · Anime4K · Mode A capped for GPU load", governorCapped.performanceLinkSummary())
    }
}
