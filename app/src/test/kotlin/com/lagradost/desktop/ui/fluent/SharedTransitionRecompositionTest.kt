package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.theme.LocalSharedInfiniteTransition
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.platform.PerformanceMode
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SharedTransitionRecompositionTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedPerformance: PerformanceMode = PerformanceMode.Auto
    private var savedMotionChoice: Motion = Motion.Full

    @Before
    fun saveState() {
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        Appearance.performance = PerformanceMode.Full
        Appearance.motionChoice = Motion.Full
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
    }

    @After
    fun restoreState() {
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
    }

    private fun Modifier.trackCompositions(onCompose: () -> Unit): Modifier = composed {
        SideEffect { onCompose() }
        this
    }

    @Test
    fun fluentThemeProvidesSharedInfiniteTransition() {
        compose.mainClock.autoAdvance = false
        var provided: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                provided = LocalSharedInfiniteTransition.current
            }
        }
        compose.mainClock.advanceTimeByFrame()

        assertNotNull(provided, "FluentTheme must provide LocalSharedInfiniteTransition")
    }

    @Test
    fun fluentMaterialThemeContinuesToProvideSharedInfiniteTransition() {
        compose.mainClock.autoAdvance = false
        var provided: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                FluentMaterialTheme {
                    provided = LocalSharedInfiniteTransition.current
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()

        assertNotNull(provided, "FluentMaterialTheme must provide LocalSharedInfiniteTransition")
    }

    @Test
    fun shimmer80BoxesShareOneTransitionAndDoNotRecomposeAcrossAnimationFrames() {
        compose.mainClock.autoAdvance = false
        val boxCompositions = IntArray(80)
        var sharedTransition: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                sharedTransition = LocalSharedInfiniteTransition.current
                Column {
                    repeat(80) { index ->
                        ShimmerProbe(onCompose = { boxCompositions[index]++ })
                    }
                }
            }
        }

        // Initial composition + draw
        compose.mainClock.advanceTimeByFrame()
        assertEquals(80, boxCompositions.sum(), "Each of the 80 shimmer boxes should compose once initially")
        assertEquals(
            80,
            assertNotNull(sharedTransition).animations.size,
            "All 80 shimmer boxes should attach to the single shared InfiniteTransition",
        )

        // Advance across 10 animation frames
        repeat(10) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }

        val afterTotal = boxCompositions.sum()
        assertEquals(
            80,
            afterTotal,
            "80 shimmer boxes should not recompose during animation frames (expected 80 total compositions, got $afterTotal)",
        )
    }

    @Test
    fun posterShelvesShareOnePulsePerRowAndDetachWithMotionOff() {
        compose.mainClock.autoAdvance = false
        var transition: androidx.compose.animation.core.InfiniteTransition? = null
        var compositions = 0
        compose.setContent {
            FluentTheme {
                transition = LocalSharedInfiniteTransition.current
                Column {
                    repeat(3) { PosterSkeletonRow(80.dp, Modifier.trackCompositions { compositions++ }) }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(3, assertNotNull(transition).animations.size)
        compose.mainClock.advanceTimeBy(160)
        assertEquals(3, compositions)
        compose.runOnIdle { Appearance.motionChoice = Motion.Off }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, assertNotNull(transition).animations.size)
    }

    @Test
    fun updatingProgressDrawsWithoutRecomposingTheBar() {
        compose.mainClock.autoAdvance = false
        var fraction by mutableStateOf(0f)
        var compositions = 0
        var lastDrawn = -1f
        compose.setContent {
            FluentTheme {
                ProgressBar(
                    progress = { fraction.also { lastDrawn = it } },
                    modifier = Modifier.trackCompositions { compositions++ },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        for (step in 1..5) {
            compose.runOnIdle { fraction = step / 5f }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals(fraction, lastDrawn) }
        }
        assertEquals(1, compositions)
    }

    @Test
    fun indeterminateProgressBarUsesSharedTransitionAndDoesNotRecompose() {
        compose.mainClock.autoAdvance = false
        var compositions = 0
        var sharedTransition: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                sharedTransition = LocalSharedInfiniteTransition.current
                ProgressBar(
                    progress = null,
                    modifier = Modifier.trackCompositions { compositions++ },
                )
            }
        }

        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compositions, "ProgressBar(null) should compose once initially")
        assertEquals(
            1,
            assertNotNull(sharedTransition).animations.size,
            "Indeterminate ProgressBar should attach its animation to LocalSharedInfiniteTransition",
        )

        repeat(10) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }

        assertEquals(
            1,
            compositions,
            "Indeterminate ProgressBar should not recompose during animation frames (got $compositions)",
        )
    }

    @Test
    fun progressRingUsesSharedTransitionAndDoesNotRecompose() {
        compose.mainClock.autoAdvance = false
        var compositions = 0
        var sharedTransition: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                sharedTransition = LocalSharedInfiniteTransition.current
                ProgressRing(
                    modifier = Modifier.trackCompositions { compositions++ },
                )
            }
        }

        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compositions, "ProgressRing should compose once initially")
        assertEquals(
            2,
            assertNotNull(sharedTransition).animations.size,
            "ProgressRing should attach rotation and sweep animations to LocalSharedInfiniteTransition",
        )

        repeat(10) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }

        assertEquals(
            1,
            compositions,
            "ProgressRing should not recompose during animation frames (got $compositions)",
        )
    }

    @Test
    fun benchmarkBeforeAndAfterRecompositionCountsAcrossFrames() {
        compose.mainClock.autoAdvance = false
        val beforeShimmerCounts = IntArray(80)
        var beforeProgressBarCount = 0
        var beforeProgressRingCount = 0
        val afterShimmerCounts = IntArray(80)
        var afterProgressBarCount = 0
        var afterProgressRingCount = 0

        compose.setContent {
            FluentTheme {
                Column {
                    // Baseline pattern: per-item transition + composition-phase float reads
                    repeat(80) { index ->
                        BaselineShimmerProbe(onCompose = { beforeShimmerCounts[index]++ })
                    }
                    BaselineProgressBar(modifier = Modifier.trackCompositions { beforeProgressBarCount++ })
                    BaselineProgressRing(modifier = Modifier.trackCompositions { beforeProgressRingCount++ })

                    // Refactored production controls: shared transition + draw-phase state reads
                    repeat(80) { index ->
                        ShimmerProbe(onCompose = { afterShimmerCounts[index]++ })
                    }
                    ProgressBar(progress = null, modifier = Modifier.trackCompositions { afterProgressBarCount++ })
                    ProgressRing(modifier = Modifier.trackCompositions { afterProgressRingCount++ })
                }
            }
        }

        compose.mainClock.advanceTimeByFrame()
        repeat(10) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }

        val beforeShimmerRecompositions = beforeShimmerCounts.sum() - 80
        val beforeBarRecompositions = beforeProgressBarCount - 1
        val beforeRingRecompositions = beforeProgressRingCount - 1
        val afterShimmerRecompositions = afterShimmerCounts.sum() - 80
        val afterBarRecompositions = afterProgressBarCount - 1
        val afterRingRecompositions = afterProgressRingCount - 1

        println(
            "Recomposition benchmark (10 frame steps): " +
                "80x shimmer before=$beforeShimmerRecompositions after=$afterShimmerRecompositions, " +
                "ProgressBar before=$beforeBarRecompositions after=$afterBarRecompositions, " +
                "ProgressRing before=$beforeRingRecompositions after=$afterRingRecompositions",
        )

        assertTrue(beforeShimmerRecompositions > 0, "Baseline 80 shimmer boxes should recompose on animation frames")
        assertTrue(beforeBarRecompositions > 0, "Baseline composition-read ProgressBar should recompose on animation frames")
        assertTrue(beforeRingRecompositions > 0, "Baseline composition-read ProgressRing should recompose on animation frames")

        assertEquals(0, afterShimmerRecompositions, "Refactored 80 shimmer boxes must have 0 recompositions")
        assertEquals(0, afterBarRecompositions, "Refactored ProgressBar(null) must have 0 recompositions")
        assertEquals(0, afterRingRecompositions, "Refactored ProgressRing must have 0 recompositions")
    }

    @Test
    fun idleScreenKeepsZeroActiveAnimationsOnSharedTransition() {
        compose.mainClock.autoAdvance = false
        var showLoading by mutableStateOf(false)
        var transition: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                transition = LocalSharedInfiniteTransition.current
                if (showLoading) {
                    Box(Modifier.size(40.dp).shimmer())
                    ProgressBar(progress = null)
                    ProgressRing()
                }
            }
        }

        compose.mainClock.advanceTimeByFrame()
        val shared = assertNotNull(transition)
        assertTrue(shared.animations.isEmpty(), "Idle screen should have 0 active animations on shared transition")

        showLoading = true
        compose.mainClock.advanceTimeByFrame()
        assertEquals(
            4,
            shared.animations.size,
            "Mounted shimmer (1) + ProgressBar (1) + ProgressRing (2) should register 4 animations on the single shared transition",
        )

        showLoading = false
        compose.mainClock.advanceTimeByFrame()
        assertTrue(
            shared.animations.isEmpty(),
            "Unmounting loading controls should leave 0 active animations on shared transition",
        )
    }

    @Test
    fun determinateProgressBarDoesNotAttachInfiniteAnimation() {
        compose.mainClock.autoAdvance = false
        var transition: androidx.compose.animation.core.InfiniteTransition? = null

        compose.setContent {
            FluentTheme {
                transition = LocalSharedInfiniteTransition.current
                ProgressBar(progress = 0.5f)
            }
        }

        compose.mainClock.advanceTimeByFrame()
        val shared = assertNotNull(transition)
        assertTrue(shared.animations.isEmpty(), "Determinate ProgressBar should not attach animations to shared transition")
    }
}

@Composable
private fun ShimmerProbe(onCompose: () -> Unit) {
    SideEffect { onCompose() }
    Box(Modifier.size(20.dp).shimmer())
}

@Composable
private fun BaselineShimmerProbe(onCompose: () -> Unit) {
    SideEffect { onCompose() }
    val t = rememberInfiniteTransition()
    val phase = t.animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing))).value
    Box(
        Modifier.size(20.dp).drawBehind {
            drawRect(Color.White.copy(alpha = 0.07f + 0.05f * phase))
        },
    )
}

@Composable
private fun BaselineProgressBar(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition()
    val t = transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart)).value
    Box(
        modifier.size(100.dp, 3.dp).drawWithContent {
            drawRect(Color.White.copy(alpha = t.coerceIn(0f, 1f)))
        },
    )
}

@Composable
private fun BaselineProgressRing(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition()
    val rotation = transition.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing))).value
    val sweep = transition.animateFloat(20f, 250f, infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Reverse)).value
    Box(
        modifier.size(32.dp).drawWithContent {
            drawRect(Color.White.copy(alpha = ((rotation + sweep) / 610f).coerceIn(0f, 1f)))
        },
    )
}
