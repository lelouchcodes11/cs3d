package com.lagradost.desktop.ui.fluent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.theme.LocalSharedInfiniteTransition
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.StartupProgressLine
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UiMotionPolicyTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedMotionChoice: Motion = Motion.Full
    private var savedPerformance: PerformanceMode = PerformanceMode.Auto
    private var savedLastInputAt: Long = 0L
    private var savedGraphicsApi: String = "OPENGL"
    private var savedGraphicsFellBack: Boolean = false
    private var savedGraphicsNote: String = ""

    @Before
    fun saveState() {
        savedMotionChoice = Appearance.motionChoice
        savedPerformance = Appearance.performance
        savedLastInputAt = InputMode.lastInputAt
        savedGraphicsApi = Graphics.api
        savedGraphicsFellBack = Graphics.fellBack
        savedGraphicsNote = Graphics.note

        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
        Appearance.performance = PerformanceMode.Full
        Appearance.motionChoice = Motion.Full
        Graphics.setRuntimeStateForTest("OPENGL", didFallBack = false)
    }

    @After
    fun restoreState() {
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
        Appearance.motionChoice = savedMotionChoice
        Appearance.performance = savedPerformance
        InputMode.lastInputAt = savedLastInputAt
        Graphics.setRuntimeStateForTest(savedGraphicsApi, savedGraphicsFellBack, savedGraphicsNote)
    }

    @Test
    fun desktopLifecycleTracksFocusAndMinimizedStates() {
        assertTrue(DesktopLifecycle.windowFocused)
        assertFalse(DesktopLifecycle.windowMinimized)
        assertTrue(DesktopLifecycle.windowActive)

        DesktopLifecycle.windowFocus(false)
        assertFalse(DesktopLifecycle.windowFocused)
        assertFalse(DesktopLifecycle.windowActive)

        DesktopLifecycle.windowFocus(true)
        assertTrue(DesktopLifecycle.windowActive)

        DesktopLifecycle.windowMinimized(true)
        assertTrue(DesktopLifecycle.windowMinimized)
        assertFalse(DesktopLifecycle.windowActive)

        DesktopLifecycle.windowMinimized(false)
        assertFalse(DesktopLifecycle.windowMinimized)
        assertTrue(DesktopLifecycle.windowActive)
    }

    @Test
    fun motionPolicyDerivesFlagsAcrossAllStates() {
        val activeFull = UiMotionPolicy(windowActive = true, motion = Motion.Full, light = false)
        assertTrue(activeFull.continuousAnimationsActive)
        assertTrue(activeFull.timersActive)
        assertFalse(activeFull.staticFallback)

        val activeReduced = UiMotionPolicy(windowActive = true, motion = Motion.Reduced, light = false)
        assertTrue(activeReduced.continuousAnimationsActive)
        assertTrue(activeReduced.timersActive)
        assertFalse(activeReduced.staticFallback)

        val motionOff = UiMotionPolicy(windowActive = true, motion = Motion.Off, light = false)
        assertFalse(motionOff.continuousAnimationsActive)
        assertTrue(motionOff.timersActive)
        assertTrue(motionOff.staticFallback)

        val lightMode = UiMotionPolicy(windowActive = true, motion = Motion.Reduced, light = true)
        assertFalse(lightMode.continuousAnimationsActive)
        assertTrue(lightMode.timersActive)
        assertTrue(lightMode.staticFallback)

        val inactive = UiMotionPolicy(windowActive = false, motion = Motion.Full, light = false)
        assertFalse(inactive.continuousAnimationsActive)
        assertFalse(inactive.timersActive)
        assertTrue(inactive.staticFallback)

        val idlePolicy = UiMotionPolicy(
            windowActive = true,
            motion = Motion.Full,
            light = false,
            idleTimeoutMs = 10_000L,
            lastInputAtProvider = { 1_000L },
        )
        assertFalse(idlePolicy.isUserIdle(sinceMs = 1_000L, nowMs = 5_000L))
        assertTrue(idlePolicy.isUserIdle(sinceMs = 1_000L, nowMs = 15_000L))
    }

    @Test
    fun motionPolicyDerivesRenderFlagsAcrossFullCombinationMatrix() {
        for (windowActive in listOf(false, true)) {
            for (motion in Motion.entries) {
                for (light in listOf(false, true)) {
                    for (softwareRenderer in listOf(false, true)) {
                        val policy = UiMotionPolicy(
                            windowActive = windowActive,
                            motion = motion,
                            light = light,
                            softwareRenderer = softwareRenderer,
                        )
                        val desc = "windowActive=$windowActive, motion=$motion, light=$light, softwareRenderer=$softwareRenderer"
                        assertEquals(windowActive, policy.timersActive, "timersActive ($desc)")
                        assertEquals(
                            windowActive && motion != Motion.Off && !light && !softwareRenderer,
                            policy.heroAutoRotateActive,
                            "heroAutoRotateActive ($desc)",
                        )
                        assertEquals(
                            if (motion == Motion.Off || light || softwareRenderer) 0 else UiMotionPolicy.DEFAULT_IMAGE_CROSSFADE_MS,
                            policy.imageCrossfadeMs,
                            "imageCrossfadeMs ($desc)",
                        )
                        assertEquals(
                            if (light || softwareRenderer) FilterQuality.Low else FilterQuality.High,
                            policy.softImageFilterQuality,
                            "softImageFilterQuality ($desc)",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun fluentThemeWiresSoftwareRendererIntoLocalUiMotionPolicy() {
        compose.mainClock.autoAdvance = false
        var observed: UiMotionPolicy? = null

        compose.setContent {
            FluentTheme {
                observed = LocalUiMotionPolicy.current
            }
        }
        compose.mainClock.advanceTimeByFrame()

        val gpuPolicy = assertNotNull(observed)
        assertFalse(gpuPolicy.softwareRenderer)
        assertTrue(gpuPolicy.heroAutoRotateActive)
        assertEquals(UiMotionPolicy.DEFAULT_IMAGE_CROSSFADE_MS, gpuPolicy.imageCrossfadeMs)
        assertEquals(FilterQuality.High, gpuPolicy.softImageFilterQuality)

        Graphics.setRuntimeStateForTest("SOFTWARE_FAST", didFallBack = false)
        compose.mainClock.advanceTimeByFrame()

        val swPolicy = assertNotNull(observed)
        assertTrue(swPolicy.softwareRenderer)
        assertFalse(swPolicy.heroAutoRotateActive)
        assertTrue(swPolicy.timersActive)
        assertEquals(0, swPolicy.imageCrossfadeMs)
        assertEquals(FilterQuality.Low, swPolicy.softImageFilterQuality)
    }

    @Test
    fun fluentMaterialThemeInheritsSharedTransitionFromFluentTheme() {
        compose.mainClock.autoAdvance = false
        var rootTransition: androidx.compose.animation.core.InfiniteTransition? = null
        var materialTransition: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                rootTransition = LocalSharedInfiniteTransition.current
                FluentMaterialTheme {
                    materialTransition = LocalSharedInfiniteTransition.current
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()

        assertNotNull(rootTransition)
        assertSame(
            rootTransition,
            materialTransition,
            "FluentMaterialTheme must inherit the exact LocalSharedInfiniteTransition instance from FluentTheme",
        )
    }

    @Test
    fun fluentMaterialThemeProvidesFallbackTransitionOutsideFluentTheme() {
        compose.mainClock.autoAdvance = false
        var materialTransition: androidx.compose.animation.core.InfiniteTransition? = null
        val fallbackColors = fluentColors(true, com.lagradost.desktop.platform.WinTheme.cachedSystemAccent)

        compose.setContent {
            CompositionLocalProvider(LocalFluentColors provides fallbackColors) {
                FluentMaterialTheme {
                    materialTransition = LocalSharedInfiniteTransition.current
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()

        assertNotNull(
            materialTransition,
            "FluentMaterialTheme must provide a fallback LocalSharedInfiniteTransition when composed outside FluentTheme",
        )
    }

    @Test
    fun controlsDetachFromSharedTransitionAcrossPolicyStatesAndReattachWhenActive() {
        compose.mainClock.autoAdvance = false
        var shared: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                shared = LocalSharedInfiniteTransition.current
                Box(Modifier.size(40.dp).shimmer())
                ProgressBar(progress = null)
                ProgressRing()
                StartupProgressLine(
                    showLine = true,
                    lineAlpha = 1f,
                    track = Color.Gray,
                    accent = Color.White,
                )
            }
        }

        // Active with Motion.Full and light=false -> 1 (shimmer) + 1 (ProgressBar) + 2 (ProgressRing) + 1 (StartupProgressLine) = 5
        compose.mainClock.advanceTimeByFrame()
        val transition = assertNotNull(shared)
        assertEquals(5, transition.animations.size, "Expected 5 active infinite animations while window is active")

        // Motion.Off -> 0 animations
        Appearance.motionChoice = Motion.Off
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, transition.animations.size, "Motion.Off must detach all infinite animations")

        // Restore Motion.Reduced -> 5 animations
        Appearance.motionChoice = Motion.Reduced
        compose.mainClock.advanceTimeByFrame()
        assertEquals(5, transition.animations.size, "Motion.Reduced with active window should reattach animations")

        // Low-end PC mode (Appearance.light == true) -> 0 animations
        Appearance.performance = PerformanceMode.Light
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, transition.animations.size, "Appearance.light must detach all infinite animations")

        // Restore Full performance -> 5 animations
        Appearance.performance = PerformanceMode.Full
        compose.mainClock.advanceTimeByFrame()
        assertEquals(5, transition.animations.size, "Restoring PerformanceMode.Full should reattach animations")

        // Unfocused window -> 0 animations
        DesktopLifecycle.windowFocus(false)
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, transition.animations.size, "Unfocused window must detach all infinite animations")

        // Refocus window -> 5 animations
        DesktopLifecycle.windowFocus(true)
        compose.mainClock.advanceTimeByFrame()
        assertEquals(5, transition.animations.size, "Refocusing window should reattach animations")

        // Minimized window -> 0 animations
        DesktopLifecycle.windowMinimized(true)
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, transition.animations.size, "Minimized window must detach all infinite animations")

        // Restore minimized window -> 5 animations
        DesktopLifecycle.windowMinimized(false)
        compose.mainClock.advanceTimeByFrame()
        assertEquals(5, transition.animations.size, "Restoring minimized window should reattach animations")
    }

    @Test
    fun startupProgressLineAttachesZeroAnimationsWhileHidden() {
        compose.mainClock.autoAdvance = false
        var showLine by mutableStateOf(false)
        var lineAlpha by mutableFloatStateOf(0f)
        var shared: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                shared = LocalSharedInfiniteTransition.current
                StartupProgressLine(
                    showLine = showLine,
                    lineAlpha = lineAlpha,
                    track = Color.Gray,
                    accent = Color.White,
                )
            }
        }

        compose.mainClock.advanceTimeByFrame()
        val transition = assertNotNull(shared)
        assertEquals(0, transition.animations.size, "StartupProgressLine must attach 0 animations when showLine is false")

        showLine = true
        lineAlpha = 0f
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, transition.animations.size, "StartupProgressLine must attach 0 animations when lineAlpha is 0")

        lineAlpha = 1f
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, transition.animations.size, "StartupProgressLine should attach 1 animation when visible and active")

        showLine = false
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, transition.animations.size, "StartupProgressLine must detach when showLine becomes false")
    }
}
