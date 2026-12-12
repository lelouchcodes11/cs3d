package com.lagradost.desktop.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.desktop.player.ScreenText
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.UiMotionPolicy
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.LocalTime
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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

    @Test
    fun skipLayerControlsToggleDoesNotRecomposeAcrossAnimationFramesAndKeepsClickBounds() {
        val savedMotion = Appearance.motion
        try {
            Appearance.motion = Motion.Full
            compose.mainClock.autoAdvance = false
            var visible by mutableStateOf(false)
            var skipLayerCompositions = 0
            var skipClicks = 0

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxSize()) {
                        SkipLayerContent(
                            stateKey = "skip-toggle-test",
                            visible = visible,
                            pip = false,
                            hasStamp = true,
                            isOpening = true,
                            skipLabel = "Skip Intro",
                            skipProgress = null,
                            onSkipStamp = { skipClicks++ },
                            hasNext = false,
                            durationMs = 120_000L,
                            positionMs = { 10_000L },
                            onNextEpisode = {},
                            onCompose = { skipLayerCompositions++ },
                        )
                    }
                }
            }

            // Settle initial enter animation of SkipPill
            repeat(30) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            // Toggle controls visible -> starts 420 ms `above` dp animation
            visible = true
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val compositionsAfterToggle = skipLayerCompositions

            // Advance across the 420 ms glide animation (30 frames * 16 ms = 480 ms)
            repeat(30) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            assertEquals(
                0,
                skipLayerCompositions - compositionsAfterToggle,
                "SkipLayerContent must not recompose during controls visibility offset animation frames",
            )

            // Verify SkipPill keeps accurate hit bounds after offset animation
            compose.onNodeWithText("Skip Intro").assertIsDisplayed().performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(1, skipClicks, "SkipPill must remain clickable after deferred Modifier.offset animation")
        } finally {
            Appearance.motion = savedMotion
        }
    }

    @Test
    fun classicSeekRowAndSeekBarDoNotRecomposeAt4HzAndQuantizeTimeLabels() {
        val state = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L)
        var bufferedFraction by mutableFloatStateOf(0.25f)
        var showRemaining by mutableStateOf(true)
        var rowCompositions = 0
        var barCompositions = 0
        var elapsedCompositions = 0
        var remainingCompositions = 0

        compose.setContent {
            FluentTheme {
                ClassicSeekRow(
                    stateKey = state,
                    live = false,
                    liveWindowKnown = false,
                    positionMs = { state.positionMs },
                    durationMs = { state.durationMs },
                    showRemainingTime = { showRemaining },
                    onToggleRemaining = { showRemaining = !showRemaining },
                    onRowCompose = { rowCompositions++ },
                    onElapsedCompose = { elapsedCompositions++ },
                    onRemainingCompose = { remainingCompositions++ },
                    seekBar = {
                        ClassicSeekBar(
                            live = { false },
                            durationMs = { state.durationMs },
                            barFraction = { (state.positionMs.toFloat() / state.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f) },
                            barBuffered = { bufferedFraction },
                            stampRanges = { listOf(0L to 30_000L) },
                            onCompose = { barCompositions++ },
                        )
                    },
                )
            }
        }
        compose.waitForIdle()
        assertEquals(1, rowCompositions)
        assertEquals(1, barCompositions)
        assertEquals(1, elapsedCompositions)
        assertEquals(1, remainingCompositions)

        // Drive 10 seconds at 4 Hz (40 ticks) in remaining-time mode
        repeat(40) { step ->
            state.positionMs = 10_000L + (step + 1) * 250L
            bufferedFraction = (0.25f + (step + 1) * 0.005f).coerceAtMost(1f)
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }

        assertEquals(0, rowCompositions - 1, "ClassicSeekRow must not recompose on 4 Hz playback ticks")
        assertEquals(0, barCompositions - 1, "ClassicSeekBar must not recompose on 4 Hz playback/buffer ticks")
        assertEquals(10, elapsedCompositions - 1, "ClassicElapsedTime should update at 1 Hz (10 times in 10 s)")
        assertEquals(10, remainingCompositions - 1, "ClassicRemainingTime should update at 1 Hz in remaining mode")
        compose.onNodeWithText("00:20").assertIsDisplayed()
        compose.onNodeWithText("-01:40").assertIsDisplayed()

        // Switch to total duration mode: ClassicRemainingTime must skip positionMs updates
        showRemaining = false
        compose.waitForIdle()
        val remainingAfterSwitch = remainingCompositions
        compose.onNodeWithText("02:00").assertIsDisplayed()

        repeat(40) { step ->
            state.positionMs = 20_000L + (step + 1) * 250L
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }

        assertEquals(0, rowCompositions - 1, "ClassicSeekRow must not recompose in total-duration mode")
        assertEquals(0, barCompositions - 1, "ClassicSeekBar must not recompose in total-duration mode")
        assertEquals(0, remainingCompositions - remainingAfterSwitch, "ClassicRemainingTime must not recompose on positionMs ticks in total-duration mode")
    }

    @Test
    fun modernTimeLeftUpdatesAt1HzSkipsPositionInTotalModeAndRefreshesTooltip() {
        val state = FakePlaybackState(positionMs = 10_000L, durationMs = 3_600_000L)
        var status by mutableStateOf(CSPlayerLoading.IsPlaying)
        var speed by mutableFloatStateOf(1f)
        var showRemaining by mutableStateOf(true)
        var timeLeftCompositions = 0
        var lastTooltip = ""
        val fixedNow = LocalTime.of(20, 0, 0)

        compose.setContent {
            FluentTheme {
                TimeLeft(
                    stateKey = state,
                    durationMs = { state.durationMs },
                    positionMs = { state.positionMs },
                    status = { status },
                    speed = { speed },
                    showRemainingTime = { showRemaining },
                    onToggle = { showRemaining = !showRemaining },
                    now = { fixedNow },
                    onTooltip = { lastTooltip = it },
                    onCompose = { timeLeftCompositions++ },
                )
            }
        }
        compose.waitForIdle()
        assertEquals(1, timeLeftCompositions)
        assertTrue(lastTooltip.contains("ends "), "Playing tooltip should include end time: $lastTooltip")

        // 10 seconds at 4 Hz in remaining-time mode -> 10 recompositions (1 Hz)
        repeat(40) { step ->
            state.positionMs = 10_000L + (step + 1) * 250L
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }
        assertEquals(10, timeLeftCompositions - 1, "TimeLeft should recompose at 1 Hz in remaining mode, not 4 Hz")

        // Switch to total-duration mode -> 0 recompositions on 4 Hz positionMs ticks
        showRemaining = false
        compose.waitForIdle()
        val compositionsInTotalMode = timeLeftCompositions
        val tooltipAt1x = lastTooltip
        compose.onNodeWithText("1:00:00").assertIsDisplayed()

        repeat(40) { step ->
            state.positionMs = 20_000L + (step + 1) * 250L
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }
        assertEquals(0, timeLeftCompositions - compositionsInTotalMode, "TimeLeft must skip positionMs updates in total-duration mode")

        // Changing playback speed must refresh end-time tooltip
        speed = 2f
        compose.waitForIdle()
        val tooltipAt2x = lastTooltip
        assertNotEquals(tooltipAt1x, tooltipAt2x, "Changing speed must refresh the end-time tooltip")

        // Changing duration must refresh end-time tooltip
        state.durationMs = 7_200_000L
        compose.waitForIdle()
        val tooltipAfterDurationChange = lastTooltip
        assertNotEquals(tooltipAt2x, tooltipAfterDurationChange, "Changing duration must refresh the end-time tooltip")

        // Pausing must remove the end-time suffix from the tooltip
        status = CSPlayerLoading.IsPaused
        compose.waitForIdle()
        assertTrue(!lastTooltip.contains("ends "), "Paused tooltip must omit end time: $lastTooltip")
    }

    @Test
    fun modernTimeLabelsRecomposeAt1HzDuring4HzPlayback() {
        val state = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L)
        var liveElapsedMs by mutableLongStateOf(5_000L)
        var liveBehindMs by mutableLongStateOf(15_000L)
        var liveLengthMs by mutableLongStateOf(60_000L)
        var liveAtEdge by mutableStateOf(false)

        var playedCompositions = 0
        var liveElapsedCompositions = 0
        var liveWindowCompositions = 0
        var lastWindowTooltip = ""

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    PlayedTime(
                        stateKey = state,
                        positionMs = { state.positionMs },
                        onCompose = { playedCompositions++ },
                    )
                    LiveElapsedTime(
                        stateKey = state,
                        liveElapsedMs = { liveElapsedMs },
                        onCompose = { liveElapsedCompositions++ },
                    )
                    LiveWindowTime(
                        stateKey = state,
                        liveAtEdge = { liveAtEdge },
                        liveBehindMs = { liveBehindMs },
                        liveLengthMs = { liveLengthMs },
                        onTooltip = { lastWindowTooltip = it },
                        onCompose = { liveWindowCompositions++ },
                    )
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, playedCompositions)
        assertEquals(1, liveElapsedCompositions)
        assertEquals(1, liveWindowCompositions)

        // Drive 10 seconds at 4 Hz (40 ticks)
        repeat(40) { step ->
            val delta = (step + 1) * 250L
            state.positionMs = 10_000L + delta
            liveElapsedMs = 5_000L + delta
            liveBehindMs = 15_000L + delta
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }

        assertEquals(10, playedCompositions - 1, "PlayedTime should recompose at 1 Hz during 4 Hz playback")
        assertEquals(10, liveElapsedCompositions - 1, "LiveElapsedTime should recompose at 1 Hz during 4 Hz playback")
        assertEquals(10, liveWindowCompositions - 1, "LiveWindowTime should recompose at 1 Hz when behind live")
        compose.onNodeWithText("00:20").assertIsDisplayed()
        compose.onNodeWithText("00:15").assertIsDisplayed()
        compose.onNodeWithText("01:00").assertIsDisplayed()
        assertTrue(lastWindowTooltip.contains("now 25 s behind live"), "Tooltip should reflect bucketed behind time: $lastWindowTooltip")

        // At live edge: 4 Hz jitter in liveBehindMs must trigger 0 recompositions
        liveAtEdge = true
        compose.waitForIdle()
        val compositionsAtEdge = liveWindowCompositions
        compose.onNodeWithText("LIVE").assertIsDisplayed()

        repeat(20) { step ->
            liveBehindMs = (step % 4) * 250L
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }
        assertEquals(0, liveWindowCompositions - compositionsAtEdge, "LiveWindowTime must not recompose at live edge")
    }

    @Test
    fun modernSeekBarDoesNotRecomposeOrRunContinuousAnimationOn4HzPlayback() {
        val state = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L)
        var bufferedFraction by mutableFloatStateOf(0.25f)
        var motion by mutableStateOf(Motion.Full)
        var minimized by mutableStateOf(false)
        var barCompositions = 0
        var barDraws = 0

        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                FluentTheme {
                    ModernSeekBar(
                        live = { false },
                        durationMs = { state.durationMs },
                        barFraction = { (state.positionMs.toFloat() / state.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f) },
                        barBuffered = { bufferedFraction },
                        stampRanges = { listOf(0L to 30_000L) },
                        motion = { motion },
                        isMinimized = { minimized },
                        onCompose = { barCompositions++ },
                        onDraw = { barDraws++ },
                    )
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(1, barCompositions, "ModernSeekBar should compose once initially")
            val drawsAfterInit = barDraws

            // Drive 10 ticks at 4 Hz; between ticks step multiple 16 ms frames to ensure no continuous Animatable ticks occur
            repeat(10) { step ->
                state.positionMs = 10_000L + (step + 1) * 250L
                bufferedFraction = (0.25f + (step + 1) * 0.01f).coerceAtMost(1f)
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val drawsAfterTick = barDraws

                // Step 4 display frames without changing state: no glide animation should redraw
                repeat(4) {
                    compose.mainClock.advanceTimeBy(16L)
                    compose.mainClock.advanceTimeByFrame()
                }
                assertEquals(
                    drawsAfterTick,
                    barDraws,
                    "ModernSeekBar must not trigger display-rate redraws between 4 Hz ticks",
                )
            }

            assertEquals(0, barCompositions - 1, "ModernSeekBar must not recompose on 4 Hz position ticks")
            assertEquals(10, barDraws - drawsAfterInit, "ModernSeekBar should redraw once per 4 Hz tick in drawBehind")

            // Gating interaction animations when Motion.Off or minimized: hovering snaps without multi-frame animation
            motion = Motion.Off
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            PlayerDev.seekHover = 0.5f
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val drawsAfterSnapOff = barDraws
            repeat(4) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            assertEquals(drawsAfterSnapOff, barDraws, "ModernSeekBar must not animate hover when Motion.Off")

            PlayerDev.seekHover = null
            motion = Motion.Full
            minimized = true
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            PlayerDev.seekHover = 0.5f
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val drawsAfterSnapMinimized = barDraws
            repeat(4) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            assertEquals(drawsAfterSnapMinimized, barDraws, "ModernSeekBar must not animate hover when window is minimized")
        } finally {
            PlayerDev.seekHover = null
        }
    }

    @Test
    fun pipControlsIsolatesFooterFromHeaderAndTransport() {
        val state = FakePlaybackState(positionMs = 10_000L, durationMs = 120_000L, showsPause = true)
        var headerCompositions = 0
        var transportCompositions = 0
        var progressCompositions = 0
        var progressDraws = 0
        var timeCompositions = 0

        compose.setContent {
            FluentTheme {
                PipControlsOverlay(
                    stateKey = state,
                    visible = true,
                    titleText = "Sample Show · S1 E1",
                    showsPause = state.showsPause,
                    positionMs = { state.positionMs },
                    durationMs = { state.durationMs },
                    onHeaderCompose = { headerCompositions++ },
                    onTransportCompose = { transportCompositions++ },
                    onProgressCompose = { progressCompositions++ },
                    onProgressDraw = { progressDraws++ },
                    onTimeCompose = { timeCompositions++ },
                )
            }
        }
        compose.waitForIdle()
        val initialHeader = headerCompositions
        val initialTransport = transportCompositions
        val initialProgress = progressCompositions
        val initialProgressDraws = progressDraws
        val initialTime = timeCompositions

        // Drive 10 seconds at 4 Hz (40 ticks)
        repeat(40) { step ->
            state.positionMs = 10_000L + (step + 1) * 250L
            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
        }

        assertEquals(0, headerCompositions - initialHeader, "PipControls header must not recompose on 4 Hz position updates")
        assertEquals(0, transportCompositions - initialTransport, "PipControls transport buttons must not recompose on 4 Hz position updates")
        assertEquals(0, progressCompositions - initialProgress, "PipProgressBar must not recompose on 4 Hz position updates")
        assertTrue(progressDraws - initialProgressDraws >= 40, "PipProgressBar should redraw at 4 Hz in drawBehind (got ${progressDraws - initialProgressDraws})")
        assertEquals(10, timeCompositions - initialTime, "PipTimeText should recompose at 1 Hz (got ${timeCompositions - initialTime})")
        compose.onNodeWithText("00:20 / 02:00").assertIsDisplayed()
    }

    @Test
    fun livePillGuardsInfinitePulseAndBucketsBehindLiveAt1Hz() {
        var atLive by mutableStateOf(false)
        var behindMs by mutableLongStateOf(15_000L)
        var light by mutableStateOf(false)
        var motion by mutableStateOf(Motion.Full)
        var minimized by mutableStateOf(false)
        var focused by mutableStateOf(true)

        var pillCompositions = 0
        var lastPulseActive = false
        var lastTooltip = ""

        compose.mainClock.autoAdvance = false
        compose.setContent {
            FluentTheme {
                CompositionLocalProvider(
                    LocalUiMotionPolicy provides UiMotionPolicy(
                        windowActive = focused && !minimized,
                        motion = motion,
                        light = light,
                    ),
                ) {
                    LivePill(
                        stateKey = "live-pill-test",
                        liveAtEdge = { atLive },
                        liveBehindMs = { behindMs },
                        isLight = { light },
                        motion = { motion },
                        isMinimized = { minimized },
                        onTooltip = { lastTooltip = it },
                        onCompose = { pillCompositions++ },
                        onPulseActive = { lastPulseActive = it },
                    )
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        // 1. Behind live -> pulse must be inactive
        assertEquals(false, lastPulseActive, "LivePill must not pulse when behind live")

        // 2. At live, Low-end PC mode (light = true) -> pulse must be inactive
        atLive = true
        light = true
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(false, lastPulseActive, "LivePill must not pulse when Appearance.light is true")

        // 3. At live, Motion.Reduced -> pulse must be inactive
        light = false
        motion = Motion.Reduced
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(false, lastPulseActive, "LivePill must not pulse when Motion is Reduced")

        // 4. At live, Motion.Off -> pulse must be inactive
        motion = Motion.Off
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(false, lastPulseActive, "LivePill must not pulse when Motion is Off")

        // 5. At live, Motion.Full, minimized = true -> pulse must be inactive
        motion = Motion.Full
        minimized = true
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(false, lastPulseActive, "LivePill must not pulse when window is minimized")

        // 6. At live, !light, Motion.Full, !minimized -> pulse IS active
        minimized = false
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(true, lastPulseActive, "LivePill should pulse when at live, not light, Motion.Full, and not minimized")

        focused = false
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(false, lastPulseActive, "LivePill must stop pulsing when the window loses focus")

        focused = true
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(true, lastPulseActive, "LivePill should resume pulsing when the window regains focus")

        // 7. Behind live: 4 Hz liveBehindMs updates must bucket to 1 Hz
        atLive = false
        behindMs = 15_000L
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(false, lastPulseActive)
        val compositionsBehindStart = pillCompositions

        repeat(40) { step ->
            behindMs = 15_000L + (step + 1) * 250L
            compose.mainClock.advanceTimeBy(250L)
            compose.mainClock.advanceTimeByFrame()
        }
        compose.waitForIdle()

        assertEquals(10, pillCompositions - compositionsBehindStart, "LivePill should recompose at 1 Hz when behind live")
        compose.onNodeWithText("LIVE  −25 s").assertIsDisplayed()
        assertTrue(lastTooltip.contains("25 s behind live"), "LivePill tooltip should reflect bucketed behind time: $lastTooltip")
    }

    @Test
    fun classicSeekBarClampsPreviewAt150And200Density() {
        for (scale in listOf(1.5f, 2.0f)) {
            var density by mutableStateOf(Density(scale))
            var setHover: ((Float?) -> Unit)? = null
            var barBounds: Rect? = null
            var showStill by mutableStateOf(true)
            val still = ImageBitmap(320, 180)

            compose.setContent {
                CompositionLocalProvider(LocalDensity provides density) {
                    FluentTheme {
                        Box(Modifier.padding(top = 240.dp, start = 40.dp).width(400.dp).onGloballyPositioned { barBounds = it.boundsInRoot() }) {
                            ClassicSeekBar(
                                live = { false },
                                durationMs = { 120_000L },
                                barFraction = { 0.5f },
                                barBuffered = { 0.75f },
                                barLabelAt = { "01:00" },
                                stillAt = { if (showStill) still else null },
                                pointerInputModifier = { _, onHoverX, _, _ ->
                                    setHover = onHoverX
                                    Modifier
                                },
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()
            val bar = requireNotNull(barBounds) { "Bar bounds should be measured at density=$scale" }
            val expectedGapPx = kotlin.math.round(12f * scale)

            for (withStill in listOf(true, false)) {
                showStill = withStill
                // Left edge clamp
                compose.runOnUiThread { setHover?.invoke(0f) }
                compose.waitForIdle()
                val leftBubble = compose.onNodeWithTag("classic-seek-preview").fetchSemanticsNode().boundsInRoot
                assertTrue(leftBubble.left >= bar.left - 1f, "density=$scale still=$withStill left=${leftBubble.left} < bar.left=${bar.left}")
                assertTrue(leftBubble.right <= bar.right + 1f, "density=$scale still=$withStill right=${leftBubble.right} > bar.right=${bar.right}")
                assertEquals(bar.top - expectedGapPx, leftBubble.bottom, 2f, "density=$scale still=$withStill vertical gap mismatch")

                // Right edge clamp
                compose.runOnUiThread { setHover?.invoke(bar.width) }
                compose.waitForIdle()
                val rightBubble = compose.onNodeWithTag("classic-seek-preview").fetchSemanticsNode().boundsInRoot
                assertTrue(rightBubble.left >= bar.left - 1f, "density=$scale still=$withStill right-edge left=${rightBubble.left} < bar.left=${bar.left}")
                assertTrue(rightBubble.right <= bar.right + 1f, "density=$scale still=$withStill right-edge right=${rightBubble.right} > bar.right=${bar.right}")
                assertEquals(bar.right, rightBubble.right, 2f, "density=$scale still=$withStill should clamp flush to bar right")
                assertEquals(bar.top - expectedGapPx, rightBubble.bottom, 2f, "density=$scale still=$withStill right-edge vertical gap mismatch")

                // Center alignment
                compose.runOnUiThread { setHover?.invoke(bar.width / 2f) }
                compose.waitForIdle()
                val centerBubble = compose.onNodeWithTag("classic-seek-preview").fetchSemanticsNode().boundsInRoot
                assertEquals(bar.left + bar.width / 2f, centerBubble.center.x, 2f, "density=$scale still=$withStill should center on hoverX")
            }
        }
    }

    @Test
    fun classicSeekBarCropsLetterboxStillAndHandlesDegenerateCrop() {
        val letterboxed = resolveClassicStillCrop(320, 180, intArrayOf(0, 30, 320, 150))
        assertEquals(IntOffset(0, 30), letterboxed.srcOffset)
        assertEquals(IntSize(320, 120), letterboxed.srcSize)
        assertEquals(2.45f, letterboxed.aspectRatio, 0.001f)

        val moderateCrop = resolveClassicStillCrop(320, 180, intArrayOf(0, 10, 320, 170))
        assertEquals(IntOffset(0, 10), moderateCrop.srcOffset)
        assertEquals(IntSize(320, 160), moderateCrop.srcSize)
        assertEquals(2.0f, moderateCrop.aspectRatio, 0.001f)

        val nullCrop = resolveClassicStillCrop(320, 180, null)
        assertEquals(IntOffset.Zero, nullCrop.srcOffset)
        assertEquals(IntSize(320, 180), nullCrop.srcSize)
        assertEquals(16f / 9f, nullCrop.aspectRatio, 0.001f)

        // Degenerate crops must safely fall back to full bitmap dimensions
        for (bad in listOf(intArrayOf(200, 100, 100, 50), intArrayOf(10, 10, 10, 100), intArrayOf(400, 400, 500, 500), intArrayOf(1, 2))) {
            val fallback = resolveClassicStillCrop(320, 180, bad)
            assertEquals(IntOffset.Zero, fallback.srcOffset)
            assertEquals(IntSize(320, 180), fallback.srcSize)
            assertEquals(16f / 9f, fallback.aspectRatio, 0.001f)
        }

        // Portrait bitmap clamps aspect ratio to minimum 1.2f
        val portrait = resolveClassicStillCrop(100, 200, null)
        assertEquals(1.2f, portrait.aspectRatio, 0.001f)

        // Verify ClassicSeekBar applies stillCrop aspect ratio to the rendered preview canvas
        var setHover: ((Float?) -> Unit)? = null
        val still = ImageBitmap(320, 180)
        compose.setContent {
            FluentTheme {
                Box(Modifier.padding(top = 240.dp).width(400.dp)) {
                    ClassicSeekBar(
                        live = { false },
                        durationMs = { 120_000L },
                        barFraction = { 0.5f },
                        barBuffered = { 0.75f },
                        barLabelAt = { "01:00" },
                        stillAt = { still },
                        stillCrop = { intArrayOf(0, 30, 320, 150) },
                        pointerInputModifier = { _, onHoverX, _, _ ->
                            setHover = onHoverX
                            Modifier
                        },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.runOnUiThread { setHover?.invoke(200f) }
        compose.waitForIdle()
        val canvasBounds = compose.onNodeWithTag("classic-seek-preview-still").fetchSemanticsNode().boundsInRoot
        assertEquals(2.45f, canvasBounds.width / canvasBounds.height, 0.05f, "Cropped still canvas should match letterbox-cropped aspect ratio")
    }

    @Test
    fun touchHoldCoordinateFallbackScalesHiDpiAndHitsControls() {
        val topBounds = Rect(0f, 0f, 1920f, 120f)
        val bottomBounds = Rect(0f, 920f, 1920f, 1080f)

        // 150% DPI: logical window origin (100, 50), insets (8, 32) -> physical client origin (162, 123)
        val onTop150 = touchScreenToClientFallback(
            screenX = 362,
            screenY = 183,
            windowOriginX = 100,
            windowOriginY = 50,
            insetLeft = 8,
            insetTop = 32,
            scaleX = 1.5,
            scaleY = 1.5,
        )
        assertEquals(Offset(200f, 60f), onTop150)
        assertTrue(isTouchPointOnControls(onTop150, topBounds, bottomBounds))

        // 200% DPI: logical window origin (120, 40), insets (0, 30) -> physical client origin (240, 140)
        val onBottom200 = touchScreenToClientFallback(
            screenX = 640,
            screenY = 1140,
            windowOriginX = 120,
            windowOriginY = 40,
            insetLeft = 0,
            insetTop = 30,
            scaleX = 2.0,
            scaleY = 2.0,
        )
        assertEquals(Offset(400f, 1000f), onBottom200)
        assertTrue(isTouchPointOnControls(onBottom200, topBounds, bottomBounds))

        // Center of video area should NOT be considered on controls
        val onVideo200 = touchScreenToClientFallback(
            screenX = 640,
            screenY = 640,
            windowOriginX = 120,
            windowOriginY = 40,
            insetLeft = 0,
            insetTop = 30,
            scaleX = 2.0,
            scaleY = 2.0,
        )
        assertEquals(Offset(400f, 500f), onVideo200)
        assertEquals(false, isTouchPointOnControls(onVideo200, topBounds, bottomBounds))

        // Invalid or non-positive scale safely falls back to 1.0
        val fallbackScale = touchScreenToClientFallback(
            screenX = 300,
            screenY = 200,
            windowOriginX = 100,
            windowOriginY = 50,
            insetLeft = 10,
            insetTop = 20,
            scaleX = 0.0,
            scaleY = Double.NaN,
        )
        assertEquals(Offset(190f, 130f), fallbackScale)
        assertEquals(false, isTouchPointOnControls(null, topBounds, bottomBounds))
    }
}
