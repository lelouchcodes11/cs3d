package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll as verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.defaultMinSize
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.PaddingValues


// ---------------------------------------------------------------------------------------------
// Popup positioning
// ---------------------------------------------------------------------------------------------

/** Below the anchor (or above when there is no room), left aligned or right aligned, kept inside the window */
class BelowAnchor(private val gap: Int = 4, private val alignEnd: Boolean = false) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        var x = if (alignEnd) anchorBounds.right - popupContentSize.width else anchorBounds.left
        x = x.coerceIn(8, (windowSize.width - popupContentSize.width - 8).coerceAtLeast(8))
        var y = anchorBounds.bottom + gap
        if (y + popupContentSize.height > windowSize.height - 8) y = anchorBounds.top - gap - popupContentSize.height
        return IntOffset(x, y.coerceAtLeast(8))
    }
}

/** At a point inside the anchor (context menus), flipped to stay inside the window */
class AtPoint(private val point: Offset) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        var x = anchorBounds.left + point.x.toInt()
        var y = anchorBounds.top + point.y.toInt()
        if (x + popupContentSize.width > windowSize.width - 8) x -= popupContentSize.width
        if (y + popupContentSize.height > windowSize.height - 8) y -= popupContentSize.height
        return IntOffset(x.coerceAtLeast(8), y.coerceAtLeast(8))
    }
}

@Composable
fun FlyoutSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(FluentShapes.overlay)
    // menus and lists open with a short fade and a little growth from their top edge instead of appearing at once
    val appear = androidx.compose.runtime.remember { androidx.compose.animation.core.Animatable(if (Appearance.motion == Motion.Off) 1f else 0f) }
    androidx.compose.runtime.LaunchedEffect(Unit) { if (appear.value < 1f) appear.animateTo(1f, androidx.compose.animation.core.tween(FluentMotion.ms(150), easing = FluentMotion.enter)) }
    Box(
        modifier
            .graphicsLayer { alpha = appear.value; scaleX = 0.94f + 0.06f * appear.value; scaleY = 0.78f + 0.22f * appear.value; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f) }
            .background(c.flyout, shape)
            .hairBorder(if (c.dark) Color(0x66757575) else Color(0x33000000), shape)
            .clip(shape),
    ) { content() }
}

// ---------------------------------------------------------------------------------------------
// Menu
// ---------------------------------------------------------------------------------------------

sealed interface MenuEntry
class MenuItem(
    val text: String,
    val icon: String? = null,
    val shortcut: String? = null,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
) : MenuEntry
object MenuSeparator : MenuEntry

/** A row that opens [entries] beside the menu when the pointer rests on it (or it is clicked), like a desktop app's "Add to ›" */
class MenuSub(val text: String, val icon: String? = null, val entries: List<MenuEntry>) : MenuEntry

/** Beside the row it belongs to: to its right, or to its left when there is no room, kept inside the window */
private class BesideAnchor : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        var x = anchorBounds.right + 6
        if (x + popupContentSize.width > windowSize.width - 8) x = anchorBounds.left - popupContentSize.width - 6
        var y = anchorBounds.top - 4
        if (y + popupContentSize.height > windowSize.height - 8) y = windowSize.height - 8 - popupContentSize.height
        return IntOffset(x.coerceAtLeast(8), y.coerceAtLeast(8))
    }
}

@Composable
fun MenuFlyout(
    entries: List<MenuEntry>,
    onDismiss: () -> Unit,
    position: PopupPositionProvider = BelowAnchor(),
) {
    Popup(popupPositionProvider = position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        FlyoutSurface(Modifier.widthIn(min = 160.dp, max = 360.dp)) {
            MenuColumn(entries, onDismiss)
        }
    }
}

