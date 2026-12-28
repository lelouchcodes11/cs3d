package com.lagradost.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import com.lagradost.desktop.ui.shell.ExternalTitleBar
import com.lagradost.desktop.ui.shell.RevealedTitleBar
import com.lagradost.desktop.ui.shell.PortableResizeEdges
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.foundation.onFocusedBoundsChanged
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.platform.SingleInstanceIpc
import com.lagradost.desktop.platform.WinTheme
import com.lagradost.desktop.platform.WindowGeometry
import com.lagradost.desktop.runtime.ui.DisplaySync
import com.lagradost.desktop.runtime.ui.ThemeBridge
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.ui.LegacyOverlays
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentSettings
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.shell.AppShell
import com.lagradost.desktop.ui.shell.ShellState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.awt.Dimension

/** The native Windows UI: one Fluent window around [AppShell] */
@Composable
fun ApplicationScope.NativeWindow() {
    val state = remember { WindowGeometry.initialState() }
    LaunchedEffect(state) {
        snapshotFlow { WindowGeometry.capture(state) }
            .collectLatest { snapshot ->
                delay(400)
                withContext(Dispatchers.IO) {
                    WindowGeometry.persist(snapshot)
                }
            }
    }
    Window(
        onCloseRequest = {
            WindowGeometry.update(state)
            SingleInstanceIpc.stopServer()
            for (step in listOf(ActivityStack::destroyAll, MainActivity::deleteFilesOnExit)) {
                try {
                    step()
                } catch (t: Throwable) {
                    android.util.Log.e("NativeApp", "shutdown step failed", t)
                }
            }
            exitApplication()
        },
        state = state,
        title = com.lagradost.desktop.ui.shell.ShellState.windowTitle,
        // Linux: no system frame, the app's own title bar instead (WinChrome.portable)
        undecorated = com.lagradost.desktop.platform.WinChrome.portable,
        icon = painterResource(R.mipmap.ic_launcher),
        onPreviewKeyEvent = NativeKeys::onPreviewKey,
        onKeyEvent = NativeKeys::onKey,
    ) {
        DesktopUiHost.window = window
        // the arrow keys move the focus (see NativeKeys.onKey)
        val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
        androidx.compose.runtime.SideEffect { NativeKeys.focusManager = focusManager }
        remember { com.lagradost.desktop.platform.StartupProfile.mark("window content composing") }
        // the rest of the extensions load once the first frame is presented (see PluginLoadGate)
        LaunchedEffect(Unit) {
            androidx.compose.runtime.withFrameNanos { }
            androidx.compose.runtime.withFrameNanos { }
            com.lagradost.desktop.platform.StartupProfile.mark("first frame rendered")
            com.lagradost.cloudstream3.plugins.PluginLoadGate.firstFrame.complete(Unit)
        }
        // files and links dropped on the window (a video plays, subtitles are added, a CloudStream link opens): the drawing surface exists once the window shows
        LaunchedEffect(window) { delay(1500); com.lagradost.desktop.ui.DropOpen.install(window) }
        if (com.lagradost.desktop.tools.FrameStats.enabled) LaunchedEffect(Unit) { com.lagradost.desktop.tools.FrameStats.run() }
        remember {
            window.addWindowFocusListener(object : java.awt.event.WindowAdapter() {
                override fun windowGainedFocus(e: java.awt.event.WindowEvent) = com.lagradost.desktop.DesktopLifecycle.windowFocus(true)
                override fun windowLostFocus(e: java.awt.event.WindowEvent) {
                    val opposite = e.oppositeWindow
                    if (opposite != null && opposite === com.lagradost.desktop.ui.screens.player.NativeVideo.overlayWindow) return
                    com.lagradost.desktop.DesktopLifecycle.windowFocus(false)
                }
            })
            window.addWindowStateListener { e ->
                val minimized = (e.newState and java.awt.Frame.ICONIFIED) != 0
                com.lagradost.desktop.DesktopLifecycle.windowMinimized(minimized)
            }
        }
        DesktopUiHost.windowState = state
        // a few seconds after the app is on screen: tells about a newer version on GitHub (nothing is installed by the app)
        remember { com.lagradost.desktop.update.UpdateCheck.startAutoCheck() }
        // Windows only snaps a window to half or a corner of the screen when the zone is not smaller than the window's minimum size: 760 x 520 (the
        // pixels of a 150 % display: 1140 x 780) was larger than a half and a corner of a 1920 x 1080 screen, so dragging the window to an edge
        // or a corner showed no snap. A quarter of the smallest common screen (1366 x 768 at 125 %) fits this.
        remember { window.minimumSize = Dimension(480, 320) }
        // a content area of a whole number of pixels: no stretched (smeared) 1 px borders at 125 / 150 / 175 % display scaling
        remember { com.lagradost.desktop.platform.EvenPixels.install(window) }
        remember { com.lagradost.desktop.platform.AppIcon.install(window) }
        remember { FluentSettings.load(); com.lagradost.desktop.ui.fluent.Appearance.load() }
        FluentTheme {
            val c = Fluent.colors
            // Paint the AWT/Swing container tree and Win32 erase brush synchronously during composition before the first frame
            // so uncovered areas during maximize/resize/DPI scaling never flash white.
            remember(window, c.bg) { runCatching { paintBackground(window, c.bg.toArgb()) } }
            LaunchedEffect(window, c.bg) { runCatching { paintBackground(window, c.bg.toArgb()) } }
            // the Compose scene must be as big as the window; when it is not (the white/blank area to the right and below the page on maximized startup)
            // the frame/canvas bounds are synced and laid out again immediately
            val sceneInfo = androidx.compose.ui.platform.LocalWindowInfo.current
            val currentBgArgb = androidx.compose.runtime.rememberUpdatedState(c.bg.toArgb())
            LaunchedEffect(window) { watchSceneSize(window, { sceneInfo.containerSize }, { currentBgArgb.value }) }
            WindowChromeStyleSync(window, c)
            // integrated title bar (falls back to the native one if the window procedure can not be hooked)
            LaunchedEffect(window) {
                com.lagradost.desktop.platform.WinChrome.setBackgroundColor(c.bg.toArgb())
                repeat(120) {
                    if (window.isDisplayable && com.lagradost.desktop.platform.WinChrome.install(window)) {
                        runCatching { paintBackground(window, currentBgArgb.value) }
                        return@LaunchedEffect
                    }
                    delay(25)
                }
            }
            // Compose can recreate its canvas. Refresh both hooks when active/restored in an isolated leaf
            // so Alt-Tab focus changes do not recompose NativeWindow's root FluentTheme scope.
            WindowHooksKeeper(window, state)
            // tracker changes that could not be sent last time (service down, offline) are tried again, a minute after the start
            LaunchedEffect(Unit) {
                delay(60_000)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.lagradost.desktop.core.SyncRetry.resume() }
            }
            // Android widgets (extension screens, engine dialogs) follow the same colours.
            // Update volatile color fields immediately and populate Android Theme off the EDT so first frame never stalls on IndexedResourceTable.
            LaunchedEffect(c) {
                ThemeBridge.colorPrimary = c.accent.toArgb()
                ThemeBridge.colorOnPrimary = c.onAccent.toArgb()
                ThemeBridge.background = c.bg.toArgb()
                ThemeBridge.surface = c.flyout.toArgb()
                ThemeBridge.surfaceVariant = c.layer.toArgb()
                ThemeBridge.textColorPrimary = c.text.toArgb()
                ThemeBridge.textColorSecondary = c.textSecondary.toArgb()
                ThemeBridge.isDark = c.dark
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        ThemeBridge.populate(com.lagradost.desktop.DesktopBootstrap.activity.theme)
                        ThemeBridge.populate(com.lagradost.desktop.runtime.AndroidRuntime.context.theme)
                    }
                }
            }
            LaunchedEffect(Unit) {
                com.lagradost.desktop.DesktopBootstrap.engineReady.await()
                NativeLinks.drainPending()
                // first run wizard, then the profile picker when there are several profiles
                if (!com.lagradost.desktop.ui.screens.setup.setupDone()) Navigator.go(com.lagradost.desktop.core.Route.Setup)
                else runCatching {
                    val skip = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.DesktopBootstrap.activity)
                        .getBoolean(com.lagradost.desktop.DesktopBootstrap.activity.getString(R.string.skip_startup_account_select_key), false)
                    val all = com.lagradost.cloudstream3.utils.DataStoreHelper.getAccounts(com.lagradost.desktop.DesktopBootstrap.activity)
                    // the profile chosen in Edit profile ("Open the app with this profile") is used without asking; a PIN of it is still asked
                    val chosen = com.lagradost.desktop.ui.shell.StartProfile.get()?.let { key -> all.firstOrNull { it.keyIndex == key } }
                    if (chosen != null) {
                        com.lagradost.desktop.ui.Startup.revealed.await()
                        if (chosen.keyIndex != com.lagradost.cloudstream3.utils.DataStoreHelper.selectedKeyIndex || chosen.lockPin != null) {
                            com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.account.AccountViewModel>().handleAccountSelect(chosen, com.lagradost.desktop.DesktopBootstrap.activity, true)
                        }
                    } else if (!skip && all.size > 1) {
                        // after the start screen
                        com.lagradost.desktop.ui.Startup.revealed.await()
                        // the last profile may be locked: the app waits behind the picker on an open one (or behind the lock cover when every profile has a PIN)
                        com.lagradost.desktop.ui.shell.PinLock.leaveLocked()
                        com.lagradost.desktop.ui.shell.showAccountPicker(forStartup = true)
                    } else {
                        // one profile (or the picker switched off) and it has a PIN: the PIN is asked before anything shows; "Other profile" opens the
                        // picker, where a new profile can be added
                        val current = all.firstOrNull { it.keyIndex == com.lagradost.cloudstream3.utils.DataStoreHelper.selectedKeyIndex }
                        if (current?.lockPin != null) {
                            com.lagradost.desktop.ui.Startup.revealed.await()
                            com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.account.AccountViewModel>().handleAccountSelect(current, com.lagradost.desktop.DesktopBootstrap.activity, true)
                        }
                    }
                }
            }
            val density = LocalDensity.current
            Box(
                Modifier
                    .fillMaxSize()
                    // where the keyboard focus is (for the Up and Down keys, see NativeKeys.onKey)
                    .then(@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class) Modifier.onFocusedBoundsChanged { NativeKeys.focused = it })
                    .onSizeChanged { DisplaySync.sync(density.density, density.fontScale, it.width, it.height) }
                    .pointerInput(Unit) {
                        // pointer use hides the keyboard focus rings
                        awaitPointerEventScope {
                            while (true) {
                                val e = awaitPointerEvent(PointerEventPass.Initial)
                                if (e.type == PointerEventType.Press || e.type == PointerEventType.Scroll) {
                                    InputMode.lastInputAt = System.currentTimeMillis()
                                    com.lagradost.desktop.platform.Graphics.markUsed()
                                }
                                if (e.type == PointerEventType.Press) {
                                    InputMode.keyboard = false
                                    InputMode.touchscreen = e.changes.any { it.type == androidx.compose.ui.input.pointer.PointerType.Touch } ||
                                        com.lagradost.desktop.platform.WindowsTouch.lastPrimaryWasTouch
                                }
                                // the pointer is over the app, not over a caption button
                                if (e.type == PointerEventType.Move && com.lagradost.desktop.platform.WinChrome.hover != 0) {
                                    com.lagradost.desktop.platform.WinChrome.hover = 0
                                }
                            }
                        }
                    },
            ) {
                androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                    // a window that is not maximized has its title bar above the app, not over it
                    ExternalTitleBar()
                    // clipped: the ambient artwork behind the pages is drawn larger than the window and spilled over the title bar (a colour fade in it)
                    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                        com.lagradost.desktop.ui.fluent.ScaledContent {
                            val pageFocus = remember { FocusRequester() }
                            val pageHasFocus = remember { booleanArrayOf(false) }
                            DialogFocusRestorer(pageFocus, pageHasFocus)
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .focusRequester(pageFocus)
                                    .onFocusChanged { pageHasFocus[0] = it.hasFocus }
                                    .focusRestorer()
                                    .focusGroup(),
                            ) {
                                com.lagradost.desktop.ui.StartupReveal {
                                    AppShell()
                                }
                            }
                            // a profile with a PIN that nobody unlocked yet: its pages stay hidden (under the PIN pad and the profile picker)
                            com.lagradost.desktop.ui.shell.LockCover()
                            // the page dims for a moment before a video page takes its place (see Navigator.go)
                            PlayerEntryDimOverlay()
                            // the native video player draws these in its controls window (this layer is behind the video then)
                            WindowModalOverlays()
                        }
                    }
                }
                // a maximized or fullscreen window shows it over the app while the pointer is at the top edge
                WindowRevealedTitleBar()
                com.lagradost.desktop.ui.shell.CommandPalette.Overlay()
                com.lagradost.desktop.ui.DropHint()
                com.lagradost.desktop.ui.fluent.DimmerLayer()
                // Linux: the edges of the frameless window resize it
                PortableResizeEdges()
            }
        }
    }
}

