package com.lagradost.desktop.ui.screens.player


import com.lagradost.desktop.platform.WinProbe
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.heightIn
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.lagradost.desktop.ui.fluent.Appearance
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.togetherWith
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.roundToInt
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import com.lagradost.desktop.ui.fluent.primaryContactPressed
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.shell.RevealedTitleBar
import com.lagradost.desktop.ui.shell.noWindowDrag
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.accentBrush
import com.lagradost.desktop.ui.fluent.FlyoutSurface
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.MenuEntry
import com.lagradost.desktop.ui.fluent.MenuFlyout
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.MenuSeparator
import com.lagradost.desktop.ui.fluent.ProgressBar
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.Slider
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.player.SubtitleLoadState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.iconLabel
import com.lagradost.desktop.ui.fluent.smoothWheel
import androidx.compose.ui.input.pointer.isAltPressed as isPointerAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed as isPointerCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed as isPointerShiftPressed

private val blankCursor = PointerIcon(
    Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "blank"),
)

private val PipBottomScrim = Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))
private val PipTopScrim = Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))
private val PlayerTopScrimModern = Brush.verticalGradient(
    0f to Color(0xB8000000), 0.3f to Color(0x85000000), 0.62f to Color(0x33000000), 0.85f to Color(0x0F000000), 1f to Color.Transparent,
)
private val PlayerTopScrimClassic = Brush.verticalGradient(
    0f to Color(0xE6000000), 0.3f to Color(0xC0000000), 0.62f to Color(0x66000000), 0.85f to Color(0x1A000000), 1f to Color.Transparent,
)
private val PlayerBottomScrimModern = Brush.verticalGradient(
    0f to Color.Transparent, 0.15f to Color(0x0F000000), 0.38f to Color(0x4D000000), 0.7f to Color(0x9E000000), 1f to Color(0xE0000000),
)
private val PlayerBottomScrimClassic = Brush.verticalGradient(listOf(Color(0xE6000000), Color(0xE6000000)))

internal fun hasPlayerModalDialog(): Boolean =
    com.lagradost.desktop.ui.fluent.Overlays.dialogs.isNotEmpty() ||
        com.lagradost.desktop.ui.DesktopUiHost.androidDialogs.isNotEmpty() ||
        com.lagradost.desktop.ui.DesktopUiHost.popups.isNotEmpty() ||
        com.lagradost.desktop.ActivityStack.activities.isNotEmpty() ||
        com.lagradost.desktop.ui.DesktopDialogs.requests.isNotEmpty()

/**
 * Consumes pointer presses/releases and mouse-wheel scroll events in [PointerEventPass.Main]
 * (after child buttons and scrollables have had their turn), so clicking or scrolling inside an
 * overlay, panel, menu, loading screen, or control bar never leaks through to the video surface
 * (volume, 2x hold-boost, play/pause, or double-click fullscreen).
 */
internal fun Modifier.consumeOverlayPointer(
    consumePress: Boolean = true,
    consumeScroll: Boolean = true,
): Modifier = pointerInput(consumePress, consumeScroll) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Main)
            when (e.type) {
                PointerEventType.Scroll -> if (consumeScroll) e.changes.forEach { it.consume() }
                PointerEventType.Press, PointerEventType.Release -> if (consumePress) e.changes.forEach { it.consume() }
            }
        }
    }
}

/**
 * Mouse-wheel volume control bound strictly to the video surface (or volume control) in
 * [PointerEventPass.Main], ignoring consumed events, modifier-key scrolls, horizontal drift,
 * and accumulating fractional precision-touchpad deltas so small nudges never slam volume.
 */
internal fun Modifier.playerWheelVolume(
    key: Any = Unit,
    enabled: () -> Boolean,
    onStep: (Int) -> Unit,
): Modifier = pointerInput(key) {
    awaitPointerEventScope {
        var accum = 0f
        var lastAt = 0L
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Main)
            if (e.type != PointerEventType.Scroll) continue
            val change = e.changes.firstOrNull() ?: continue
            if (change.isConsumed || !enabled()) {
                accum = 0f
                continue
            }
            val mods = e.keyboardModifiers
            if (mods.isPointerCtrlPressed || mods.isPointerShiftPressed || mods.isPointerAltPressed) continue
            val delta = change.scrollDelta
            val dy = delta.y
            val dx = delta.x
            if (dy == 0f || kotlin.math.abs(dy) < kotlin.math.abs(dx)) continue
            val now = System.currentTimeMillis()
            if (now - lastAt > 250L || (accum != 0f && (accum > 0f) != (dy > 0f))) accum = 0f
            lastAt = now
            accum += dy
            var steps = 0
            while (accum <= -1f) { accum += 1f; steps++ }
            while (accum >= 1f) { accum -= 1f; steps-- }
            if (steps != 0) {
                val dir = if (steps > 0) 1 else -1
                repeat(kotlin.math.abs(steps).coerceAtMost(4)) { onStep(dir) }
            }
            change.consume()
        }
    }
}

internal fun isMainWindowActive(window: java.awt.Window?): Boolean {
    if (window == null || !window.isShowing || !window.isFocused) return false
    if (window is java.awt.Frame && (window.extendedState and java.awt.Frame.ICONIFIED) != 0) return false
    return true
}

internal fun shouldRestorePlayerFocus(
    mainWindowActive: Boolean,
    rootFocused: Boolean,
    hasModalDialog: Boolean,
    typing: Boolean,
    delayEditing: Boolean,
    overlayTextActive: Boolean,
    isReleased: Boolean = false,
): Boolean =
    mainWindowActive && !rootFocused && !hasModalDialog && !typing && !delayEditing && !overlayTextActive && !isReleased

