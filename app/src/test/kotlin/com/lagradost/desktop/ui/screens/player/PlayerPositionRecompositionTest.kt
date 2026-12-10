package com.lagradost.desktop.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.lagradost.desktop.player.ScreenText
import com.lagradost.desktop.ui.fluent.FluentTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Regression tests ensuring 4 Hz [PlayerSession.positionMs] polling ticks do not recompose the
 * root player scope or [SkipLayer] when controls are hidden, while preserving translation
 * auto-dismissal and next-episode countdown behavior.
 */
class PlayerPositionRecompositionTest {
    @get:Rule val compose = createComposeRule()

    private class FakePlaybackState(
        positionMs: Long = 10_000L,
        durationMs: Long = 120_000L,
        showsPause: Boolean = false,
        hasNext: Boolean = true,
    ) {
        var positionMs by mutableLongStateOf(positionMs)
        var durationMs by mutableLongStateOf(durationMs)
        var showsPause by mutableStateOf(showsPause)
        var hasNext by mutableStateOf(hasNext)
    }

    @Before
    fun resetBefore() {
        ScreenText.clear()
    }

    @After
    fun resetAfter() {
        ScreenText.clear()
    }

    private fun driveTenSecondsAt4Hz(state: FakePlaybackState, startMs: Long = state.positionMs) {
        state.positionMs = startMs
        compose.waitForIdle()
        repeat(40) { step ->
            state.positionMs = startMs + (step + 1) * 250L
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }
    }

    @Composable
    private fun ScopedPlayerRoot(
        state: FakePlaybackState,
        onCompose: () -> Unit,
    ) {
        SideEffect(onCompose)
        ScreenTextDismissEffect(
            showsPause = { state.showsPause },
            positionMs = { state.positionMs },
        )
    }

    @Composable
    private fun ScopedSkipLayer(
        state: FakePlaybackState,
        pip: Boolean,
        hasStamp: Boolean,
        onSkipLayerCompose: () -> Unit,
        onPromptCompose: () -> Unit,
        onPositionRead: () -> Unit = {},
        onNextEpisode: () -> Unit = {},
    ) {
        SideEffect(onSkipLayerCompose)
        Box(Modifier.fillMaxSize()) {
            NextEpisodePrompt(
                stateKey = state,
                pip = pip,
                hasNext = state.hasNext,
                durationMs = state.durationMs,
                hasStamp = hasStamp,
                positionMs = {
                    onPositionRead()
                    state.positionMs
                },
                onNextEpisode = onNextEpisode,
                modifier = Modifier.align(Alignment.BottomEnd),
                onCompose = onPromptCompose,
            )
        }
    }

    @Test
    fun rootScopeRecomposesZeroTimesDuringTenSecondsWhenScreenTextIdle() {
        val state = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L, showsPause = true)
        var rootCompositions = 0

        compose.setContent {
            ScopedPlayerRoot(state) { rootCompositions++ }
        }
        compose.waitForIdle()
        assertEquals(1, rootCompositions, "Expected exactly one initial composition")

        driveTenSecondsAt4Hz(state)

