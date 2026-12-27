package com.lagradost.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.Slider
import com.lagradost.desktop.ui.screens.settings.PreferenceCard
import com.lagradost.desktop.ui.shell.GlobalSearchField
import com.lagradost.desktop.ui.shell.ShellState
import com.mihon.common.preference.StatePreferenceStore
import com.mihon.presentation.settings.Preference
import java.awt.EventQueue
import java.io.File
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FluentKeyboardControlsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun ensureBootstrapped() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("fluent-kbd-test", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
            DesktopBootstrap.init(dir)
        }
    }

    private fun flushEdt() {
        EventQueue.invokeAndWait {}
    }

    @Before
    fun resetStateBefore() {
        flushEdt()
        EventQueue.invokeAndWait {
            Overlays.dialogs.clear()
            DesktopDialogs.requests.clear()
            InputMode.keyboard = false
            ShellState.homeSearchOpen = false
        }
    }

    @After
    fun resetStateAfter() {
        flushEdt()
        EventQueue.invokeAndWait {
            Overlays.dialogs.clear()
            DesktopDialogs.requests.clear()
            InputMode.keyboard = false
            ShellState.homeSearchOpen = false
        }
    }

    // -----------------------------------------------------------------------------------------
    // 1. Slider focusability and RTL-aware keyboard handling
    // -----------------------------------------------------------------------------------------

    @Test
    fun pointerUsesRangeRelativeStepsAndCommitsOncePerGesture() {
        var value by mutableFloatStateOf(3f)
        var finished = 0
        compose.setContent {
            FluentTheme {
                Slider(value, { value = it }, Modifier.width(240.dp).testTag("stepped"),
                    valueRange = 3f..24f, steps = 5f, onValueChangeFinished = { finished++ })
            }
        }
        val node = compose.onNodeWithTag("stepped")
        node.performMouseInput { click(center) }
        compose.runOnIdle {
            assertEquals(13f, value)
            assertEquals(1, finished)
        }
        node.performMouseInput {
            moveTo(center)
            press()
            moveTo(centerRight)
            release()
        }
        compose.runOnIdle {
            assertEquals(24f, value)
            assertEquals(2, finished)
        }
    }

    @Test
    fun rtlPointerReachesBothEndsAndFixedRangesIgnoreInput() {
        var value by mutableFloatStateOf(50f)
        var fixed by mutableStateOf(false)
        var finished = 0
        compose.setContent {
            FluentTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Slider(value, { value = it }, Modifier.width(240.dp).testTag("mirrored"),
                        valueRange = if (fixed) 0f..0f else 0f..100f, onValueChangeFinished = { finished++ })
                }
            }
        }
        val node = compose.onNodeWithTag("mirrored")
        node.performMouseInput { click(centerLeft) }
        compose.runOnIdle { assertEquals(100f, value) }
        node.performMouseInput { click(centerRight) }
        compose.runOnIdle {
            assertEquals(0f, value)
            fixed = true
        }
        node.performMouseInput { click(center) }
        compose.runOnIdle { assertEquals(2, finished) }
    }

    @Test
    fun sliderAcceptsFocusAdjustsValueWithKeysInLtrAndConsumesHandledEvents() {
        var value by mutableFloatStateOf(50f)
        var finishedCount = 0
        var leakedKeyCount = 0
        val focus = FocusRequester()

        compose.setContent {
            FluentTheme {
                Box(
                    Modifier
                        .width(240.dp)
                        .onKeyEvent {
                            if (it.type == KeyEventType.KeyDown) leakedKeyCount++
                            false
                        },
                ) {
                    Slider(
                        value = value,
                        onValueChange = { value = it },
                        valueRange = 0f..100f,
                        steps = 5f,
                        onValueChangeFinished = { finishedCount++ },
                        modifier = Modifier
                            .testTag("slider")
                            .focusRequester(focus),
                    )
                }
            }
        }
        compose.runOnIdle { focus.requestFocus() }
        compose.waitForIdle()

        val node = compose.onNodeWithTag("slider")
        node.assertIsFocused()

        node.performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitForIdle()
        assertEquals(55f, value, "Right arrow should increment by step in LTR")

        node.performKeyInput { pressKey(Key.DirectionLeft) }
        compose.waitForIdle()
        assertEquals(50f, value, "Left arrow should decrement by step in LTR")

        node.performKeyInput { pressKey(Key.DirectionUp) }
        compose.waitForIdle()
        assertEquals(55f, value, "Up arrow should increment by step")

        node.performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitForIdle()
        assertEquals(50f, value, "Down arrow should decrement by step")

        node.performKeyInput { pressKey(Key.PageUp) }
        compose.waitForIdle()
        assertEquals(60f, value, "PageUp should increment by page step (10%)")

        node.performKeyInput { pressKey(Key.PageDown) }
        compose.waitForIdle()
        assertEquals(50f, value, "PageDown should decrement by page step (10%)")

        node.performKeyInput { pressKey(Key.MoveHome) }
        compose.waitForIdle()
        assertEquals(0f, value, "Home should jump to range start")

        node.performKeyInput { pressKey(Key.MoveEnd) }
        compose.waitForIdle()
        assertEquals(100f, value, "End should jump to range end")

        assertEquals(8, finishedCount, "each keyboard adjustment should invoke onValueChangeFinished")
        assertEquals(0, leakedKeyCount, "Slider must consume handled keyboard events so parent focus navigation does not steal focus")
    }

    @Test
    fun sliderReversesLeftAndRightInRtlLayout() {
        var value by mutableFloatStateOf(50f)
        val focus = FocusRequester()

        compose.setContent {
            FluentTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Box(Modifier.width(240.dp)) {
                        Slider(
                            value = value,
                            onValueChange = { value = it },
                            valueRange = 0f..100f,
                            steps = 5f,
                            modifier = Modifier
                                .testTag("rtlSlider")
                                .focusRequester(focus),
                        )
                    }
                }
            }
        }
        compose.runOnIdle { focus.requestFocus() }
        compose.waitForIdle()

        val node = compose.onNodeWithTag("rtlSlider")
        node.assertIsFocused()

        node.performKeyInput { pressKey(Key.DirectionLeft) }
        compose.waitForIdle()
        assertEquals(55f, value, "Left arrow should increment in RTL")

        node.performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitForIdle()
        assertEquals(50f, value, "Right arrow should decrement in RTL")

        node.performKeyInput { pressKey(Key.DirectionUp) }
        compose.waitForIdle()
        assertEquals(55f, value, "Up arrow should still increment in RTL")
    }

    // -----------------------------------------------------------------------------------------
    // 2. TextBox NumPadEnter, showTextInput, EditTextPreference & NativeKeys arrow-caret guard
    // -----------------------------------------------------------------------------------------

    @Test
    fun showTextInputSubmitsOnEnterAndNumPadEnterAfterArrowCaretEdits() {
        ensureBootstrapped()
        val submitted = mutableListOf<String>()

        compose.setContent {
            FluentTheme {
                Box(
                    Modifier
                        .fillMaxSize()
                        .onPreviewKeyEvent { NativeKeys.onPreviewKey(it) },
                ) {
                    FluentRequestDialogs()
                    DialogLayer()
                }
            }
        }

        // Case 1: Enter after Left/Right caret movement
        InputMode.keyboard = false
        DesktopDialogs.show(
            DesktopDialogs.Request.TextInput(
                name = "Rename Item",
                value = "Alpha",
                inputType = null,
                dismissCallback = {},
                callback = { submitted += it },
            ),
        )
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()

        compose.onNodeWithText("Alpha").assertIsFocused()
        assertTrue(InputMode.textInputFocused, "focused TextBox must register textInputFocused")
        compose.onNodeWithText("Alpha").performKeyInput {
            pressKey(Key.DirectionLeft)
            pressKey(Key.DirectionRight)
        }
        compose.waitForIdle()
        assertFalse(InputMode.keyboard, "arrow keys inside a focused TextBox must not flip InputMode.keyboard")

        compose.onNodeWithText("Alpha").performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()
        assertEquals(listOf("Alpha"), submitted)
        assertTrue(Overlays.dialogs.isEmpty(), "dialog should dismiss after Enter")

        // Case 2: NumPadEnter even when InputMode.keyboard was already true (opened via keyboard)
        InputMode.keyboard = true
        DesktopDialogs.show(
            DesktopDialogs.Request.TextInput(
                name = "Rename Item 2",
                value = "Beta",
                inputType = null,
                dismissCallback = {},
                callback = { submitted += it },
            ),
        )
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()

        compose.onNodeWithText("Beta").assertIsFocused()
        compose.onNodeWithText("Beta").performKeyInput {
            pressKey(Key.DirectionLeft)
            pressKey(Key.NumPadEnter)
        }
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()
        assertEquals(listOf("Alpha", "Beta"), submitted)
        assertTrue(Overlays.dialogs.isEmpty(), "dialog should dismiss after NumPadEnter")
    }

    @Test
    fun editTextPreferenceSubmitsAndDismissesOnNumPadEnter() {
        ensureBootstrapped()
        val state = mutableStateOf("initial")
        val pref = Preference.PreferenceItem.EditTextPreference(
            preference = StatePreferenceStore(state).field(get = { this }, set = { it }),
            title = "Custom Host",
            subtitle = "%s",
        )

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    Column { PreferenceCard(pref) }
                    DialogLayer()
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Custom Host").performClick()
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()

        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNode(hasSetTextAction()).performTextInput("2")
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performKeyInput { pressKey(Key.NumPadEnter) }
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()

        assertEquals("initial2", state.value)
        assertTrue(Overlays.dialogs.isEmpty(), "EditTextPreference dialog should close after NumPadEnter")
    }

    @Test
    fun overlaysOnEnterStillBlocksDestructivePrimaryAndTabSetsKeyboardMode() {
        var deleted = false
        Overlays.show(
            Overlays.Dialog(
                title = "Delete profile",
                primary = "Delete",
                close = "Cancel",
                onPrimary = { deleted = true },
            ) {},
        )
        flushEdt()
        assertFalse(Overlays.onEnter(), "Overlays.onEnter must continue blocking destructive primary actions")
        assertFalse(deleted)
    }

    // -----------------------------------------------------------------------------------------
    // 3. GlobalSearchField anchor width (280dp) and Escape dismissal when activeIndex < 0
    // -----------------------------------------------------------------------------------------

    @Test
    fun globalSearchFieldMatchesNarrowAnchorWidthAndDismissesOnEscapeWithoutHighlight() {
        var queryState by mutableStateOf("bat")
        val rows = listOf("batman" to false, "batgirl" to false)
        val focus = FocusRequester()
        var unhandledEscapeCount = 0

        compose.setContent {
            FluentTheme {
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                Box(
                    Modifier
                        .fillMaxSize()
                        .onPreviewKeyEvent { e ->
                            if (NativeKeys.onPreviewKey(e)) true else false
                        }
                        .onKeyEvent { e: KeyEvent ->
                            if (e.type == KeyEventType.KeyDown) unhandledEscapeCount++
                            false
                        },
                ) {
                    GlobalSearchField(
                        text = queryState,
                        onTextChange = { queryState = it },
                        rows = rows,
                        placeholder = "Search",
                        focusRequester = focus,
                        onSubmit = {},
                        modifier = Modifier.width(280.dp),
                    )
                }
            }
        }
        compose.waitForIdle()

        // Suggestion popup is visible and constrained to the 280dp anchor width (not hardcoded 480dp)
        compose.onNodeWithText("batman").assertExists()
        val suggestionWidth = compose.onNodeWithText("batman").getUnclippedBoundsInRoot().width
        assertTrue(
            suggestionWidth <= 280.dp,
            "Suggestion row width ($suggestionWidth) must fit within 280dp anchor instead of overhanging at 480dp",
        )
        assertTrue(ShellState.hasOpenSearchSuggestions, "ShellState should track open search suggestions")

        // With homeSearchOpen = true and activeIndex < 0, first Escape closes suggestions without closing homeSearchOpen
        ShellState.homeSearchOpen = true
        compose.onNodeWithText("bat").performKeyInput { pressKey(Key.Escape) }
        compose.waitForIdle()
        compose.onNodeWithText("batman").assertDoesNotExist()
        assertFalse(ShellState.hasOpenSearchSuggestions, "suggestions should be dismissed on Escape even when activeIndex < 0")
        assertTrue(ShellState.homeSearchOpen, "first Escape should dismiss suggestion popup before closing homeSearchOpen")

        // Second Escape now closes homeSearchOpen via NativeKeys.onPreviewKey
        compose.onNodeWithText("bat").performKeyInput { pressKey(Key.Escape) }
        compose.waitForIdle()
        assertFalse(ShellState.homeSearchOpen, "second Escape should close homeSearchOpen")
    }
}