internal fun fmt(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

@Composable
fun PlayerScreen(entry: Entry, route: Route.Player) {
    val session = remember(entry.id) {
        PlayerSession(
            vm = entry.vms.get<PlayerGeneratorViewModel>(),
            generator = route.generator,
            index = route.index,
            sync = entry.vms.get<SyncViewModel>(),
            syncData = route.syncData,
            exit = { Navigator.back() },
        )
    }
    // automatic subtitle timing (when it is on): once per video and subtitle, see SubtitleSync
    androidx.compose.runtime.LaunchedEffect(session, SubtitleSync.automatic) {
        if (!SubtitleSync.automatic) return@LaunchedEffect
        while (true) {
            val minimized = com.lagradost.desktop.DesktopLifecycle.windowMinimized
            kotlinx.coroutines.delay(if (minimized) 5000L else 1500L)
            if (!com.lagradost.desktop.DesktopLifecycle.windowMinimized) SubtitleSync.tick(session)
        }
    }
    DisposableEffect(session) {
        com.lagradost.desktop.platform.DesktopMemoryTrim.onEnterPlayer()
        com.lagradost.desktop.platform.WinMedia.startMediaKeys()
        com.lagradost.desktop.platform.WinMedia.handler = { key ->
            when (key) {
                com.lagradost.desktop.platform.WinMedia.Key.PlayPause -> session.togglePlay()
                com.lagradost.desktop.platform.WinMedia.Key.Next -> session.nextEpisode()
                com.lagradost.desktop.platform.WinMedia.Key.Previous -> session.prevEpisode()
                com.lagradost.desktop.platform.WinMedia.Key.Stop -> Navigator.back()
            }
        }
        onDispose {
            com.lagradost.desktop.platform.WinMedia.handler = null
            com.lagradost.desktop.platform.WinMedia.keepAwake(false)
            com.lagradost.desktop.ui.shell.ShellState.windowTitle = "CloudStream"
            session.exitFullscreen()
            if (session.pip) session.setPip(false)
            session.release()
        }
    }
    // Keep the display awake while playing/buffering so paused videos let the screen sleep.
    val keepScreenAwake = session.status != CSPlayerLoading.IsPaused
    LaunchedEffect(session, keepScreenAwake) {
        com.lagradost.desktop.platform.WinMedia.keepAwake(keepScreenAwake)
    }
    // the taskbar shows what is playing
    LaunchedEffect(session.title, session.episodeLabel) {
        if (session.title.isNotBlank()) com.lagradost.desktop.ui.shell.ShellState.windowTitle = listOfNotNull(session.title, session.episodeLabel).joinToString(" · ") + " — CloudStream"
    }
    PlayerContent(session)
}

/**
 * Keys of the player, handled for the whole window (see `NativeKeys`): they work whatever has the keyboard focus.
 * A button that disappeared together with the controls used to leave the focus nowhere and the shortcuts dead
 * until something was clicked.
 */
/** How long a press on the picture, or Space, is held before the picture plays at 2x */
internal const val HOLD_BOOST_MS = 350L

object PlayerKeys {
    @Volatile
    var handler: ((KeyEvent) -> Boolean)? = null

    /** Handles mouse back button / hardware back inside the player with the same overlay priority as Esc. */
    @Volatile
    var onBack: (() -> Boolean)? = null

    // Ctrl, Shift or Alt pressed alone and let go: [observe] sees every key of the window (also the ones the app takes first, as Ctrl + K), so a
    // modifier that was part of a combination, or held for long, is not taken for a tap
    private var lone: KeyCombo? = null
    private var loneAt = 0L
    private var spoiled = false

    fun observe(e: KeyEvent) {
        val mod = KeyCombo.modifierOf(e.key)
        when (e.type) {
            KeyEventType.KeyDown -> when {
                // another key: a modifier that is down was part of a combination (a plain key with none down changes nothing)
                mod == null -> { if (lone != null || e.isCtrlPressed || e.isShiftPressed || e.isAltPressed) spoiled = true; lone = null }
                // a held modifier repeats: only its first press arms it, and a second modifier spoils it
                lone == null && !spoiled -> {
                    // no other modifier is down (the event may or may not count the pressed one itself)
                    val others = listOf(e.isCtrlPressed && !mod.ctrl, e.isShiftPressed && !mod.shift, e.isAltPressed && !mod.alt).count { it }
                    if (others == 0) { lone = mod; loneAt = System.currentTimeMillis() } else spoiled = true
                }
                lone != null && lone != mod -> { lone = null; spoiled = true }
            }
            KeyEventType.KeyUp -> if (mod != null && !e.isCtrlPressed && !e.isShiftPressed && !e.isAltPressed) {
                // the last modifier is up: the next press starts over (the tap itself is taken by [takeLoneModifier] before this)
                spoiled = false
                lone = null
            }
        }
    }

    /** On the release of a modifier: the modifier alone when it was pressed and let go within 1 s with nothing else in between */
    fun takeLoneModifier(e: KeyEvent): KeyCombo? {
        val l = lone ?: return null
        if (KeyCombo.modifierOf(e.key) != l || spoiled || System.currentTimeMillis() - loneAt > 1000) return null
        lone = null
        return l
    }
}

/** Dev: keeps the controls up (/player?hold=1) so that they can be looked at */
object PlayerDev {
    var hold by mutableStateOf(false)

    /** Dev: a menu page to open (MenuPage name; "none" closes the menu) */
    var menu by mutableStateOf<String?>(null)

    /** Dev: artwork and story shown on the pause screen when the video has no title page behind it (a plain link) */
    @Volatile var pauseLogo: String? = null
    @Volatile var pausePlot: String? = null

    /** Dev: the seek bar acts as if the pointer were at this fraction of its width (null: the real pointer decides) */
    var seekHover by mutableStateOf<Float?>(null)

    /** Dev: the pause screen is shown as soon as the video is paused (the controls are not waited for) */
    var pauseNow by mutableStateOf(false)

    /** Dev: how many pointer moves made the controls show, and whether they are shown now (a resting pointer must not count up) */
    @Volatile var pokes = 0
    @Volatile var controlsShown = true
    @Volatile var overControls = false

    /** C pressed: the controls stay on the picture */
    @Volatile var pinned = false
}

@Composable
private fun PlayerContent(s: PlayerSession) {
    // the player keeps the Default theme's look whatever the theme is (see Skins.inPlayer); it takes over once the page before has faded out, so that page does not change under its own fade
    LaunchedEffect(Unit) {
        com.lagradost.desktop.ui.DesktopUiHost.cancelPageDialogs()
        delay(260)
        com.lagradost.desktop.ui.fluent.Skins.inPlayer = true
    }
    DisposableEffect(Unit) { onDispose { com.lagradost.desktop.ui.fluent.Skins.inPlayer = false } }
    val c = Fluent.colors
    val focus = remember { FocusRequester() }
    var rootFocused by remember { mutableStateOf(false) }
    var lastActivity by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // the player menu (PlayerMenu.kt): the page it shows, null when it is closed
    var menuPage by remember { mutableStateOf<MenuPage?>(null) }
    // menu text fields that need the native overlay window focusable (Sources search, inline delay editor)
    var sourcesSearchOpen by remember { mutableStateOf(false) }
    var delayEditing by remember { mutableStateOf(false) }
    // hoisted so both the pre-overlay and overlay-window LoadingOverlay/FailureOverlay share it, and Esc/scroll guards see it
    var loadingSourcesOpen by remember { mutableStateOf(false) }
    var loadingSourcesSearchOpen by remember { mutableStateOf(false) }
    LaunchedEffect(s.loadingText == null && s.failure == null) {
        if (s.loadingText == null && s.failure == null) {
            loadingSourcesOpen = false
            loadingSourcesSearchOpen = false
        }
    }
    LaunchedEffect(loadingSourcesOpen) {
        if (!loadingSourcesOpen) {
            loadingSourcesSearchOpen = false
            if (menuPage == null) s.typing = false
        }
    }
    LaunchedEffect(menuPage == null) {
        if (menuPage == null) {
            sourcesSearchOpen = false
            delayEditing = false
            s.typing = false
        }
    }
    // dev: /player?menu=Sources opens that page of the menu (the dev server's clicks go to the main window, not to the controls window)
    LaunchedEffect(PlayerDev.menu) { PlayerDev.menu?.let { name -> menuPage = MenuPage.entries.firstOrNull { it.name.equals(name, true) }; PlayerDev.menu = null } }
    // the menu comes up from the pills at the top, or from the buttons at the bottom
    var menuAnchor by remember { mutableStateOf<Rect?>(null) }
    var showEpisodes by remember { mutableStateOf(false) }
    var hoveringControls by remember { mutableStateOf(false) }
    // a mouse button is held down (a drag of the seek bar or the volume)
    var pointerDown by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(true) }
    // where the controls are (root pixels), so "the pointer is on them" does not depend on enter/exit events
    var topBounds by remember { mutableStateOf<Rect?>(null) }
    var bottomBounds by remember { mutableStateOf<Rect?>(null) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val paused = s.status != CSPlayerLoading.IsPlaying
    val fullscreen = AndroidRuntime.host.isFullscreen()
    val pip = com.lagradost.desktop.platform.WinChrome.pip
    // the native video player (beta) is decided when the page opens (the setting applies to the next video: a core that is already playing
    // has no native window); it is given up for the standard player when it can not start
    val nativeRequested = remember { NativeVideo.available() }
    val native = nativeRequested && !NativeVideo.broken && !s.player.softwareFallback
    // a native video that fills the window (maximised or full screen): the window's own picture is behind it, so the trim for whole pixels would
    // only leave a one pixel strip at the right and bottom edge that no window covers (see EvenPixels.hold)
    val fillsWindow = native && (fullscreen || com.lagradost.desktop.platform.WinChrome.maximized)
    // The trim comes off only when the video's window is there to cover the window's own picture: taking it off changes the size of that picture
    // (3 px), the window's drawing surface is made again at the new size, and while that was done in the middle of the page opening it showed an
    // undrawn buffer (the white flash on the first video of a run).
    val videoCovers = NativeVideo.hostAdded && System.getProperty("cloudstream.nohold") == null
    DisposableEffect(fillsWindow && videoCovers) {
        val frame = com.lagradost.desktop.ui.DesktopUiHost.window
        if (fillsWindow && videoCovers && frame != null) com.lagradost.desktop.platform.EvenPixels.hold(frame, true)
        onDispose { frame?.let { com.lagradost.desktop.platform.EvenPixels.hold(it, false) } }
    }
    // leaving a native video page: the video core goes first, the page is taken apart after it (see PlayerSession.closeThen)
    DisposableEffect(s, native) {
        // Back can come from any thread (the end of a playlist); the player is released on the UI thread
        val hook: (() -> Unit) -> Boolean = { done ->
            if (java.awt.EventQueue.isDispatchThread()) s.closeThen(done)
            else { java.awt.EventQueue.invokeLater { if (!s.closeThen(done)) done() }; true }
        }
        if (native) com.lagradost.desktop.core.PlayerExit.hook = hook
        onDispose { if (com.lagradost.desktop.core.PlayerExit.hook === hook) com.lagradost.desktop.core.PlayerExit.hook = null }
    }

    /** The mouse moved or was pressed: the controls show and the 2 s countdown starts again. Keys never call this. */
    fun poke(local: Offset?) {
        lastActivity = System.currentTimeMillis()
        visible = true
        if (local != null) {
            val p = if (native) local else local + origin
            val slack = 8f
            fun Rect?.has() = this != null && p.x >= left - slack && p.x <= right + slack && p.y >= top - slack && p.y <= bottom + slack
            hoveringControls = topBounds.has() || bottomBounds.has()
        }
    }

    // Controls go away 2 s after the last mouse movement, unless the pointer is on them (or a menu / the episode list is open).
    // Keyboard shortcuts show their own small bubble instead (volume, seek, speed ...), never the controls.
    // (Settings > Appearance: the delay can be longer, or the controls can stay.) A pressed button holds them too: dragging the seek bar or the volume
    // and resting the pointer beside the bar used to take the bar away under the drag.
    val hideAfter = Appearance.controlsHideSeconds
    // C keeps the controls on the picture (a fail-safe for a PC where they do not show by themselves, see ControlsGuard); C again lets them hide as usual
    var pinned by remember { mutableStateOf(false) }
    val modalOpen = hasPlayerModalDialog()
    val overlayBlocksHide = s.loadingText != null || s.failure != null || loadingSourcesOpen || modalOpen || com.lagradost.desktop.platform.WinChrome.revealed
    var hoveringSkipPill by remember { mutableStateOf(false) }
    LaunchedEffect(lastActivity, hoveringControls, hoveringSkipPill, pointerDown, menuPage, showEpisodes, PlayerDev.hold, hideAfter, pinned, overlayBlocksHide) {
        if (hoveringControls || hoveringSkipPill || pointerDown || menuPage != null || showEpisodes || PlayerDev.hold || hideAfter <= 0 || pinned || overlayBlocksHide) {
            visible = true
            return@LaunchedEffect
        }
        delay(hideAfter * 1000L)
        visible = false
    }
    // The safety net (ControlsGuard): Windows is asked where the pointer is, so the controls come back when the pointer moves over the app even if no
    // pointer event reached Compose; in the native player the controls window is watched too (never there, behind the video, or letting the pointer
    // through) and the standard player takes over when it can not be repaired.
    val guardOn = Appearance.controlsGuard
    val guardWindowActive = com.lagradost.desktop.DesktopLifecycle.windowActive
    LaunchedEffect(guardOn, native, guardWindowActive) {
        if (!guardOn || !guardWindowActive || !com.lagradost.desktop.DesktopPlatform.isWindows) return@LaunchedEffect
        ControlsGuard.note("watching (${if (native) "GPU player" else "standard player"})")
        val uiDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] ?: kotlinx.coroutines.Dispatchers.Main
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val watch = ControlsGuard.PointerWatch()
            val health = ControlsGuard.OverlayHealth()
            var moveAt = 0L
            var pokesAtMove = 0
            var warnedDeaf = false
            var deaf = 0
            var stillTicks = 0
            val activePollMs = if (native) 120L else 250L
            val idlePollMs = if (native) 360L else 500L
            while (true) {
                val sleepMs = if (stillTicks >= 4 && moveAt == 0L) idlePollMs else activePollMs
                delay(sleepMs)
                if (s.closing || s.isReleased) continue
                val frame = com.lagradost.desktop.ui.DesktopUiHost.window
                if (isOverlayOwnerPaused(frame)) {
                    health.clear()
                    moveAt = 0L
                    stillTicks = 0
                    continue
                }
                val overlay = if (native) WinProbe.handleOf(NativeVideo.overlayWindow) else 0L
                val sample = ControlsGuard.sample(watch, WinProbe.cursor()) { x, y ->
                    val root = WinProbe.rootAt(x, y)
                    when {
                        root == 0L -> ControlsGuard.Hit.Other
                        root == overlay -> ControlsGuard.Hit.Overlay
                        root == WinProbe.handleOf(frame) -> ControlsGuard.Hit.Main
                        else -> ControlsGuard.Hit.Other
                    }
                } ?: continue
                val moved = sample.moved
                val overlayVisible = if (native) WinProbe.isVisible(overlay) else false
                if (moved || (native && !overlayVisible)) stillTicks = 0 else if (stillTicks < 4) stillTicks++
                val rect = if (moved && native) WinProbe.rect(overlay) else null
                val now = System.currentTimeMillis()
                if (moved && sample.hit != ControlsGuard.Hit.Other && moveAt == 0L) { moveAt = now; pokesAtMove = PlayerDev.pokes }
                // Compose gets its pointer events first; only a movement it did not see within 0.2 s is covered here
                if (moveAt != 0L && now - moveAt >= 200) {
                    if (PlayerDev.pokes == pokesAtMove) {
                        ControlsGuard.pointerAssists.incrementAndGet()
                        kotlinx.coroutines.withContext(uiDispatcher) { poke(null) }
                        if (++deaf == 20 && !warnedDeaf) { warnedDeaf = true; ControlsGuard.note("pointer events do not reach the player, the net shows the controls"); android.util.Log.w("ControlsGuard", "20 pointer movements over the player were not delivered to the window: the safety net shows the controls") }
                    }
                    moveAt = 0L
                }
                if (native && !NativeVideo.broken) {
                    // inside the controls window, away from its edge (a pixel of the edge can be see-through)
                    val inside = rect != null && sample.x in (rect[0] + 6) until (rect[2] - 6) && sample.y in (rect[1] + 6) until (rect[3] - 6)
                    when (health.sample(overlayVisible, moved && inside, sample.hit)) {
                        ControlsGuard.Verdict.Fine -> {}
                        ControlsGuard.Verdict.Heal -> {
                            val reason = if (overlayVisible) "the pointer goes through it to the video" else "it is not visible"
                            ControlsGuard.heal(overlay, reason)
                        }
                        ControlsGuard.Verdict.GiveUp -> {
                            kotlinx.coroutines.withContext(uiDispatcher) {
                                ControlsGuard.giveUpNative(if (overlayVisible) "the pointer goes through it to the video" else "it is not visible")
                            }
                            return@withContext
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(visible, hoveringControls) { PlayerDev.controlsShown = visible; PlayerDev.overControls = hoveringControls }
    LaunchedEffect(pinned) { PlayerDev.pinned = pinned }
    val restoreFocusIfActive = rememberUpdatedState { forceWhenFocused: Boolean ->
        val frame = com.lagradost.desktop.ui.DesktopUiHost.window
        val overlayTextActive = native && menuPage != null && !pip && sourcesSearchOpen
        if (shouldRestorePlayerFocus(
                mainWindowActive = isMainWindowActive(frame),
                rootFocused = if (forceWhenFocused) false else rootFocused,
                hasModalDialog = hasPlayerModalDialog(),
                typing = s.typing,
                delayEditing = delayEditing,
                overlayTextActive = overlayTextActive,
                isReleased = s.isReleased,
            )
        ) {
            runCatching { focus.requestFocus() }
        }
    }
    LaunchedEffect(Unit) { restoreFocusIfActive.value(true) }
    // the window changes size and may lose the keyboard focus when it enters or leaves full screen
    LaunchedEffect(fullscreen, pip) { delay(250); restoreFocusIfActive.value(true) }
    // the keyboard comes back to the player when a dialog (tracks, sources, search, source priority) closes
    val dialogCount = com.lagradost.desktop.ui.fluent.Overlays.dialogs.size + com.lagradost.desktop.ui.DesktopUiHost.androidDialogs.size
    LaunchedEffect(dialogCount) { if (dialogCount == 0) { delay(100); restoreFocusIfActive.value(true) } }
    LaunchedEffect(menuPage == null, showEpisodes, visible, s.typing, delayEditing, sourcesSearchOpen) {
        restoreFocusIfActive.value(false)
    }
    // restore keyboard focus when the main window regains OS focus (no idle polling when unfocused or minimized)
    val mainWindow = com.lagradost.desktop.ui.DesktopUiHost.window
    DisposableEffect(mainWindow) {
        val frame = mainWindow ?: return@DisposableEffect onDispose {}
        val focusListener = object : java.awt.event.WindowAdapter() {
            override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {
                restoreFocusIfActive.value(false)
            }
        }
        frame.addWindowFocusListener(focusListener)
        onDispose { frame.removeWindowFocusListener(focusListener) }
    }

    fun toggleFullscreen() = AndroidRuntime.host.setFullscreen(!AndroidRuntime.host.isFullscreen())

    // a key held down repeats about 30 times a second: a jump is taken at most every 140 ms (7 a second, 70 s of film a second at 10 s a step)
    val lastSeekKey = remember { LongArray(1) }
    fun seekKeyReady(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastSeekKey[0] < 140) return false
        lastSeekKey[0] = now
        return true
    }

    // The play / pause key (Space, K, or any key without Ctrl, Shift or Alt chosen for it): a tap pauses or plays when it is let go; held for 0.35 s it
    // plays at 2x for as long as it is down (and letting go then does not pause)
    val spaceDown = remember { BooleanArray(2) } // [0] is down, [1] the hold started the 2x
    val spaceAt = remember { LongArray(1) }
    val tapKey = remember { LongArray(1) } // the key that is down
    val spaceTimer = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    val keyScope = androidx.compose.runtime.rememberCoroutineScope()
    DisposableEffect(Unit) { onDispose { spaceTimer[0]?.cancel(); s.endBoost() } }
    fun onSpace(e: KeyEvent): Boolean {
        when (e.type) {
            KeyEventType.KeyDown -> {
                // a key held down repeats: only the first press counts (a press whose release never came, because the focus moved, is over after 1.5 s)
                val now = System.currentTimeMillis()
                val repeat = spaceDown[0] && tapKey[0] == e.key.keyCode && now - spaceAt[0] < 1500
                spaceAt[0] = now
                if (repeat) return true
                if (spaceDown[1]) s.endBoost()
                tapKey[0] = e.key.keyCode
                spaceDown[0] = true
                spaceDown[1] = false
                spaceTimer[0]?.cancel()
                spaceTimer[0] = keyScope.launch {
                    delay(HOLD_BOOST_MS)
                    if (spaceDown[0] && s.showsPause && !s.live) {
                        spaceDown[1] = true
                        s.beginBoost()
                    }
                }
            }
            KeyEventType.KeyUp -> {
                if (!spaceDown[0]) return true
                spaceDown[0] = false
                spaceTimer[0]?.cancel()
                if (spaceDown[1]) {
                    spaceDown[1] = false
                    s.endBoost()
                } else {
                    // what the press does decides the mark (it said "Playing" for a press that paused a video that was buffering)
                    val resumes = s.togglePlay()
                    s.showHud(if (resumes) Icons.Play else Icons.Pause, if (resumes) "Playing" else "Paused")
                }
            }
            else -> return false
        }
        return true
    }

    /** What a shortcut does ([PlayerKeymap] says which keys); false when it means nothing right now (End on a video that is not live) */
    fun runAction(a: PlayerAction): Boolean {
        when (a) {
            PlayerAction.PlayPause -> {
                val resumes = s.togglePlay()
                s.showHud(if (resumes) Icons.Play else Icons.Pause, if (resumes) "Playing" else "Paused")
            }
            PlayerAction.Speed2x -> s.changeSpeed(if (s.speed == 2f) 1f else 2f)
            PlayerAction.Slower -> s.changeSpeed((s.speed - 0.25f).coerceAtLeast(0.25f))
            PlayerAction.Faster -> s.changeSpeed((s.speed + 0.25f).coerceAtMost(3f))
            PlayerAction.NormalSpeed -> s.changeSpeed(1f)
            PlayerAction.AbLoop -> s.cycleAbLoop()
            PlayerAction.SeekBack -> if (seekKeyReady()) s.seekBy(-10_000)
            PlayerAction.SeekForward -> if (seekKeyReady()) s.seekBy(10_000)
            PlayerAction.SeekBackLong -> if (seekKeyReady()) s.seekBy(-30_000)
            PlayerAction.SeekForwardLong -> if (seekKeyReady()) s.seekBy(30_000)
            PlayerAction.FrameBack -> s.stepFrame(false)
            PlayerAction.FrameForward -> s.stepFrame(true)
            PlayerAction.ToStart -> if (s.liveWindowKnown) s.seekToFraction(0f) else s.seekTo(0)
            PlayerAction.GoLive -> if (s.live) s.goLive() else return false
            PlayerAction.PrevChapter -> return s.prevChapter()
            PlayerAction.NextChapter -> return s.nextChapter()
            PlayerAction.NextEpisode -> s.nextEpisode()
            PlayerAction.PrevEpisode -> s.prevEpisode()
            PlayerAction.EpisodeList -> showEpisodes = !showEpisodes
            PlayerAction.VolumeUp -> s.stepVolume(1)
            PlayerAction.VolumeDown -> s.stepVolume(-1)
            PlayerAction.Mute -> s.toggleMute()
            PlayerAction.NextAudio -> s.cycleAudio()
            PlayerAction.NextSubtitle -> s.cycleSubtitle()
            PlayerAction.PictureSize -> s.cycleResize()
            PlayerAction.Translate -> s.toggleScreenText()
            PlayerAction.Screenshot -> s.saveScreenshot()
            PlayerAction.Fullscreen -> toggleFullscreen()
            PlayerAction.Pip -> s.togglePip()
            // the fail-safe of the controls: they show and stay until the key is pressed again (works when nothing else brings them up)
            PlayerAction.PinControls -> {
                pinned = !pinned
                lastActivity = System.currentTimeMillis()
                visible = true
                s.showHud(Icons.Eye, if (pinned) "Controls stay on screen (press again to let them hide)" else "Controls hide as usual")
            }
            PlayerAction.ShowShortcuts -> Shortcuts.show()
        }
        return true
    }

    fun handleBackAction(): Boolean {
        if (loadingSourcesOpen) { loadingSourcesOpen = false; return true }
        if (menuPage != null) { menuPage = null; return true }
        if (showEpisodes) { showEpisodes = false; return true }
        if (com.lagradost.desktop.player.ScreenText.state != com.lagradost.desktop.player.ScreenText.State.Idle) {
            com.lagradost.desktop.player.ScreenText.clear()
            return true
        }
        if (com.lagradost.desktop.platform.WinChrome.pip) { s.setPip(false); return true }
        if (AndroidRuntime.host.isFullscreen()) { toggleFullscreen(); return true }
        Navigator.back()
        return true
    }

    fun onKey(e: KeyEvent): Boolean {
        // a dialog (subtitle style, search, the shortcuts list, source priority) has the keys while it is open
        if (hasPlayerModalDialog()) return false
        // a text box of the menu (subtitle delay, source search) or any focused text input has the keys;
        // while DelayValue is editing, let Esc reach the editor instead of closing the whole menu
        val textFocused = s.typing || InputMode.textInputFocused
        if (delayEditing || (textFocused && e.key != Key.Escape)) return false
        val screenUp = s.loadingText != null || s.failure != null || s.closing
        // Ctrl (or Shift, Alt) pressed and let go on its own (PlayerKeys.loneModifier says whether another key came in between)
        if (KeyCombo.isModifier(e.key)) {
            if (!screenUp && menuPage == null && !showEpisodes && e.type == KeyEventType.KeyUp) {
                PlayerKeys.takeLoneModifier(e)?.let { lone -> PlayerKeymap.actionFor(lone)?.let { return runAction(it) } }
            }
            return false
        }
        if (e.type == KeyEventType.KeyUp) return if (spaceDown[0] && tapKey[0] == e.key.keyCode) onSpace(e) else false
        if (e.type != KeyEventType.KeyDown) return false
        val bare = !e.isCtrlPressed && !e.isShiftPressed && !e.isAltPressed
        if (e.key == Key.Escape) return handleBackAction()
        if (e.key == Key.F11 && bare) { toggleFullscreen(); return true }
        val combo = KeyCombo.of(e) ?: return false
        val action = PlayerKeymap.actionFor(combo)
        // While loading / failed / closing, block playback, seek, volume, speed, track, episode, and translate shortcuts
        if (screenUp) {
            if (action == PlayerAction.ShowShortcuts) return runAction(action)
            return false
        }
        // When a menu or episode panel is open, don't hijack arrow keys or Space from focused controls/sliders inside it
        if ((menuPage != null || showEpisodes) && (e.key == Key.DirectionUp || e.key == Key.DirectionDown || e.key == Key.DirectionLeft || e.key == Key.DirectionRight || (e.key == Key.Spacebar && InputMode.keyboard))) {
            return false
        }
        // When navigating buttons/sliders with keyboard focus, let focused controls take Space/arrows
        if (InputMode.keyboard && !rootFocused && (e.key == Key.Spacebar || e.key == Key.DirectionLeft || e.key == Key.DirectionRight || e.key == Key.DirectionUp || e.key == Key.DirectionDown)) {
            return false
        }
        if (action == null && bare && !e.isMetaPressed && (e.key == Key.Enter || e.key == Key.NumPadEnter)) {
            when (enterPromptAction(
                hasStamp = s.activeStamp != null,
                hasNext = s.hasNext,
                durationMs = s.durationMs,
                positionMs = s.positionMs,
                pip = pip,
                overlayOpen = menuPage != null || showEpisodes || loadingSourcesOpen,
                keyboardNav = InputMode.keyboard,
                rootFocused = rootFocused,
                controlsVisible = visible,
            )) {
                EnterPromptAction.SkipStamp -> { s.skipStamp(); return true }
                EnterPromptAction.NextEpisode -> { s.nextEpisode(); return true }
                null -> return false
            }
        }
        if (action == PlayerAction.PlayPause && bare) return onSpace(e)
        if (action != null) return runAction(action)
        if (!bare) return false
        when (e.key) {
            Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine, Key.Zero -> {
                val digit = when (e.key) {
                    Key.Zero -> 0; Key.One -> 1; Key.Two -> 2; Key.Three -> 3; Key.Four -> 4
                    Key.Five -> 5; Key.Six -> 6; Key.Seven -> 7; Key.Eight -> 8; else -> 9
                }
                if (s.liveWindowKnown) s.seekToFraction(digit / 10f) else if (!s.live && s.durationMs > 0) s.seekTo(s.durationMs * digit / 10)
            }
            else -> return false
        }
        return true
    }

    // the translated writing belongs to one picture: playing, a seek or leaving the page puts it away
    DisposableEffect(Unit) { onDispose { com.lagradost.desktop.player.ScreenText.clear() } }
    ScreenTextDismissEffect(s)

    // the window hands the keys to the newest version of this function
    val latestKey = rememberUpdatedState<(KeyEvent) -> Boolean> { onKey(it) }
    val latestBack = rememberUpdatedState<() -> Boolean> { handleBackAction() }
    fun canInteractWithVideo(): Boolean =
        !s.closing && s.loadingText == null && s.failure == null && !loadingSourcesOpen &&
            menuPage == null && !showEpisodes && !hasPlayerModalDialog() &&
            com.lagradost.desktop.player.ScreenText.state !is com.lagradost.desktop.player.ScreenText.State.Problem
    // A finger held still on the picture plays it at 2x for as long as it stays (Windows gives no mouse press for a still finger, see WindowsTouch.holdListener;
    // the left mouse button is held in tapGestures). Not on the controls, in the small window, with a menu open or while paused or live.
    DisposableEffect(Unit) {
        com.lagradost.desktop.platform.WindowsTouch.holdListener = { start, sx, sy ->
            if (!start) s.endBoost()
            else if (s.showsPause && !s.live && !com.lagradost.desktop.platform.WinChrome.pip && canInteractWithVideo()) {
                val window = NativeVideo.overlayWindow ?: com.lagradost.desktop.ui.DesktopUiHost.window
                val local = resolveTouchClientPoint(window, sx, sy)
                val onControls = isTouchPointOnControls(local, topBounds, bottomBounds)
                if (!onControls) s.beginBoost()
            }
        }
        onDispose { com.lagradost.desktop.platform.WindowsTouch.holdListener = null; s.endBoost() }
    }
    DisposableEffect(Unit) {
        PlayerKeys.handler = { e -> latestKey.value(e) }
        PlayerKeys.onBack = { latestBack.value() }
        onDispose { PlayerKeys.handler = null; PlayerKeys.onBack = null }
    }

    val holdSuppressesClick = remember { BooleanArray(1) }
    val holdBoost = Modifier.pointerInput(s) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = true)
            holdSuppressesClick[0] = false
            if (!currentEvent.primaryContactPressed || com.lagradost.desktop.platform.WinChrome.pip || !canInteractWithVideo()) return@awaitEachGesture
            val ended = withTimeoutOrNull(HOLD_BOOST_MS) {
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: continue
                    if (!ch.pressed || ch.isConsumed || (ch.position - down.position).getDistance() > viewConfiguration.touchSlop || !canInteractWithVideo()) return@withTimeoutOrNull true
                }
                @Suppress("UNREACHABLE_CODE") false
            }
            // timed out with the pointer still down and in place
            if (ended == null && s.showsPause && !s.live && canInteractWithVideo()) {
                s.beginBoost()
                holdSuppressesClick[0] = true
                try {
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: continue
                        if (!ch.pressed) break
                        ch.consume()
                    }
                } finally {
                    s.endBoost()
                }
            }
        }
    }
    val touchTaps = Modifier.playerTouchTaps(
        enabled = { !com.lagradost.desktop.platform.WinChrome.pip && canInteractWithVideo() },
        suppressTap = { holdSuppressesClick[0].also { holdSuppressesClick[0] = false } },
        onSingleTap = { s.togglePlay() },
        onSeek = { if (!s.live || s.liveWindowKnown) s.seekBy(it) },
    )
    val wheelVolume = Modifier.playerWheelVolume(
        key = s,
        enabled = { canInteractWithVideo() },
        onStep = { dir -> s.stepVolume(dir) },
    )
    val tapGestures = wheelVolume.then(touchTaps).then(holdBoost).pointerInput(s) {
        awaitPointerEventScope {
            var lastClick = 0L
            var playingBefore = false
            var downAt: androidx.compose.ui.geometry.Offset? = null
            var downId: androidx.compose.ui.input.pointer.PointerId? = null
            while (true) {
                val e = awaitPointerEvent()
                when (e.type) {
                    PointerEventType.Press -> {
                        val change = e.changes.firstOrNull() ?: continue
                        if (change.isConsumed || !canInteractWithVideo()) {
                            downAt = null; downId = null
                            continue
                        }
                        val touch = !com.lagradost.desktop.platform.WinChrome.pip &&
                            isPlayerTouch(change.type, com.lagradost.desktop.platform.WindowsTouch.lastPrimaryWasTouch)
                        if (touch) lastClick = 0L // a mouse click and a finger tap are never one double click
                        if (e.primaryContactPressed && !touch) {
                            downAt = change.position
                            downId = change.id
                        } else {
                            downAt = null
                            downId = null
                        }
                    }
                    PointerEventType.Release -> {
                        val start = downAt ?: continue
                        val trackedId = downId
                        val change = e.changes.firstOrNull { it.id == trackedId } ?: continue
                        if (e.buttons.isPrimaryPressed) continue
                        downAt = null
                        downId = null
                        // the end of a hold (2x) is not a click
                        if (holdSuppressesClick[0]) { holdSuppressesClick[0] = false; continue }
                        if (!canInteractWithVideo() || change.isConsumed || (change.position - start).getDistance() > viewConfiguration.touchSlop) continue
                        // the small window was dragged: the pointer is where it was pressed in the window's own terms, which looks like a click
                        if (com.lagradost.desktop.platform.WinChrome.pip && com.lagradost.desktop.platform.WinChrome.pipMoved) continue
                        val now = System.currentTimeMillis()
                        if (now - lastClick < 350) {
                            lastClick = 0L
                            // back to how it was before the first click (the state the first click set may not be reported yet)
                            if (playingBefore) s.play() else s.pause()
                            if (com.lagradost.desktop.platform.WinChrome.pip) s.setPip(false) else toggleFullscreen()
                        } else {
                            lastClick = now
                            playingBefore = s.showsPause
                            s.togglePlay()
                        }
                    }
                }
            }
        }
    }
    // The pointer: moving it shows the controls. [ownsHover]: this window's events say whether the pointer is on the controls. With the native video
    // player two windows see the mouse (the app's window under the video and the transparent controls window above it, whose coordinates differ):
    // only the controls window decides, else the answer flipped between the two (the controls hid under a pointer that rested on them and came
    // back at the next twitch).
    fun pointerWatch(ownsHover: Boolean): Modifier = Modifier
            .pointerInput(s, ownsHover, native) {
                awaitPointerEventScope {
                    // where the pointer last made the controls show: Compose repeats the last position as a Move when something under a resting pointer
                    // changes (the cursor going blank, controls sliding away), and that used to show the controls again and again
                    var shownAt: Offset? = null
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        val firstChange = e.changes.firstOrNull()
                        val position = firstChange?.position
                        if (e.type == PointerEventType.Press || e.type == PointerEventType.Scroll || e.type == PointerEventType.Move) {
                            InputMode.lastInputAt = System.currentTimeMillis()
                            if (e.type == PointerEventType.Press) {
                                InputMode.keyboard = false
                                if (firstChange?.type == androidx.compose.ui.input.pointer.PointerType.Touch) InputMode.touchscreen = true
                            }
                        }
                        when (e.type) {
                            PointerEventType.Move -> {
                                // the release was missed (the window lost the pointer while a button was down): the controls are not held for ever
                                if (ownsHover && pointerDown && !e.buttons.isPrimaryPressed) pointerDown = false
                                val before = shownAt
                                if (position != null && (before == null || (position - before).getDistance() >= 2f)) {
                                    shownAt = position
                                    PlayerDev.pokes++
                                    poke(if (ownsHover) position else null)
                                }
                            }
                            PointerEventType.Release -> if (ownsHover) pointerDown = false
                            PointerEventType.Press -> {
                                shownAt = position
                                if (ownsHover) pointerDown = true
                                val isPip = com.lagradost.desktop.platform.WinChrome.pip
                                if (ownsHover && isPip) com.lagradost.desktop.platform.WinChrome.pipDragBegin()
                                val holdOverlayFocus = native && (hasPlayerModalDialog() || s.typing || InputMode.textInputFocused || (menuPage != null && !isPip && (sourcesSearchOpen || delayEditing)))
                                // the controls window over the picture does not activate by itself: the keys must come to this app
                                // (except while the overlay window needs focus for a dialog or a menu text field)
                                if (ownsHover && native && !holdOverlayFocus) com.lagradost.desktop.platform.WinChrome.activateMainWindow()
                                poke(if (ownsHover) position else null)
                                if (!holdOverlayFocus) runCatching { focus.requestFocus() }
                            }
                            // the pointer left the window: nothing is hovered any more
                            PointerEventType.Exit -> if (ownsHover) { hoveringControls = false; shownAt = null; if (!e.buttons.isPrimaryPressed) pointerDown = false }
                        }
                    }
                }
            }
    // everything over the picture
    val overlay: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = overlay@{
        // the page is going: a dark screen with a ring, nothing else touches the released player
        if (s.closing) {
            Box(Modifier.fillMaxSize().background(Color.Black).consumeOverlayPointer(), contentAlignment = Alignment.Center) { ProgressRing(size = 40.dp, color = Color.White) }
            return@overlay
        }
        // the episode list is open: a click on the picture closes it and does not pause the video (below the controls, which keep working)
        if (showEpisodes && !pip) Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Main)
                        when (e.type) {
                            PointerEventType.Press -> {
                                if (e.changes.any { !it.isConsumed }) {
                                    e.changes.forEach { it.consume() }
                                    showEpisodes = false
                                }
                            }
                            PointerEventType.Release, PointerEventType.Scroll -> e.changes.forEach { it.consume() }
                        }
                    }
                }
            },
        )
        // the loading screen fades out over the first picture (it used to cut away)
        AnimatedVisibility(s.loadingText != null && s.failure == null, enter = androidx.compose.animation.EnterTransition.None, exit = fadeOut(tween(com.lagradost.desktop.ui.fluent.FluentMotion.ms(280)))) {
            LoadingOverlay(s, listOpen = loadingSourcesOpen, onListOpenChange = { loadingSourcesOpen = it }, onSearchOpen = { loadingSourcesSearchOpen = it })
        }
        LaunchedEffect(s.loadingText == null) { if (s.loadingText == null) { delay(400); if (s.loadingText == null) s.loadingAppearAt = 0L } }
        if (s.failure != null) FailureOverlay(s, listOpen = loadingSourcesOpen, onListOpenChange = { loadingSourcesOpen = it }, onSearchOpen = { loadingSourcesSearchOpen = it })
        // playing, but no picture moves: waiting for data (shown after 0.3 s so that short stalls do not flicker)
        BufferingRing(s.loadingText == null && s.failure == null && s.status == CSPlayerLoading.IsBuffering, Modifier.align(Alignment.Center))
        // a paused video says so, also when the controls are hidden
        if (s.loadingText == null && s.failure == null && s.status == CSPlayerLoading.IsPaused && !pip) PausedBadge(s, Modifier.align(Alignment.Center))

        // a pause that lasts, with nobody on the controls: the picture says what it is
        var pauseInfo by remember { mutableStateOf(false) }
        LaunchedEffect(s.status, visible, s.loadingText, s.failure, pip) {
            if (s.status == CSPlayerLoading.IsPaused && (!visible || PlayerDev.pauseNow) && s.loadingText == null && s.failure == null && !pip) { delay(if (PlayerDev.pauseNow) 100 else 1100); pauseInfo = true } else pauseInfo = false
        }
        if (!pip) PauseInfo(s, pauseInfo)
        if (!pip) ResumePulse(s, Modifier.align(Alignment.Center))

        // the writing of the picture, translated (T): under the controls
        if (!pip) ScreenTextLayer(s)

        // skip intro / recap / credits, next episode
        SkipLayer(s, visible, pip, onHoverChange = { hoveringSkipPill = it })

        val modernChrome = Appearance.playerStyle == com.lagradost.desktop.ui.fluent.PlayerStyle.Modern
        if (pip) {
            PipControls(s, visible, tapGestures)
        } else if (modernChrome) {
            ModernChrome(
                s, visible, fullscreen, { p, anchor -> menuAnchor = anchor; menuPage = if (menuPage == p) null else p },
                { showEpisodes = !showEpisodes }, ::toggleFullscreen, { topBounds = it }, { bottomBounds = it }, showEpisodes, loading = s.loadingText != null || s.failure != null,
            )
        } else AnimatedVisibility(visible, enter = fadeIn(tween(200)), exit = fadeOut(tween(350))) {
            PlayerChrome(s, fullscreen, { menuAnchor = null; menuPage = if (menuPage == it) null else it }, { showEpisodes = !showEpisodes }, ::toggleFullscreen, { topBounds = it }, { bottomBounds = it })
        }

        // the menu, above the buttons at the bottom right (or below the pills at the top); a click anywhere else closes it (and does not pause the video)
        val page = menuPage
        if (page != null && !pip) androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent(PointerEventPass.Main)
                            when (e.type) {
                                PointerEventType.Press -> {
                                    if (e.changes.any { !it.isConsumed }) {
                                        e.changes.forEach { it.consume() }
                                        menuPage = null
                                    }
                                }
                                PointerEventType.Release, PointerEventType.Scroll -> e.changes.forEach { it.consume() }
                            }
                        }
                    }
                },
            )
            // it opens above the button that was clicked (the settings gear, Sources ...), not in a corner
            val density = androidx.compose.ui.platform.LocalDensity.current
            val anchor = menuAnchor
            val anchorX = anchor?.let { with(density) { it.center.x.toDp() } }
            // a button in the upper half (Video & Audio at the top right): the menu hangs below it
            val below = anchor != null && with(density) { anchor.center.y.toDp() } < maxHeight / 2
            val belowTop = anchor?.let { with(density) { it.bottom.toDp() } + 10.dp } ?: 80.dp
            val menuWidth = (if (page == MenuPage.Sources) 480.dp else 360.dp).coerceAtMost((maxWidth - 32.dp).coerceAtLeast(300.dp))
            val menuStart = anchorX?.let { (it - menuWidth / 2).coerceIn(16.dp, (maxWidth - menuWidth - 16.dp).coerceAtLeast(16.dp)) }
            val sourcesExtraRoom = page == MenuPage.Sources
            val bottomOffset = if (modernChrome) 108.dp else 80.dp
            val maxMenuHeight = when {
                below -> maxHeight - belowTop - 24.dp
                sourcesExtraRoom -> maxHeight - bottomOffset - 28.dp
                else -> maxHeight - 200.dp
            }.coerceAtLeast(200.dp)
            PlayerMenu(
                s, page, { menuPage = it },
                maxHeight = maxMenuHeight,
                when {
                    menuStart != null && below -> Modifier.align(Alignment.TopStart).padding(start = menuStart, top = belowTop)
                    menuStart != null -> Modifier.align(Alignment.BottomStart).padding(start = menuStart, bottom = 108.dp)
                    else -> Modifier.align(Alignment.BottomEnd).padding(end = 28.dp, bottom = if (modernChrome) 108.dp else 80.dp)
                },
                width = menuWidth,
                fromTop = below,
                originX = if (menuStart != null && anchorX != null) ((anchorX - menuStart) / menuWidth).coerceIn(0f, 1f) else 1f,
                onSearchOpen = { sourcesSearchOpen = it },
                onDelayEditing = { delayEditing = it },
            )
        }
        LaunchedEffect(pip) { if (pip) menuPage = null }

        HudOverlay(s, Modifier.align(Alignment.TopCenter).padding(top = if (pip) 14.dp else 56.dp))
        BoostPill(s, Modifier.align(Alignment.TopCenter).padding(top = if (pip) 14.dp else 56.dp))
        // subtitles: fetching, on, or given up; at the top right, lower while the controls are shown
        if (!pip) {
            val pillTop = androidx.compose.animation.core.animateDpAsState(if (visible) (if (modernChrome) 112.dp else 96.dp) else 24.dp, glide(300))
            SubtitlePill(s, Modifier.align(Alignment.TopEnd).padding(end = 28.dp + com.lagradost.desktop.ui.shell.captionInset).offset { androidx.compose.ui.unit.IntOffset(0, pillTop.value.roundToPx()) })
            TorrentPill(s, Modifier.align(Alignment.TopStart).padding(start = 28.dp).offset { androidx.compose.ui.unit.IntOffset(0, pillTop.value.roundToPx()) })
        }

        val episodesOn = showEpisodes && !pip
        val panelRevealState = androidx.compose.animation.core.animateFloatAsState(if (episodesOn) 1f else 0f, if (episodesOn) glide(420) else tween(180))
        val panelThere by remember { androidx.compose.runtime.derivedStateOf { panelRevealState.value > 0.01f } }
        if (panelThere) Box(Modifier.align(Alignment.CenterEnd).graphicsLayer { val r = panelRevealState.value; alpha = r; translationX = (1f - r) * 72.dp.toPx() }) {
            EpisodesPanel(s, onClose = { showEpisodes = false })
        }
    }

    val hideCursor = !visible && !paused && !overlayBlocksHide
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onGloballyPositioned { origin = it.positionInRoot() }
            .focusRequester(focus)
            .onFocusChanged { rootFocused = it.hasFocus }
            .focusable()
            // always there, only its icon changes: adding and removing the modifier changed the root's pointer chain at the moment of a press, which cancelled the press (no click, no drag)
            .pointerHoverIcon(if (hideCursor) blankCursor else PointerIcon.Default)
            .then(pointerWatch(!native)),
    ) {
        // until the controls window lies over the video the main window draws the loading screen itself (the video's window is hidden till then)
        if (native && !NativeVideo.overlayPainted && s.loadingText != null && s.failure == null && !s.closing) {
            LoadingOverlay(s, listOpen = loadingSourcesOpen, onListOpenChange = { loadingSourcesOpen = it })
        }
        if (native) NativeVideoHost(Modifier.fillMaxSize()) else VideoSurface(s, Modifier.fillMaxSize().then(tapGestures))
        if (native) {
            val menuTextInUse = (menuPage != null && !pip && (sourcesSearchOpen || delayEditing)) || (loadingSourcesOpen && loadingSourcesSearchOpen)
            val dialogsOpen = hasPlayerModalDialog() || s.typing || menuTextInUse
            NativeOverlayWindow(focusable = dialogsOpen) {
                Box(
                    Modifier.fillMaxSize()
                        .onKeyEvent { e ->
                            // while the overlay window has focus (e.g. Sources search), Esc closes the menu unless DelayValue is cancelling its own edit
                            if (!hasPlayerModalDialog() && !delayEditing && menuPage != null && e.type == KeyEventType.KeyDown && e.key == Key.Escape) {
                                menuPage = null
                                true
                            } else false
                        }
                        .then(pointerWatch(true)),
                ) {
                    // the picture's layer under the controls (taps play and pause, a double tap is full screen); nearly invisible, not transparent:
                    // a fully transparent pixel of a window lets the pointer through to the video below
                    Box(
                        Modifier.fillMaxSize().background(Color(0x01000000))
                            .pointerHoverIcon(if (hideCursor) blankCursor else PointerIcon.Default)
                            .then(tapGestures),
                    )
                    overlay()
                    // dialogs and messages are drawn here too: the main window's layer is behind the video
                    com.lagradost.desktop.ui.FluentRequestDialogs()
                    com.lagradost.desktop.ui.LegacyOverlays()
                    com.lagradost.desktop.ui.fluent.DialogLayer()
                    RevealedTitleBar()
                }
            }
            // the keys come back to the player when the dialog closes
            // (the dialog's window had the keyboard: the main window gets it back, then the player's own focus, only if our app is active)
            LaunchedEffect(dialogsOpen) {
                if (!dialogsOpen && !s.isReleased) {
                    delay(120)
                    if (!s.isReleased) {
                        val frame = com.lagradost.desktop.ui.DesktopUiHost.window
                        val overlayWin = NativeVideo.overlayWindow
                        val canRestore = frame != null && frame.isShowing &&
                            (frame !is java.awt.Frame || (frame.extendedState and java.awt.Frame.ICONIFIED) == 0) &&
                            (frame.isFocused || overlayWin?.isFocused == true)
                        if (canRestore) {
                            runCatching { frame.requestFocus() }
                            runCatching { focus.requestFocus() }
                        }
                    }
                }
            }
        } else {
            overlay()
        }
    }
}

