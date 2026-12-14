package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import com.lagradost.desktop.platform.WinChrome
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import androidx.compose.ui.semantics.Role
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction

/** Room the pages leave at the right of the top row for the caption buttons (0 with the native title bar) */
val captionInset: Dp
    @Composable get() = 0.dp // the caption buttons are in the title bar, never over the pages

/**
 * Marks an area of the integrated title bar band as a control, so a press there reaches the app instead of
 * dragging the window.
 */
@Composable
fun Modifier.noWindowDrag(key: Any): Modifier {
    DisposableEffect(key) { onDispose { WinChrome.clearNoDrag(key) } }
    return this.onGloballyPositioned { c ->
        val b = c.boundsInWindow()
        WinChrome.setNoDrag(key, b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
    }
}

/**
 * A press on the empty part of the bar takes the window with it, two presses in a row maximize or restore it. In the window of the app the frame
 * does this by itself (the hit test answers "caption" and the press never reaches Compose); the bar that is drawn in the controls window of the
 * native video player is a separate window the frame never sees, and there the press arrives here.
 */
private fun Modifier.moveWindowByPress(): Modifier = this.pointerInput(Unit) {
    awaitPointerEventScope {
        var lastPress = 0L
        while (true) {
            val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Main)
            val change = e.changes.firstOrNull() ?: continue
            // the buttons of the bar consume their presses before this sees them
            if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Press && e.buttons.isPrimaryPressed && !change.isConsumed) {
                val now = System.currentTimeMillis()
                if (now - lastPress < 400) {
                    lastPress = 0L
                    WinChrome.performCaptionCommand(2)
                } else {
                    lastPress = now
                    val frame = WinChrome.portableFrame
                    if (frame == null) WinChrome.windowMoveBegin() else dragPortable(frame)
                }
            }
        }
    }
}

/**
 * Linux: the window follows the pointer until the button is let go (screen positions, so the moving window does not shift the numbers). Dragging a
 * maximized window first restores it under the pointer, as a Windows title bar does.
 */
private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.dragPortable(frame: java.awt.Frame) {
    val start = java.awt.MouseInfo.getPointerInfo()?.location ?: return
    var origin = frame.location
    var restored = !WinChrome.maximized
    while (true) {
        val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Main)
        if (!e.buttons.isPrimaryPressed) break
        val p = java.awt.MouseInfo.getPointerInfo()?.location ?: continue
        val dx = p.x - start.x
        val dy = p.y - start.y
        if (!restored) {
            if (dx * dx + dy * dy < 64) continue
            // keep the pointer at the same share of the bar's width after the window shrinks back
            val share = (start.x - frame.x).toDouble() / frame.width.coerceAtLeast(1)
            frame.extendedState = java.awt.Frame.NORMAL
            origin = java.awt.Point(start.x - (frame.width * share).toInt(), start.y - 12)
            restored = true
        }
        frame.setLocation(origin.x + dx, origin.y + dy)
    }
}

/** Height of the title bar; the caption buttons are as high (the hit test of [WinChrome] knows the same number) */
val TitleBarHeight = 36.dp

/**
 * The title bar: back button, the app mark and the title at the left, minimize / maximize / close at the right; one full width opaque bar.
 * The buttons are only drawn here: the pointer over them is reported to Windows as caption buttons (Snap Layouts, click handling),
 * see [WinChrome]. The empty part drags the window.
 *
 * A window that is not maximized shows it as a row of its own above the app ([ExternalTitleBar]: the app starts below it).
 * A maximized window hides it; the pointer at the top edge brings it back over the app ([RevealedTitleBar]) and it goes away
 * at once when the pointer moves off it.
 */
@Composable
private fun TitleBarRow(modifier: Modifier = Modifier) {
    val c = Fluent.colors
    Row(
        modifier.fillMaxWidth().moveWindowByPress().background(c.bg).drawBehind { drawLine(c.stroke, androidx.compose.ui.geometry.Offset(0f, size.height - 0.5f), androidx.compose.ui.geometry.Offset(size.width, size.height - 0.5f), 1f) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(6.dp))
        // not over the player: its own Back (the same arrow, in a round button like its other controls) is just below; two Backs of two sizes
        if (com.lagradost.desktop.core.Navigator.current.route !is com.lagradost.desktop.core.Route.Player) com.lagradost.desktop.ui.fluent.IconButton(
            com.lagradost.desktop.ui.fluent.Icons.Back, { com.lagradost.desktop.core.Navigator.back() },
            Modifier.noWindowDrag("barBack"), tooltip = "Back (Alt+Left)", enabled = com.lagradost.desktop.core.Navigator.canGoBack, size = com.lagradost.desktop.ui.fluent.BackMetrics.bar, iconSize = com.lagradost.desktop.ui.fluent.BackMetrics.icon,
        )
        Box(Modifier.width(8.dp))
        com.lagradost.desktop.ui.components.brandLogo()?.let { androidx.compose.foundation.Image(it, null, Modifier.size(16.dp)) }
        Box(Modifier.width(8.dp))
        com.lagradost.desktop.ui.fluent.FText(ShellState.windowTitle, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, softWrap = false, modifier = Modifier.widthIn(max = 420.dp))
        Box(Modifier.weight(1f))
        CaptionButtons()
    }
}