/** Isolated overlay so animating [Navigator.enteringPlayer] never recomposes root [AppShell]. */
@Composable
private fun PlayerEntryDimOverlay() {
    val entering = com.lagradost.desktop.core.Navigator.enteringPlayer
    val dimState = androidx.compose.animation.core.animateFloatAsState(
        if (entering) 1f else 0f,
        if (entering) androidx.compose.animation.core.tween(
            com.lagradost.desktop.ui.fluent.FluentMotion.ms(com.lagradost.desktop.core.Navigator.ENTER_PLAYER_MS).coerceAtLeast(1),
            easing = androidx.compose.animation.core.LinearOutSlowInEasing,
        ) else androidx.compose.animation.core.snap(),
        label = "enterPlayerDim",
    )
    if (!entering && dimState.value <= 0f) return
    val dimColor = if (com.lagradost.desktop.ui.fluent.Fluent.colors.dark) {
        com.lagradost.desktop.ui.fluent.Fluent.colors.bg
    } else {
        androidx.compose.ui.graphics.Color(0xFF0E0F13)
    }
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = dimState.value }
            .background(dimColor),
    )
}

/** Window wide shortcuts of the native UI */
object NativeKeys {
    fun onPreviewKey(e: KeyEvent): Boolean {
        // a shortcut being recorded (Settings > Keyboard shortcuts) takes every key, also the ones the app uses
        com.lagradost.desktop.ui.screens.player.KeyRecorder.listener?.let { return it(e) }
        com.lagradost.desktop.ui.fluent.InputMode.lastInputAt = System.currentTimeMillis()
        val locked = com.lagradost.desktop.ui.shell.PinLock.covered
        // keys held to play at 2x, and Ctrl tapped alone: the player needs to see them let go
        if (e.type == KeyEventType.KeyUp) {
            val r = if (locked) false else playerKey(e)
            com.lagradost.desktop.ui.screens.player.PlayerKeys.observe(e)
            return r
        }
        com.lagradost.desktop.ui.screens.player.PlayerKeys.observe(e)
        if (e.type != KeyEventType.KeyDown) return false
        when (e.key) {
            Key.Tab -> InputMode.keyboard = true
            Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight -> {
                if (!InputMode.textInputFocused) InputMode.keyboard = true
            }
        }
        val modalOpen = Overlays.dialogs.isNotEmpty() || com.lagradost.desktop.ui.DesktopUiHost.androidDialogs.isNotEmpty()
        return when {
            e.key == Key.Escape && com.lagradost.desktop.ui.shell.CommandPalette.open -> {
                com.lagradost.desktop.ui.shell.CommandPalette.close()
                true
            }
            !locked && !modalOpen && e.isCtrlPressed && !e.isAltPressed && e.key == Key.P &&
                Navigator.current.route !is com.lagradost.desktop.core.Route.Player &&
                Navigator.current.route !is com.lagradost.desktop.core.Route.Setup -> {
                com.lagradost.desktop.ui.shell.CommandPalette.toggle()
                true
            }
            com.lagradost.desktop.ui.shell.CommandPalette.open -> false
            // Esc closes the top dialog first, then search suggestions (handled by GlobalSearchField), then home search,
            // then player overlays/menus/panels BEFORE exiting fullscreen
            e.key == Key.Escape -> Overlays.onEscape() || com.lagradost.desktop.ui.DesktopUiHost.closeTopAndroidDialog() ||
                (!locked && ShellState.homeSearchOpen && !ShellState.hasOpenSearchSuggestions && run { ShellState.homeSearchOpen = false; true }) ||
                (!locked && playerKey(e)) ||
                (!locked && run {
                    val host = com.lagradost.desktop.runtime.AndroidRuntime.host
                    if (host.isFullscreen()) { host.setFullscreen(false); true } else false
                })
            // Enter presses the main button of the top dialog, as in Windows (it did nothing); not while typing in a text box or navigating with keyboard
            (e.key == Key.Enter || e.key == Key.NumPadEnter) && !InputMode.keyboard && !InputMode.textInputFocused && Overlays.onEnter() -> true
            // Alt+Left must not navigate the page behind an open modal dialog or while PIN-locked
            !locked && !modalOpen && !InputMode.textInputFocused && e.isAltPressed && e.key == Key.DirectionLeft -> Navigator.back()
            // Ctrl+F on Settings focuses the "Search settings" box instead of global media search
            !locked && !modalOpen && e.isCtrlPressed && e.key == Key.F && Navigator.current.route is com.lagradost.desktop.core.Route.Settings -> {
                runCatching { ShellState.settingsSearchFocus.requestFocus() }
                true
            }
            // Ctrl+F / Ctrl+K / Ctrl+E: not on the video page (where F is fullscreen) and not while typing in a modal/text box
            !locked && !modalOpen && !InputMode.textInputFocused && e.isCtrlPressed && (e.key == Key.K || ((e.key == Key.E || e.key == Key.F) && Navigator.current.route !is com.lagradost.desktop.core.Route.Player)) -> {
                when {
                    ShellState.hasMountedSearchFocus -> runCatching { ShellState.searchFocus.requestFocus() }
                    ShellState.hasMountedExtensionSearch -> ShellState.homeSearchOpen = true
                    else -> Navigator.goTab(com.lagradost.desktop.core.Tab.Search)
                }
                true
            }
            !locked && !modalOpen && e.key == Key.F11 -> {
                val host = com.lagradost.desktop.runtime.AndroidRuntime.host
                host.setFullscreen(!host.isFullscreen())
                true
            }
            // Global desktop tab switching (Ctrl+1..6, Ctrl+,) and Home refresh (F5 / Ctrl+R) outside the video player
            !locked && !modalOpen && !InputMode.textInputFocused && Navigator.current.route !is com.lagradost.desktop.core.Route.Player &&
                resolveGlobalTabShortcut(e.key, e.isCtrlPressed, e.isShiftPressed, e.isAltPressed) != null -> {
                resolveGlobalTabShortcut(e.key, e.isCtrlPressed, e.isShiftPressed, e.isAltPressed)?.let { Navigator.goTab(it) }
                true
            }
            !locked && !modalOpen && !InputMode.textInputFocused && Navigator.current.route is com.lagradost.desktop.core.Route.Home &&
                ((e.key == Key.F5 && !e.isCtrlPressed && !e.isAltPressed && !e.isShiftPressed) ||
                    (e.key == Key.R && e.isCtrlPressed && !e.isAltPressed && !e.isShiftPressed)) -> {
                ShellState.homeActions?.reload?.invoke()
                true
            }
            else -> !locked && playerKey(e)
        }
    }