/**
 * The skip button of the segment that plays (an opening or a recap at the left, credits and the like at the right) and the next-episode
 * button before the end. Automatic skipping counts down on the button itself. They ride above the controls while these are shown.
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.SkipLayer(
    s: PlayerSession,
    visible: Boolean,
    pip: Boolean,
    onHoverChange: (Boolean) -> Unit = {},
) {
    val stamp = s.activeStamp
    var countdown by remember(stamp) { mutableStateOf(5) }
    LaunchedEffect(stamp, Appearance.autoSkipStamps, Appearance.autoSkipDelay5s) {
        if (stamp != null && Appearance.autoSkipStamps) {
            if (!Appearance.autoSkipDelay5s) {
                s.skipStamp()
            } else {
                countdown = 5
                while (countdown > 0) {
                    kotlinx.coroutines.delay(1000L)
                    if (s.status == CSPlayerLoading.IsPlaying) countdown--
                }
                if (s.activeStamp == stamp) s.skipStamp()
            }
        }
    }
    val isOpening = stamp != null && when (stamp.timestamp.type) {
        com.lagradost.cloudstream3.utils.videoskip.SkipType.Opening,
        com.lagradost.cloudstream3.utils.videoskip.SkipType.Recap,
        com.lagradost.cloudstream3.utils.videoskip.SkipType.MixedOpening,
        com.lagradost.cloudstream3.utils.videoskip.SkipType.Intro -> true
        else -> false
    }
    // the last stamp stays while the button fades out
    var lastStamp by remember { mutableStateOf(stamp) }
    if (stamp != null) lastStamp = stamp
    val shown = stamp ?: lastStamp
    val skipLabel = shown?.uiText?.asStringNull(com.lagradost.desktop.DesktopBootstrap.activity) ?: "Skip"
    SkipLayerContent(
        stateKey = s,
        visible = visible,
        pip = pip,
        hasStamp = stamp != null,
        isOpening = isOpening,
        skipLabel = if (shown != null) skipLabel else null,
        skipProgress = if (Appearance.autoSkipStamps && Appearance.autoSkipDelay5s) (5 - countdown) / 5f else null,
        onSkipStamp = { s.skipStamp() },
        hasNext = s.hasNext,
        durationMs = s.durationMs,
        positionMs = { s.positionMs },
        onNextEpisode = { s.nextEpisode() },
        onHoverChange = onHoverChange,
    )
}

@Composable
internal fun androidx.compose.foundation.layout.BoxScope.SkipLayerContent(
    stateKey: Any,
    visible: Boolean,
    pip: Boolean,
    hasStamp: Boolean,
    isOpening: Boolean,
    skipLabel: String?,
    skipProgress: Float?,
    onSkipStamp: () -> Unit,
    hasNext: Boolean,
    durationMs: Long,
    positionMs: () -> Long,
    onNextEpisode: () -> Unit,
    onCompose: (() -> Unit)? = null,
    onHoverChange: (Boolean) -> Unit = {},
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val skipHover = rememberInteraction()
    val nextHover = rememberInteraction()
    val skipHovered by skipHover.collectIsHoveredAsState()
    val nextHovered by nextHover.collectIsHoveredAsState()
    LaunchedEffect(skipHovered, nextHovered) { onHoverChange(skipHovered || nextHovered) }
    DisposableEffect(Unit) { onDispose { onHoverChange(false) } }
    val above = androidx.compose.animation.core.animateDpAsState(if (visible) 128.dp else 44.dp, glide(420))
    val enter = fadeIn(glide(300)) + androidx.compose.animation.slideInVertically(glide(460)) { it / 2 }
    val exit = fadeOut(tween(140)) + androidx.compose.animation.slideOutVertically(tween(160)) { it / 3 }
    AnimatedVisibility(
        hasStamp && !pip,
        Modifier.align(if (isOpening) Alignment.BottomStart else Alignment.BottomEnd)
            .padding(horizontal = 28.dp)
            .offset { androidx.compose.ui.unit.IntOffset(0, -above.value.roundToPx()) }
            .hoverable(skipHover)
            .consumeOverlayPointer(consumePress = false, consumeScroll = true),
        enter = enter, exit = exit,
    ) {
        if (skipLabel != null) {
            SkipPill(skipLabel, skipProgress, onSkipStamp)
        }
    }
    NextEpisodePrompt(
        stateKey = stateKey,
        pip = pip,
        hasNext = hasNext,
        durationMs = durationMs,
        hasStamp = hasStamp,
        positionMs = positionMs,
        onNextEpisode = onNextEpisode,
        enter = enter,
        exit = exit,
        modifier = Modifier.align(Alignment.BottomEnd)
            .padding(end = 28.dp)
            .offset { androidx.compose.ui.unit.IntOffset(0, -above.value.roundToPx()) }
            .hoverable(nextHover)
            .consumeOverlayPointer(consumePress = false, consumeScroll = true),
    )
}

/**
 * Leaf composable that watches playback state only while translated on-screen text is showing,
 * so 4 Hz [PlayerSession.positionMs] ticks never recompose [PlayerContent].
 */
