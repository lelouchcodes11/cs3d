package com.lagradost.desktop.core

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.screens.player.KeyRecorder
import com.lagradost.desktop.ui.screens.player.PlayerKeys
import com.lagradost.desktop.ui.shell.PinLock
import com.lagradost.desktop.ui.shell.ShellState
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(InternalComposeUiApi::class)
class NavigationShortcutsAndBackTest {
    @get:Rule
    val compose = createComposeRule()

    private var savedCovered = false
    private var savedHomeSearchOpen = false
    private var savedPlayerHandler: ((KeyEvent) -> Boolean)? = null
    private var savedKeyRecorder: ((KeyEvent) -> Boolean)? = null
    private var savedPlayerExitHook: ((() -> Unit) -> Boolean)? = null
    private val cleanups = ArrayList<() -> Unit>()

    @Before
    fun setUp() {
        savedCovered = PinLock.covered
        savedHomeSearchOpen = ShellState.homeSearchOpen
        savedPlayerHandler = PlayerKeys.handler
        savedKeyRecorder = KeyRecorder.listener
        savedPlayerExitHook = PlayerExit.hook

        PinLock.covered = false
        ShellState.homeSearchOpen = false
        Overlays.dialogs.clear()
        PlayerKeys.handler = null
        KeyRecorder.listener = null
        PlayerExit.hook = null
        Navigator.clearBackInterceptors()
        setStack(Route.Home)
    }

    @After
    fun tearDown() {
        for (cleanup in cleanups.asReversed()) runCatching { cleanup() }
        cleanups.clear()
        Navigator.clearBackInterceptors()
        Overlays.dialogs.clear()
        PinLock.covered = savedCovered
        ShellState.homeSearchOpen = savedHomeSearchOpen
        PlayerKeys.handler = savedPlayerHandler
        KeyRecorder.listener = savedKeyRecorder
        PlayerExit.hook = savedPlayerExitHook
        setStack(Route.Home)
    }

    private fun flushEdt() {
        repeat(3) { EventQueue.invokeAndWait {} }
    }

    private fun setStack(vararg routes: Route) {
        EventQueue.invokeAndWait {
            Navigator.stack.forEach { it.vms.clear() }
            Navigator.stack.clear()
            routes.forEach { Navigator.stack.add(Entry(it)) }
        }
    }

    private fun keyDown(
        key: Key,
        ctrl: Boolean = false,
        alt: Boolean = false,
    ): KeyEvent = KeyEvent(
        key = key,
        type = KeyEventType.KeyDown,
        isCtrlPressed = ctrl,
        isAltPressed = alt,
    )

    @Test
    fun backIsBlockedWhenPinLockCovered() {
        setStack(Route.Home, Route.Library)
        PinLock.covered = true

        assertFalse(Navigator.back())
        flushEdt()
        assertEquals(2, Navigator.stack.size)
        assertEquals(Route.Library, Navigator.current.route)
    }

    @Test
    fun backIsBlockedWhenOverlayDialogOpen() {
        setStack(Route.Home, Route.Library)
        Overlays.show(Overlays.Dialog(title = "Test", close = "Close") {})
        flushEdt()

        assertFalse(Navigator.back())
        flushEdt()
        assertEquals(2, Navigator.stack.size)
        assertEquals(Route.Library, Navigator.current.route)
    }

    @Test
    fun backIsBlockedOnSetupRoute() {
        setStack(Route.Home, Route.Setup)

        assertFalse(Navigator.canGoBack)
        assertFalse(Navigator.back())
        flushEdt()
        assertEquals(2, Navigator.stack.size)
        assertEquals(Route.Setup, Navigator.current.route)
    }

    @Test
    fun backInterceptorsRunLifoAndUpdateCanGoBack() {
        setStack(Route.Home)
        var firstActive by mutableStateOf(true)
        var secondActive by mutableStateOf(true)
        val events = ArrayList<String>()

        assertFalse(Navigator.canGoBack)

        val unreg1 = Navigator.registerBackInterceptor(
            enabled = { firstActive },
            onBack = {
                events.add("first")
                firstActive = false
                true
            },
        )
        cleanups.add(unreg1)
        val unreg2 = Navigator.registerBackInterceptor(
            enabled = { secondActive },
            onBack = {
                events.add("second")
                secondActive = false
                true
            },
        )
        cleanups.add(unreg2)

        assertTrue(Navigator.canGoBack)
        assertTrue(Navigator.back())
        assertEquals(listOf("second"), events)
        assertTrue(Navigator.canGoBack)

        assertTrue(Navigator.back())
        assertEquals(listOf("second", "first"), events)
        assertFalse(Navigator.canGoBack)
        assertFalse(Navigator.back())
    }

    @Test
    fun backInterceptorRunsBeforeStackPopAndFallsThroughWhenDisabled() {
        setStack(Route.Home, Route.Downloads)
        var folderOpen by mutableStateOf(true)

        val unreg = Navigator.registerBackInterceptor(
            enabled = { folderOpen },
            onBack = {
                folderOpen = false
                true
            },
        )
        cleanups.add(unreg)

        // First Back closes the nested folder without popping Route.Downloads
        assertTrue(Navigator.back())
        flushEdt()
        assertFalse(folderOpen)
        assertEquals(2, Navigator.stack.size)
        assertEquals(Route.Downloads, Navigator.current.route)

        // Second Back pops Route.Downloads back to Route.Home
        assertTrue(Navigator.back())
        flushEdt()
        assertEquals(1, Navigator.stack.size)
        assertEquals(Route.Home, Navigator.current.route)
    }

