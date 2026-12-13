package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.ui.fluent.InputMode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Motion
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class PlayerOverlayRecompositionTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedPerformance = PerformanceMode.Auto
    private var savedMotionChoice = Motion.Full
    private var savedWindowFocus = true
    private var savedWindowMinimized = false

    @Before
    fun saveAndPrepareState() {
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        savedWindowFocus = DesktopLifecycle.windowFocused
        savedWindowMinimized = DesktopLifecycle.windowMinimized

        Appearance.performance = PerformanceMode.Smooth
        Appearance.motionChoice = Motion.Full
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
    }

    @After
    fun restoreState() {
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        DesktopLifecycle.windowFocus(savedWindowFocus)
        DesktopLifecycle.windowMinimized(savedWindowMinimized)
    }

    private fun createTestSession(): PlayerSession {
        val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
        else Files.createTempDirectory("cs3d-overlay-recomp").toFile().apply { deleteOnExit() }
        DesktopBootstrap.init(dir)
        lateinit var session: PlayerSession
        EventQueue.invokeAndWait {
            session = PlayerSession(
                vm = PlayerGeneratorViewModel(),
                generator = ExtractorLinkGenerator(emptyList(), emptyList()),
                index = 0,
                sync = SyncViewModel(),
                exit = {},
            )
        }
        return session
    }

    @Test
    fun keyboardFocusRevealsVolumeSliderWithoutHover() {
        val session = createTestSession()
        val keyboard = InputMode.keyboard
        try {
            InputMode.keyboard = true
            compose.setContent { FluentTheme { VolumeControl(session) } }
            val slider = compose.onNodeWithContentDescription(Tr.t("Volume"))
            compose.onNodeWithContentDescription(Tr.t("Mute (M) · wheel: volume"))
                .performSemanticsAction(SemanticsActions.RequestFocus)
            slider.assertIsDisplayed()
            slider.performSemanticsAction(SemanticsActions.RequestFocus)
            slider.assertIsFocused().assertIsDisplayed()
        } finally {
            InputMode.keyboard = keyboard
            EventQueue.invokeAndWait { session.release() }
        }
    }

    @Test
    fun skipPillDoesNotRecomposeAcrossHoverPressAndCountdownFillFrames() {
        compose.mainClock.autoAdvance = false
        var progress by mutableStateOf<Float?>(0f)
        var compositions = 0

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    SkipPill(
                        label = "Skip Intro",
                        progress = progress,
                        onClick = {},
                        modifier = Modifier.testTag("skipPill"),
                        onCompose = { compositions++ },
                    )
                }
            }
        }

        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }

        // Hover starts 200 ms scale animation
        compose.onNodeWithTag("skipPill").performMouseInput { enter(center) }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val afterHover = compositions

        repeat(15) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }
        compose.waitForIdle()
        assertEquals(0, compositions - afterHover, "SkipPill must not recompose across hover scale animation frames")

        // Press starts 200 ms scale animation
        compose.onNodeWithTag("skipPill").performMouseInput { press() }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val afterPress = compositions

        repeat(15) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }
        compose.waitForIdle()
        assertEquals(0, compositions - afterPress, "SkipPill must not recompose across press scale animation frames")

        // Release and trigger countdown fill animation (1000 ms linear tween)
        compose.onNodeWithTag("skipPill").performMouseInput { release() }
        progress = 0.8f
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val afterFillStart = compositions

        repeat(20) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }
        compose.waitForIdle()
        assertEquals(0, compositions - afterFillStart, "SkipPill must not recompose across countdown fill animation frames")
    }

    @Test
    fun loadingOverlayAndScreenArtDoNotRecomposeAcrossAppearAnimationFrames() {
        val session = createTestSession()
        try {
            compose.mainClock.autoAdvance = false
            var overlayCompositions = 0
            var artCompositions = 0

            compose.setContent {
                FluentTheme {
                    LoadingOverlay(
                        s = session,
                        onCompose = { overlayCompositions++ },
                        onArtCompose = { artCompositions++ },
                    )
                }
            }

            // Settle initial composition and onSizeChanged in ScreenArt
            repeat(2) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            val overlayAfterStart = overlayCompositions
            val artAfterStart = artCompositions

            // Advance across the 360 ms appear animation (25 * 16 ms = 400 ms, staying under 900 ms nameShown delay)
            repeat(25) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            assertEquals(0, overlayCompositions - overlayAfterStart, "LoadingOverlay must not recompose across appear animation frames")
            assertEquals(0, artCompositions - artAfterStart, "ScreenArt inside LoadingOverlay must not recompose across appear animation frames")
        } finally {
            EventQueue.invokeAndWait { session.release() }
        }
    }

    @Test
    fun failureOverlayAndScreenArtDoNotRecomposeAcrossAppearAnimationFrames() {
        val session = createTestSession()
        try {
            compose.mainClock.autoAdvance = false
            var overlayCompositions = 0
            var artCompositions = 0

            compose.setContent {
                FluentTheme {
                    FailureOverlay(
                        s = session,
                        onCompose = { overlayCompositions++ },
                        onArtCompose = { artCompositions++ },
                    )
                }
            }

            // Settle initial composition and onSizeChanged in ScreenArt
            repeat(2) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            val overlayAfterStart = overlayCompositions
            val artAfterStart = artCompositions

            // Advance across the 300 ms appear animation (22 * 16 ms = 352 ms)
            repeat(22) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            assertEquals(0, overlayCompositions - overlayAfterStart, "FailureOverlay must not recompose across appear animation frames")
            assertEquals(0, artCompositions - artAfterStart, "ScreenArt inside FailureOverlay must not recompose across appear animation frames")
        } finally {
            EventQueue.invokeAndWait { session.release() }
        }
    }
}
