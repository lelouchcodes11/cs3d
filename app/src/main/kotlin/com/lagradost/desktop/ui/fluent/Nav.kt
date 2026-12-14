package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.ui.shell.noWindowDrag

class NavItem(val id: String, val label: String, val glyph: String, val badge: () -> Boolean = { false })

/** The icon of a navigation item; a small dot at its corner when the item has news (new episodes on the Schedule page) */
@Composable
fun NavIcon(item: NavItem, size: Dp, tint: androidx.compose.ui.graphics.Color) {
    Box {
        Icon(item.glyph, size = size, tint = tint)
        if (item.badge()) Box(
            Modifier.align(Alignment.TopEnd).offset(3.dp, (-2).dp).size(7.dp).background(Fluent.colors.accent, androidx.compose.foundation.shape.CircleShape),
        )
    }
}

@Composable
fun NavIcon(item: NavItem, size: Dp, tintProvider: () -> androidx.compose.ui.graphics.Color) {
    Box {
        Icon(item.glyph, tintProvider = tintProvider, size = size)
        if (item.badge()) Box(
            Modifier.align(Alignment.TopEnd).offset(3.dp, (-2).dp).size(7.dp).background(Fluent.colors.accent, androidx.compose.foundation.shape.CircleShape),
        )
    }
}

const val NavPaneOpen = 240
const val NavPaneCompact = 48

/** Windows 11 NavigationView pane: back + hamburger on top, items, footer items at the bottom */
@Composable
fun NavigationPane(
    items: List<NavItem>,
    footerItems: List<NavItem>,
    selectedId: String,
    expanded: Boolean,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onToggle: () -> Unit,
    onSelect: (NavItem) -> Unit,
    modifier: Modifier = Modifier,
    footer: @Composable () -> Unit = {},
    showMenuButton: Boolean = true,
    header: @Composable () -> Unit = {},
    showBack: Boolean = true,
) {
    val widthState = animateDpAsState(if (expanded) NavPaneOpen.dp else NavPaneCompact.dp, FluentMotion.tweenIn(220))
    Column(
        modifier
            .layout { measurable, constraints ->
                val w = widthState.value.roundToPx().coerceIn(constraints.minWidth, constraints.maxWidth)
                val placeable = measurable.measure(constraints.copy(minWidth = w, maxWidth = w))
                layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
            }
            .fillMaxHeight()
            .padding(vertical = 4.dp)
            .noWindowDrag("pane"),
    ) {
        header()
        if (showBack) NavButton(Icons.Back, "", expanded, false, canGoBack, onBack, tooltip = "Back (Alt+Left)")
        if (showMenuButton) NavButton(Icons.Menu, "", expanded, false, true, onToggle, tooltip = if (expanded) "Close navigation" else "Open navigation")
        Box(Modifier.height(4.dp))
        for (item in items) NavButton(item.glyph, item.label, expanded, item.id == selectedId, true, { onSelect(item) }, tooltip = if (expanded) null else item.label)
        Spacer(Modifier.weight(1f))
        for (item in footerItems) NavButton(item.glyph, item.label, expanded, item.id == selectedId, true, { onSelect(item) }, tooltip = if (expanded) null else item.label)
        footer()
    }
}

@Composable
private fun NavButton(
    glyph: String,
    label: String,
    expanded: Boolean,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    tooltip: String? = null,
) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.pill
    val body = @Composable {
        Box(Modifier.padding(horizontal = 4.dp, vertical = 2.dp).fillMaxWidth().height(42.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .clip(shape)
                    .background(
                        when {
                            selected -> c.controlHover
                            hovered && enabled -> c.subtleHover
                            else -> androidx.compose.ui.graphics.Color.Transparent
                        }, shape,
                    )
                    .fluentClickable(source, enabled, shape, Role.Tab, onClick),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(glyph, size = 18.dp, tint = if (!enabled) c.textDisabled else c.text)
                }
                if (expanded && label.isNotEmpty()) {
                    FText(label, Modifier.padding(end = 12.dp), style = if (selected) Fluent.type.bodyStrong else Fluent.type.body, color = if (enabled) c.text else c.textDisabled, maxLines = 1, softWrap = false)
                }
            }
            // the indicator grows in when the page is chosen (drawn in draw phase so no recomposition per frame)
            val barState = animateDpAsState(if (selected) 16.dp else 0.dp, FluentMotion.tweenIn(250))
            val accent = c.accent
            Box(
                Modifier.align(Alignment.CenterStart).size(3.dp, 16.dp).drawBehind {
                    val h = barState.value.toPx()
                    if (h > 0.5f) {
                        val r = 2.dp.toPx()
                        drawRoundRect(
                            color = accent,
                            topLeft = androidx.compose.ui.geometry.Offset(0f, (size.height - h) / 2f),
                            size = androidx.compose.ui.geometry.Size(size.width, h),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
                        )
                    }
                },
            )
        }
    }
    if (tooltip != null) Tooltip(tooltip) { body() } else body()
}

/** Pivot style tabs (underline on the selected one) */
@Composable
fun TabBar(
    tabs: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Fluent.colors
    Row(modifier) {
        tabs.forEachIndexed { i, text ->
            val source = rememberInteraction()
            val hovered by source.collectIsHoveredAsState()
            val shape = RoundedCornerShape(FluentShapes.control)
            Column(
                Modifier
                    .padding(end = 4.dp)
                    .clip(shape)
                    .background(if (hovered) c.subtleHover else androidx.compose.ui.graphics.Color.Transparent, shape)
                    .fluentClickable(source, true, shape, Role.Tab) { onSelect(i) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                FText(text, style = if (i == selected) Fluent.type.bodyStrong else Fluent.type.body,
                    color = if (i == selected) c.text else c.textSecondary, maxLines = 1, softWrap = false)
                Box(Modifier.height(4.dp))
                Box(Modifier.width(if (i == selected) 24.dp else 0.dp).height(3.dp).background(c.accent, RoundedCornerShape(2.dp)))
            }
        }
    }
}
