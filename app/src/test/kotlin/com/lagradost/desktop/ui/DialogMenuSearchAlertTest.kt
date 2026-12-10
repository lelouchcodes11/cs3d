package com.lagradost.desktop.ui

import android.app.AlertDialog
import android.content.DialogInterface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.ui.fluent.DialogLayer
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.MenuFlyout
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.MenuSeparator
import com.lagradost.desktop.ui.fluent.MenuSub
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.shell.GlobalSearchField
import java.io.File
import java.awt.EventQueue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialogMenuSearchAlertTest {
    @get:Rule
    val compose = createComposeRule()

    private fun ensureBootstrapped() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("ui-test", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
            DesktopBootstrap.init(dir)
        }
    }

    private fun flushEdt() {
        EventQueue.invokeAndWait {}
    }

    @Before
    fun clearOverlaysBefore() {
        flushEdt()
        EventQueue.invokeAndWait {
            Overlays.dialogs.clear()
            DesktopDialogs.requests.clear()
        }
    }

    @After
    fun clearOverlaysAfter() {
        flushEdt()
        EventQueue.invokeAndWait {
            Overlays.dialogs.clear()
            DesktopDialogs.requests.clear()
        }
    }

    // -----------------------------------------------------------------------------------------
    // 1. Dialog focus in FluentRequests (showTextInput & showPin)
    // -----------------------------------------------------------------------------------------

    @Test
    fun textInputDialogFocusesTextBoxOnOpen() {
        ensureBootstrapped()
        var submitted: String? = null

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    FluentRequestDialogs()
                    DialogLayer()
                }
            }
        }

        DesktopDialogs.show(
            DesktopDialogs.Request.TextInput(
                name = "Rename Profile",
                value = "Init",
                inputType = null,
                dismissCallback = {},
                callback = { submitted = it },
            ),
        )
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()

        compose.onNodeWithText("Init").assertIsFocused()
        compose.onNodeWithText("Init").performTextInput("2")
        compose.waitForIdle()
        assertTrue(Overlays.onEnter(), "Enter should submit text input dialog")
        flushEdt()
        compose.waitForIdle()
        assertEquals("Init2", submitted)
    }

    @Test
    fun pinDialogFocusesTextBoxOnOpen() {
        ensureBootstrapped()
        var enteredPin: String? = null

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    FluentRequestDialogs()
                    DialogLayer()
                }
            }
        }

        DesktopDialogs.show(
            DesktopDialogs.Request.PinInput(
                currentPin = "1234",
                editAccount = false,
                forStartup = false,
                errorText = null,
                callback = { enteredPin = it },
            ),
        )
        compose.waitForIdle()
        flushEdt()
        compose.waitForIdle()

        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNode(hasSetTextAction()).performTextInput("1234")
        flushEdt()
        compose.waitForIdle()
        assertEquals("1234", enteredPin)
    }

    // -----------------------------------------------------------------------------------------
    // 2. MenuFlyout keyboard navigation
    // -----------------------------------------------------------------------------------------

    @Test
    fun menuFlyoutNavigatesEnabledItemsSubmenusAndEscape() {
        val clicks = mutableListOf<String>()
        var dismissed = 0

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    MenuFlyout(
                        entries = listOf(
                            MenuSeparator,
                            MenuItem("Disabled First", enabled = false) { clicks.add("disabled-first") },
                            MenuItem("First") { clicks.add("first") },
                            MenuSeparator,
                            MenuItem("Disabled Mid", enabled = false) { clicks.add("disabled-mid") },
                            MenuSub(
                                "More",
                                entries = listOf(
                                    MenuItem("Sub One") { clicks.add("sub-one") },
                                    MenuItem("Sub Two") { clicks.add("sub-two") },
                                ),
                            ),
                            MenuItem("Last") { clicks.add("last") },
                        ),
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        compose.waitForIdle()

        // Initial active item is "First" (skips leading separator and disabled item).
        // Down -> skips separator & disabled -> lands on "More" submenu.
        compose.onNodeWithText("First").performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionRight)
        }
        compose.waitForIdle()
        // Submenu should now be open; Down moves to "Sub Two" and Left closes submenu back to "More".
        compose.onNodeWithText("Sub One").assertExists()
        compose.onNodeWithText("Sub Two").assertExists()

        compose.onNodeWithText("First").performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        compose.waitForIdle()
        compose.onNodeWithText("Sub One").assertDoesNotExist()

        // Re-open submenu with Right, move Down to "Sub Two", press Enter to activate.
        compose.onNodeWithText("First").performKeyInput {
            pressKey(Key.DirectionRight)
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        compose.waitForIdle()

        assertEquals(listOf("sub-two"), clicks)
        assertEquals(1, dismissed)
    }

    @Test
    fun menuFlyoutWithNoEnabledItemsHandlesKeysAndEscapeSafely() {
        var dismissed = 0

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    MenuFlyout(
                        entries = listOf(
                            MenuSeparator,
                            MenuItem("Unavailable", enabled = false) {},
                        ),
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Unavailable").performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionUp)
            pressKey(Key.Enter)
            pressKey(Key.DirectionRight)
            pressKey(Key.DirectionLeft)
            pressKey(Key.Escape)
        }
        compose.waitForIdle()
        assertEquals(1, dismissed)
    }

    // -----------------------------------------------------------------------------------------
    // 3. GlobalSearchBox / GlobalSearchField keyboard suggestion navigation
    // -----------------------------------------------------------------------------------------

    @Test
    fun globalSearchFieldSubmitsRawTextByDefaultAndNavigatesSuggestions() {
        val submitted = mutableListOf<String>()
        var queryState by mutableStateOf("bat")
        var rowsState by mutableStateOf(listOf("batman" to false, "batgirl" to false, "battle" to true))

        compose.setContent {
            FluentTheme {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                Box(Modifier.width(480.dp)) {
                    GlobalSearchField(
                        text = queryState,
                        onTextChange = { queryState = it },
                        rows = rowsState,
                        placeholder = "Search",
                        focusRequester = focus,
                        onSubmit = { submitted.add(it) },
                    )
                }
            }
        }
        compose.waitForIdle()

        // Enter before any arrow key submits raw text ("bat"), not suggestion[0].
        compose.onNodeWithText("bat").performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(listOf("bat"), submitted)

        // Down -> index 0 ("batman"), Down -> index 1 ("batgirl"), Enter -> submits "batgirl".
        compose.onNodeWithText("bat").performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        compose.waitForIdle()
        assertEquals(listOf("bat", "batgirl"), submitted)

        // Up from 1 -> 0, Up from 0 -> -1 (raw text), Enter -> submits "bat".
        compose.onNodeWithText("bat").performKeyInput {
            pressKey(Key.DirectionUp)
            pressKey(Key.DirectionUp)
            pressKey(Key.Enter)
        }
        compose.waitForIdle()
        assertEquals(listOf("bat", "batgirl", "bat"), submitted)

        // Highlight suggestion 0, then change rows -> activeIndex resets to -1 so Enter submits raw text.
        compose.onNodeWithText("bat").performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitForIdle()
        rowsState = listOf("batmobile" to false)
        compose.waitForIdle()
        compose.onNodeWithText("bat").performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(listOf("bat", "batgirl", "bat", "bat"), submitted)
    }

    // -----------------------------------------------------------------------------------------
    // 4. FluentAlerts cleanup on throwing listeners
    // -----------------------------------------------------------------------------------------

    @Test
    fun fluentAlertsCleansUpShownWhenPositiveButtonListenerThrows() {
        ensureBootstrapped()
        val ctx = DesktopBootstrap.activity
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Confirm")
            .setMessage("Proceed?")
            .setPositiveButton("Proceed") { _, _ -> throw IllegalStateException("listener boom") }
            .setNegativeButton("Cancel", null)
            .create()

        assertTrue(FluentAlerts.show(dialog))
        flushEdt()
        val overlay = Overlays.dialogs.last()

        assertFailsWith<IllegalStateException> {
            overlay.onPrimary()
        }
        flushEdt()
        assertFalse(dialog.isShowing(), "dialog must be dismissed even when positive listener throws")

        // If shown was cleaned up, calling show(dialog) again creates a new Overlays.Dialog entry.
        val countBefore = Overlays.dialogs.size
        assertTrue(FluentAlerts.show(dialog))
        flushEdt()
        assertEquals(countBefore + 1, Overlays.dialogs.size, "dialog must not remain stuck in FluentAlerts.shown")

        // Calling FluentAlerts.dismiss twice must be idempotent.
        FluentAlerts.dismiss(dialog)
        FluentAlerts.dismiss(dialog)
        flushEdt()
    }

    @Test
    fun fluentAlertsCleansUpShownWhenNeutralButtonListenerThrows() {
        ensureBootstrapped()
        val ctx = DesktopBootstrap.activity
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Notice")
            .setNeutralButton("Maybe") { _, _ -> throw RuntimeException("neutral boom") }
            .create()

        assertTrue(FluentAlerts.show(dialog))
        flushEdt()
        val overlay = Overlays.dialogs.last()

        assertFailsWith<RuntimeException> {
            overlay.onSecondary()
        }
        flushEdt()

        val countBefore = Overlays.dialogs.size
        assertTrue(FluentAlerts.show(dialog))
        flushEdt()
        assertEquals(countBefore + 1, Overlays.dialogs.size, "neutral button must remove dialog from FluentAlerts.shown")
        FluentAlerts.dismiss(dialog)
        flushEdt()
    }

    @Test
    fun fluentAlertsCleansUpShownWhenPlainListItemListenerThrows() {
        ensureBootstrapped()
        val ctx = DesktopBootstrap.activity
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Pick One")
            .setItems(arrayOf("Alpha", "Beta")) { _, _ -> throw IllegalArgumentException("list boom") }
            .create()

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    DialogLayer()
                }
            }
        }

        assertTrue(FluentAlerts.show(dialog))
        flushEdt()
        compose.waitForIdle()

        assertFailsWith<IllegalArgumentException> {
            compose.onNodeWithText("Alpha").performClick()
            compose.waitForIdle()
        }
        flushEdt()
        compose.waitForIdle()

        // Overlay must be dismissed and dialog must be removed from FluentAlerts.shown.
        assertTrue(Overlays.dialogs.isEmpty(), "plain-list alert overlay must be dismissed even if item listener throws")
        assertTrue(FluentAlerts.show(dialog))
        flushEdt()
        assertEquals(1, Overlays.dialogs.size, "plain-list alert must be re-showable after throwing listener")
        FluentAlerts.dismiss(dialog)
        flushEdt()
    }
}