    /** Maps desktop-standard Ctrl+1..6 and Ctrl+, shortcuts to top-level tabs; returns null for all other chords. */
    internal fun resolveGlobalTabShortcut(
        key: Key,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
    ): com.lagradost.desktop.core.Tab? {
        if (!ctrl || shift || alt) return null
        return when (key) {
            Key.One -> com.lagradost.desktop.core.Tab.Home
            Key.Two -> com.lagradost.desktop.core.Tab.Search
            Key.Three -> com.lagradost.desktop.core.Tab.Library
            Key.Four -> com.lagradost.desktop.core.Tab.Schedule
            Key.Five -> com.lagradost.desktop.core.Tab.Downloads
            Key.Six, Key.Comma -> com.lagradost.desktop.core.Tab.Settings
            else -> null
        }
    }

    @Volatile var focusManager: androidx.compose.ui.focus.FocusManager? = null

    /**
     * An arrow key that nothing on the page used (a text box, a slider and the player use theirs) moves the focus to the nearest card or button that way, like
     * on a TV: on the desktop Compose moves the focus with Tab only, so the arrows did nothing on Home. Lazy rows scroll the focused card into view.
     */
    fun onKey(e: KeyEvent): Boolean {
        if (e.type != KeyEventType.KeyDown || e.isAltPressed || e.isCtrlPressed) return false
        if (Navigator.current.route is com.lagradost.desktop.core.Route.Player && Overlays.dialogs.isEmpty()) return false
        val direction = when (e.key) {
            Key.DirectionLeft -> androidx.compose.ui.focus.FocusDirection.Left
            Key.DirectionRight -> androidx.compose.ui.focus.FocusDirection.Right
            Key.DirectionUp -> androidx.compose.ui.focus.FocusDirection.Up
            Key.DirectionDown -> androidx.compose.ui.focus.FocusDirection.Down
            else -> return false
        }
        val fm = focusManager ?: return false
        if (runCatching { fm.moveFocus(direction) }.getOrDefault(false)) return true
        // while a dialog is open, Compose's moveFocus above stays inside its focus group; skip the top-bar Tab-order walk
        if (Overlays.dialogs.isNotEmpty()) return true
        // Down from the top bar found nothing (Compose's search does not leave it): the focus goes along the Tab order until it is below (or above) where it was
        val down = direction == androidx.compose.ui.focus.FocusDirection.Down
        if (!down && direction != androidx.compose.ui.focus.FocusDirection.Up) return false
        val start = focusedRect() ?: return false
        val step = if (down) androidx.compose.ui.focus.FocusDirection.Next else androidx.compose.ui.focus.FocusDirection.Previous
        var moved = 0
        while (moved < 40 && runCatching { fm.moveFocus(step) }.getOrDefault(false)) {
            moved++
            val r = focusedRect() ?: break
            if (if (down) r.top >= start.bottom - 1f else r.bottom <= start.top + 1f) return true
        }
        // nothing that way: the focus goes back where it was
        val back = if (down) androidx.compose.ui.focus.FocusDirection.Previous else androidx.compose.ui.focus.FocusDirection.Next
        repeat(moved) { runCatching { fm.moveFocus(back) } }
        return false
    }