@Composable
private fun ScreenTextDismissEffect(s: PlayerSession) {
    ScreenTextDismissEffect(
        showsPause = { s.showsPause },
        positionMs = { s.positionMs },
    )
}

@Composable
internal fun ScreenTextDismissEffect(
    showsPause: () -> Boolean,
    positionMs: () -> Long,
    screenTextState: () -> com.lagradost.desktop.player.ScreenText.State = { com.lagradost.desktop.player.ScreenText.state },
    onClear: () -> Unit = { com.lagradost.desktop.player.ScreenText.clear() },
) {
    val shownText = screenTextState() as? com.lagradost.desktop.player.ScreenText.State.Showing ?: return
    LaunchedEffect(shownText) {
        snapshotFlow { showsPause() to positionMs() }.collect { (playing, pos) ->
            if (playing || Math.abs(pos - shownText.atMs) > 1500) {
                onClear()
            }
        }
    }
}

/**
 * Leaf composable for the next-episode countdown pill. Short-circuits before reading [PlayerSession.positionMs]
 * when ineligible, and gates visibility with [derivedStateOf] so 4 Hz ticks outside the final 25 s never recompose [SkipLayer].
 */
@Composable
internal fun NextEpisodePrompt(
    stateKey: Any,
    pip: Boolean,
    hasNext: Boolean,
    durationMs: Long,
    hasStamp: Boolean,
    positionMs: () -> Long,
    onNextEpisode: () -> Unit,
    enter: androidx.compose.animation.EnterTransition = fadeIn(glide(300)) + androidx.compose.animation.slideInVertically(glide(460)) { it / 2 },
    exit: androidx.compose.animation.ExitTransition = fadeOut(tween(140)) + androidx.compose.animation.slideOutVertically(tween(160)) { it / 3 },
    modifier: Modifier = Modifier,
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    if (pip || !hasNext || durationMs <= 0L || hasStamp) return
    val showNext by remember(stateKey, durationMs) {
        derivedStateOf { showNextPrompt(durationMs, positionMs()) }
    }
    AnimatedVisibility(showNext, modifier, enter = enter, exit = exit) {
        val sec by remember(stateKey, durationMs) {
            derivedStateOf { (((durationMs - positionMs()) / 1000L) + 1L).toInt().coerceIn(1, 25) }
        }
        SkipPill("Next episode in $sec s", (1f - sec / 25f).coerceIn(0f, 1f), onNextEpisode)
    }
}

internal fun showNextPrompt(durationMs: Long, positionMs: Long) =
    durationMs > 0 && durationMs - positionMs in 1..25_000

internal enum class EnterPromptAction { SkipStamp, NextEpisode }

internal fun enterPromptAction(
    hasStamp: Boolean,
    hasNext: Boolean,
    durationMs: Long,
    positionMs: Long,
    pip: Boolean,
    overlayOpen: Boolean,
    keyboardNav: Boolean,
    rootFocused: Boolean,
    controlsVisible: Boolean,
): EnterPromptAction? {
    if (pip || overlayOpen) return null
    if (keyboardNav && !rootFocused && controlsVisible) return null
    return when {
        hasStamp -> EnterPromptAction.SkipStamp
        hasNext && showNextPrompt(durationMs, positionMs) -> EnterPromptAction.NextEpisode
        else -> null
    }
}

/**
 * Picture in picture: the picture is the whole window. Press and drag anywhere on it to move the window (it sticks to the edges of the screen),
 * drag its edges or corners to resize it (it keeps the video's shape); a click plays or pauses, a double click goes back to the app. The title,
 * back to the app and close buttons, play and the progress show while the pointer is moving over it.
 */
@Composable
private fun PipControls(s: PlayerSession, visible: Boolean, taps: Modifier) {
    val bar = com.lagradost.desktop.platform.WinChrome.PIP_STRIP_DP.dp
    // the window is moved from here, not by the frame window: over the video of the native player the frame never sees the pointer
    val drag = Modifier.pointerInput(Unit) {
        detectDragGestures(
            onDragStart = { },
            onDragEnd = { com.lagradost.desktop.platform.WinChrome.pipDragEnd() },
            onDragCancel = { com.lagradost.desktop.platform.WinChrome.pipDragEnd() },
        ) { change, _ ->
            change.consume()
            com.lagradost.desktop.platform.WinChrome.pipDragMove()
        }
    }
    Box(Modifier.fillMaxSize()) {
        // Background layer handles PiP clicks/drag behind buttons and resize grips so clicking a grip or bar never toggles play/pause
        Box(Modifier.fillMaxSize().then(taps).then(drag))
        PipControlsOverlay(
            stateKey = s,
            visible = visible,
            titleText = listOfNotNull(s.title, s.episodeLabel).joinToString(" · "),
            showsPause = s.showsPause,
            positionMs = { s.positionMs },
            durationMs = { s.durationMs },
            bar = bar,
            onBackToApp = { s.setPip(false) },
            onClose = { Navigator.back() },
            onSeekBy = { s.seekBy(it) },
            onTogglePlay = { s.togglePlay() },
        )
        // the grips: the edges and corners resize the window (always there, drawn by the pointer's shape only)
        val edge = 6.dp
        val corner = 16.dp
        PipGrip(3, Alignment.TopCenter, Modifier.fillMaxWidth().height(edge), java.awt.Cursor.N_RESIZE_CURSOR)
        PipGrip(6, Alignment.BottomCenter, Modifier.fillMaxWidth().height(edge), java.awt.Cursor.S_RESIZE_CURSOR)
        PipGrip(1, Alignment.CenterStart, Modifier.fillMaxHeight().width(edge), java.awt.Cursor.W_RESIZE_CURSOR)
        PipGrip(2, Alignment.CenterEnd, Modifier.fillMaxHeight().width(edge), java.awt.Cursor.E_RESIZE_CURSOR)
        PipGrip(4, Alignment.TopStart, Modifier.size(corner), java.awt.Cursor.NW_RESIZE_CURSOR)
        PipGrip(5, Alignment.TopEnd, Modifier.size(corner), java.awt.Cursor.NE_RESIZE_CURSOR)
        PipGrip(7, Alignment.BottomStart, Modifier.size(corner), java.awt.Cursor.SW_RESIZE_CURSOR)
        PipGrip(8, Alignment.BottomEnd, Modifier.size(corner), java.awt.Cursor.SE_RESIZE_CURSOR)
    }
}

@Composable
internal fun PipControlsOverlay(
    stateKey: Any,
    visible: Boolean,
    titleText: String,
    showsPause: Boolean,
    positionMs: () -> Long,
    durationMs: () -> Long,
    bar: Dp = com.lagradost.desktop.platform.WinChrome.PIP_STRIP_DP.dp,
    onBackToApp: () -> Unit = {},
    onClose: () -> Unit = {},
    onSeekBy: (Long) -> Unit = {},
    onTogglePlay: () -> Unit = {},
    onHeaderCompose: (() -> Unit)? = null,
    onTransportCompose: (() -> Unit)? = null,
    onProgressCompose: (() -> Unit)? = null,
    onProgressDraw: (() -> Unit)? = null,
    onTimeCompose: (() -> Unit)? = null,
) {
    AnimatedVisibility(visible, Modifier.fillMaxSize(), enter = fadeIn(tween(120)), exit = fadeOut(tween(250))) {
        Box(Modifier.fillMaxSize()) {
            PipHeaderBar(titleText, bar, onBackToApp, onClose, Modifier.align(Alignment.TopStart), onHeaderCompose)
            PipTransportRow(showsPause, onSeekBy, onTogglePlay, Modifier.align(Alignment.Center), onTransportCompose)
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(PipBottomScrim).padding(horizontal = 12.dp, vertical = 6.dp)) {
                PipProgressBar(positionMs, durationMs, Modifier.fillMaxWidth(), onProgressCompose, onProgressDraw)
                PipTimeText(stateKey, positionMs, durationMs, onTimeCompose)
            }
        }
    }
}

@Composable
private fun PipHeaderBar(
    titleText: String,
    bar: Dp,
    onBackToApp: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    Row(
        modifier.fillMaxWidth().height(bar + 10.dp)
            .background(PipTopScrim).padding(start = 12.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FText(titleText, Modifier.weight(1f), style = Fluent.type.caption, color = Color(0xE6FFFFFF), maxLines = 1)
        IconButton(Icons.BackToWindow, onBackToApp, tooltip = "Back to the app (Esc)", size = bar, iconSize = 13.dp, tint = Color.White)
        IconButton(Icons.Close, onClose, tooltip = "Close", size = bar, iconSize = 13.dp, tint = Color.White)
    }
}

@Composable
private fun PipTransportRow(
    showsPause: Boolean,
    onSeekBy: (Long) -> Unit,
    onTogglePlay: () -> Unit,
    modifier: Modifier = Modifier,
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    // back 10 s, play / pause, forward 10 s
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        PipSeek(back = true) { onSeekBy(-10_000) }
        Box(Modifier.size(52.dp).background(Color(0x99000000), CircleShape), contentAlignment = Alignment.Center) {
            IconButton(if (showsPause) Icons.Pause else Icons.Play, onTogglePlay, size = 52.dp, iconSize = 22.dp, tint = Color.White)
        }
        PipSeek(back = false) { onSeekBy(10_000) }
    }
}

@Composable
private fun PipProgressBar(
    positionMs: () -> Long,
    durationMs: () -> Long,
    modifier: Modifier = Modifier,
    onCompose: (() -> Unit)? = null,
    onDraw: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val c = Fluent.colors
    val trackColor = c.strokeStrong.copy(alpha = 0.25f)
    val fillColor = c.accent
    val height = 3.dp
    val shape = RoundedCornerShape(height)
    Box(
        modifier.fillMaxWidth().height(height).clip(shape).drawBehind {
            if (onDraw != null) onDraw()
            val duration = durationMs().coerceAtLeast(1L)
            val progress = (positionMs().toFloat() / duration).coerceIn(0f, 1f)
            val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f, size.height / 2f)
            drawRoundRect(trackColor, cornerRadius = radius)
            val fillWidth = size.width * progress
            if (fillWidth > 0f) {
                drawRoundRect(fillColor, size = Size(fillWidth, size.height), cornerRadius = radius)
            }
        },
    )
}

@Composable
private fun PipTimeText(
    stateKey: Any,
    positionMs: () -> Long,
    durationMs: () -> Long,
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val text by remember(stateKey) {
        derivedStateOf {
            val posSec = (positionMs() / 1000L).coerceAtLeast(0L)
            val durSec = (durationMs() / 1000L).coerceAtLeast(0L)
            "${fmt(posSec * 1000L)} / ${fmt(durSec * 1000L)}"
        }
    }
    FText(text, style = Fluent.type.caption, color = Color(0xCCFFFFFF), maxLines = 1)
}

@Composable
private fun PipSeek(back: Boolean, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    com.lagradost.desktop.ui.fluent.Tooltip(if (back) "Back 10 s (J)" else "Forward 10 s (L)") {
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(if (hovered) Color(0xCC000000) else Color(0x99000000), CircleShape)
                .fluentClickable(source, true, CircleShape, Role.Button, onClick),
            contentAlignment = Alignment.Center,
        ) { SeekGlyph(back, 10, 24.dp) }
    }
}

/** One grip of the small window: [edge] numbers as WMSZ_* (left 1, right 2, top 3, topleft 4, topright 5, bottom 6, bottomleft 7, bottomright 8) */
@Composable
private fun BoxScope.PipGrip(edge: Int, at: Alignment, size: Modifier, cursor: Int) {
    val chrome = com.lagradost.desktop.platform.WinChrome
    Box(
        Modifier.align(at).then(size)
            .pointerHoverIcon(PointerIcon(java.awt.Cursor.getPredefinedCursor(cursor)))
            .consumeOverlayPointer()
            .pointerInput(edge) {
                detectDragGestures(
                    onDragStart = { chrome.pipResizeBegin(edge) },
                    onDragEnd = { chrome.pipResizeEnd() },
                    onDragCancel = { chrome.pipResizeEnd() },
                ) { change, _ ->
                    change.consume()
                    chrome.pipResizeMove()
                }
            },
    )
}

// ------------------------------------------------------------------------------------------------

@Composable
private fun VideoSurface(s: PlayerSession, modifier: Modifier) {
    val surface = s.surface
    // a very large window is rendered smaller than it is and enlarged here (see MpvSurfaceView.scaledDrawing)
    surface.scaledDrawing = true
    // (the governor switches it off for a PC that can not keep up, see PlaybackGovernor)
    val smooth = com.lagradost.desktop.ui.fluent.Appearance.smoothMotionOn && surface.smoothAllowed
    surface.smoothMotion = smooth
    // smooth motion: while a video whose frame rate does not divide the screen's plays, the picture is drawn on every refresh (a mix of the two frames
    // around it, see MpvSurfaceView.pick); otherwise it is drawn when a frame arrives
    // a minimised window shows nothing: frames are not drawn then (the video kept being drawn 24 times a second into the minimised window, as much
    // CPU as on screen: 186 ms a second while somebody only listens)
    val minimized = com.lagradost.desktop.ui.DesktopUiHost.windowState?.isMinimized == true
    LaunchedEffect(surface, minimized) {
        surface.offScreen = minimized
        if (!minimized) surface.requestRender()
    }
    val everyRefresh = smooth && surface.blendUseful && s.status == CSPlayerLoading.IsPlaying && !minimized
    LaunchedEffect(surface, everyRefresh) {
        if (!everyRefresh) return@LaunchedEffect
        while (true) {
            androidx.compose.runtime.withFrameNanos { }
            surface.drawTick.intValue++
        }
    }
    val drawCache = remember { VideoDrawCache() }
    androidx.compose.runtime.DisposableEffect(drawCache) {
        onDispose { drawCache.close() }
    }
    Box(
        modifier
            .onSizeChanged { surface.setRenderSize(it.width, it.height) }
            .drawBehind {
                val version = surface.frameVersion.intValue
                val image = surface.frame ?: return@drawBehind
                surface.present.drawn(version)
                var mixed: org.jetbrains.skia.Image? = null
                var first = image
                var alpha = 0f
                if (everyRefresh) {
                    surface.drawTick.intValue
                    val grid = surface.present.grid
                    // the refresh this draw ends up in: the next one after it (the draw is handed to the window a few milliseconds from now)
                    val show = grid?.refreshAtOrAfter(System.nanoTime() + 3_000_000L) ?: 0L
                    if (grid != null && show != 0L) {
                        val pick = surface.pick(show, grid.periodNs)
                        pick.first?.let { first = it }
                        mixed = pick.second
                        alpha = pick.alpha
                    }
                }
                val qualityCapPixels = surface.qualityCapPixels
                drawVideoImage(first, 1f, drawCache, secondary = false, qualityCapPixels = qualityCapPixels)
                val second = when (blendDebug) {
                    "off" -> null
                    "alpha1" -> mixed?.let { it to 1f }
                    else -> mixed?.let { it to alpha }
                }
                if (second != null) {
                    drawVideoImage(second.first, second.second, drawCache, secondary = true, qualityCapPixels = qualityCapPixels)
                } else {
                    drawCache.clearSecondary()
                }
            },
    )
}

