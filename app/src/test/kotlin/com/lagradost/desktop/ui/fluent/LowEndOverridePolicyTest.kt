package com.lagradost.desktop.ui.fluent

import androidx.compose.runtime.State
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.platform.PerformanceMode
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LowEndOverridePolicyTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedPerformance: PerformanceMode = PerformanceMode.Auto
    private var savedMotionChoice: Motion = Motion.Full
    private var savedHoverZoom: Boolean = true
    private var savedSmoothMotion: Boolean = true
    private var savedSeekPreviews: Boolean = true
    private var savedUpscaler: Upscaler = Upscaler.Off
    private var savedComposeAheadProp: String? = null

    @Before
    fun saveState() {
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        savedHoverZoom = Appearance.hoverZoom
        savedSmoothMotion = Appearance.smoothMotion
        savedSeekPreviews = Appearance.seekPreviews
        savedUpscaler = Appearance.upscaler
        savedComposeAheadProp = System.getProperty("cloudstream.composeahead")
    }

    @After
    fun restoreState() {
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        Appearance.hoverZoom = savedHoverZoom
        Appearance.smoothMotion = savedSmoothMotion
        Appearance.seekPreviews = savedSeekPreviews
        Appearance.upscaler = savedUpscaler
        if (savedComposeAheadProp == null) {
            System.clearProperty("cloudstream.composeahead")
        } else {
            System.setProperty("cloudstream.composeahead", savedComposeAheadProp!!)
        }
    }

    @Test
    fun fullModeDoesNotOverrideAnyPreferences() {
        val policy = LowEndOverridePolicy.evaluate(
            lowEndActive = false,
            motionChoice = Motion.Full,
            hoverZoom = true,
            smoothMotion = true,
            seekPreviews = true,
        )
        assertFalse(policy.lowEndActive)
        assertEquals(Motion.Full, policy.effectiveMotion)
        assertFalse(policy.animationsOverridden)
        assertTrue(policy.effectiveHoverZoom)
        assertFalse(policy.hoverZoomOverridden)
        assertTrue(policy.effectiveSmoothMotion)
        assertFalse(policy.smoothMotionOverridden)
        assertTrue(policy.effectiveSeekPreviews)
        assertFalse(policy.seekPreviewsOverridden)
        assertTrue(policy.composeAheadEnabled)
        assertFalse(policy.composeAheadOverridden)
        assertFalse(policy.anyOverridden)
    }

    @Test
    fun animationsAreOverriddenOnlyWhenLightAndMotionFull() {
        val full = LowEndOverridePolicy.evaluate(
            lowEndActive = true,
            motionChoice = Motion.Full,
            hoverZoom = false,
            smoothMotion = false,
            seekPreviews = false,
        )
        assertTrue(full.animationsOverridden)
        assertEquals(Motion.Reduced, full.effectiveMotion)

        val reduced = LowEndOverridePolicy.evaluate(
            lowEndActive = true,
            motionChoice = Motion.Reduced,
            hoverZoom = false,
            smoothMotion = false,
            seekPreviews = false,
        )
        assertFalse(reduced.animationsOverridden)
        assertEquals(Motion.Reduced, reduced.effectiveMotion)

        val off = LowEndOverridePolicy.evaluate(
            lowEndActive = true,
            motionChoice = Motion.Off,
            hoverZoom = false,
            smoothMotion = false,
            seekPreviews = false,
        )
        assertFalse(off.animationsOverridden)
        assertEquals(Motion.Off, off.effectiveMotion)
    }

    @Test
    fun booleanPreferencesAreOverriddenOnlyWhenLightAndSavedTrue() {
        val allOn = LowEndOverridePolicy.evaluate(
            lowEndActive = true,
            motionChoice = Motion.Reduced,
            hoverZoom = true,
            smoothMotion = true,
            seekPreviews = true,
        )
        assertTrue(allOn.hoverZoomOverridden)
        assertFalse(allOn.effectiveHoverZoom)
        assertTrue(allOn.smoothMotionOverridden)
        assertFalse(allOn.effectiveSmoothMotion)
        assertTrue(allOn.seekPreviewsOverridden)
        assertFalse(allOn.effectiveSeekPreviews)
        assertFalse(allOn.composeAheadEnabled)
        assertTrue(allOn.composeAheadOverridden)

        val allOff = LowEndOverridePolicy.evaluate(
            lowEndActive = true,
            motionChoice = Motion.Off,
            hoverZoom = false,
            smoothMotion = false,
            seekPreviews = false,
            composeAheadDisabledByProperty = true,
        )
        assertFalse(allOff.hoverZoomOverridden)
        assertFalse(allOff.smoothMotionOverridden)
        assertFalse(allOff.seekPreviewsOverridden)
        assertFalse(allOff.composeAheadEnabled)
        assertFalse(allOff.composeAheadOverridden)
        assertFalse(allOff.anyOverridden)
    }

    @Test
    fun togglingLowEndModePreservesSavedAppearancePreferences() {
        Appearance.motionChoice = Motion.Full
        Appearance.hoverZoom = true
        Appearance.smoothMotion = true
        Appearance.seekPreviews = true

        Appearance.performance = PerformanceMode.Light
        val lightPolicy = LowEndOverridePolicy.current(composeAheadDisabledByProperty = false)
        assertTrue(lightPolicy.lowEndActive)
        assertTrue(lightPolicy.animationsOverridden)
        assertTrue(lightPolicy.hoverZoomOverridden)
        assertTrue(lightPolicy.smoothMotionOverridden)
        assertTrue(lightPolicy.seekPreviewsOverridden)
        assertEquals(Motion.Reduced, Appearance.motion)
        assertFalse(Appearance.hoverZoomOn)
        assertFalse(Appearance.smoothMotionOn)
        assertFalse(Appearance.seekPreviewsOn)

        // Saved preferences must remain intact
        assertEquals(Motion.Full, Appearance.motionChoice)
        assertTrue(Appearance.hoverZoom)
        assertTrue(Appearance.smoothMotion)
        assertTrue(Appearance.seekPreviews)

        Appearance.performance = PerformanceMode.Full
        val fullPolicy = LowEndOverridePolicy.current(composeAheadDisabledByProperty = false)
        assertFalse(fullPolicy.lowEndActive)
        assertFalse(fullPolicy.anyOverridden)
        assertEquals(Motion.Full, Appearance.motion)
        assertTrue(Appearance.hoverZoomOn)
        assertTrue(Appearance.smoothMotionOn)
        assertTrue(Appearance.seekPreviewsOn)
    }

    @Test
    fun shouldComposeAheadGatesOnAppearanceLightAndSystemProperty() {
        assertFalse(shouldComposeAhead(light = true, disabledByProperty = false))
        assertTrue(shouldComposeAhead(light = false, disabledByProperty = false))
        assertFalse(shouldComposeAhead(light = false, disabledByProperty = true))
        assertFalse(shouldComposeAhead(light = true, disabledByProperty = true))
    }

    @Test
    fun rememberComposeAheadRespondsToManualPerformanceModeAndProperty() {
        System.clearProperty("cloudstream.composeahead")
        Appearance.performance = PerformanceMode.Light

        var latestState: State<Dp>? = null
        compose.setContent {
            latestState = rememberComposeAhead(step = 300.dp)
        }

        compose.waitForIdle()
        assertNull(latestState, "PerformanceMode.Light must disable compose-ahead regardless of hardware")

        Appearance.performance = PerformanceMode.Full
        compose.waitForIdle()
        assertNotNull(latestState, "PerformanceMode.Full must enable compose-ahead regardless of hardware")

        Appearance.performance = PerformanceMode.Smooth
        compose.waitForIdle()
        assertNotNull(latestState, "PerformanceMode.Smooth must keep compose-ahead enabled")

        System.setProperty("cloudstream.composeahead", "false")
        Appearance.performance = PerformanceMode.Full
        compose.waitForIdle()
        assertNull(latestState, "-Dcloudstream.composeahead=false must disable compose-ahead")
    }

    @Test
    fun heavyUpscalersAreCappedInLowEndModeWithoutMutatingSavedPreference() {
        for (mode in Upscaler.entries) {
            val full = LowEndOverridePolicy.evaluate(
                lowEndActive = false,
                motionChoice = Motion.Off,
                hoverZoom = false,
                smoothMotion = false,
                seekPreviews = false,
                composeAheadDisabledByProperty = true,
                upscaler = mode,
            )
            assertEquals(mode, full.effectiveUpscaler)
            assertFalse(full.upscalerOverridden)

            val light = LowEndOverridePolicy.evaluate(
                lowEndActive = true,
                motionChoice = Motion.Off,
                hoverZoom = false,
                smoothMotion = false,
                seekPreviews = false,
                composeAheadDisabledByProperty = true,
                upscaler = mode,
            )
            if (mode.load >= Upscaler.HEAVY_UPSCALER_LOAD) {
                assertEquals(Upscaler.LOW_END_CAP, light.effectiveUpscaler)
                assertTrue(light.upscalerOverridden)
                assertTrue(light.anyOverridden)
            } else {
                assertEquals(mode, light.effectiveUpscaler)
                assertFalse(light.upscalerOverridden)
            }
        }

        Appearance.upscaler = Upscaler.Anime4kA
        Appearance.performance = PerformanceMode.Light
        val currentLight = LowEndOverridePolicy.current(composeAheadDisabledByProperty = true)
        assertEquals(Upscaler.Sharp, currentLight.effectiveUpscaler)
        assertTrue(currentLight.upscalerOverridden)
        assertEquals(Upscaler.Anime4kA, Appearance.upscaler, "Saved Appearance.upscaler must remain intact")

        Appearance.performance = PerformanceMode.Full
        val currentFull = LowEndOverridePolicy.current(composeAheadDisabledByProperty = true)
        assertEquals(Upscaler.Anime4kA, currentFull.effectiveUpscaler)
        assertFalse(currentFull.upscalerOverridden)
    }

    @Test
    fun safeGraphicsForcesLightOverridesAcrossAutoFullAndSmoothWithoutMutatingSavedPrefs() {
        val prevApi = com.lagradost.desktop.platform.Graphics.api
        val prevFellBack = com.lagradost.desktop.platform.Graphics.fellBack
        val prevNote = com.lagradost.desktop.platform.Graphics.note
        try {
            Appearance.motionChoice = Motion.Full
            Appearance.hoverZoom = true
            Appearance.smoothMotion = true
            Appearance.seekPreviews = true
            Appearance.upscaler = Upscaler.Anime4kA

            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
            for (mode in listOf(PerformanceMode.Auto, PerformanceMode.Full, PerformanceMode.Smooth)) {
                Appearance.performance = mode
                assertTrue(com.lagradost.desktop.platform.LowEnd.active(mode), "LowEnd.active must be true for $mode under safe graphics")
                assertTrue(Appearance.light, "Appearance.light must be true for $mode under safe graphics")
                assertEquals(mode, Appearance.performance, "Saved Appearance.performance must not be mutated")

                val policy = LowEndOverridePolicy.current(composeAheadDisabledByProperty = false)
                assertTrue(policy.lowEndActive)
                assertTrue(policy.forcedBySafeGraphics)
                assertTrue(policy.shadowsDisabled)
                assertTrue(policy.offscreenCompositingDisabled)
                assertTrue(policy.animationsOverridden)
                assertTrue(policy.hoverZoomOverridden)
                assertTrue(policy.smoothMotionOverridden)
                assertTrue(policy.seekPreviewsOverridden)
                assertTrue(policy.upscalerOverridden)
                assertEquals(Motion.Reduced, Appearance.motion)
                assertFalse(Appearance.hoverZoomOn)
                assertFalse(Appearance.smoothMotionOn)
                assertFalse(Appearance.seekPreviewsOn)
            }

            // Saved preferences must remain intact after recovering to Direct3D
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            Appearance.performance = PerformanceMode.Full
            val recovered = LowEndOverridePolicy.current(composeAheadDisabledByProperty = false)
            assertFalse(recovered.lowEndActive)
            assertFalse(recovered.forcedBySafeGraphics)
            assertFalse(recovered.shadowsDisabled)
            assertFalse(recovered.offscreenCompositingDisabled)
            assertFalse(recovered.anyOverridden)
            assertEquals(Motion.Full, Appearance.motionChoice)
            assertTrue(Appearance.hoverZoom)
            assertTrue(Appearance.smoothMotion)
            assertTrue(Appearance.seekPreviews)
            assertEquals(Upscaler.Anime4kA, Appearance.upscaler)
        } finally {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }
}