    /** The focused element (reported by the window's root) */
    @Volatile var focused: androidx.compose.ui.layout.LayoutCoordinates? = null

    private fun focusedRect(): androidx.compose.ui.geometry.Rect? = focused?.takeIf { it.isAttached }?.let { it.boundsInWindow() }

    /** The player's shortcuts work for the whole window, whatever has the focus (nothing while a dialog is open) */
    private fun playerKey(e: KeyEvent): Boolean = com.lagradost.desktop.ui.screens.player.PlayerKeys.handler?.invoke(e) == true
}

/** Deep links (`cloudstreamapp://`, `cloudstreamrepo://`, `cloudstreamsearch://`, `https://cs.repo/`, `csshare:`) */
object NativeLinks {
    private val pendingLock = Any()
    private val pendingLinks = ArrayDeque<String>()
    @Volatile
    private var readyForLinks = false

    internal var isEngineReadyForTest: (() -> Boolean)? = null

    fun open(link: String) {
        val dispatchNow = synchronized(pendingLock) {
            val engineReady = isEngineReadyForTest?.invoke() ?: DesktopBootstrap.engineReady.isCompleted
            if (readyForLinks || engineReady) {
                true
            } else {
                pendingLinks.addLast(link)
                false
            }
        }
        if (dispatchNow) openNow(link)
    }

