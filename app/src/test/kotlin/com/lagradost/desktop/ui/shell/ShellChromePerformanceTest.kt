package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.DesktopLifecycle
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.Toasts
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.NavPosition
import com.lagradost.desktop.ui.fluent.NavStyle
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ShellChromePerformanceTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedPerformance = PerformanceMode.Auto
    private var savedMotionChoice = Motion.Full
    private var savedNavPosition = NavPosition.Floating
    private var savedNavStyle = NavStyle.Hover
    private var savedTopBarSolid = true
    private var savedStack: List<Entry> = emptyList()
    private var savedWindowFocus = true
    private var savedWindowMinimized = false

    @Before
    fun saveState() {
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        savedNavPosition = Appearance.navPosition
        savedNavStyle = Appearance.navStyle
        savedTopBarSolid = ShellState.topBarSolid
        savedStack = Navigator.stack.toList()
        savedWindowFocus = DesktopLifecycle.windowFocused
        savedWindowMinimized = DesktopLifecycle.windowMinimized

        Appearance.performance = PerformanceMode.Smooth
        Appearance.motionChoice = Motion.Full
        DesktopLifecycle.windowFocus(true)
        DesktopLifecycle.windowMinimized(false)
        Toasts.current.clear()
    }

    @After
    fun restoreState() {
        Toasts.current.clear()
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
        Appearance.navPosition = savedNavPosition
        Appearance.navStyle = savedNavStyle
        ShellState.topBarSolid = savedTopBarSolid
        Navigator.stack.clear()
        Navigator.stack.addAll(savedStack)
        DesktopLifecycle.windowFocus(savedWindowFocus)
        DesktopLifecycle.windowMinimized(savedWindowMinimized)
    }

    private fun isDropShadowModifier(modifierText: String): Boolean {
        if (modifierText.contains("ShadowGraphicsLayerElement")) {
            return !modifierText.contains("elevation=0.0.dp")
        }
        val match = Regex("""shadowElevation=([0-9.]+)""").find(modifierText) ?: return false
        return (match.groupValues[1].toFloatOrNull() ?: 0f) > 0f
    }

    private fun hasShadowModifier(node: SemanticsNode): Boolean {
        if (node.layoutInfo.getModifierInfo().any { isDropShadowModifier(it.modifier.toString()) }) {
            return true
        }
        return node.children.any { hasShadowModifier(it) }
    }

    private fun hasShadowModifierInLayoutSubtree(node: SemanticsNode): Boolean {
        if (node.layoutInfo.getModifierInfo().any { isDropShadowModifier(it.modifier.toString()) }) {
            return true
        }
        return hasShadowModifier(node)
    }

    @Test
    fun topBarDoesNotRecomposeAcrossSolidTransitionAnimationFrames() {
        Appearance.navPosition = NavPosition.Left
        ShellState.topBarSolid = false
        Navigator.stack.clear()
        Navigator.stack.add(Entry(Route.Icons("")))

        compose.mainClock.autoAdvance = false
        var topBarCompositions = 0

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    TopBar(topNav = false, onCompose = { topBarCompositions++ })
                }
            }
        }

        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }

        // Flip topBarSolid -> triggers 220 ms color transition
        ShellState.topBarSolid = true
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val compositionsAfterFlip = topBarCompositions

        repeat(16) {
            compose.mainClock.advanceTimeBy(16L)
            compose.mainClock.advanceTimeByFrame()
        }
        compose.waitForIdle()

        assertEquals(
            0,
            topBarCompositions - compositionsAfterFlip,
            "TopBar must not recompose during topBarSolid background color transition frames",
        )
    }

    @Test
    fun floatingDockSkipsShadowWhenLightModeActive() {
        Navigator.stack.clear()
        Navigator.stack.add(Entry(Route.Home))
        Appearance.performance = PerformanceMode.Smooth

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    FloatingDock(Modifier.align(Alignment.CenterStart).testTag("floatingDock"))
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            hasShadowModifierInLayoutSubtree(compose.onNodeWithTag("floatingDock").fetchSemanticsNode()),
            "FloatingDock must retain shadow when Appearance.light is false",
        )

        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        assertFalse(
            hasShadowModifierInLayoutSubtree(compose.onNodeWithTag("floatingDock").fetchSemanticsNode()),
            "FloatingDock must skip shadow when Appearance.light is true",
        )
    }

    @Test
    fun bottomDockSkipsManualShadowPassWhenLightModeActive() {
        Navigator.stack.clear()
        Navigator.stack.add(Entry(Route.Home))
        Appearance.performance = PerformanceMode.Smooth

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    BottomDock(Modifier.align(Alignment.BottomCenter).testTag("bottomDock"))
                }
            }
        }
        compose.waitForIdle()
        val standardHasDrawBehind = compose.onNodeWithTag("bottomDock")
            .fetchSemanticsNode()
            .layoutInfo
            .getModifierInfo()
            .any { it.modifier.toString().contains("DrawBehind", ignoreCase = true) }
        assertTrue(standardHasDrawBehind, "BottomDock must retain 5-pass drawBehind shadow when Appearance.light is false")

        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        val lightHasDrawBehind = compose.onNodeWithTag("bottomDock")
            .fetchSemanticsNode()
            .layoutInfo
            .getModifierInfo()
            .any { it.modifier.toString().contains("DrawBehind", ignoreCase = true) }
        assertFalse(lightHasDrawBehind, "BottomDock must skip 5-pass drawBehind shadow when Appearance.light is true")
    }

    @Test
    fun navCapsuleSkipsShadowWhenLightModeActive() {
        Navigator.stack.clear()
        Navigator.stack.add(Entry(Route.Home))
        Appearance.performance = PerformanceMode.Smooth

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    NavCapsule(compact = false, modifier = Modifier.align(Alignment.Center).testTag("navCapsule"))
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            hasShadowModifierInLayoutSubtree(compose.onNodeWithTag("navCapsule").fetchSemanticsNode()),
            "NavCapsule must retain shadow when Appearance.light is false",
        )

        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        assertFalse(
            hasShadowModifierInLayoutSubtree(compose.onNodeWithTag("navCapsule").fetchSemanticsNode()),
            "NavCapsule must skip shadow when Appearance.light is true",
        )
    }

    @Test
    fun sideRailSkipsShadowWhenLightModeActive() {
        Navigator.stack.clear()
        Navigator.stack.add(Entry(Route.Home))
        Appearance.navStyle = NavStyle.Hover
        Appearance.performance = PerformanceMode.Smooth

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    SideRail(Modifier.align(Alignment.CenterStart).testTag("sideRail"), end = false)
                }
            }
        }
        compose.waitForIdle()

        // Hover SideRail past the 150 ms open delay so floating == true
        compose.onNodeWithTag("sideRail").performMouseInput { enter(center) }
        compose.mainClock.advanceTimeBy(220L)
        compose.waitForIdle()

        assertTrue(
            hasShadowModifierInLayoutSubtree(compose.onNodeWithTag("sideRail").fetchSemanticsNode()),
            "Floating SideRail must retain shadow when Appearance.light is false",
        )

        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        assertFalse(
            hasShadowModifierInLayoutSubtree(compose.onNodeWithTag("sideRail").fetchSemanticsNode()),
            "Floating SideRail must skip shadow when Appearance.light is true",
        )
    }

    @Test
    fun toastLayerSkipsShadowWhenLightModeActive() {
        Appearance.performance = PerformanceMode.Smooth
        Toasts.show("Shadow test toast", long = true)

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize().testTag("toastRoot")) {
                    ToastLayer()
                }
            }
        }
        compose.mainClock.advanceTimeBy(350L)
        compose.waitForIdle()

        val toastTextNode = compose.onNodeWithText("Shadow test toast").fetchSemanticsNode()
        val toastRow = toastTextNode.parent!!
        assertTrue(
            hasShadowModifierInLayoutSubtree(toastRow),
            "ToastLayer must retain shadow when Appearance.light is false",
        )

        Appearance.performance = PerformanceMode.Light
        compose.waitForIdle()
        val toastRowLight = compose.onNodeWithText("Shadow test toast").fetchSemanticsNode().parent!!
        assertFalse(
            hasShadowModifierInLayoutSubtree(toastRowLight),
            "ToastLayer must skip shadow when Appearance.light is true",
        )
    }
}