/** Dev: "off" draws no second frame, "alpha1" draws it fully, anything else is the normal mix (set with /look?blend=) */
@Volatile var blendDebug = ""

internal fun videoSamplingMode(
    imageWidth: Int,
    imageHeight: Int,
    dstWidth: Int,
    dstHeight: Int,
    lightMode: Boolean = com.lagradost.desktop.ui.fluent.Appearance.light,
    gpuVideoAllowed: Boolean = com.lagradost.desktop.platform.Graphics.gpuVideoAllowed,
    qualityCapPixels: Long = 0L,
): org.jetbrains.skia.SamplingMode {
    if (imageWidth == dstWidth && imageHeight == dstHeight) {
        return org.jetbrains.skia.SamplingMode.DEFAULT
    }
    return if (lightMode || !gpuVideoAllowed || qualityCapPixels > 0L) {
        org.jetbrains.skia.SamplingMode.LINEAR
    } else {
        org.jetbrains.skia.SamplingMode.CATMULL_ROM
    }
}

internal class VideoDrawCache : AutoCloseable {
    val paint: org.jetbrains.skia.Paint = org.jetbrains.skia.Paint()

    private var rectW = Float.NaN
    private var rectH = Float.NaN
    private var cachedRect: org.jetbrains.skia.Rect = org.jetbrains.skia.Rect.makeWH(0f, 0f)

    private var matrixSx = Float.NaN
    private var matrixSy = Float.NaN
    private var cachedMatrix: org.jetbrains.skia.Matrix33 = org.jetbrains.skia.Matrix33.IDENTITY

    private class ShaderSlot {
        var image: org.jetbrains.skia.Image? = null
        var samplingMode: org.jetbrains.skia.SamplingMode? = null
        var scaleX: Float = Float.NaN
        var scaleY: Float = Float.NaN
        var shader: org.jetbrains.skia.Shader? = null

        fun obtain(
            image: org.jetbrains.skia.Image,
            samplingMode: org.jetbrains.skia.SamplingMode,
            scaleX: Float,
            scaleY: Float,
            matrix: org.jetbrains.skia.Matrix33,
        ): org.jetbrains.skia.Shader {
            val existing = shader
            if (existing != null && !existing.isClosed &&
                this.image === image &&
                this.samplingMode == samplingMode &&
                this.scaleX == scaleX &&
                this.scaleY == scaleY
            ) {
                return existing
            }
            clear()
            val created = image.makeShader(
                org.jetbrains.skia.FilterTileMode.CLAMP,
                org.jetbrains.skia.FilterTileMode.CLAMP,
                samplingMode,
                matrix,
            )
            this.image = image
            this.samplingMode = samplingMode
            this.scaleX = scaleX
            this.scaleY = scaleY
            this.shader = created
            return created
        }

        fun clear() {
            shader?.let { if (!it.isClosed) it.close() }
            shader = null
            image = null
            samplingMode = null
            scaleX = Float.NaN
            scaleY = Float.NaN
        }
    }

    private val primary = ShaderSlot()
    private val secondary = ShaderSlot()

    fun dstRect(width: Float, height: Float): org.jetbrains.skia.Rect {
        if (width != rectW || height != rectH) {
            cachedRect = org.jetbrains.skia.Rect.makeWH(width, height)
            rectW = width
            rectH = height
        }
        return cachedRect
    }

    fun scaleMatrix(sx: Float, sy: Float): org.jetbrains.skia.Matrix33 {
        if (sx != matrixSx || sy != matrixSy) {
            cachedMatrix = org.jetbrains.skia.Matrix33.makeScale(sx, sy)
            matrixSx = sx
            matrixSy = sy
        }
        return cachedMatrix
    }

    fun shaderFor(
        image: org.jetbrains.skia.Image,
        samplingMode: org.jetbrains.skia.SamplingMode,
        scaleX: Float,
        scaleY: Float,
        secondary: Boolean = false,
    ): org.jetbrains.skia.Shader {
        val matrix = scaleMatrix(scaleX, scaleY)
        val slot = if (secondary) this.secondary else this.primary
        return slot.obtain(image, samplingMode, scaleX, scaleY, matrix)
    }

    fun clearSlot(secondary: Boolean) {
        if (secondary) this.secondary.clear() else this.primary.clear()
    }

    fun clearSecondary() {
        secondary.clear()
    }

    override fun close() {
        if (!paint.isClosed) {
            paint.shader = null
        }
        primary.clear()
        secondary.clear()
        if (!paint.isClosed) {
            paint.close()
        }
    }
}

/** One video frame over the whole of the draw area; [alpha] below 1 lays it over what is already drawn (the mix of two frames) */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawVideoImage(
    image: org.jetbrains.skia.Image,
    alpha: Float,
    cache: VideoDrawCache,
    secondary: Boolean = false,
    qualityCapPixels: Long = 0L,
) {
    val dstW = size.width.roundToInt()
    val dstH = size.height.roundToInt()
    val dstRect = cache.dstRect(size.width, size.height)
    if (alpha >= 1f && image.width == dstW && image.height == dstH) {
        cache.clearSlot(secondary)
        drawIntoCanvas { c -> c.nativeCanvas.drawImageRect(image, dstRect) }
        return
    }
    // a mix, or rendered smaller than the view (enlarged by the graphics card with a smooth filter): a shader, because the image overloads
    // with a sampling mode or a paint draw nothing in a layer
    // shaders are cached strictly by active Image identity and closed immediately when swapped or disposed so frame memory never accumulates
    val sampling = videoSamplingMode(
        imageWidth = image.width,
        imageHeight = image.height,
        dstWidth = dstW,
        dstHeight = dstH,
        qualityCapPixels = qualityCapPixels,
    )
    val sx = size.width / image.width
    val sy = size.height / image.height
    val shader = cache.shaderFor(
        image = image,
        samplingMode = sampling,
        scaleX = sx,
        scaleY = sy,
        secondary = secondary,
    )
    drawIntoCanvas { c ->
        val paint = cache.paint
        paint.shader = shader
        paint.setAlphaf(alpha)
        c.nativeCanvas.drawRect(dstRect, paint)
        paint.shader = null
    }
}

/**
 * The picture behind the loading and failure screens: the episode's still or the title's backdrop full bleed and dark (only a poster is blurred:
 * a tall picture stretched over a wide window would be a smear), shaded in the middle where the words are.
 */
@Composable
internal fun ScreenArt(
    s: PlayerSession,
    response: com.lagradost.cloudstream3.LoadResponse?,
    appear: () -> Float,
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val headers = response?.posterHeaders
    // a still that must be enlarged a lot to cover the window (Netflix sends 150-200 px stills, and its tall poster as the backdrop) was a blocky close-up:
    // TMDB's wide picture of the title is shown instead, or the still blurred like a poster; it stays unseen until its size is known
    var place by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val tmdbWide by androidx.compose.runtime.produceState<String?>(null, response?.url) {
        if (response != null && com.lagradost.desktop.tmdb.Tmdb.enabled) value = runCatching {
            com.lagradost.desktop.tmdb.Tmdb.info(response.name, response.year, response.type?.isMovieType() == true, response.syncData.values)
        }.getOrNull()?.backdrop
    }
    Box(Modifier.fillMaxSize().onSizeChanged { place = it }.graphicsLayer { alpha = appear() }) {
        val still = s.episodePoster ?: response?.backgroundPosterUrl?.takeIf { it.isNotBlank() && it != response.posterUrl }
        var stillSize by remember(still) { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
        val known = stillSize.width > 0 && stillSize.height > 0
        // a tall picture (a poster) is cropped to a close-up across a wide window whatever its size
        val soft = known && (stillSize.height > stillSize.width || maxOf(place.width.toFloat() / stillSize.width, place.height.toFloat() / stillSize.height) > 1.8f)
        if (still != null) RemoteImage(still, headers, null, Modifier.fillMaxSize(), ContentScale.Crop, alpha = if (known && !soft) 0.6f else 0f,
            onSize = { w, h -> stillSize = androidx.compose.ui.unit.IntSize(w, h) }, inexact = true)
        val wideArt = tmdbWide
        if ((still == null || soft) && wideArt != null) RemoteImage(wideArt, null, null, Modifier.fillMaxSize(), ContentScale.Crop, alpha = 0.6f)
        else if (still == null || soft) (if (soft) still else response?.posterUrl)?.let { com.lagradost.desktop.ui.components.SoftImage(it, headers, Modifier.fillMaxSize(), alpha = 0.34f) }
        Box(
            Modifier.fillMaxSize().drawWithCache {
                val radial = Brush.radialGradient(
                    0f to Color(0xB3000000),
                    1f to Color.Transparent,
                    center = Offset(size.width / 2f, size.height / 2f),
                    radius = (size.maxDimension * 0.6f).coerceAtLeast(1f),
                )
                val vertical = Brush.verticalGradient(0.6f to Color.Transparent, 1f to Color(0x99000000))
                onDrawBehind {
                    drawRect(Color(0x66000000))
                    drawRect(radial)
                    drawRect(vertical)
                }
            },
        )
    }
}

/**
 * Two blocks one under the other, the first ending at a fixed height of the room (56 %), the second starting under it: neither moves when the other
 * grows or shrinks. In a room too low for that they are stacked in the middle as a column would.
 */
@Composable
private fun SteadySplit(modifier: Modifier, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content, modifier) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val upper = measurables[0].measure(loose)
        val lower = measurables[1].measure(loose)
        val gap = 12.dp.roundToPx()
        val width = maxOf(upper.width, lower.width).coerceIn(constraints.minWidth, constraints.maxWidth)
        val both = upper.height + gap + lower.height
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else both
        layout(width, height) {
            val split = (height * 0.56f).toInt()
            // room for the longest lower part there is (five rows and the buttons) is not asked for: what is there has to fit
            val steady = upper.height <= split && split + gap + lower.height <= height
            val top = if (steady) split - upper.height else ((height - both) / 2).coerceAtLeast(0)
            upper.place((width - upper.width) / 2, top)
            lower.place((width - lower.width) / 2, top + upper.height + gap)
        }
    }
}

@Composable
internal fun LoadingOverlay(
    s: PlayerSession,
    onCompose: (() -> Unit)? = null,
    onArtCompose: (() -> Unit)? = null,
    listOpen: Boolean? = null,
    onListOpenChange: ((Boolean) -> Unit)? = null,
    onSearchOpen: (Boolean) -> Unit = {},
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    var localListOpen by remember { mutableStateOf(false) }
    val showList = listOpen ?: localListOpen
    fun setShowList(v: Boolean) {
        if (onListOpenChange != null) onListOpenChange(v) else localListOpen = v
    }
    // what the title looks like: the extension's own artwork, TMDB's logo when it sent none (the same lookup the pause screen does)
    val response = remember(s.title, s.episodeVersion) { s.titleResponse }
    val headers = response?.posterHeaders
    val logoState = rememberTitleLogoState(response)
    val logo = logoState.url
    // the name in letters while the logo is asked for: only when the answer takes long
    var nameShown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(900); nameShown = true }
    val facts = remember(response) {
        listOfNotNull(
            response?.year?.toString(), response?.contentRating?.takeIf { it.isNotBlank() },
            response?.tags?.take(3)?.joinToString(" / ")?.takeIf { it.isNotBlank() },
        ).joinToString("   ·   ")
    }
    // the screen settles in instead of cutting from the page to a black plate
    // (one start time for both copies: the main window's and the controls window's, which takes over a moment later and must not start again from nothing)
    val appearMs = com.lagradost.desktop.ui.fluent.FluentMotion.ms(360)
    val appear = remember { androidx.compose.animation.core.Animatable(if (s.loadingAppearAt == 0L || appearMs <= 0) 0f else ((System.currentTimeMillis() - s.loadingAppearAt).toFloat() / appearMs).coerceIn(0f, 1f)) }
    LaunchedEffect(Unit) {
        if (s.loadingAppearAt == 0L) s.loadingAppearAt = System.currentTimeMillis()
        val left = (appearMs - (System.currentTimeMillis() - s.loadingAppearAt)).toInt().coerceAtLeast(0)
        if (left > 0) appear.animateTo(1f, tween(left, easing = androidx.compose.animation.core.FastOutSlowInEasing)) else appear.snapTo(1f)
    }
    // the last words stay while the screen fades out
    val lastText = remember { arrayOf("") }
    s.loadingText?.let { lastText[0] = it }
    // The loading overlay always sits on a dark player backdrop even in Light mode
    val darkColors = com.lagradost.desktop.ui.fluent.LocalFluentDarkColors.current ?: Fluent.colors
    androidx.compose.runtime.CompositionLocalProvider(com.lagradost.desktop.ui.fluent.LocalFluentColors provides darkColors) {
    Box(
        // the page colour of the theme, as every other page (a blue-grey gradient used to show here)
        Modifier.fillMaxSize().background(playerPageColor()).consumeOverlayPointer(),
    ) {
        ScreenArt(s, response, { appear.value }, onCompose = onArtCompose)
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val overlayWidth = maxWidth
        val split = overlayWidth >= 780.dp
        val splitPanelWidth = (overlayWidth * 0.44f).coerceIn(320.dp, 490.dp)
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
        // The title and the line keep their place whatever comes and goes under them (the source's name, the count, the countdown, the buttons): in one
        // centred column every row that appeared or left moved the whole screen up or down by half its height, several times while a video
        // started, which read as the screen shaking. The upper part ends at a fixed height of the screen; the rest hangs under it.
        SteadySplit(
            Modifier.widthIn(max = 640.dp).padding(horizontal = if (showList && split) 20.dp else 32.dp)
                .graphicsLayer { alpha = appear.value; translationY = (1f - appear.value) * 18.dp.toPx() },
        ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            // the logo's room is kept from the start (the name in letters is lower than the logo that replaces it), and the name is not put up
            // for the moment the logo is still being asked for: name, then logo, then the same again in the controls window was a flicker of its own
            com.lagradost.desktop.ui.fluent.TitleMark(logo, headers, s.title, 104.dp, 440.dp, Modifier.heightIn(min = 104.dp), centered = true) {
                if (Appearance.showRawTitles || logoState.answered || nameShown)
                FText(s.title, style = Fluent.type.titleLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Black, fontSize = 40.sp, lineHeight = 46.sp, shadow = androidx.compose.ui.graphics.Shadow(Color(0x99000000), Offset(0f, 2f), 16f)), color = Color.White, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center, translate = false)
            }
            s.episodeLabel?.let { FText(it, style = Fluent.type.bodyStrong.copy(fontSize = 17.sp), color = Color.White, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
            if (facts.isNotBlank()) FText(facts, style = Fluent.type.bodyStrong.copy(fontSize = 13.sp), color = Color(0xCCFFFFFF), maxLines = 1)
            Box(Modifier.height(8.dp))
            ProgressBar(null, Modifier.widthIn(max = 360.dp).fillMaxWidth(0.75f), height = 3.dp)
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            FText(s.loadingText ?: lastText[0], color = Color(0xCCFFFFFF), maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            // a torrent: who it is downloaded from and how far the first part is
            s.torrent?.let { t ->
                if (t.peers > 0 || t.speedBps > 0) FText("${t.peers} peers (${t.seeds} seeds)" + (if (t.speedBps > 0) "  ·  " + com.lagradost.desktop.torrent.TorrentConsent.speed(t.speedBps) else ""), style = Fluent.type.caption, color = Color(0xB3FFFFFF))
                if (t.percent in 1..99) ProgressBar(t.percent / 100f, Modifier.width(260.dp))
            }
            // which source is being started, and how far down the list it is
            if (s.startingSource) {
                s.sourceName?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { FText(it, color = Color(0xB3FFFFFF), maxLines = 1, translate = false) }
                s.sourcePosition?.let { FText(it, color = Color(0x99FFFFFF), style = Fluent.type.caption) }
                LoadingWaitLabel(s.sourceStartedAt)
            }
            val autoPlaying = s.autoPlayAt > 0L && s.canSkipLoading && !s.startingSource && !s.waitingForMoreSources
            // "Source 1 of 3" above already says how many there are: the count comes back when it has more to say (a countdown, still looking)
            val countSaid = s.startingSource && s.sourcePosition != null && !autoPlaying && !s.loadingMore
            if (s.linksFound > 0 && !countSaid) {
                LoadingSourcesCountLabel(s.linksFound, autoPlaying, s.autoPlayAt, s.loadingMore)
            }
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    // a source is starting: it can be skipped instead of waiting for it to give up
                    s.startingSource -> if (s.hasNextMirror) Button("Try next source", { s.skipStartingSource() }, kind = ButtonKind.Accent, icon = Icons.Next)
                    s.waitingForMoreSources -> Button("Stop looking", { s.skipLoading() }, icon = Icons.Refresh)
                    s.canSkipLoading -> Button("Play now", { s.skipLoading() }, kind = ButtonKind.Accent, icon = Icons.Play)
                }
                // the sources found so far, to pick one by hand without waiting (opening the list stops the countdown: the user is choosing)
                if (s.linksFound > 0) Button(if (showList) "Hide sources" else "Show sources", { val next = !showList; setShowList(next); if (next) s.holdAutoPlay() }, icon = Icons.Link)
                Button("Cancel", { Navigator.back() })
            }
        }
        }
        }
        if (showList && split) SourcesPanel(s, { setShowList(false) }, panelWidth = splitPanelWidth, modifier = Modifier.padding(end = 24.dp, top = 24.dp, bottom = 24.dp), onSearchOpen = onSearchOpen)
        }
        if (showList && !split) {
            Box(
                Modifier.fillMaxSize().background(Color(0xD9000000)).consumeOverlayPointer(),
                contentAlignment = Alignment.Center,
            ) {
                SourcesPanel(
                    s,
                    { setShowList(false) },
                    panelWidth = (overlayWidth - 32.dp).coerceIn(280.dp, 500.dp),
                    modifier = Modifier.padding(16.dp),
                    onSearchOpen = onSearchOpen,
                )
            }
        }
        }
    }
    }
}