    /** Dispatches any deep links queued before [DesktopBootstrap.engineReady] completed. */
    fun drainPending() {
        val queued = synchronized(pendingLock) {
            readyForLinks = true
            if (pendingLinks.isEmpty()) emptyList()
            else pendingLinks.toList().also { pendingLinks.clear() }
        }
        queued.forEach(::openNow)
    }

    internal fun resetForTest() {
        synchronized(pendingLock) {
            readyForLinks = false
            pendingLinks.clear()
        }
    }

    internal var openHandlerForTest: ((String) -> Unit)? = null

    private fun openNow(link: String) {
        openHandlerForTest?.let { it(link); return }
        val activity = DesktopBootstrap.activityOrNull() ?: return
        try {
            MainActivity.handleAppIntentUrl(activity, link, false, null)
        } catch (t: Throwable) {
            android.util.Log.e("NativeLinks", "link $link", t)
        }
    }
}

internal fun paintBackground(window: java.awt.Window, argb: Int) {
    val color = java.awt.Color(argb)
    // Paint the window and its Swing/AWT container tree (rootPane, layeredPane, contentPane, SkiaLayer/Canvas)
    // so uncovered regions during initial maximize, resize, or DPI transition never show default white.
    fun applyTree(component: java.awt.Component, depth: Int) {
        if (depth > 6) return
        runCatching { component.background = color }
        if (component is java.awt.Container) {
            for (child in component.components) {
                applyTree(child, depth + 1)
            }
        }
    }
    window.background = color
    (window as? javax.swing.RootPaneContainer)?.let { root ->
        root.rootPane?.let { applyTree(it, 0) }
        root.layeredPane?.background = color
        root.contentPane?.let { applyTree(it, 0) }
    }
    com.lagradost.desktop.platform.WinChrome.setBackgroundColor(argb)
    // and the native class brush, which is what Windows erases the window with (white by default) when a child window appears over a part of it
    if (System.getProperty("cloudstream.noclassbrush") == null) com.lagradost.desktop.ui.screens.player.NativeVideo.paintClassBackground(window, argb)
}