        val recompositionsAfterInit = rootCompositions - 1
        assertEquals(0, recompositionsAfterInit, "Root scope must not recompose on 4 Hz positionMs ticks when ScreenText is Idle")
    }

    @Test
    fun nextEpisodePromptRecomposesZeroTimesWhenMoreThan25SecondsRemain() {
        val state = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L, hasNext = true)
        var skipLayerCompositions = 0
        var promptCompositions = 0

        compose.setContent {
            ScopedSkipLayer(
                state = state,
                pip = false,
                hasStamp = false,
                onSkipLayerCompose = { skipLayerCompositions++ },
                onPromptCompose = { promptCompositions++ },
            )
        }
        compose.waitForIdle()
        assertEquals(1, skipLayerCompositions)
        assertEquals(1, promptCompositions)

        driveTenSecondsAt4Hz(state)

        assertEquals(0, skipLayerCompositions - 1, "SkipLayer must not recompose when > 25 s remain")
        assertEquals(0, promptCompositions - 1, "NextEpisodePrompt must not recompose when > 25 s remain")
    }

    @Test
    fun nextEpisodePromptRecomposesZeroTimesDuringPipAndSkipsPositionReads() {
        val state = FakePlaybackState(positionMs = 100_000L, durationMs = 120_000L, hasNext = true)
        var skipLayerCompositions = 0
        var promptCompositions = 0
        var positionReads = 0

        compose.setContent {
            ScopedSkipLayer(
                state = state,
                pip = true,
                hasStamp = false,
                onSkipLayerCompose = { skipLayerCompositions++ },
                onPromptCompose = { promptCompositions++ },
                onPositionRead = { positionReads++ },
            )
        }
        compose.waitForIdle()
        driveTenSecondsAt4Hz(state)

        assertEquals(0, skipLayerCompositions - 1, "SkipLayer must not recompose during PiP")
        assertEquals(0, promptCompositions - 1, "NextEpisodePrompt must not recompose during PiP")
        assertEquals(0, positionReads, "NextEpisodePrompt must short-circuit before reading positionMs during PiP")
    }

    @Test
    fun nextEpisodePromptRecomposesZeroTimesWhenHasNextIsFalseAndSkipsPositionReads() {
        val state = FakePlaybackState(positionMs = 100_000L, durationMs = 120_000L, hasNext = false)
        var skipLayerCompositions = 0
        var promptCompositions = 0
        var positionReads = 0

        compose.setContent {
            ScopedSkipLayer(
                state = state,
                pip = false,
                hasStamp = false,
                onSkipLayerCompose = { skipLayerCompositions++ },
                onPromptCompose = { promptCompositions++ },
                onPositionRead = { positionReads++ },
            )
        }
        compose.waitForIdle()
        driveTenSecondsAt4Hz(state)

        assertEquals(0, skipLayerCompositions - 1, "SkipLayer must not recompose when hasNext is false")
        assertEquals(0, promptCompositions - 1, "NextEpisodePrompt must not recompose when hasNext is false")
        assertEquals(0, positionReads, "NextEpisodePrompt must short-circuit before reading positionMs when hasNext is false")
    }

    @Test
    fun nextEpisodePromptRecomposesZeroTimesWhenActiveStampIsPresentAndSkipsPositionReads() {
        val state = FakePlaybackState(positionMs = 100_000L, durationMs = 120_000L, hasNext = true)
        var skipLayerCompositions = 0
        var promptCompositions = 0
        var positionReads = 0

        compose.setContent {
            ScopedSkipLayer(
                state = state,
                pip = false,
                hasStamp = true,
                onSkipLayerCompose = { skipLayerCompositions++ },
                onPromptCompose = { promptCompositions++ },
                onPositionRead = { positionReads++ },
            )
        }
        compose.waitForIdle()
        driveTenSecondsAt4Hz(state)

        assertEquals(0, skipLayerCompositions - 1, "SkipLayer must not recompose when activeStamp is non-null")
        assertEquals(0, promptCompositions - 1, "NextEpisodePrompt must not recompose when activeStamp is non-null")
        assertEquals(0, positionReads, "NextEpisodePrompt must short-circuit before reading positionMs when activeStamp is non-null")
    }

    @Test
    fun screenTextClearsWhenPlaybackResumes() {
        val state = FakePlaybackState(positionMs = 30_000L, showsPause = false)
        var screenTextState by mutableStateOf<ScreenText.State>(
            ScreenText.State.Showing(
                blocks = emptyList(),
                picture = ScreenText.Picture(0f, 0f, 1f, 1f),
                atMs = 30_000L,
                from = "ja",
                to = "en",
            ),
        )
        var clearCount = 0

        compose.setContent {
            ScreenTextDismissEffect(
                showsPause = { state.showsPause },
                positionMs = { state.positionMs },
                screenTextState = { screenTextState },
                onClear = {
                    clearCount++
                    screenTextState = ScreenText.State.Idle
                },
            )
        }
        compose.waitForIdle()
        assertEquals(0, clearCount)
        assertIs<ScreenText.State.Showing>(screenTextState)

        state.showsPause = true
        compose.waitForIdle()

        assertEquals(1, clearCount, "Resuming playback must clear ScreenText")
        assertEquals(ScreenText.State.Idle, screenTextState)
    }

    @Test
    fun screenTextClearsWhenPositionJumpsByMoreThan1500Ms() {
        val state = FakePlaybackState(positionMs = 30_000L, showsPause = false)
        var screenTextState by mutableStateOf<ScreenText.State>(
            ScreenText.State.Showing(
                blocks = emptyList(),
                picture = ScreenText.Picture(0f, 0f, 1f, 1f),
                atMs = 30_000L,
                from = "ja",
                to = "en",
            ),
        )
        var clearCount = 0

        compose.setContent {
            ScreenTextDismissEffect(
                showsPause = { state.showsPause },
                positionMs = { state.positionMs },
                screenTextState = { screenTextState },
                onClear = {
                    clearCount++
                    screenTextState = ScreenText.State.Idle
                },
            )
        }
        compose.waitForIdle()

        // Within 1500 ms threshold: must stay visible
        state.positionMs = 31_500L
        compose.waitForIdle()
        assertEquals(0, clearCount, "Movement within 1500 ms must not clear ScreenText")
        assertIs<ScreenText.State.Showing>(screenTextState)

        // Beyond 1500 ms threshold: must clear
        state.positionMs = 31_501L
        compose.waitForIdle()
        assertEquals(1, clearCount, "Movement > 1500 ms from shownText.atMs must clear ScreenText")
        assertEquals(ScreenText.State.Idle, screenTextState)
    }

    @Composable
    private fun LegacyPlayerRoot(
        state: FakePlaybackState,
        onCompose: () -> Unit,
    ) {
        SideEffect(onCompose)
        val shownText = ScreenText.state as? ScreenText.State.Showing
        LaunchedEffect(shownText, state.showsPause) { if (shownText != null && state.showsPause) ScreenText.clear() }
        LaunchedEffect(shownText, state.positionMs) { if (shownText != null && Math.abs(state.positionMs - shownText.atMs) > 1500) ScreenText.clear() }
    }

    @Composable
    private fun LegacySkipLayer(
        state: FakePlaybackState,
        onCompose: () -> Unit,
    ) {
        SideEffect(onCompose)
        val remaining = state.durationMs - state.positionMs
        AnimatedVisibility(state.hasNext && state.durationMs > 0 && remaining in 1..25_000) {
            SkipPill("Next episode in ${(remaining / 1000 + 1).coerceAtLeast(1)} s", (1f - remaining / 25_000f).coerceIn(0f, 1f), {})
        }
    }

    @Test
    fun nextEpisodeCountdownRendersUpdatesAndClicksInFinal25SecondsWithoutRecomposingSkipLayer() {
        val state = FakePlaybackState(positionMs = 94_000L, durationMs = 120_000L, hasNext = true)
        var skipLayerCompositions = 0
        var promptCompositions = 0
        var nextClicks = 0

        compose.setContent {
            FluentTheme {
                ScopedSkipLayer(
                    state = state,
                    pip = false,
                    hasStamp = false,
                    onSkipLayerCompose = { skipLayerCompositions++ },
                    onPromptCompose = { promptCompositions++ },
                    onNextEpisode = { nextClicks++ },
                )
            }
        }
        compose.waitForIdle()
        assertEquals(1, skipLayerCompositions)

        // Enter the final 25 s: remaining = 20_000 ms -> "Next episode in 21 s"
        state.positionMs = 100_000L
        compose.mainClock.advanceTimeBy(500L)
        compose.waitForIdle()
        compose.onNodeWithText("Next episode in 21 s").assertIsDisplayed()

        // Advance 5 seconds: remaining = 15_000 ms -> "Next episode in 16 s"
        state.positionMs = 105_000L
        compose.mainClock.advanceTimeBy(250L)
        compose.waitForIdle()
        compose.onNodeWithText("Next episode in 16 s").assertIsDisplayed()

        // Click the countdown pill
        compose.onNodeWithText("Next episode in 16 s").performClick()
        compose.waitForIdle()
        assertEquals(1, nextClicks)

        // Enclosing SkipLayer never recomposed even while countdown appeared and ticked
        assertEquals(0, skipLayerCompositions - 1, "SkipLayer must not recompose during next-episode countdown")
        assertTrue(promptCompositions <= 2, "NextEpisodePrompt should only recompose when showNext flips (got $promptCompositions)")
    }

    @Test
    fun benchmarkBeforeVsAfterRecompositionsPerTenSeconds() {
        val beforeRootState = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L, showsPause = true)
        val beforeSkipState = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L, hasNext = true)
        val afterRootState = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L, showsPause = true)
        val afterSkipState = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L, hasNext = true)

        var beforeRootCompositions = 0
        var beforeSkipCompositions = 0
        var afterRootCompositions = 0
        var afterSkipCompositions = 0

        compose.setContent {
            FluentTheme {
                LegacyPlayerRoot(beforeRootState) { beforeRootCompositions++ }
                LegacySkipLayer(beforeSkipState) { beforeSkipCompositions++ }
                ScopedPlayerRoot(afterRootState) { afterRootCompositions++ }
                ScopedSkipLayer(
                    state = afterSkipState,
                    pip = false,
                    hasStamp = false,
                    onSkipLayerCompose = { afterSkipCompositions++ },
                    onPromptCompose = {},
                )
            }
        }
        compose.waitForIdle()

        repeat(40) { step ->
            val nextPos = 10_000L + (step + 1) * 250L
            beforeRootState.positionMs = nextPos
            beforeSkipState.positionMs = nextPos
            afterRootState.positionMs = nextPos
            afterSkipState.positionMs = nextPos
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }

        val beforeRootRecompositions = beforeRootCompositions - 1
        val beforeSkipRecompositions = beforeSkipCompositions - 1
        val afterRootRecompositions = afterRootCompositions - 1
        val afterSkipRecompositions = afterSkipCompositions - 1

        println("Benchmark (40 ticks / 10 s hidden-controls playback):")
        println("  PlayerContent recompositions: before=$beforeRootRecompositions -> after=$afterRootRecompositions")
        println("  SkipLayer recompositions:     before=$beforeSkipRecompositions -> after=$afterSkipRecompositions")

        assertEquals(40, beforeRootRecompositions)
        assertEquals(40, beforeSkipRecompositions)
        assertEquals(0, afterRootRecompositions)
        assertEquals(0, afterSkipRecompositions)
    }
}
