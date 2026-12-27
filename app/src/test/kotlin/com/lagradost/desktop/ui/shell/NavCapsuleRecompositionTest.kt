package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Motion
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

/**
 * Regression tests ensuring [NavCapsule] tab transitions defer pill position and width reads
 * to the draw phase so neither [NavCapsule] nor [CapsuleItem] recomposes on spring animation frames.
 */
class NavCapsuleRecompositionTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun capsuleCentersWhenPossibleAndRespectsLogoAndActionBoundsInBothDirections() {
        val rtl = mutableStateOf(false)
        val width = mutableStateOf(600.dp)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl.value) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                Box(Modifier.size(width.value, 52.dp).testTag("bar")) {
                    Box(Modifier.capsuleBounds(94.dp, 200.dp)) {
                        Box(Modifier.size(300.dp, 46.dp).testTag("tabs"))
                    }
                }
            }
        }
        fun start() = compose.onNodeWithTag("tabs").getUnclippedBoundsInRoot().left -
            compose.onNodeWithTag("bar").getUnclippedBoundsInRoot().left
        assertEquals(100.dp, start())
        rtl.value = true
        assertEquals(200.dp, start())
        width.value = 560.dp
        val bounds = compose.onNodeWithTag("tabs").getUnclippedBoundsInRoot()
        assertEquals(266.dp, bounds.right - bounds.left)
        rtl.value = false
        assertEquals(94.dp, start())
        width.value = 760.dp
        assertEquals(230.dp, start())
    }

    @Test
    fun tabSwitchDoesNotRecomposeNavCapsuleOrItemsAcrossSpringAnimationFrames() {
        val savedStack = Navigator.stack.toList()
        val savedMotion = Appearance.motion
        try {
            Appearance.motion = Motion.Full
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))

            compose.mainClock.autoAdvance = false
            var capsuleCompositions = 0
            val itemCompositions = mutableMapOf<String, Int>()

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxSize()) {
                        NavCapsule(
                            compact = false,
                            modifier = Modifier.align(Alignment.Center),
                            onCompose = { capsuleCompositions++ },
                            onItemCompose = { id -> itemCompositions[id] = (itemCompositions[id] ?: 0) + 1 },
                        )
                    }
                }
            }

            // Settle initial layout & onGloballyPositioned spot capture
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }

            // Trigger a tab switch (Home -> Search)
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Search()))
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            // Capture counts right after the tab switch recomposition
            val capsuleAfterSwitch = capsuleCompositions
            val itemsAfterSwitch = itemCompositions.toMap()

            // Advance across 20 spring animation frames (320 ms)
            repeat(20) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            assertEquals(
                0,
                capsuleCompositions - capsuleAfterSwitch,
                "NavCapsule must not recompose during spring pill animation frames",
            )
            for ((id, beforeCount) in itemsAfterSwitch) {
                assertEquals(
                    0,
                    (itemCompositions[id] ?: 0) - beforeCount,
                    "CapsuleItem($id) must not recompose during spring pill animation frames",
                )
            }
        } finally {
            Appearance.motion = savedMotion
            Navigator.stack.clear()
            Navigator.stack.addAll(savedStack)
        }
    }

    @Test
    fun navCapsuleSnapsCleanlyWhenMotionIsOff() {
        val savedStack = Navigator.stack.toList()
        val savedMotion = Appearance.motion
        try {
            Appearance.motion = Motion.Off
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))

            compose.mainClock.autoAdvance = false
            var capsuleCompositions = 0

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxSize()) {
                        NavCapsule(
                            compact = false,
                            modifier = Modifier.align(Alignment.Center),
                            onCompose = { capsuleCompositions++ },
                        )
                    }
                }
            }

            repeat(2) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }

            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Library))
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            val afterSwitch = capsuleCompositions
            repeat(10) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            assertEquals(
                0,
                capsuleCompositions - afterSwitch,
                "NavCapsule must not recompose after snapping in Motion.Off mode",
            )
        } finally {
            Appearance.motion = savedMotion
            Navigator.stack.clear()
            Navigator.stack.addAll(savedStack)
        }
    }

    @Test
    fun navCapsuleGlidesInLightModeWithoutRecomposingAcrossFrames() {
        val savedStack = Navigator.stack.toList()
        val savedMotion = Appearance.motionChoice
        val savedPerf = Appearance.performance
        try {
            Appearance.performance = com.lagradost.desktop.platform.PerformanceMode.Light
            Appearance.motionChoice = Motion.Full
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))

            compose.mainClock.autoAdvance = false
            var capsuleCompositions = 0
            val itemCompositions = mutableMapOf<String, Int>()

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxSize()) {
                        NavCapsule(
                            compact = false,
                            modifier = Modifier.align(Alignment.Center),
                            onCompose = { capsuleCompositions++ },
                            onItemCompose = { id -> itemCompositions[id] = (itemCompositions[id] ?: 0) + 1 },
                        )
                    }
                }
            }

            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }

            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Library))
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            val capsuleAfterSwitch = capsuleCompositions
            val itemsAfterSwitch = itemCompositions.toMap()

            repeat(15) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            assertEquals(
                0,
                capsuleCompositions - capsuleAfterSwitch,
                "NavCapsule must not recompose during Light mode pill glide frames",
            )
            for ((id, beforeCount) in itemsAfterSwitch) {
                assertEquals(
                    0,
                    (itemCompositions[id] ?: 0) - beforeCount,
                    "CapsuleItem($id) must not recompose during Light mode pill glide frames",
                )
            }
        } finally {
            Appearance.performance = savedPerf
            Appearance.motionChoice = savedMotion
            Navigator.stack.clear()
            Navigator.stack.addAll(savedStack)
        }
    }

    @Test
    fun compactModeTabSwitchDoesNotRecomposeNavCapsuleDuringLabelExpandShrinkFrames() {
        val savedStack = Navigator.stack.toList()
        val savedMotion = Appearance.motion
        try {
            Appearance.motion = Motion.Full
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))

            compose.mainClock.autoAdvance = false
            var capsuleCompositions = 0
            val itemCompositions = mutableMapOf<String, Int>()

            compose.setContent {
                FluentTheme {
                    Box(Modifier.fillMaxSize()) {
                        NavCapsule(
                            compact = true,
                            modifier = Modifier.align(Alignment.Center),
                            onCompose = { capsuleCompositions++ },
                            onItemCompose = { id -> itemCompositions[id] = (itemCompositions[id] ?: 0) + 1 },
                        )
                    }
                }
            }

            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }

            // Switch Home -> Library in compact mode (Home label shrinks while Library label expands)
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Library))
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            val capsuleAfterSwitch = capsuleCompositions
            val itemsAfterSwitch = itemCompositions.toMap()

            repeat(20) {
                compose.mainClock.advanceTimeBy(16L)
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()

            assertEquals(
                0,
                capsuleCompositions - capsuleAfterSwitch,
                "NavCapsule must not recompose during compact-mode label expand/shrink frames",
            )
            for ((id, beforeCount) in itemsAfterSwitch) {
                assertEquals(
                    0,
                    (itemCompositions[id] ?: 0) - beforeCount,
                    "CapsuleItem($id) must not recompose during compact-mode label expand/shrink frames",
                )
            }
        } finally {
            Appearance.motion = savedMotion
            Navigator.stack.clear()
            Navigator.stack.addAll(savedStack)
        }
    }
}