/** The bar of a window that is not maximized: above the app, which starts below it (the row grows and shrinks with the window state) */
@Composable
fun ExternalTitleBar() {
    val show = WinChrome.windowedBar
    val hState = androidx.compose.animation.core.animateDpAsState(if (show) TitleBarHeight else 0.dp, com.lagradost.desktop.ui.fluent.FluentMotion.tweenStd(140))
    val visible by androidx.compose.runtime.remember { androidx.compose.runtime.derivedStateOf { hState.value > 0.dp } }
    if (visible) Box(
        Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val targetH = hState.value.roundToPx().coerceAtLeast(0)
                val placeable = measurable.measure(constraints.copy(minHeight = targetH, maxHeight = targetH))
                layout(placeable.width, targetH) { placeable.place(0, 0) }
            }
            .clip(androidx.compose.ui.graphics.RectangleShape),
    ) {
        TitleBarRow(Modifier.requiredHeight(TitleBarHeight))
    }
}

/** The bar of a maximized or fullscreen window: over the app while the pointer is at the top edge, gone the moment it leaves */
@Composable
fun BoxScope.RevealedTitleBar() {
    val autoHides = WinChrome.autoHides
    val windowActive = com.lagradost.desktop.DesktopLifecycle.windowActive
    val activeRef = androidx.compose.runtime.remember { java.util.concurrent.atomic.AtomicBoolean(windowActive) }
    androidx.compose.runtime.SideEffect {
        activeRef.set(windowActive)
    }
    androidx.compose.runtime.LaunchedEffect(autoHides, windowActive) {
        if (!autoHides) {
            WinChrome.resetReveal()
            return@LaunchedEffect
        }
        if (!windowActive) {
            // Suspend Win32 cursor/geometry polling completely when unfocused or minimized (0 Hz / 0 JNA calls).
            if (WinChrome.revealedSnapshot()) WinChrome.applyRevealed(false)
            return@LaunchedEffect
        }
        WinChrome.beginAutoHideReveal()
        val uiDispatcher = coroutineContext[kotlin.coroutines.ContinuationInterceptor] ?: kotlinx.coroutines.Dispatchers.Main
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            while (true) {
                val eval = WinChrome.evaluateReveal()
                if (eval.desiredRevealed != WinChrome.revealedSnapshot()) {
                    kotlinx.coroutines.withContext(uiDispatcher) {
                        WinChrome.applyRevealed(eval.desiredRevealed)
                    }
                }
                kotlinx.coroutines.delay(
                    WinChrome.revealPollDelayMs(
                        revealed = eval.desiredRevealed,
                        nearTop = eval.nearTop,
                        debugActive = eval.debugActive,
                        windowActive = activeRef.get(),
                    )
                )
            }
        }
    }
    if (!WinChrome.enabled || WinChrome.pip || !autoHides) return
    val enter = androidx.compose.animation.slideInVertically(com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(120)) { -it } + androidx.compose.animation.fadeIn(com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(100))
    val exit = androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(70)) { -it } + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(60))
    androidx.compose.animation.AnimatedVisibility(WinChrome.revealed, Modifier.align(Alignment.TopStart).fillMaxWidth(), enter = enter, exit = exit) {
        TitleBarRow(
            Modifier.requiredHeight(TitleBarHeight)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Main)
                            if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Scroll) e.changes.forEach { it.consume() }
                        }
                    }
                },
        )
    }
}

@Composable
private fun CaptionButtons() {
    val c = Fluent.colors
    CaptionButton("", 1, c.subtleHover, Color.Unspecified) { WinChrome.performCaptionCommand(1) }
    CaptionButton(if (WinChrome.maximized || WinChrome.fullscreen) "" else "", 2, c.subtleHover, Color.Unspecified) { WinChrome.performCaptionCommand(2) }
    CaptionButton("", 3, Color(0xFFC42B1C), Color.White) { WinChrome.performCaptionCommand(3) }
}

@Composable
private fun CaptionButton(glyph: String, id: Int, hoverFill: Color, hoverTint: Color, onClick: () -> Unit = {}) {
    val c = Fluent.colors
    val source = rememberInteraction()
    // In the app's own window Windows reports the pointer over these buttons (WM_NCHITTEST: Snap Layouts, clicks), so WinChrome knows the hover. In
    // the controls window of the video player (a window of its own over the video, whose messages WinChrome does not see) the pointer reaches Compose
    // like anywhere else: the buttons did not light up there.
    val ownHover by source.collectIsHoveredAsState()
    val ownPress by source.collectIsPressedAsState()
    val hovered = WinChrome.hover == id || ownHover
    val pressed = (WinChrome.hover == id && WinChrome.pressed == id) || ownPress
    Box(
        Modifier.size(46.dp, TitleBarHeight)
            .background(if (pressed) hoverFill.copy(alpha = hoverFill.alpha * 0.7f) else if (hovered) hoverFill else Color.Transparent)
            .fluentClickable(source, true, androidx.compose.ui.graphics.RectangleShape, Role.Button) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph, size = 10.dp, tint = if (hovered && hoverTint != Color.Unspecified) hoverTint else c.text)
    }
}
