package com.lagradost.desktop.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.Overlays
import java.awt.EventQueue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StackedDialogLayerTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var savedPerformance: PerformanceMode
    private lateinit var savedMotionChoice: Motion

    private fun flushEdt() {
        EventQueue.invokeAndWait {}
    }

    @Before
    fun setUp() {
        savedPerformance = Appearance.performance
        savedMotionChoice = Appearance.motionChoice
        Appearance.performance = PerformanceMode.Full
        Appearance.motionChoice = Motion.Full
        flushEdt()
        EventQueue.invokeAndWait {
            Overlays.dialogs.clear()
            DesktopDialogs.requests.clear()
        }
    }

    @After
    fun tearDown() {
        flushEdt()
        EventQueue.invokeAndWait {
            Overlays.dialogs.clear()
            DesktopDialogs.requests.clear()
        }
        Appearance.performance = savedPerformance
        Appearance.motionChoice = savedMotionChoice
    }

    @Test
    fun stackedChildDialogPreservesParentRememberStateScrollAndCallbacks() {
        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    DialogLayer()
                }
            }
        }

        Overlays.show(
            Overlays.Dialog(title = "Parent Dialog", close = "Close", width = 620.dp) {
                var managing by remember { mutableStateOf(false) }
                var adding by remember { mutableStateOf(false) }
                var updates by remember { mutableIntStateOf(0) }
                val scroll = rememberScrollState()

                Column(
                    Modifier.fillMaxWidth().height(160.dp).verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FText("Mode: ${if (managing) "Managing" else "Browsing"}")
                    FText("Adding: $adding")
                    FText("Updates: $updates")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button("Toggle Manage", { managing = !managing })
                        Button(
                            "Open Child",
                            {
                                Overlays.show(
                                    Overlays.Dialog(
                                        title = "Child PIN",
                                        primary = "Approve",
                                        close = "Cancel",
                                        width = 360.dp,
                                        onPrimary = {
                                            adding = true
                                            updates++
                                        },
                                    ) {
                                        FText("Enter PIN")
                                    },
                                )
                            },
                        )
                    }
                    repeat(12) { i -> FText("Row $i") }
                }
            },
        )
        flushEdt()
        compose.waitForIdle()

        // Mutate parent local state before opening child dialog
        compose.onNodeWithText("Toggle Manage").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Mode: Managing").assertExists()

        // Push child dialog on top of parent
        compose.onNodeWithText("Open Child").performClick()
        flushEdt()
        compose.waitForIdle()
        compose.onNodeWithText("Enter PIN").assertExists()

        // Approve child dialog -> triggers callback mutating parent's remembered state and dismisses child
        compose.onNodeWithText("Approve").performClick()
        flushEdt()
        compose.waitForIdle()

        // Child is gone; parent preserved managing=true AND received adding=true, updates=1
        compose.onNodeWithText("Enter PIN").assertDoesNotExist()
        compose.onNodeWithText("Mode: Managing").assertExists()
        compose.onNodeWithText("Adding: true").assertExists()
        compose.onNodeWithText("Updates: 1").assertExists()
    }

    @Test
    fun coveredDialogIsIsolatedFromFocusAndClicksAndRestoresFocusWhenChildCloses() {
        var parentClicks = 0
        var childClicks = 0

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    DialogLayer()
                }
            }
        }

        // Wide parent dialog whose left-aligned button peeks outside the narrower child card
        Overlays.show(
            Overlays.Dialog(title = "Wide Parent", close = null, width = 760.dp) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Button(
                        "Parent Left",
                        { parentClicks++ },
                        Modifier.testTag("parentLeft"),
                    )
                    Button(
                        "Parent Right",
                        { parentClicks++ },
                        Modifier.testTag("parentRight"),
                    )
                }
            },
        )
        flushEdt()
        compose.waitForIdle()

        // Focus second button in parent so focusRestorer remembers it
        compose.onNodeWithTag("parentLeft").assertIsFocused()
        compose.onNodeWithTag("parentLeft").performKeyInput { pressKey(Key.Tab) }
        compose.waitForIdle()
        compose.onNodeWithTag("parentRight").assertIsFocused()

        // Push narrower child dialog on top
        val child = Overlays.Dialog(title = "Narrow Child", close = null, width = 320.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button("Child A", { childClicks++ }, Modifier.testTag("childA"))
                Button("Child B", { childClicks++ }, Modifier.testTag("childB"))
            }
        }
        Overlays.show(child)
        flushEdt()
        compose.waitForIdle()

        // Focus moves into child dialog and stays trapped inside child on Tab
        compose.onNodeWithTag("childA").assertIsFocused()
        compose.onNodeWithTag("parentRight").assertIsNotFocused()
        compose.onNodeWithTag("childA").performKeyInput { pressKey(Key.Tab) }
        compose.waitForIdle()
        compose.onNodeWithTag("childB").assertIsFocused()
        compose.onNodeWithTag("childB").performKeyInput { pressKey(Key.Tab) }
        compose.waitForIdle()
        // Tab must not escape into covered parent dialog
        compose.onNodeWithTag("parentLeft").assertIsNotFocused()
        compose.onNodeWithTag("parentRight").assertIsNotFocused()

        // Clicking a peeking covered parent button must be blocked by the scrim above parent
        compose.onNodeWithTag("parentLeft").performClick()
        compose.waitForIdle()
        assertEquals(0, parentClicks, "covered parent dialog must not receive pointer clicks")

        // Clicking child button works normally
        compose.onNodeWithTag("childA").performClick()
        compose.waitForIdle()
        assertEquals(1, childClicks, "top active child dialog must receive pointer clicks")

        // Dismiss child -> focus restores to parent dialog and parent becomes clickable again
        Overlays.dismiss(child)
        flushEdt()
        compose.waitForIdle()

        compose.onNodeWithTag("childA").assertDoesNotExist()
        compose.onNodeWithTag("parentRight").assertIsFocused()

        compose.onNodeWithTag("parentLeft").performClick()
        compose.waitForIdle()
        assertEquals(1, parentClicks, "parent dialog must accept clicks once child closes")
    }

    @Test
    fun dismissingLastDialogRetainsContentDuring110msExitFadeAndBlocksDuplicateClicks() {
        var primaryCount = 0
        var closeCount = 0

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    DialogLayer()
                }
            }
        }

        val dialog = Overlays.Dialog(
            title = "Exit Test",
            primary = "Save",
            close = "Close",
            onPrimary = { primaryCount++ },
            onClose = { closeCount++ },
        ) {
            FText("Fading Body")
        }
        Overlays.show(dialog)
        flushEdt()
        compose.waitForIdle()
        compose.onNodeWithText("Fading Body").assertExists()

        // Pause auto-advance so we can inspect mid-transition state during the 110ms fadeOut
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Save").performClick()
        flushEdt()
        compose.mainClock.advanceTimeBy(50L)
        compose.waitForIdle()

        assertTrue(Overlays.dialogs.isEmpty(), "dialog should be removed from Overlays.dialogs immediately")
        assertEquals(1, primaryCount, "onPrimary should fire once")
        // Dialog content must remain composed during the 110ms exit fade
        compose.onNodeWithText("Fading Body").assertExists()

        // Clicking buttons on the dismissing dialog during its exit fade must not re-fire callbacks
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Close").performClick()
        compose.mainClock.advanceTimeBy(20L)
        compose.waitForIdle()
        assertEquals(1, primaryCount, "exiting dialog must not re-fire onPrimary during exit fade")
        assertEquals(0, closeCount, "exiting dialog must not fire onClose during exit fade")

        // Advance past the 110ms fadeOut duration -> dialog must unmount completely
        compose.mainClock.advanceTimeBy(120L)
        compose.waitForIdle()
        compose.onNodeWithText("Fading Body").assertDoesNotExist()
    }

    @Test
    fun poppingChildOverParentRetainsChildDuring110msExitFade() {
        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    DialogLayer()
                }
            }
        }

        Overlays.show(Overlays.Dialog(title = "Parent", close = "Close") { FText("Parent Body") })
        val child = Overlays.Dialog(title = "Child", close = "Close") { FText("Child Body") }
        Overlays.show(child)
        flushEdt()
        compose.waitForIdle()

        compose.onNodeWithText("Parent Body").assertExists()
        compose.onNodeWithText("Child Body").assertExists()

        compose.mainClock.autoAdvance = false
        Overlays.dismiss(child)
        flushEdt()
        compose.mainClock.advanceTimeBy(50L)
        compose.waitForIdle()

        // Child stays mounted during its 110ms exit fade alongside parent
        compose.onNodeWithText("Parent Body").assertExists()
        compose.onNodeWithText("Child Body").assertExists()

        compose.mainClock.advanceTimeBy(120L)
        compose.waitForIdle()

        // Child is unmounted after fade completes, parent remains
        compose.onNodeWithText("Child Body").assertDoesNotExist()
        compose.onNodeWithText("Parent Body").assertExists()
    }

    @Test
    fun reducedMotionOffCompletesExitPromptly() {
        Appearance.motionChoice = Motion.Off

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    DialogLayer()
                }
            }
        }

        val dialog = Overlays.Dialog(title = "Instant Exit", close = "Close") { FText("Instant Body") }
        Overlays.show(dialog)
        flushEdt()
        compose.waitForIdle()
        compose.onNodeWithText("Instant Body").assertExists()

        compose.mainClock.autoAdvance = false
        Overlays.dismiss(dialog)
        flushEdt()
        // With Motion.Off (snap()), a single frame advances the exit to completion
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onNodeWithText("Instant Body").assertDoesNotExist()
    }

    @Test
    fun pageFocusRestoresWhenLastDialogDismissesAndDismissOnOutsideClosesOnlyTop() {
        var childClosed = 0

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize().testTag("root")) {
                    val pageFocus = remember { FocusRequester() }
                    var pageHasFocus by remember { mutableStateOf(false) }
                    val dialogOpen = Overlays.dialogs.isNotEmpty()
                    var hadDialog by remember { mutableStateOf(false) }
                    LaunchedEffect(dialogOpen) {
                        if (!dialogOpen && hadDialog && !pageHasFocus) runCatching { pageFocus.restoreFocusedChild() }
                        hadDialog = dialogOpen
                    }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .focusRequester(pageFocus)
                            .onFocusChanged { pageHasFocus = it.hasFocus }
                            .focusRestorer()
                            .focusGroup(),
                    ) {
                        Button("Page Action", {}, Modifier.testTag("pageAction"))
                    }
                    DialogLayer()
                }
            }
        }
        compose.waitForIdle()

        // Focus page button first
        compose.onNodeWithTag("pageAction").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("pageAction").assertIsFocused()

        // Open parent + dismissOnOutside child
        val parent = Overlays.Dialog(title = "Parent", close = "Close", width = 440.dp) {
            Button("Parent Action", {}, Modifier.testTag("parentAction"))
        }
        val child = Overlays.Dialog(
            title = "Child",
            close = "Close",
            width = 320.dp,
            dismissOnOutside = true,
            onClose = { childClosed++ },
        ) {
            FText("Outside Dismissible")
        }
        Overlays.show(parent)
        Overlays.show(child)
        flushEdt()
        compose.waitForIdle()

        // Click top-left corner of scrim (outside both centered cards) -> dismisses only child
        compose.onNodeWithTag("root").performTouchInput { click(Offset(4f, 4f)) }
        flushEdt()
        compose.waitForIdle()
        assertEquals(1, childClosed, "outside click should dismiss top child once")
        assertEquals(1, Overlays.dialogs.size, "parent dialog should remain open")
        compose.onNodeWithText("Outside Dismissible").assertDoesNotExist()
        compose.onNodeWithTag("parentAction").assertIsFocused()

        // Dismiss parent -> NativeApp-style page focus restoration must reclaim focus
        Overlays.dismiss(parent)
        flushEdt()
        compose.waitForIdle()
        compose.onNodeWithTag("pageAction").assertIsFocused()
    }
}