/** Isolated leaf for DWM window frame styling so fullscreen transitions do not recompose the root FluentTheme block. */
@Composable
private fun WindowChromeStyleSync(window: java.awt.Window, c: com.lagradost.desktop.ui.fluent.FluentColors) {
    val fullscreenNow = com.lagradost.desktop.platform.WinChrome.fullscreen
    LaunchedEffect(window, c.dark, c.bg, c.text, fullscreenNow) {
        WinTheme.styleWindow(window, c.dark, c.bg, c.text, fullscreenNow)
    }
}

/** Isolated leaf for periodic WinChrome/WindowsTouch hook maintenance when focused. */
@Composable
private fun WindowHooksKeeper(window: java.awt.Window, state: androidx.compose.ui.window.WindowState) {
    val active = com.lagradost.desktop.DesktopLifecycle.windowActive
    LaunchedEffect(window, active) {
        if (!DesktopPlatform.isWindows || !active) return@LaunchedEffect
        while (true) {
            if (window.isShowing && !state.isMinimized) {
                if (com.lagradost.desktop.platform.WinChrome.enabled) {
                    com.lagradost.desktop.platform.WinChrome.refreshChildren(window)
                }
                com.lagradost.desktop.platform.WindowsTouch.installAsync(window)
            }
            delay(10_000)
        }
    }
}