@Composable
private fun LoadingWaitLabel(sourceStartedAt: Long) {
    var waited by remember(sourceStartedAt) { mutableStateOf(0) }
    LaunchedEffect(sourceStartedAt) {
        while (true) {
            waited = ((System.currentTimeMillis() - sourceStartedAt) / 1000).toInt()
            delay(1000)
        }
    }
    if (waited >= 6) FText("Waiting for the source… ${waited} s", color = Color(0x99FFFFFF), style = Fluent.type.caption)
}

@Composable
private fun LoadingSourcesCountLabel(linksFound: Int, autoPlaying: Boolean, autoPlayAt: Long, loadingMore: Boolean) {
    var autoPlayIn by remember(autoPlayAt) { mutableStateOf(0) }
    if (autoPlaying && autoPlayAt > 0L) {
        LaunchedEffect(autoPlayAt) {
            while (true) {
                autoPlayIn = ((autoPlayAt - System.currentTimeMillis() + 999) / 1000).toInt().coerceAtLeast(0)
                if (autoPlayIn <= 0) break
                delay(250)
            }
        }
    }
    FText(
        "$linksFound source${if (linksFound == 1) "" else "s"} found" + when {
            autoPlaying -> " · playing the best in $autoPlayIn s"
            loadingMore -> " · still looking"
            else -> ""
        },
        color = Color(0x99FFFFFF), style = Fluent.type.caption,
    )
}

@Composable
private fun BufferingRing(on: Boolean, modifier: Modifier) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(on) {
        if (on) { delay(300); show = true } else show = false
    }
    if (show) Box(modifier) { ProgressRing(size = 48.dp, color = Color.White) }
}

/** A round "paused" mark in the middle of the picture; a click resumes */
@Composable
private fun PausedBadge(s: PlayerSession, modifier: Modifier) {
    val appear = remember { androidx.compose.animation.core.Animatable(0.6f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, androidx.compose.animation.core.spring(0.5f, 420f)) }
    Box(
        modifier.size(88.dp).graphicsLayer { scaleX = appear.value; scaleY = appear.value; alpha = ((appear.value - 0.6f) / 0.4f).coerceIn(0f, 1f) }
            .clip(CircleShape).background(Color(0x73000000))
            .pointerInput(Unit) { detectTapGestures { s.play() } },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Play, size = 34.dp, tint = Color.White)
    }
}

@Composable
internal fun FailureOverlay(
    s: PlayerSession,
    onCompose: (() -> Unit)? = null,
    onArtCompose: (() -> Unit)? = null,
    listOpen: Boolean? = null,
    onListOpenChange: ((Boolean) -> Unit)? = null,
    onSearchOpen: (Boolean) -> Unit = {},
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    var localListOpen by remember { mutableStateOf(false) }
    val showList = listOpen ?: localListOpen
    fun setShowList(v: Boolean) {
        if (onListOpenChange != null) onListOpenChange(v) else localListOpen = v
    }
    // the same picture as the loading screen, so a failure is not a different, bare page
    val response = remember(s.title, s.episodeVersion) { s.titleResponse }
    val appear = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, tween(com.lagradost.desktop.ui.fluent.FluentMotion.ms(300), easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
    val darkColors = com.lagradost.desktop.ui.fluent.LocalFluentDarkColors.current ?: Fluent.colors
    androidx.compose.runtime.CompositionLocalProvider(com.lagradost.desktop.ui.fluent.LocalFluentColors provides darkColors) {
    Box(Modifier.fillMaxSize().background(playerPageColor()).consumeOverlayPointer()) {
        ScreenArt(s, response, { appear.value }, onCompose = onArtCompose)
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val overlayWidth = maxWidth
        val split = overlayWidth >= 780.dp
        val splitPanelWidth = (overlayWidth * 0.44f).coerceIn(320.dp, 490.dp)
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.widthIn(max = 640.dp).padding(horizontal = if (showList && split) 20.dp else 32.dp).graphicsLayer { alpha = appear.value; translationY = (1f - appear.value) * 14.dp.toPx() },
        ) {
            // Light mode's caution colour is a dark amber made for a light page: on the player's dark screen it is a bright one
            Box(Modifier.size(52.dp).background(Color(0x26FFFFFF), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Warning, size = 24.dp, tint = if (Fluent.colors.dark) Fluent.colors.caution else Color(0xFFFFB84D))
            }
            FText(s.title, style = Fluent.type.bodyStrong.copy(fontSize = 15.sp), color = Color(0xCCFFFFFF), maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center, translate = false)
            FText("This video could not be played", style = Fluent.type.titleLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, fontSize = 32.sp, lineHeight = 38.sp), color = Color.White, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            FText(s.failure ?: "", color = Color(0xCCFFFFFF), maxLines = 5, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (s.hasNextMirror) Button("Try next source", { s.nextMirror() }, kind = ButtonKind.Accent, icon = Icons.Next)
                Button("Reload sources", { s.reloadSources() }, icon = Icons.Refresh)
                if (s.linksFound > 0) Button(if (showList) "Hide sources" else "Show sources (${s.linksFound})", { val next = !showList; setShowList(next); if (next) s.holdAutoPlay() }, icon = Icons.Link)
                Button("Back", { Navigator.back() })
            }
        }
        }
        if (showList && split) SourcesPanel(s, { setShowList(false) }, panelWidth = splitPanelWidth, modifier = Modifier.padding(end = 24.dp, top = 24.dp, bottom = 24.dp), onSearchOpen = onSearchOpen)
        }
        if (showList && !split) {
            Box(
                Modifier.fillMaxSize().background(Color(0xD9000000)).consumeOverlayPointer(),
                contentAlignment = Alignment.Center,
            ) {
                SourcesPanel(
                    s,
                    { setShowList(false) },
                    panelWidth = (overlayWidth - 32.dp).coerceIn(280.dp, 500.dp),
                    modifier = Modifier.padding(16.dp),
                    onSearchOpen = onSearchOpen,
                )
            }
        }
        }
    }
    }
}