@Composable
private fun MenuColumn(
    entries: List<MenuEntry>,
    onDismiss: () -> Unit,
    onClose: (() -> Unit)? = null,
    registerKeyHandler: (((androidx.compose.ui.input.key.KeyEvent) -> Boolean)?) -> Unit = {},
) {
    // the submenu that is open (the pointer rests on its row or keyboard opened it); another row under the pointer closes it
    var openSub by remember(entries) { mutableStateOf<MenuSub?>(null) }
    val navigableIndices = remember(entries) {
        entries.indices.filter { i ->
            val e = entries[i]
            (e is MenuItem && e.enabled) || e is MenuSub
        }
    }
    var activeIndex by remember(entries) { mutableStateOf(navigableIndices.firstOrNull() ?: -1) }
    var subKeyHandler by remember(entries) { mutableStateOf<((androidx.compose.ui.input.key.KeyEvent) -> Boolean)?>(null) }

    val handleKey: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = { e ->
        if (e.type != KeyEventType.KeyDown) {
            false
        } else if (openSub != null) {
            when {
                subKeyHandler?.invoke(e) == true -> true
                e.key == Key.Escape -> { onDismiss(); true }
                e.key == Key.DirectionLeft -> { openSub = null; true }
                else -> false
            }
        } else {
            when (e.key) {
                Key.DirectionDown -> {
                    if (navigableIndices.isNotEmpty()) {
                        val pos = navigableIndices.indexOf(activeIndex)
                        activeIndex = if (pos < 0) navigableIndices.first() else navigableIndices[(pos + 1).coerceAtMost(navigableIndices.lastIndex)]
                    }
                    true
                }
                Key.DirectionUp -> {
                    if (navigableIndices.isNotEmpty()) {
                        val pos = navigableIndices.indexOf(activeIndex)
                        activeIndex = if (pos < 0) navigableIndices.last() else navigableIndices[(pos - 1).coerceAtLeast(0)]
                    }
                    true
                }
                Key.Enter, Key.NumPadEnter -> {
                    when (val active = entries.getOrNull(activeIndex)) {
                        is MenuItem -> if (active.enabled) { onDismiss(); active.onClick() }
                        is MenuSub -> openSub = active
                        else -> Unit
                    }
                    true
                }
                Key.DirectionRight -> {
                    val active = entries.getOrNull(activeIndex)
                    if (active is MenuSub) { openSub = active; true } else false
                }
                Key.DirectionLeft -> {
                    if (onClose != null) { onClose(); true } else false
                }
                Key.Escape -> {
                    onDismiss()
                    true
                }
                else -> false
            }
        }
    }

    val latestHandleKey by androidx.compose.runtime.rememberUpdatedState(handleKey)
    val columnModifier = if (onClose == null) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        Modifier
            .focusRequester(focus)
            .focusTarget()
            .onPreviewKeyEvent { latestHandleKey(it) }
    } else {
        androidx.compose.runtime.DisposableEffect(registerKeyHandler) {
            val dispatcher: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = { latestHandleKey(it) }
            registerKeyHandler(dispatcher)
            onDispose { registerKeyHandler(null) }
        }
        Modifier
    }

    Column(columnModifier.padding(vertical = 4.dp).width(IntrinsicSize.Max)) {
        entries.forEachIndexed { i, entry ->
            when (entry) {
                MenuSeparator -> Box(Modifier.padding(vertical = 4.dp)) { Divider() }
                is MenuItem -> MenuRow(
                    entry,
                    active = i == activeIndex,
                    onHover = { openSub = null; if (entry.enabled) activeIndex = i },
                ) { onDismiss(); entry.onClick() }
                is MenuSub -> Box {
                    MenuRow(
                        MenuItem(entry.text, entry.icon) {},
                        open = openSub === entry,
                        active = i == activeIndex,
                        sub = true,
                        onHover = { activeIndex = i; openSub = entry },
                    ) { activeIndex = i; openSub = if (openSub === entry) null else entry }
                    if (openSub === entry) {
                        Popup(popupPositionProvider = BesideAnchor(), properties = PopupProperties(focusable = false)) {
                            FlyoutSurface(Modifier.widthIn(min = 160.dp, max = 360.dp)) {
                                MenuColumn(
                                    entry.entries,
                                    onDismiss = onDismiss,
                                    onClose = { openSub = null },
                                    registerKeyHandler = { subKeyHandler = it },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuRow(item: MenuItem, open: Boolean = false, active: Boolean = false, sub: Boolean = false, onHover: (() -> Unit)? = null, onClick: () -> Unit) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    if (onHover != null) androidx.compose.runtime.LaunchedEffect(hovered) { if (hovered) { kotlinx.coroutines.delay(120); onHover() } }
    val shape = RoundedCornerShape(FluentShapes.row)
    Row(
        Modifier
            .padding(horizontal = 4.dp)
            .fillMaxWidth()
            .height(32.dp)
            .background(if ((hovered || open || active) && item.enabled) c.subtleHover else Color.Transparent, shape)
            .fluentClickable(source, item.enabled, shape, Role.Button, onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            if (item.checked) Icon(Icons.Check, size = 12.dp, tint = c.text)
            else if (item.icon != null) Icon(item.icon, size = 16.dp, tint = if (item.destructive) c.critical else c.text)
        }
        Box(Modifier.width(12.dp))
        FText(
            item.text, Modifier.weight(1f),
            color = when {
                !item.enabled -> c.textDisabled
                item.destructive -> c.critical
                else -> c.text
            },
            maxLines = 1,
        )
        if (item.shortcut != null) {
            Box(Modifier.width(24.dp))
            FText(item.shortcut, style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        }
        if (sub) {
            Box(Modifier.width(16.dp))
            Icon(Icons.ChevronRightSmall, size = 10.dp, tint = c.textSecondary)
        }
    }
}

/** Right click opens [entries] at the pointer */
@Composable
fun ContextMenuArea(entries: () -> List<MenuEntry>, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var point by remember { mutableStateOf<Offset?>(null) }
    Box(modifier.onSecondaryClick { point = it }) {
        content()
        point?.let { p ->
            val list = entries()
            if (list.isNotEmpty()) MenuFlyout(list, { point = null }, AtPoint(p)) else point = null
        }
    }
}

// ---------------------------------------------------------------------------------------------
// ComboBox
// ---------------------------------------------------------------------------------------------

@Composable
fun <T> ComboBox(
    items: List<T>,
    selected: T?,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    enabled: Boolean = true,
    icon: String? = null,
    minWidth: Dp = 120.dp,
    height: Dp = 32.dp,
    trailingItem: (@Composable (T) -> Unit)? = null,
    /** Before the name, in the box and in the list (an extension's icon) */
    leadingItem: (@Composable (T) -> Unit)? = null,
) {
    val c = Fluent.colors
    var open by remember { mutableStateOf(false) }
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    // a pill like every other control; the hairline lights up neutrally (the accent colour is kept for state: switches, sliders, progress)
    val shape = FluentShapes.pill
    // Stored in a plain IntArray so initial layout never forces a redundant closed-state recomposition.
    val anchorWidth = remember { IntArray(1) }
    val density = LocalDensity.current
    Box(modifier.onSizeChanged { anchorWidth[0] = it.width }) {
        // the arrow sits at the right edge of the box (it followed the text, so a wide box read "Dark ⌄" and then empty space)
        Box(
            Modifier
                .defaultMinSize(minWidth = minWidth)
                .height(height)
                .background(if (!enabled) c.controlDisabled else if (hovered) c.controlHover else c.control, shape)
                .hairBorder(if (enabled && (hovered || open)) c.text.copy(alpha = if (open) 0.55f else 0.32f) else c.stroke, shape)
                .fluentClickable(source, enabled, shape, Role.DropdownList) { open = !open }
                .padding(start = 14.dp, end = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(Modifier.padding(end = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Icon(icon, size = 14.dp, tint = c.textSecondary)
                    Box(Modifier.width(8.dp))
                }
                if (selected != null && leadingItem != null) {
                    leadingItem(selected)
                    Box(Modifier.width(8.dp))
                }
                val text = selected?.let(label) ?: placeholder
                FText(text, Modifier.weight(1f, fill = false), color = if (selected == null) c.textTertiary else c.text, maxLines = 1)
                if (selected != null && trailingItem != null) {
                    Box(Modifier.width(6.dp))
                    trailingItem(selected)
                }
            }
            Icon(Icons.ChevronDownSmall, size = 12.dp, tint = c.textSecondary, modifier = Modifier.align(Alignment.CenterEnd))
        }
        if (open) {
            Popup(popupPositionProvider = BelowAnchor(2), onDismissRequest = { open = false }, properties = PopupProperties(focusable = true)) {
                DropdownList(
                    items, selected, label,
                    width = with(density) { anchorWidth[0].toDp() },
                    trailingItem = trailingItem, leadingItem = leadingItem,
                    onPick = { open = false; onSelect(it) },
                )
            }
        }
    }
}

@Composable
private fun <T> DropdownList(items: List<T>, selected: T?, label: (T) -> String, width: Dp, trailingItem: (@Composable (T) -> Unit)? = null, leadingItem: (@Composable (T) -> Unit)? = null, onPick: (T) -> Unit) {
    val c = Fluent.colors
    val focus = remember { FocusRequester() }
    val list = rememberLazyListState()
    var index by remember { mutableStateOf(items.indexOf(selected).coerceAtLeast(0)) }
    val short = items.size <= 40
    LaunchedEffect(Unit) {
        focus.requestFocus()
        if (!short && index > 0) list.scrollToItem((index - 2).coerceAtLeast(0))
    }
    @Composable
    fun Row(i: Int, item: T) {
        val isSel = item == selected
        val source = rememberInteraction()
        val hovered by source.collectIsHoveredAsState()
        val shape = RoundedCornerShape(FluentShapes.row)
        Box(
            Modifier
                .padding(horizontal = 4.dp, vertical = 1.dp)
                .fillMaxWidth()
                .height(32.dp)
                .background(
                    when {
                        i == index -> c.subtleHover
                        isSel -> c.subtlePressed
                        hovered -> c.subtleHover
                        else -> Color.Transparent
                    }, shape,
                )
                .fluentClickable(source, true, shape, Role.DropdownList) { onPick(item) }
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                if (leadingItem != null) {
                    leadingItem(item)
                    Box(Modifier.width(10.dp))
                }
                FText(label(item), Modifier.weight(1f, fill = false), maxLines = 1, softWrap = false)
                if (trailingItem != null) {
                    Box(Modifier.width(8.dp))
                    trailingItem(item)
                }
                if (isSel) {
                    Box(Modifier.width(12.dp))
                    Icon(Icons.Check, size = 12.dp, tint = c.text)
                }
            }
        }
    }
    FlyoutSurface(
        Modifier
            .widthIn(min = if (short) width else maxOf(width, 260.dp), max = 480.dp)
            .heightIn(max = 360.dp)
            .focusRequester(focus)
            .focusTarget()
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.DirectionDown -> { index = (index + 1).coerceAtMost(items.lastIndex); true }
                    Key.DirectionUp -> { index = (index - 1).coerceAtLeast(0); true }
                    Key.Enter, Key.NumPadEnter -> { items.getOrNull(index)?.let(onPick); true }
                    else -> false
                }
            },
    ) {
        if (short) {
            // fits its content like a Windows ComboBox
            val scroll = androidx.compose.foundation.rememberScrollState()
            // the row the arrow keys moved to is scrolled into view (it went below the visible part of a list of 10+ rows, and Enter picked a row nobody saw)
            val spans = remember { HashMap<Int, Pair<Int, Int>>() }
            LaunchedEffect(index) {
                val (top, bottom) = spans[index] ?: return@LaunchedEffect
                val view = scroll.viewportSize
                if (view <= 0) return@LaunchedEffect
                if (top < scroll.value) scroll.animateScrollTo(top) else if (bottom > scroll.value + view) scroll.animateScrollTo(bottom - view)
            }
            Column(Modifier.width(IntrinsicSize.Max).verticalScroll(scroll).padding(vertical = 4.dp)) {
                items.forEachIndexed { i, item ->
                    Box(Modifier.onGloballyPositioned { c -> val y = c.positionInParent().y.toInt(); spans[i] = y to (y + c.size.height) }) { Row(i, item) }
                }
            }
        } else {
            LaunchedEffect(index) { runCatching { list.animateScrollToItem((index - 3).coerceAtLeast(0)) } }
            LazyColumn(state = list, contentPadding = PaddingValues(vertical = 4.dp)) {
                itemsIndexed(items, key = { i, item -> "$i:${label(item)}" }) { i, item -> Row(i, item) }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// ContentDialog
// ---------------------------------------------------------------------------------------------

object Overlays {
    class Dialog(
        val title: String?,
        val primary: String? = null,
        val secondary: String? = null,
        val close: String? = "Close",
        val primaryEnabled: () -> Boolean = { true },
        val onPrimary: () -> Unit = {},
        val onSecondary: () -> Unit = {},
        val onClose: () -> Unit = {},
        val width: Dp = 440.dp,
        /** The most the body may be tall (a list that scrolls inside it); it is also kept inside the window */
        val bodyMax: Dp = 520.dp,
        /** A click on the dimmed area around the card closes it (menus that apply each choice at once) */
        val dismissOnOutside: Boolean = false,
        /** No card: the body fills the window over the dimmed area (a picture viewer); Esc and the body's own buttons close it */
        val fullscreen: Boolean = false,
        /** Enter presses [primary] (off for a window that comes by itself, while the person may be typing elsewhere) */
        val enterPresses: Boolean = true,
        val body: @Composable (dismiss: () -> Unit) -> Unit,
    )

    private val DESTRUCTIVE = listOf("remove", "clear", "reset", "erase", "delete", "cancel", "uninstall", "sign out", "log out", "restart", "stop")

    val dialogs = mutableStateListOf<Dialog>()

    fun show(dialog: Dialog) {
        java.awt.EventQueue.invokeLater { dialogs.add(dialog) }
    }

    fun dismiss(dialog: Dialog) {
        java.awt.EventQueue.invokeLater { dialogs.remove(dialog) }
    }

    /** Simple message or confirmation */
    fun message(
        title: String,
        text: String,
        primary: String? = null,
        onPrimary: () -> Unit = {},
        close: String? = if (primary == null) "OK" else "Cancel",
    ) = show(Dialog(title, primary = primary, onPrimary = onPrimary, close = close) { FText(text, color = Fluent.colors.textSecondary) })

    /** Enter: the top dialog's main button, when it has one and it can be pressed; returns whether it was pressed */
    fun onEnter(): Boolean {
        val top = dialogs.lastOrNull() ?: return false
        if (top.fullscreen || top.primary == null || !top.primaryEnabled() || !top.enterPresses) return false
        // never a button that removes or ends something: an Enter meant for something else must not delete a profile or erase the data
        val p = top.primary.lowercase()
        if (DESTRUCTIVE.any { it in p }) return false
        try { top.onPrimary() } finally { dismiss(top) }
        return true
    }

    /** Esc: closes the top dialog; returns whether one was open */
    fun onEscape(): Boolean {
        val top = dialogs.lastOrNull() ?: return false
        dialogs.remove(top)
        top.onClose()
        return true
    }
}

private class DialogEntry(
    val dialog: Overlays.Dialog,
    var order: Int,
    var exiting: Boolean = false,
)

@Composable
fun DialogLayer() {
    val activeDialogs = Overlays.dialogs.toList()
    val topActive = activeDialogs.lastOrNull()
    val hasActive = topActive != null
    val c = Fluent.colors
    val entries = remember { mutableListOf<DialogEntry>() }
    val nextOrder = remember { intArrayOf(0) }
    var pruneTick by remember { mutableIntStateOf(0) }
    // subscribe to exit-completion pruning
    @Suppress("UNUSED_EXPRESSION")
    pruneTick

    // Reconcile active stack into retained entries synchronously so active dialogs stay composed
    // in stack order and dismissed dialogs remain mounted until their exit fade completes.
    for (entry in entries) {
        if (activeDialogs.none { it === entry.dialog }) {
            entry.exiting = true
        }
    }
    for (dialog in activeDialogs) {
        val existing = entries.firstOrNull { it.dialog === dialog }
        if (existing == null) {
            entries.add(DialogEntry(dialog, ++nextOrder[0], exiting = false))
        } else if (existing.exiting) {
            existing.exiting = false
            existing.order = ++nextOrder[0]
        }
    }

    val scrimAlpha = remember { Animatable(0f) }
    LaunchedEffect(hasActive) {
        if (hasActive) {
            if (Appearance.motion == Motion.Off) scrimAlpha.snapTo(1f)
            else scrimAlpha.animateTo(1f, FluentMotion.tweenIn(FluentMotion.BASE))
        } else {
            if (Appearance.motion == Motion.Off) scrimAlpha.snapTo(0f)
            else scrimAlpha.animateTo(0f, FluentMotion.tweenOut(FluentMotion.FAST))
        }
    }

    val scrimVisible by remember { androidx.compose.runtime.derivedStateOf { scrimAlpha.value > 0f } }
    if (entries.isEmpty() && !scrimVisible) return

    val topActiveEntry = topActive?.let { active -> entries.firstOrNull { it.dialog === active } }
    val scrimZ = topActiveEntry?.let { it.order * 2f - 1f } ?: 0f

    BoxWithConstraints(
        Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val windowWidth = maxWidth
        val windowHeight = maxHeight

        // Single shared backdrop scrim positioned directly beneath the top active dialog so
        // covered dialogs never stack dark scrims and cannot receive pointer input.
        var dismissedOutside by remember(topActive) { mutableStateOf(false) }
        val scrimColor = c.scrim
        val maxScrimAlpha = (scrimColor.alpha * 1.4f).coerceAtMost(0.75f)
        Box(
            Modifier
                .fillMaxSize()
                .zIndex(scrimZ)
                .drawBehind {
                    val a = maxScrimAlpha * scrimAlpha.value
                    if (a > 0f) drawRect(scrimColor.copy(alpha = a))
                }
                .pointerInput(topActive) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            // the card consumes its own clicks: a press that reaches the scrim is outside it
                            val outside = e.type == PointerEventType.Press && e.changes.none { it.isConsumed }
                            // only presses and the wheel: a button under the pointer drops its click when any event during the press comes back
                            // consumed, and Windows sends moves (also of 0 px, "Unknown" here) between press and release, so buttons in dialogs often
                            // needed a second click
                            if (e.type == PointerEventType.Press || e.type == PointerEventType.Scroll) e.changes.forEach { it.consume() }
                            if (outside && !dismissedOutside && topActive?.dismissOnOutside == true) {
                                dismissedOutside = true
                                Overlays.dismiss(topActive)
                                topActive.onClose()
                            }
                        }
                    }
                },
        )

        for (entry in entries.toList()) {
            key(entry.dialog) {
                val isTopActive = !entry.exiting && entry.dialog === topActive
                DialogLayerEntry(
                    entry = entry,
                    exiting = entry.exiting,
                    isTopActive = isTopActive,
                    windowWidth = windowWidth,
                    windowHeight = windowHeight,
                    onExitFinished = { finished ->
                        if (finished.exiting && entries.remove(finished)) {
                            pruneTick++
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun DialogLayerEntry(
    entry: DialogEntry,
    exiting: Boolean,
    isTopActive: Boolean,
    windowWidth: Dp,
    windowHeight: Dp,
    onExitFinished: (DialogEntry) -> Unit,
) {
    val dialog = entry.dialog
    val focusManager = LocalFocusManager.current
    // the card rises and grows into place on enter, and fades out over 110 ms on exit
    val appear = remember { Animatable(0f) }
    LaunchedEffect(exiting) {
        if (!exiting) {
            if (Appearance.motion == Motion.Off) appear.snapTo(1f)
            else appear.animateTo(1f, FluentMotion.tweenIn(FluentMotion.BASE))
        } else {
            if (Appearance.motion == Motion.Off) appear.snapTo(0f)
            else appear.animateTo(0f, FluentMotion.tweenOut(FluentMotion.FAST))
            onExitFinished(entry)
        }
    }

    val dialogFocus = remember { FocusRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(isTopActive) {
        if (!isTopActive) return@LaunchedEffect
        // wait a frame so layout and focus properties are ready and a dialog body that focuses its own field keeps it
        withFrameNanos {}
        if (!hasFocus) {
            val restored = runCatching { dialogFocus.restoreFocusedChild() }.getOrDefault(false)
            if (!restored && !runCatching { dialogFocus.requestFocus() }.getOrDefault(false)) {
                // nothing in the dialog can take focus: clear whatever behind the scrim had it
                runCatching { focusManager.clearFocus() }
            }
        }
    }

    // Only the top active dialog traps Tab, Shift+Tab, and arrow-key focus; covered and exiting
    // dialogs reject focus entry and release onExit so parent/page focus restoration is never blocked.
    val focusTrap = Modifier
        .focusRequester(dialogFocus)
        .onFocusChanged { hasFocus = it.hasFocus }
        .focusProperties {
            if (isTopActive) {
                onExit = { cancelFocusChange() }
            } else {
                canFocus = false
                onEnter = { cancelFocusChange() }
            }
        }
        .focusRestorer()
        .focusGroup()

    // Swallow pointer events on an exiting dialog before they reach its buttons during the 110 ms fade-out.
    val exitingInputGuard = if (exiting) {
        Modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    if (e.type == PointerEventType.Press || e.type == PointerEventType.Release || e.type == PointerEventType.Scroll) {
                        e.changes.forEach { it.consume() }
                    }
                }
            }
        }
    } else {
        Modifier
    }

    val z = entry.order * 2f
    if (dialog.fullscreen) {
        Box(
            Modifier
                .fillMaxSize()
                .zIndex(z)
                .graphicsLayer { alpha = appear.value }
                .then(exitingInputGuard)
                .then(focusTrap),
        ) {
            dialog.body { Overlays.dismiss(dialog) }
        }
    } else {
        Box(
            Modifier
                .zIndex(z)
                .graphicsLayer {
                    val a = appear.value
                    alpha = a
                    val s = 0.97f + 0.03f * a
                    scaleX = s
                    scaleY = s
                }
                .then(exitingInputGuard)
                .then(focusTrap)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            if (e.type == PointerEventType.Press || e.type == PointerEventType.Scroll) e.changes.forEach { it.consume() }
                        }
                    }
                },
        ) {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides if (com.lagradost.desktop.i18n.Tr.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                ContentDialogCard(dialog, windowWidth, windowHeight, interactive = isTopActive)
            }
        }
    }
}

@Composable
internal fun ContentDialogCard(d: Overlays.Dialog, windowWidth: Dp, windowHeight: Dp, interactive: Boolean = true) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(FluentShapes.overlay)
    val dismiss = { Overlays.dismiss(d) }
    var closing by remember(d) { mutableStateOf(false) }
    LaunchedEffect(interactive) {
        if (interactive) closing = false
    }
    fun act(action: () -> Unit) {
        if (!interactive || closing) return
        closing = true
        try { action() } finally { dismiss() }
    }
    // never wider than the window, and a list never taller than what is left of it under the title and above the buttons
    val width = minOf(d.width, (windowWidth - 48.dp).coerceAtLeast(280.dp))
    // a dialog without a title has that much more room
    val bodyMax = minOf(d.bodyMax, (windowHeight - (if (d.title == null) 196.dp else 250.dp)).coerceAtLeast(200.dp))
    Column(
        Modifier
            .padding(24.dp)
            .width(width)
            .fluentShadow(48.dp, shape, clip = false)
            .background(c.flyout, shape)
            .hairBorder(if (c.dark) Color(0x66757575) else Color(0x33000000), shape)
            .clip(shape),
    ) {
        Column(Modifier.padding(24.dp)) {
            if (d.title != null) {
                FText(d.title, style = Fluent.type.subtitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), maxLines = 3)
                Box(Modifier.height(14.dp))
            }
            Box(Modifier.heightIn(max = bodyMax)) { d.body(dismiss) }
        }
        if (d.primary != null || d.secondary != null || d.close != null) {
            Row(
                Modifier.fillMaxWidth().background(c.bgPane.copy(alpha = if (c.dark) 0.6f else 0.8f)).padding(24.dp, 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (d.primary != null) Button(d.primary, { act(d.onPrimary) }, Modifier.weight(1f), ButtonKind.Accent, enabled = d.primaryEnabled())
                if (d.secondary != null) Button(d.secondary, { act(d.onSecondary) }, Modifier.weight(1f))
                if (d.close != null) Button(d.close, { act(d.onClose) }, Modifier.weight(1f))
            }
        }
    }
}