/** Isolated leaf restoring keyboard focus when the last Fluent dialog closes, without recomposing ScaledContent. */
@Composable
private fun DialogFocusRestorer(pageFocus: FocusRequester, pageHasFocus: BooleanArray) {
    val dialogOpen = Overlays.dialogs.isNotEmpty()
    val hadDialog = remember { booleanArrayOf(false) }
    LaunchedEffect(dialogOpen) {
        if (!dialogOpen && hadDialog[0] && !pageHasFocus[0]) runCatching { pageFocus.restoreFocusedChild() }
        hadDialog[0] = dialogOpen
    }
}

/** Isolated leaf gating main-window modal overlays on NativeVideo.overlayActive. */
@Composable
private fun WindowModalOverlays() {
    if (!com.lagradost.desktop.ui.screens.player.NativeVideo.overlayActive) {
        com.lagradost.desktop.ui.FluentRequestDialogs()
        LegacyOverlays()
        // above the engine's Android dialogs: a prompt raised by an extension's settings sheet must be seen
        com.lagradost.desktop.ui.fluent.DialogLayer()
    }
}

/** Isolated leaf gating RevealedTitleBar on NativeVideo.overlayActive. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.WindowRevealedTitleBar() {
    if (!com.lagradost.desktop.ui.screens.player.NativeVideo.overlayActive) {
        RevealedTitleBar()
    }
}

internal fun sceneSizeMismatch(
    nativeWidth: Int,
    nativeHeight: Int,
    sceneWidth: Int,
    sceneHeight: Int,
): Boolean =
    nativeWidth > 0 && nativeHeight > 0 && sceneWidth > 0 && sceneHeight > 0 &&
        (kotlin.math.abs(nativeWidth - sceneWidth) > maxOf(48, nativeWidth / 25) ||
            kotlin.math.abs(nativeHeight - sceneHeight) > maxOf(48, nativeHeight / 25))

internal fun sceneSizePollDelayMs(elapsedMs: Long): Long = when {
    elapsedMs < 10_000L -> 80L
    elapsedMs < 20_000L -> 150L
    else -> 500L
}

/**
 * Number of consecutive mismatched polls before issuing the next heal step.
 * Non-flickering heals (re-layout, child canvas sync, WM_NCCALCSIZE/WM_SIZE resend) run quickly even during
 * splash startup (~160 ms); the heavier Floating↔Maximized placement toggle fallback waits longer to avoid flicker.
 */