    @Test
    fun shortcutsBlockedWhenPinLockCovered() {
        setStack(Route.Home, Route.Library)
        PinLock.covered = true
        val unregExt = ShellState.registerExtensionSearchTarget()
        cleanups.add(unregExt)

        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.K, ctrl = true)))
        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.E, ctrl = true)))
        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.F, ctrl = true)))
        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.DirectionLeft, alt = true)))
        flushEdt()

        assertFalse(ShellState.homeSearchOpen)
        assertEquals(2, Navigator.stack.size)
        assertEquals(Route.Library, Navigator.current.route)
    }

    @Test
    fun shortcutsBlockedWhenOverlayDialogOpen() {
        setStack(Route.Home, Route.Library)
        Overlays.show(Overlays.Dialog(title = "Modal", close = "Close") {})
        flushEdt()

        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.K, ctrl = true)))
        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.E, ctrl = true)))
        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.F, ctrl = true)))
        assertFalse(NativeKeys.onPreviewKey(keyDown(Key.DirectionLeft, alt = true)))
        flushEdt()

        assertEquals(2, Navigator.stack.size)
        assertEquals(Route.Library, Navigator.current.route)
    }

    @Test
    fun ctrlKAndCtrlEOpenExtensionSearchWhenMounted() {
        setStack(Route.Home)
        val unregExt = ShellState.registerExtensionSearchTarget()
        cleanups.add(unregExt)

        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.K, ctrl = true)))
        flushEdt()
        assertTrue(ShellState.homeSearchOpen)
        assertEquals(Route.Home, Navigator.current.route)

        ShellState.homeSearchOpen = false
        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.E, ctrl = true)))
        flushEdt()
        assertTrue(ShellState.homeSearchOpen)
        assertEquals(Route.Home, Navigator.current.route)
    }

    @Test
    fun ctrlKAndCtrlERouteToSearchTabWhenNoSearchBoxMounted() {
        setStack(Route.Home)

        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.K, ctrl = true)))
        flushEdt()
        assertFalse(ShellState.homeSearchOpen)
        assertIs<Route.Search>(Navigator.current.route)

        setStack(Route.Home, Route.Downloads)
        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.E, ctrl = true)))
        flushEdt()
        assertIs<Route.Search>(Navigator.current.route)
    }

    @Test
    fun ctrlFOnSettingsFocusesSettingsSearchWhileCtrlKOpensGlobalSearch() {
        setStack(Route.Home, Route.Settings())
        var settingsSearchFocused = false

        compose.setContent {
            Box(
                Modifier
                    .size(40.dp)
                    .focusRequester(ShellState.settingsSearchFocus)
                    .onFocusChanged { settingsSearchFocused = it.isFocused }
                    .focusable(),
            )
        }
        compose.waitForIdle()

        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.F, ctrl = true)))
        compose.waitForIdle()
        flushEdt()

        assertTrue(settingsSearchFocused, "Ctrl+F on Route.Settings should focus ShellState.settingsSearchFocus")
        assertIs<Route.Settings>(Navigator.current.route)

        // Ctrl+K on Settings still navigates to global Search when no inline search box is mounted
        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.K, ctrl = true)))
        flushEdt()
        assertIs<Route.Search>(Navigator.current.route)
    }

    @Test
    fun ctrlKFocusesMountedSearchFocusWithoutNavigating() {
        setStack(Route.Home, Route.Library)
        var searchFocused = false
        val unreg = ShellState.registerSearchFocusTarget()
        cleanups.add(unreg)

        compose.setContent {
            Box(
                Modifier
                    .size(40.dp)
                    .focusRequester(ShellState.searchFocus)
                    .onFocusChanged { searchFocused = it.isFocused }
                    .focusable(),
            )
        }
        compose.waitForIdle()

        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.K, ctrl = true)))
        compose.waitForIdle()
        flushEdt()

        assertTrue(searchFocused, "Ctrl+K should focus mounted ShellState.searchFocus")
        assertEquals(Route.Library, Navigator.current.route)
    }

    @Test
    fun ctrlFOnPlayerReachesPlayerKeysAndKeyRecorderWins() {
        val dummyPlayerRoute = Route.Player(
            generator = com.lagradost.cloudstream3.ui.player.LinkGenerator(emptyList(), id = null),
            index = 0,
            syncData = null,
        )
        setStack(Route.Home, dummyPlayerRoute)

        var playerSawCtrlF = false
        PlayerKeys.handler = { e ->
            if (e.key == Key.F) {
                playerSawCtrlF = true
                true
            } else {
                false
            }
        }

        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.F, ctrl = true)))
        flushEdt()
        assertTrue(playerSawCtrlF, "Ctrl+F on Route.Player must reach PlayerKeys.handler")
        assertIs<Route.Player>(Navigator.current.route)

        var recorderSawKey = false
        KeyRecorder.listener = {
            recorderSawKey = true
            true
        }
        assertTrue(NativeKeys.onPreviewKey(keyDown(Key.K, ctrl = true)))
        assertTrue(recorderSawKey, "KeyRecorder.listener must take precedence over shell shortcuts")
    }
}