/** Split-screen sources panel shown beside the title artwork while loading or after a failure */
@Composable
internal fun SourcesPanel(
    s: PlayerSession,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    panelWidth: Dp? = null,
    onSearchOpen: (Boolean) -> Unit = {},
) {
    val itemsCount = remember(s.sourcesVersion) { s.sources().count { it.usable || it.current } }
    val shape = RoundedCornerShape(18.dp)
    val darkColors = com.lagradost.desktop.ui.fluent.LocalFluentDarkColors.current ?: Fluent.colors
    val rtlDir = if (com.lagradost.desktop.i18n.Tr.rtl) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
    androidx.compose.runtime.CompositionLocalProvider(
        com.lagradost.desktop.ui.fluent.LocalFluentColors provides darkColors,
        androidx.compose.ui.platform.LocalLayoutDirection provides rtlDir,
    ) {
    androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
        val resolvedWidth = panelWidth ?: (maxWidth * 0.44f).coerceIn(320.dp, 490.dp)
        val panelMaxHeight = (maxHeight - 16.dp).coerceIn(300.dp, 680.dp)
        Column(
            Modifier.width(resolvedWidth).heightIn(max = panelMaxHeight)
                .clip(shape).background(Color(0xF2121316), shape)
                .border(1.dp, PlayerSurfaceBorder, shape)
                .consumeOverlayPointer(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    FText("Sources", style = Fluent.type.subtitle, color = Color.White, maxLines = 1)
                    FText(
                        "$itemsCount found" + if (s.loadingMore) "  ·  still looking" else "",
                        style = Fluent.type.caption,
                        color = Color(0x99FFFFFF),
                        maxLines = 1,
                    )
                }
                IconButton(Icons.Refresh, { onClose(); s.reloadSources() }, tooltip = "Reload sources: look for them again", tint = Color.White)
                IconButton(Icons.Close, onClose, tooltip = "Close", tint = Color.White)
            }
            SourcesBrowser(
                s = s,
                showLiveStats = false,
                onCloseAfterPick = onClose,
                onSearchOpen = onSearchOpen,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
    }
}

// ------------------------------------------------------------------------------------------------

/**
 * The controls over the picture. Modern: a soft shade at the top (back, title, what plays) and one at the bottom with the seek
 * bar and the buttons right on the picture; Classic: the same in a solid full-width band. Both report where they are so the
 * 2 s auto-hide knows the pointer is on them.
 */
@Composable
private fun PlayerChrome(
    s: PlayerSession,
    fullscreen: Boolean,
    openMenu: (MenuPage) -> Unit,
    toggleEpisodes: () -> Unit,
    toggleFullscreen: () -> Unit,
    onTop: (Rect) -> Unit,
    onBottom: (Rect) -> Unit,
) {
    val modern = com.lagradost.desktop.ui.fluent.Appearance.playerStyle == com.lagradost.desktop.ui.fluent.PlayerStyle.Modern
    Box(Modifier.fillMaxSize()) {
        // as on Android the tracks button only exists when there is something to choose: more than one video or audio track
        // top: back, title, what plays
        Box(
            Modifier.align(Alignment.TopStart).fillMaxWidth()
                .background(if (modern) PlayerTopScrimModern else PlayerTopScrimClassic)
                .padding(start = 20.dp, end = 20.dp + com.lagradost.desktop.ui.shell.captionInset, top = 16.dp, bottom = 64.dp),
        ) {
            Row(Modifier.fillMaxWidth().consumeOverlayPointer().onGloballyPositioned { onTop(it.boundsInRoot()) }, verticalAlignment = Alignment.CenterVertically) {
                GlassIconButton(Icons.Back, "Back (Esc)", Modifier.noWindowDrag("playerBack"), size = com.lagradost.desktop.ui.fluent.BackMetrics.player) { Navigator.back() }
                Box(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    FText(s.title, style = Fluent.type.subtitle.copy(fontSize = 19.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = Color.White, maxLines = 1)
                    s.episodeLabel?.let { FText(it, color = Color(0xB3FFFFFF), maxLines = 1) }
                    // what plays: the source in use and its picture size, quietly, under the title
                    s.sourceName?.let { name ->
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            InfoChip(name.lineSequence().first())
                            s.resolution?.let { InfoChip(it) }
                            if (!s.live && !s.seekable) InfoChip(
                                com.lagradost.desktop.net.SourceSeekability.LABEL,
                                caution = true,
                                tooltip = com.lagradost.desktop.net.SourceSeekability.TOOLTIP,
                            )
                            if (s.loadingMore) FText("more sources loading…", style = Fluent.type.caption, color = Color(0x99FFFFFF), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
        // bottom: seek bar and buttons
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(if (modern) PlayerBottomScrimModern else PlayerBottomScrimClassic)
                .padding(top = if (modern) 110.dp else 0.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = if (modern) 0.dp else 10.dp, bottom = if (modern) 14.dp else 10.dp)
                    .consumeOverlayPointer()
                    .onGloballyPositioned { onBottom(it.boundsInRoot()) },
            ) {
                SeekRow(s)
                ControlRow(s, fullscreen, openMenu, toggleEpisodes, toggleFullscreen)
            }
        }
    }
}

/** Elapsed time, the seek bar and the length of the video (a live channel has only the bar) */
@Composable
private fun SeekRow(s: PlayerSession) {
    ClassicSeekRow(
        stateKey = s,
        live = s.live,
        liveWindowKnown = s.liveWindowKnown,
        positionMs = { s.positionMs },
        durationMs = { s.durationMs },
        liveElapsedMs = { s.liveElapsedMs },
        liveAtEdge = { s.liveAtEdge },
        liveLengthMs = { s.liveLengthMs },
        seekBar = { SeekBar(s) },
    )
}

@Composable
internal fun ClassicSeekRow(
    stateKey: Any,
    live: Boolean,
    liveWindowKnown: Boolean,
    positionMs: () -> Long,
    durationMs: () -> Long,
    liveElapsedMs: () -> Long = { 0L },
    liveAtEdge: () -> Boolean = { true },
    liveLengthMs: () -> Long = { 0L },
    showRemainingTime: () -> Boolean = { Appearance.showRemainingTime },
    onToggleRemaining: () -> Unit = {
        Appearance.showRemainingTime = !Appearance.showRemainingTime
        Appearance.save()
    },
    onRowCompose: (() -> Unit)? = null,
    onElapsedCompose: (() -> Unit)? = null,
    onRemainingCompose: (() -> Unit)? = null,
    seekBar: @Composable () -> Unit,
) {
    if (onRowCompose != null) androidx.compose.runtime.SideEffect(onRowCompose)
    val time = Fluent.type.bodyStrong.copy(fontFeatureSettings = "tnum")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (!live) ClassicElapsedTime(stateKey, positionMs, time, onElapsedCompose)
        // a live channel: how far into its window playback is (left) and how long the window is (right)
        else if (liveWindowKnown) ClassicLiveElapsedTime(stateKey, liveElapsedMs, time)
        Box(Modifier.weight(1f)) { seekBar() }
        if (live) {
            if (liveWindowKnown) ClassicLiveWindowTime(stateKey, liveAtEdge, liveLengthMs, time)
        } else {
            ClassicRemainingTime(stateKey, durationMs, positionMs, showRemainingTime, onToggleRemaining, time, onRemainingCompose)
        }
    }
}

@Composable
private fun ClassicElapsedTime(
    stateKey: Any,
    positionMs: () -> Long,
    style: androidx.compose.ui.text.TextStyle,
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val seconds by remember(stateKey) { derivedStateOf { (positionMs() / 1000L).coerceAtLeast(0L) } }
    FText(fmt(seconds * 1000L), Modifier.widthIn(min = 52.dp), style = style, color = Color.White, maxLines = 1, softWrap = false)
}

@Composable
private fun ClassicLiveElapsedTime(
    stateKey: Any,
    liveElapsedMs: () -> Long,
    style: androidx.compose.ui.text.TextStyle,
) {
    val seconds by remember(stateKey) { derivedStateOf { (liveElapsedMs() / 1000L).coerceAtLeast(0L) } }
    FText(fmt(seconds * 1000L), Modifier.widthIn(min = 52.dp), style = style, color = Color.White, maxLines = 1, softWrap = false)
}

@Composable
private fun ClassicLiveWindowTime(
    stateKey: Any,
    liveAtEdge: () -> Boolean,
    liveLengthMs: () -> Long,
    style: androidx.compose.ui.text.TextStyle,
) {
    if (liveAtEdge()) com.lagradost.desktop.ui.fluent.Tooltip("Live: the newest picture of the channel") {
        FText("LIVE", Modifier.widthIn(min = 54.dp), style = style.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), color = Color(0xFFFF6B6B), maxLines = 1, softWrap = false, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    } else com.lagradost.desktop.ui.fluent.Tooltip("How far back you can go (what the channel keeps)") {
        val seconds by remember(stateKey) { derivedStateOf { (liveLengthMs() / 1000L).coerceAtLeast(0L) } }
        FText(fmt(seconds * 1000L), Modifier.widthIn(min = 54.dp), style = style.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal), color = Color(0xB3FFFFFF), maxLines = 1, softWrap = false, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

@Composable
private fun ClassicRemainingTime(
    stateKey: Any,
    durationMs: () -> Long,
    positionMs: () -> Long,
    showRemainingTime: () -> Boolean,
    onToggleRemaining: () -> Unit,
    style: androidx.compose.ui.text.TextStyle,
    onCompose: (() -> Unit)? = null,
) {
    val showLeft = showRemainingTime()
    val text by remember(stateKey, showLeft) {
        derivedStateOf {
            if (showLeft) {
                val remainingSec = ((durationMs() - positionMs()).coerceAtLeast(0L)) / 1000L
                "-${fmt(remainingSec * 1000L)}"
            } else {
                fmt(durationMs())
            }
        }
    }
    val tooltip = if (showLeft) "Remaining time (click for total)" else "Total duration (click for remaining)"
    com.lagradost.desktop.ui.fluent.Tooltip(tooltip) {
        if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
        val shape = RoundedCornerShape(4.dp)
        FText(
            text,
            Modifier.widthIn(min = 54.dp)
                .clip(shape)
                .fluentClickable(rememberInteraction(), true, shape, Role.Button, onToggleRemaining),
            style = style.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal),
            color = Color(0xB3FFFFFF),
            maxLines = 1,
            softWrap = false,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}


/** A round see-through button for use on the picture */
@Composable
private fun GlassIconButton(glyph: String, tooltip: String, modifier: Modifier = Modifier, size: Dp = 40.dp, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val bg by androidx.compose.animation.animateColorAsState(if (hovered) Color(0x40FFFFFF) else Color(0x1FFFFFFF), com.lagradost.desktop.ui.fluent.FluentMotion.tweenStd(140))
    com.lagradost.desktop.ui.fluent.Tooltip(tooltip) {
        Box(
            modifier.size(size).clip(CircleShape).background(bg, CircleShape)
                .fluentClickable(source, true, CircleShape, Role.Button, onClick),
            contentAlignment = Alignment.Center,
        ) { Icon(glyph, size = 16.dp, tint = Color.White) }
    }
}

@Composable
private fun InfoChip(text: String, caution: Boolean = false, tooltip: String? = null) {
    val bg = if (caution) Fluent.colors.caution.copy(alpha = 0.16f) else Color(0x26FFFFFF)
    val fg = if (caution) Fluent.colors.caution else Color(0xE6FFFFFF)
    val chip = @Composable {
        Box(Modifier.background(bg, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 1.dp)) {
            FText(text, style = Fluent.type.caption, color = fg, maxLines = 1, softWrap = false)
        }
    }
    if (tooltip != null) Tooltip(tooltip) { chip() } else chip()
}

/**
 * Seek bar: thin at rest, thicker under the pointer with a glowing accent fill, the buffered part, skip markers and a time
 * bubble. For a live channel it spans the buffered window and its end is "live".
 */
@Composable
private fun SeekBar(s: PlayerSession) {
    ClassicSeekBar(
        live = { s.live },
        durationMs = { s.durationMs },
        barFraction = { s.barFraction },
        barBuffered = { s.barBuffered },
        stampRanges = { s.stampRanges() },
        chapterStarts = { s.chapterStarts() },
        abLoop = { s.abLoop },
        stampLabelAt = { ms -> s.stampLabelAt(ms) },
        barLabelAt = { f -> s.barLabelAt(f) },
        stillAt = { f -> s.seekThumbs?.frameAt(f) },
        stillCrop = { s.seekThumbs?.content() },
        pointerInputModifier = { width, onHoverX, dragFraction, onDragFraction ->
            Modifier.seekBarPointerInput(s, width, onHoverX, dragFraction, onDragFraction)
        },
    )
}

internal data class StillCropSpec(
    val srcOffset: androidx.compose.ui.unit.IntOffset,
    val srcSize: androidx.compose.ui.unit.IntSize,
    val aspectRatio: Float,
)

internal fun resolveClassicStillCrop(bitmapWidth: Int, bitmapHeight: Int, crop: IntArray?): StillCropSpec {
    val safeW = bitmapWidth.coerceAtLeast(1)
    val safeH = bitmapHeight.coerceAtLeast(1)
    val (ox, oy, sw, sh) = if (crop != null && crop.size >= 4) {
        val left = crop[0].coerceIn(0, safeW)
        val top = crop[1].coerceIn(0, safeH)
        val right = crop[2].coerceIn(0, safeW)
        val bottom = crop[3].coerceIn(0, safeH)
        val cw = right - left
        val ch = bottom - top
        if (cw > 0 && ch > 0) intArrayOf(left, top, cw, ch)
        else intArrayOf(0, 0, safeW, safeH)
    } else {
        intArrayOf(0, 0, safeW, safeH)
    }
    val aspect = (sw.toFloat() / sh.coerceAtLeast(1)).coerceIn(1.2f, 2.45f)
    return StillCropSpec(
        srcOffset = androidx.compose.ui.unit.IntOffset(ox, oy),
        srcSize = androidx.compose.ui.unit.IntSize(sw, sh),
        aspectRatio = aspect,
    )
}

internal fun touchScreenToClientFallback(
    screenX: Int,
    screenY: Int,
    windowOriginX: Int,
    windowOriginY: Int,
    insetLeft: Int,
    insetTop: Int,
    scaleX: Double,
    scaleY: Double,
): Offset {
    val sx = if (scaleX.isFinite() && scaleX > 0.0) scaleX else 1.0
    val sy = if (scaleY.isFinite() && scaleY > 0.0) scaleY else 1.0
    return Offset(
        (screenX - (windowOriginX + insetLeft) * sx).toFloat(),
        (screenY - (windowOriginY + insetTop) * sy).toFloat(),
    )
}

internal fun isTouchPointOnControls(
    local: Offset?,
    topBounds: Rect?,
    bottomBounds: Rect?,
): Boolean = local != null && (topBounds?.contains(local) == true || bottomBounds?.contains(local) == true)

private fun resolveTouchClientPoint(window: java.awt.Window?, sx: Int, sy: Int): Offset? {
    if (window == null) return null
    val handle = com.lagradost.desktop.platform.WinProbe.handleOf(window)
    com.lagradost.desktop.platform.WinProbe.screenToClient(handle, sx, sy)?.let {
        return Offset(it[0].toFloat(), it[1].toFloat())
    }
    val origin = runCatching { window.locationOnScreen }.getOrNull() ?: return null
    val insets = runCatching { window.insets }.getOrNull()
    val tx = runCatching { window.graphicsConfiguration?.defaultTransform }.getOrNull()
    return touchScreenToClientFallback(
        screenX = sx,
        screenY = sy,
        windowOriginX = origin.x,
        windowOriginY = origin.y,
        insetLeft = insets?.left ?: 0,
        insetTop = insets?.top ?: 0,
        scaleX = tx?.scaleX ?: 1.0,
        scaleY = tx?.scaleY ?: 1.0,
    )
}

@Composable
internal fun ClassicSeekBar(
    live: () -> Boolean,
    durationMs: () -> Long,
    barFraction: () -> Float,
    barBuffered: () -> Float,
    stampRanges: () -> List<Pair<Long, Long>> = { emptyList() },
    chapterStarts: () -> List<Long> = { emptyList() },
    abLoop: () -> com.lagradost.desktop.player.AbLoopState = { com.lagradost.desktop.player.AbLoopState() },
    stampLabelAt: (Long) -> String? = { null },
    barLabelAt: (Float) -> String = { "" },
    stillAt: (Float) -> androidx.compose.ui.graphics.ImageBitmap? = { null },
    stillCrop: () -> IntArray? = { null },
    pointerInputModifier: (
        width: () -> Float,
        onHoverX: (Float?) -> Unit,
        dragFraction: () -> Float?,
        onDragFraction: (Float?) -> Unit,
    ) -> Modifier = { _, _, _, _ -> Modifier },
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    var width by remember { mutableStateOf(1f) }
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    var hoverX by remember { mutableStateOf<Float?>(null) }
    val active = hovered || dragFraction != null
    val trackH = androidx.compose.animation.core.animateDpAsState(if (active) 7.dp else 4.dp, com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(160))
    val thumb = androidx.compose.animation.core.animateFloatAsState(if (active) 1f else 0f, com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(180))
    val accent = c.accent

    Box(
        Modifier
            .fillMaxWidth()
            .height(26.dp)
            .hoverable(source)
            .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
            .pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon.Hand)
            .then(pointerInputModifier({ width }, { hoverX = it }, { dragFraction }, { dragFraction = it }))
            .drawBehind {
                val isLive = live()
                val duration = durationMs().coerceAtLeast(1)
                val shown = dragFraction ?: barFraction()
                val buffered = barBuffered()
                val h = trackH.value.toPx()
                val y = (size.height - h) / 2
                val r = androidx.compose.ui.geometry.CornerRadius(h / 2, h / 2)
                drawRoundRect(Color(0x33FFFFFF), Offset(0f, y), Size(size.width, h), r)
                drawRoundRect(Color(0x4DFFFFFF), Offset(0f, y), Size(size.width * buffered, h), r)
                // skip markers (intro / outro)
                if (!isLive) for ((from, to) in stampRanges()) {
                    val a = (from.toFloat() / duration).coerceIn(0f, 1f) * size.width
                    val b = (to.toFloat() / duration).coerceIn(0f, 1f) * size.width
                    if (b > a) drawRect(Color(0xCCFFD54F), Offset(a, y), Size(b - a, h))
                }
                // the played part: a flat accent fill (no glow)
                drawRoundRect(accent, Offset(0f, y), Size(size.width * shown, h), r)
                // A–B repeat loop highlight
                if (!isLive && duration > 1L) {
                    val loop = abLoop()
                    val la = loop.aMs
                    val lb = loop.bMs
                    if (la != null && lb != null) {
                        val a = (la.toFloat() / duration).coerceIn(0f, 1f) * size.width
                        val b = (lb.toFloat() / duration).coerceIn(0f, 1f) * size.width
                        if (b > a) drawRect(Color(0xB338BDF8), Offset(a, y), Size(b - a, h))
                    } else if (la != null) {
                        val a = (la.toFloat() / duration).coerceIn(0f, 1f) * size.width
                        drawRect(Color(0xE638BDF8), Offset(a - 1.25.dp.toPx(), y - 2.dp.toPx()), Size(2.5.dp.toPx(), h + 4.dp.toPx()))
                    }
                }
                // embedded chapter dividers
                if (!isLive && duration > 1L) {
                    val ticks = chapterStarts()
                    if (ticks.isNotEmpty()) {
                        val tickW = 1.5.dp.toPx()
                        for (ms in ticks) {
                            val cx = (ms.toFloat() / duration).coerceIn(0f, 1f) * size.width
                            if (cx > tickW && cx < size.width - tickW) {
                                drawRect(Color(0x99000000), Offset(cx - tickW / 2f, y), Size(tickW, h))
                            }
                        }
                    }
                }
                hoverX?.let { hx -> if (!isLive) drawRect(Color(0x66FFFFFF), Offset(hx - 1f, y), Size(2f, h)) }
                val t = thumb.value
                if (t > 0f) {
                    val cx = size.width * shown
                    drawCircle(Color.White, 7.dp.toPx() * t, Offset(cx, size.height / 2))
                }
            },
    ) {
        hoverX?.let { x ->
            val isLive = live()
            val f = (x / width).coerceIn(0f, 1f)
            val stamp = if (isLive) null else stampLabelAt((f * durationMs()).toLong())
            val label = barLabelAt(f)
            // the still of the scene (SeekThumbs), when there is one
            val still = if (isLive) null else stillAt(f)
            val crop = if (still != null) stillCrop() else null
            val gap = 12.dp
            Box(
                Modifier.align(Alignment.TopStart).layout { measurable, _ ->
                    // measured without the bar's height as a limit (the bar is 26 dp, the bubble is taller and stands above it)
                    val p = measurable.measure(androidx.compose.ui.unit.Constraints())
                    layout(p.width, 0) {
                        val left = (x - p.width / 2f).coerceIn(0f, (width - p.width).coerceAtLeast(0f)).toInt()
                        p.place(left, -p.height - gap.roundToPx())
                    }
                },
            ) {
                Column(
                    Modifier.testTag("classic-seek-preview").background(PlayerSurface, RoundedCornerShape(com.lagradost.desktop.ui.fluent.FluentShapes.small)).padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (still != null) {
                        val spec = resolveClassicStillCrop(still.width, still.height, crop)
                        androidx.compose.foundation.Canvas(
                            Modifier.testTag("classic-seek-preview-still").width(144.dp).aspectRatio(spec.aspectRatio).clip(RoundedCornerShape(4.dp)),
                        ) {
                            drawImage(
                                still,
                                srcOffset = spec.srcOffset,
                                srcSize = spec.srcSize,
                                dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)),
                                filterQuality = androidx.compose.ui.graphics.FilterQuality.High,
                            )
                        }
                        Box(Modifier.height(4.dp))
                    }
                    if (stamp != null) FText(stamp, style = Fluent.type.caption, color = Color(0xFFFFD54F), maxLines = 1, softWrap = false)
                    FText(label, style = Fluent.type.bodyStrong, color = Color.White, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------

@Composable
private fun ControlRow(s: PlayerSession, fullscreen: Boolean, openMenu: (MenuPage) -> Unit, toggleEpisodes: () -> Unit, toggleFullscreen: () -> Unit) {
    val white = Color.White
    Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        PlayPauseButton(s)
        Box(Modifier.width(8.dp))
        if (s.hasPrev) IconButton(Icons.Previous, { s.prevEpisode() }, tooltip = "Previous episode (Ctrl+Left)", size = 40.dp, iconSize = 18.dp, tint = white)
        IconButton(Icons.Rewind, { s.seekBy(-10_000) }, tooltip = "Back 10 s (J)", size = 40.dp, iconSize = 20.dp, tint = white)
        IconButton(Icons.FastForward, { s.seekBy(10_000) }, tooltip = "Forward 10 s (L)", size = 40.dp, iconSize = 20.dp, tint = white)
        if (s.hasNext) IconButton(Icons.Next, { s.nextEpisode() }, tooltip = "Next episode (Ctrl+Right)", size = 40.dp, iconSize = 18.dp, tint = white)
        Box(Modifier.width(4.dp))
        VolumeControl(s)
        if (s.live) { Box(Modifier.width(12.dp)); LivePill(s) }
        Box(Modifier.weight(1f))
        if (s.speed != 1f) Box(Modifier.padding(end = 8.dp)) { InfoChip("${s.speed}×") }

        // one menu for every choice (PlayerMenu.kt): these open it at their page, the gear at the list of all settings
        IconButton(Icons.Subtitles, { openMenu(MenuPage.Subtitles) }, tooltip = "Subtitles (S: next)", size = 40.dp, iconSize = 18.dp, tint = white)
        IconButton(Icons.Link, { openMenu(MenuPage.Sources) }, tooltip = "Sources", size = 40.dp, iconSize = 18.dp, tint = white)
        IconButton(Icons.Settings, { openMenu(MenuPage.Root) }, tooltip = "Quality, audio, speed and more", size = 40.dp, iconSize = 18.dp, tint = white)
        IconButton(Icons.List, toggleEpisodes, tooltip = "Episodes (E)", size = 40.dp, iconSize = 18.dp, tint = white)
        IconButton(Icons.Pip, { s.togglePip() }, tooltip = "Picture in picture (I)", size = 40.dp, iconSize = 18.dp, tint = white)
        IconButton(if (fullscreen) Icons.ExitFullscreen else Icons.Fullscreen, toggleFullscreen, tooltip = if (fullscreen) "Exit full screen (F)" else "Full screen (F)", size = 40.dp, iconSize = 18.dp, tint = white)
    }
}

/** The main button: an accent disc that swaps its glyph with a little turn */
@Composable
private fun PlayPauseButton(s: PlayerSession) {
    val c = Fluent.colors
    val playing = s.status == CSPlayerLoading.IsPlaying
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(if (pressed) 0.92f else if (hovered) 1.06f else 1f, com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(140))
    com.lagradost.desktop.ui.fluent.Tooltip("Play / Pause (Space)") {
        Box(
            Modifier.size(42.dp).graphicsLayer { scaleX = scale; scaleY = scale }.clip(CircleShape).background(c.accentBrush(hovered, pressed), CircleShape)
                .fluentClickable(source, true, CircleShape, Role.Button) { s.togglePlay() },
            contentAlignment = Alignment.Center,
        ) {
            com.lagradost.desktop.ui.fluent.PlayPauseMorph(playing, 18.dp, c.onAccent)
        }
    }
}

/** Keep the volume slider visible while tabbing between mute and the slider. */
@Composable
internal fun VolumeControl(s: PlayerSession) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val open = hovered || dragging || (focused && InputMode.keyboard)
    val w by androidx.compose.animation.core.animateDpAsState(if (open) 108.dp else 0.dp, com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(180))
    Row(
        Modifier.hoverable(source)
            .onFocusChanged { focused = it.hasFocus }
            .focusGroup()
            .playerWheelVolume(key = s, enabled = { true }, onStep = { dir -> s.stepVolume(dir) }),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(if (s.muted || s.volume == 0) Icons.Mute else Icons.Volume, { s.toggleMute() }, tooltip = "Mute (M) · wheel: volume", size = 40.dp, iconSize = 18.dp, tint = Color.White)
        // Reveal a full-size control without remeasuring the slider and number at every animation step.
        Box(Modifier.width(w).clipToBounds().wrapContentWidth(Alignment.Start, unbounded = true)) {
            Row(Modifier.width(108.dp), verticalAlignment = Alignment.CenterVertically) {
                val value = if (s.muted) 0f else s.volume.toFloat()
                Slider(
                    value = value, onValueChange = { dragging = true; s.changeVolume(it.toInt()) },
                    valueRange = 0f..200f, onValueChangeFinished = { dragging = false },
                    modifier = Modifier.width(66.dp).iconLabel("Volume").semantics {
                        progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..200f)
                    },
                )
                FText("${s.volume}", style = Fluent.type.caption, color = Color(0xCCFFFFFF), modifier = Modifier.padding(start = 8.dp), maxLines = 1, softWrap = false)
            }
        }
    }
}

/** Live: a red dot and LIVE at the live point; behind it, how far, and a click goes back to live */
@Composable
internal fun LivePill(s: PlayerSession) {
    LivePill(
        stateKey = s,
        liveAtEdge = { s.liveAtEdge },
        liveBehindMs = { s.liveBehindMs },
        behindText = s::behindText,
        onGoLive = { s.goLive() },
    )
}

@Composable
internal fun LivePill(
    stateKey: Any,
    liveAtEdge: () -> Boolean,
    liveBehindMs: () -> Long,
    behindText: (Long) -> String = { ms -> if (ms < 60_000L) "${ms / 1000} s" else fmt(ms).removePrefix("0") },
    onGoLive: () -> Unit = {},
    isLight: () -> Boolean = { Appearance.light },
    motion: () -> com.lagradost.desktop.ui.fluent.Motion = { Appearance.motion },
    isMinimized: () -> Boolean = { com.lagradost.desktop.ui.DesktopUiHost.windowState?.isMinimized == true },
    onTooltip: ((String) -> Unit)? = null,
    onCompose: (() -> Unit)? = null,
    onPulseActive: ((Boolean) -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val atLive by remember(stateKey) { derivedStateOf { liveAtEdge() } }
    val behindSec by remember(stateKey, atLive) {
        derivedStateOf { if (atLive) 0L else (liveBehindMs() / 1000L).coerceAtLeast(0L) }
    }
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shouldPulse = atLive && !isLight() && motion() == com.lagradost.desktop.ui.fluent.Motion.Full && !isMinimized() &&
        com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current.continuousAnimationsActive
    if (onPulseActive != null) androidx.compose.runtime.SideEffect { onPulseActive(shouldPulse) }
    val pulseAlphaState = if (shouldPulse) {
        com.lagradost.desktop.ui.fluent.rememberPolicyInfiniteFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(tween(900), androidx.compose.animation.core.RepeatMode.Reverse),
            staticValue = 1f,
            label = "LivePillPulse",
        )
    } else {
        null
    }
    val shape = RoundedCornerShape(50)
    val behindLabel = if (atLive) "" else behindText(behindSec * 1000L)
    val tip = if (atLive) "Live: the newest picture of the channel" else "$behindLabel behind live. Click to go to the live picture (End)"
    if (onTooltip != null) androidx.compose.runtime.SideEffect { onTooltip(tip) }
    com.lagradost.desktop.ui.fluent.Tooltip(tip) {
        Row(
            Modifier.height(28.dp).clip(shape)
                .background(if (atLive) Color(0x33FF4040) else if (hovered) Color(0x40FFFFFF) else Color(0x26FFFFFF), shape)
                .fluentClickable(source, !atLive, shape, Role.Button, onGoLive)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).graphicsLayer { alpha = pulseAlphaState?.value ?: 1f }.background(if (atLive) Color(0xFFFF4545) else Color(0xFF9E9E9E), CircleShape))
            Box(Modifier.width(8.dp))
            FText(if (atLive) "LIVE" else "LIVE  −$behindLabel", style = Fluent.type.bodyStrong, color = Color.White, maxLines = 1, softWrap = false)
        }
    }
}

// ------------------------------------------------------------------------------------------------

@Composable
private fun EpisodesPanel(s: PlayerSession, onClose: () -> Unit) {
    val c = Fluent.colors
    val items by androidx.compose.runtime.produceState(emptyList<PlayerSession.EpisodeItem>(), s.episodeVersion) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { s.episodes() }
    }
    val listState = rememberLazyListState()
    // the list is one for every season (a long series has hundreds of episodes): a season at a time, the one that plays first, and a range of
    // 25 inside a season that is longer than 60 episodes
    val currentItem = remember(items) { items.firstOrNull { it.current } }
    val seasonNumbers = remember(items) { items.map { it.episode.season ?: 0 }.distinct().sorted() }
    var seasonPick by remember { mutableStateOf<Int?>(null) }
    var rangePick by remember { mutableStateOf<Int?>(null) }
    val season = (seasonPick ?: currentItem?.episode?.season ?: 0).takeIf { it in seasonNumbers } ?: seasonNumbers.firstOrNull() ?: 0
    val inSeason = remember(items, season) { items.filter { (it.episode.season ?: 0) == season } }
    val rangeSize = 25
    val ranges = remember(inSeason) { if (inSeason.size > 60) (0 until (inSeason.size + rangeSize - 1) / rangeSize).toList() else emptyList() }
    val currentInSeasonIdx = remember(inSeason) { inSeason.indexOfFirst { it.current } }
    val range = if (ranges.isEmpty()) 0 else (rangePick ?: currentInSeasonIdx.takeIf { it >= 0 }?.div(rangeSize) ?: 0).coerceIn(0, ranges.lastIndex)
    val shown = remember(inSeason, ranges, range) { if (ranges.isEmpty()) inSeason else inSeason.drop(range * rangeSize).take(rangeSize) }
    LaunchedEffect(items.isNotEmpty(), season, range) { shown.indexOfFirst { it.current }.takeIf { it >= 0 }?.let { listState.scrollToItem((it - 1).coerceAtLeast(0)) } ?: listState.scrollToItem(0) }
    // a card that floats at the right edge (it slides in, see the caller)
    val panelShape = RoundedCornerShape(18.dp)
    Column(
        Modifier.padding(top = if (com.lagradost.desktop.platform.WinChrome.windowedBar) 46.dp else 12.dp, end = 12.dp, bottom = 12.dp)
            .fillMaxHeight().width(392.dp).clip(panelShape).background(Color(0xFF161719), panelShape)
            .consumeOverlayPointer(),
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
            FText("Episodes", Modifier.weight(1f), style = Fluent.type.subtitle, color = Color.White)
            // the stills of the episodes ahead are blurred while spoilers are hidden: the list used to look as if its data was missing
            IconButton(
                if (Appearance.hideSpoilers) Icons.Hide else Icons.Eye,
                { Appearance.hideSpoilers = !Appearance.hideSpoilers; Appearance.save() },
                tooltip = if (Appearance.hideSpoilers) "Spoilers hidden: click to show the episodes ahead" else "Spoilers shown: click to hide the episodes ahead",
                tint = Color.White,
            )
            IconButton(Icons.Close, onClose, tooltip = "Close", tint = Color.White)
        }
        // the seasons, and the ranges of a long one, as rows of small pills
        if (seasonNumbers.size > 1) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            seasonNumbers.forEach { n -> PanelChip(if (n == 0) "Specials" else "Season $n", n == season) { seasonPick = n; rangePick = null } }
        }
        if (ranges.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ranges.forEach { r ->
                val first = inSeason[r * rangeSize].episode.episode
                val last = inSeason[(r * rangeSize + rangeSize - 1).coerceAtMost(inSeason.lastIndex)].episode.episode
                PanelChip("$first–$last", r == range) { rangePick = r }
            }
        }
        val currentIdx = remember(items) { items.indexOfFirst { it.current } }
        val firstUnwatched = remember(items) { items.indexOfFirst { it.fraction <= 0f && it.episode.videoWatchState != com.lagradost.cloudstream3.ui.result.VideoWatchState.Watched } }
        val uncoveredIds = remember { mutableStateListOf<Int>() }
        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().weight(1f).smoothWheel(listState)) {
            itemsIndexed(shown, key = { _, item -> "ep:${item.episode.id}:${item.index}" }) { _, item ->
                // the place in the whole list (the episodes ahead of the one that plays are the ones covered, whatever season is shown)
                val index = item.index
                val ep = item.episode
                val source = rememberInteraction()
                val hovered by source.collectIsHoveredAsState()
                val shape = RoundedCornerShape(6.dp)

                val isAfterCurrent = if (currentIdx >= 0) index > currentIdx else firstUnwatched >= 0 && index > firstUnwatched
                val isUnviewed = item.fraction <= 0f && ep.videoWatchState != com.lagradost.cloudstream3.ui.result.VideoWatchState.Watched
                val spoilerAhead = Appearance.hideSpoilers && isAfterCurrent && isUnviewed
                val isCovered = spoilerAhead && (ep.id !in uncoveredIds)

                Row(
                    Modifier.padding(horizontal = 8.dp, vertical = 2.dp).fillMaxWidth().clip(shape)
                        .background(if (item.current) Color(0x22FFFFFF) else if (hovered) Color(0x14FFFFFF) else Color.Transparent, shape)
                        .fluentClickable(source, true, shape, Role.Button) { s.playEpisode(item) }
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(Modifier.size(112.dp, 63.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x22FFFFFF))) {
                        // a still not reached yet: decoded tiny and stretched (looks blurred, costs nothing a frame), as on the title page; a blur filter was
                        // an offscreen layer per covered episode, redrawn every frame while the list is open over the video
                        if (isCovered) com.lagradost.desktop.ui.components.SoftImage(ep.poster, null, Modifier.fillMaxSize(), tiny = true)
                        else RemoteImage(ep.poster, null, null, Modifier.fillMaxSize(), ContentScale.Crop)
                        if (isCovered) {
                            Box(Modifier.fillMaxSize().background(Color(0x66000000)))
                            Box(
                                Modifier.align(Alignment.Center).clip(CircleShape).background(Color(0x99000000)).padding(6.dp)
                                    .fluentClickable(rememberInteraction(), true, CircleShape, Role.Button) { uncoveredIds.add(ep.id) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Eye, size = 14.dp, tint = Color.White)
                            }
                        }
                        if (item.current) Box(Modifier.fillMaxSize().background(Color(0x66000000)), contentAlignment = Alignment.Center) { Icon(Icons.Play, size = 20.dp, tint = Color.White) }
                        if (item.fraction > 0f) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth()) { ProgressBar(item.fraction, height = 3.dp) }
                    }
                    Column(Modifier.weight(1f)) {
                        FText(buildString {
                            if (ep.season != null) append("S${ep.season} · ")
                            append("Episode ${ep.episode}")
                        }, style = Fluent.type.caption, color = Color(0xCCFFFFFF), maxLines = 1)
                        // the title of a covered episode stays (Settings > Appearance > "Hide the titles as well" covers it too)
                        val title = if (isCovered && Appearance.hideSpoilerTitles) "Episode ${ep.episode}" else ep.name?.takeIf { it.isNotBlank() } ?: "Episode ${ep.episode}"
                        FText(title, style = Fluent.type.bodyStrong, color = Color.White, maxLines = 2)
                    }
                    // a spoiler that was shown can be covered again
                    if (spoilerAhead && !isCovered) IconButton(Icons.Hide, { uncoveredIds.remove(ep.id) }, tooltip = "Hide spoiler", size = 28.dp, iconSize = 14.dp, tint = Color(0xCCFFFFFF))
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------

private val SUBTITLE_SIGNS_REGEX = Regex("""signs?\s*(&|and|/|-)?\s*songs?|\bsigns?\b|\bsongs?\b|\bforced\b|\bs\s*&\s*s\b|typeset|\bfx\b""", RegexOption.IGNORE_CASE)

/** Online subtitle search across the subtitle providers (OpenSubtitles, SubDL, ...) */
internal fun openSubtitleSearch(s: PlayerSession) {
    com.lagradost.desktop.ui.fluent.Overlays.show(
        com.lagradost.desktop.ui.fluent.Overlays.Dialog(title = "Search subtitles", close = "Close", width = 680.dp) { dismiss ->
            val c = Fluent.colors
            var q by remember { mutableStateOf(s.defaultSubtitleQuery) }
            var lang by remember { mutableStateOf(com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.getAutoSelectLanguageTagIETF()) }
            var results by remember { mutableStateOf<List<com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleEntity>>(emptyList()) }
            var busy by remember { mutableStateOf(false) }
            var searched by remember { mutableStateOf(false) }
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val tags = remember { com.lagradost.cloudstream3.utils.SubtitleHelper.languages.map { it.IETF_tag }.distinct() }
            // a new search replaces the one that is running (Search, Enter, another language), instead of being ignored until it ends
            val generation = remember { intArrayOf(0) }
            val running = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
            fun search() {
                running[0]?.cancel()
                val mine = ++generation[0]
                busy = true
                results = emptyList()
                running[0] = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    // results show as each provider answers (one that times out must not hold the rest back)
                    try {
                        val all = s.searchSubtitles(q, lang) { partial -> if (mine == generation[0]) results = partial }
                        if (mine == generation[0]) results = all
                    } finally {
                        if (mine == generation[0]) { busy = false; searched = true }
                    }
                }
            }
            LaunchedEffect(Unit) { search() }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    com.lagradost.desktop.ui.fluent.TextBox(q, { q = it }, Modifier.weight(1f), placeholder = "Title", leadingIcon = Icons.Search, onSubmit = ::search)
                    com.lagradost.desktop.ui.fluent.ComboBox(tags, lang, { t -> com.lagradost.cloudstream3.utils.SubtitleHelper.getNameNextToFlagEmoji(t) ?: t }, { lang = it; search() }, minWidth = 170.dp)
                    Button("Search", ::search, kind = ButtonKind.Accent)
                }
                if (busy) ProgressBar(null, Modifier.fillMaxWidth())
                if (!busy && searched && results.isEmpty()) FText("No subtitles found. Try another language or a shorter title.", color = c.textSecondary)
                // what kind of track: the full dialogue, or only the signs, songs and forced lines (the on-screen text of an anime)
                var kind by remember { mutableStateOf(0) }
                val chosen = remember { mutableStateListOf<com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleEntity>() }
                val shown = remember(results, kind) {
                    when (kind) {
                        1 -> results.filter { !SUBTITLE_SIGNS_REGEX.containsMatchIn(it.name) }
                        2 -> results.filter { SUBTITLE_SIGNS_REGEX.containsMatchIn(it.name) }
                        else -> results
                    }
                }
                val keyedShown = remember(shown) {
                    com.lagradost.desktop.ui.fluent.withUniqueKeys(shown) { e ->
                        "${e.idPrefix}|${e.data}|${e.name}|${e.lang}|${e.epNumber}"
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    com.lagradost.desktop.ui.fluent.Chip("All", kind == 0, { kind = 0 })
                    com.lagradost.desktop.ui.fluent.Chip("Full dialogue", kind == 1, { kind = 1 })
                    com.lagradost.desktop.ui.fluent.Chip("Signs & songs / forced", kind == 2, { kind = 2 })
                    Box(Modifier.weight(1f))
                    if (results.isNotEmpty()) FText("${shown.size} of ${results.size}", style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
                }
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    itemsIndexed(keyedShown, key = { _, (k, _) -> k }) { _, (_, entity) ->
                        val source = rememberInteraction()
                        val hovered by source.collectIsHoveredAsState()
                        val shape = RoundedCornerShape(4.dp)
                        val on = chosen.any { it.idPrefix == entity.idPrefix && it.data == entity.data && it.name == entity.name }
                        Row(
                            Modifier.fillMaxWidth().clip(shape).background(if (on) c.subtlePressed else if (hovered) c.subtleHover else Color.Transparent, shape)
                                .fluentClickable(source, true, shape, Role.Button) { s.downloadOnlineSubtitle(entity); dismiss() }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            // several at once: tick the ones to add (the first is shown, the second becomes the second subtitle)
                            com.lagradost.desktop.ui.fluent.CheckBox(on, { v ->
                                chosen.removeAll { it.idPrefix == entity.idPrefix && it.data == entity.data && it.name == entity.name }
                                if (v) chosen.add(entity)
                            })
                            Column(Modifier.weight(1f)) {
                                FText(entity.name, maxLines = 2)
                                FText(listOfNotNull(entity.source, entity.lang, entity.epNumber?.let { "E$it" }, if (SUBTITLE_SIGNS_REGEX.containsMatchIn(entity.name)) "Signs & songs" else null, if (entity.isHearingImpaired) "Hearing impaired" else null).joinToString("  ·  "), style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
                            }
                            Icon(Icons.Download, size = 14.dp, tint = c.textSecondary)
                        }
                    }
                }
                if (chosen.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FText(
                            if (chosen.size == 1) "1 selected" else "${chosen.size} selected: the first is shown, the second goes beside it as a second subtitle",
                            style = Fluent.type.caption, color = c.textSecondary, modifier = Modifier.weight(1f), maxLines = 2,
                        )
                        Button("Clear", { chosen.clear() }, kind = ButtonKind.Standard)
                        Button("Add ${chosen.size}", { s.downloadOnlineSubtitles(chosen.toList()); dismiss() }, kind = ButtonKind.Accent)
                    }
                }
            }
        },
    )
}

/**
 * Says what the subtitle loader is doing, so a subtitle that takes a while (or never comes) is not a mystery: a subtitles glyph while it is looked
 * for or fetched, a check when it is on (gone after 2 s), a warning when it could not be loaded (gone after 5 s). Quick local loads do not flash it.
 * No animation at all: a ring or a fade over the video made its frames arrive late (measured: publish->draw 0.8 ms -> 6.9 ms, late frames).
 */
@Composable
private fun SubtitlePill(s: PlayerSession, modifier: Modifier) {
    val status = s.subtitleIndicator
    var shown by remember { mutableStateOf(false) }
    // keyed by the status object itself: the timers below must follow the status that is shown, also when a new one has the same words
    LaunchedEffect(status) {
        when (status?.state) {
            null -> shown = false
            // a pill that is up stays up when the next step of the same load replaces it (download -> adding it to the video), no blink in between
            SubtitleLoadState.Loading -> {
                if (!shown) { delay(300); shown = true }
                // a load that never answers, or a title that has no subtitles, does not keep this on the picture for ever
                delay(if (status.text.startsWith("Looking")) 8_000L else 20_000L)
                shown = false
                s.clearSubtitleStatus(status)
            }
            SubtitleLoadState.Loaded -> { shown = true; delay(2000); s.clearSubtitleStatus(status) }
            SubtitleLoadState.Failed -> { shown = true; delay(5000); s.clearSubtitleStatus(status) }
        }
    }
    if (shown && status != null) {
        val st = status
        val shape = RoundedCornerShape(50)
        Row(
            modifier.widthIn(max = 380.dp).background(PlayerSurface, shape).padding(start = 12.dp, end = 14.dp).height(32.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (st.state) {
                SubtitleLoadState.Loading -> Icon(Icons.Subtitles, size = 14.dp, tint = Color(0xB3FFFFFF))
                SubtitleLoadState.Loaded -> Icon(Icons.Check, size = 14.dp, tint = Color(0xFF6CCB5F))
                SubtitleLoadState.Failed -> Icon(Icons.Warning, size = 14.dp, tint = Color(0xFFFFB74D))
            }
            FText(st.text, style = Fluent.type.caption, color = Color(0xE6FFFFFF), maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

/** While a press on the picture or Space is held: "2×" at the top of the picture */
@Composable
private fun BoostPill(s: PlayerSession, modifier: Modifier) {
    val on = s.boosting
    var last by remember { mutableStateOf(2f) }
    if (on) last = s.boostSpeed
    AnimatedVisibility(on, modifier, enter = fadeIn(tween(90)), exit = fadeOut(tween(180))) {
        val shape = RoundedCornerShape(50)
        Row(
            Modifier.background(PlayerSurface, shape).padding(start = 14.dp, end = 16.dp).height(38.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Speed, size = 16.dp, tint = Color.White)
            FText(if (last == last.toInt().toFloat()) "${last.toInt()}×" else "$last×", style = Fluent.type.bodyStrong, color = Color.White, maxLines = 1, softWrap = false)
        }
    }
}

/** A small pill at the top of the picture that confirms volume, seek, speed and play/pause changes made with the keyboard */
@Composable
private fun HudOverlay(s: PlayerSession, modifier: Modifier) {
    val hud = s.hud
    var last by remember { mutableStateOf<Hud?>(null) }
    if (hud != null) last = hud
    LaunchedEffect(hud) {
        if (hud != null) {
            delay(1000)
            s.clearHud(hud)
        }
    }
    AnimatedVisibility(
        hud != null, modifier,
        enter = fadeIn(tween(100)) + androidx.compose.animation.slideInVertically(androidx.compose.animation.core.spring(0.7f, 800f)) { -it / 2 } +
            androidx.compose.animation.scaleIn(androidx.compose.animation.core.spring(0.7f, 800f), initialScale = 0.9f),
        exit = fadeOut(tween(260)) + androidx.compose.animation.slideOutVertically(tween(260)) { -it / 3 },
    ) {
        val h = last ?: return@AnimatedVisibility
        val shape = RoundedCornerShape(50)
        Row(
            Modifier.background(PlayerSurface, shape).padding(start = 14.dp, end = 16.dp).height(38.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(h.glyph, size = 16.dp, tint = Color.White)
            FText(h.text, style = Fluent.type.bodyStrong, color = Color.White, maxLines = 1, softWrap = false)
            h.fraction?.let { target ->
                val shown by androidx.compose.animation.core.animateFloatAsState(target.coerceIn(0f, 1f), tween(120))
                Box(Modifier.width(64.dp).height(4.dp).background(Color(0x40FFFFFF), RoundedCornerShape(2.dp))) {
                    Box(Modifier.fillMaxWidth(shown).fillMaxHeight().background(Fluent.colors.accent, RoundedCornerShape(2.dp)))
                }
            }
        }
    }
}


/** While a torrent plays: the peers it comes from, the speed and how full the buffer is (the viewer sees why it stalls) */
@Composable
private fun TorrentPill(s: PlayerSession, modifier: Modifier) {
    val t = s.torrent ?: return
    if (s.loadingText != null) return
    val shape = RoundedCornerShape(50)
    Row(
        modifier.widthIn(max = 420.dp).background(PlayerSurface, shape).padding(start = 12.dp, end = 14.dp).height(32.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Link, size = 14.dp, tint = Fluent.colors.accent)
        FText(
            "Torrent  ·  ${t.peers} peers  ·  ${com.lagradost.desktop.torrent.TorrentConsent.speed(t.speedBps)}" + if (t.percent in 1..99) "  ·  buffer ${t.percent} %" else "",
            style = Fluent.type.caption, color = Color(0xE6FFFFFF), maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/** A small pill of the episode list (a season, a range of episodes): white when it is the one shown */
@Composable
private fun PanelChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.clip(shape).background(if (selected) Color(0xFFF2F2F2) else if (hovered) Color(0x33FFFFFF) else Color(0x1FFFFFFF), shape)
            .hoverable(source).fluentClickable(source, true, shape, Role.Button, onClick).padding(horizontal = 14.dp, vertical = 6.dp),
    ) { FText(text, style = Fluent.type.caption, color = if (selected) Color(0xFF111111) else Color.White, maxLines = 1, softWrap = false) }
}

/** The page colour behind the player's loading and error screens: the theme's in a dark theme, the dark of the player in Light mode (their text is white) */
@Composable
private fun playerPageColor(): Color = if (Fluent.colors.dark) Fluent.colors.bg else Color(0xFF0E0F13)