internal fun sceneSizeRequiredBadPolls(starting: Boolean, completedHeals: Int): Int = when {
    completedHeals < 2 -> 2
    starting -> 10
    else -> 4
}

/**
 * Looks at the picture of the window against the window. The picture is always a little smaller than the client area of the frame (the invisible
 * resize frame: 21 x 10 px measured at 150 %), so only a clear difference counts: a stale canvas, as in a bug report of the page drawn at the size
 * the window had when it opened, in the top left of a window that was then made bigger (the saved window was small and maximized: the rest of the
 * screen stayed white). Non-flickering layout/frame/canvas sync runs quickly during startup; if the scene still stays wedged, a maximized window is
 * toggled Floating→Maximized (or a floating window nudged by 1 px). Never in full screen or the small window.
 */
private suspend fun watchSceneSize(
    window: java.awt.Window,
    scene: () -> androidx.compose.ui.unit.IntSize,
    bgArgb: () -> Int,
) {
    val chrome = com.lagradost.desktop.platform.WinChrome
    val opened = System.currentTimeMillis()
    var badPolls = 0
    var heals = 0
    while (true) {
        val elapsed = System.currentTimeMillis() - opened
        // After startup completes, suspend completely while minimized (0 wakeups) and back off when unfocused.
        if (elapsed >= 20_000L && com.lagradost.desktop.DesktopLifecycle.windowMinimized) {
            badPolls = 0; heals = 0
            snapshotFlow { !com.lagradost.desktop.DesktopLifecycle.windowMinimized }.first { it }
            continue
        }
        val baseDelay = sceneSizePollDelayMs(elapsed)
        val pollDelay = if (elapsed >= 20_000L && !com.lagradost.desktop.DesktopLifecycle.windowActive) 2_000L else baseDelay
        delay(pollDelay)
        val native = chrome.clientSize()
        val size = scene()
        val off = native != null && !chrome.fullscreen && !chrome.pip &&
            sceneSizeMismatch(native[0], native[1], size.width, size.height)
        if (!off) { badPolls = 0; heals = 0; continue }
        val starting = !com.lagradost.desktop.ui.Startup.revealed.isCompleted && elapsed < 15_000
        if (++badPolls < sceneSizeRequiredBadPolls(starting, heals)) continue
        badPolls = 0
        heals++
        android.util.Log.w("NativeApp", "the picture is ${size.width}x${size.height} but the window is ${native[0]}x${native[1]}: laying it out again (#$heals, maximized=${chrome.maximized})")
        java.awt.EventQueue.invokeLater {
            runCatching {
                paintBackground(window, bgArgb())
                chrome.syncChildCanvasBounds(window)
                chrome.resendFrame()
                window.invalidate(); window.validate(); window.repaint()
            }
        }
        if (heals >= 3) {
            val state = com.lagradost.desktop.ui.DesktopUiHost.windowState
            if (state != null && state.placement == androidx.compose.ui.window.WindowPlacement.Maximized) {
                // the window is maximized and its picture is not: made normal and maximized again, which lays everything out as a new maximize does
                state.placement = androidx.compose.ui.window.WindowPlacement.Floating
                delay(250)
                state.placement = androidx.compose.ui.window.WindowPlacement.Maximized
            } else if (!chrome.maximized) {
                java.awt.EventQueue.invokeLater {
                    runCatching { val w = window.width; val h = window.height; window.setSize(w + 1, h); window.setSize(w, h) }
                }
            }
        }
    }
}
