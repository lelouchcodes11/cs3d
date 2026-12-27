package com.lagradost.desktop.ui.shell

import com.lagradost.desktop.ui.fluent.fluentShadow
import com.lagradost.desktop.ui.fluent.hairBorder

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import com.lagradost.desktop.ui.fluent.LeftToRight
import com.lagradost.desktop.ui.fluent.visual
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.lagradost.desktop.ui.fluent.iconLabel
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.NavItem
import com.lagradost.desktop.ui.fluent.NavIcon
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.primaryBorder
import com.lagradost.desktop.ui.fluent.primaryContent
import com.lagradost.desktop.ui.fluent.primaryFill
import com.lagradost.desktop.ui.fluent.rememberInteraction
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The top bar of the "Floating bar" look: nothing but what is needed, floating over the page. At the left the app's mark (and Back when the title
 * bar has none), in the middle a capsule with the pages (a light pill glides to the page you choose), at the right what belongs to the page (on
 * Home: customise, reload and the extension) and your profile. It has no background of its own: over artwork the page shows through, over a page
 * that has scrolled a soft fade of the page colour keeps the capsule and the buttons readable.
 */
@Composable
internal fun FloatingTopBar() {
    val c = Fluent.colors
    val fadeState = animateFloatAsState(if (ShellState.topBarSolid) 1f else 0f, FluentMotion.tweenStd(260), label = "barFade")
    val onHome by remember { androidx.compose.runtime.derivedStateOf { Navigator.current.route is com.lagradost.desktop.core.Route.Home } }
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(TopBarHeight)
            .drawBehind {
                val fade = fadeState.value
                if (fade > 0.01f) {
                    // the page colour behind the bar while the page has scrolled under it: one flat band, no fade
                    drawRect(c.bg.copy(alpha = 0.94f * fade), size = Size(size.width, size.height))
                }
            },
    ) {
        // Search and the provider controls share one slot. Opening it must never relocate the tabs.
        val downloadPill = rememberDownloadPillState()
        val downloadReserve = if (downloadPill.visible) 86.dp else 0.dp
        val integrated = !com.lagradost.desktop.platform.WinChrome.windowedBar
        val leading = if (integrated) 94.dp else 16.dp
        val actions = (maxWidth - leading - 304.dp - 56.dp - downloadReserve).coerceIn(0.dp, 326.dp)
        val trailing = actions + 56.dp + downloadReserve
        val room = maxWidth - leading - trailing
        val showReload = actions >= 292.dp
        val showSearch = actions >= 196.dp
        val editing = showSearch && ShellState.homeSearchOpen
        // a see-through bar lies on a banner (Home, a title, a person): in Light mode its buttons were dark grey on the dark picture (the search and
        // reload buttons and the extension chooser could hardly be seen); there they take the dark set of the theme, like the banner's own text
        val overArt = !ShellState.topBarSolid && !Fluent.colors.dark
        androidx.compose.runtime.CompositionLocalProvider(com.lagradost.desktop.ui.fluent.LocalFluentColors provides (if (overArt) com.lagradost.desktop.ui.fluent.LocalFluentDarkColors.current ?: Fluent.colors else Fluent.colors)) {
        Row(Modifier.fillMaxSize().padding(start = 14.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!com.lagradost.desktop.platform.WinChrome.windowedBar) {
                IconButton(Icons.Back, { Navigator.back() }, Modifier.noWindowDrag("topBack"), enabled = Navigator.canGoBack, tooltip = "Back (Alt+Left)", size = com.lagradost.desktop.ui.fluent.BackMetrics.bar, iconSize = com.lagradost.desktop.ui.fluent.BackMetrics.icon)
                Box(Modifier.width(6.dp))
            }
            // a window with its title bar above the app already shows the logo there: not twice
            if (!com.lagradost.desktop.platform.WinChrome.windowedBar) brandLogo?.let { androidx.compose.foundation.Image(it, "CloudStream", Modifier.size(26.dp)) }
            Box(Modifier.weight(1f))
            if (onHome) {
                if (showSearch) ExtensionSearch(selectedHomeProvider(), actions - 46.dp)
                if (!editing && showReload) ShellState.homeActions?.let { a ->
                    IconButton(Icons.Refresh, a.reload, Modifier.noWindowDrag("reload"), tooltip = "Reload the home page", kind = ButtonKind.Subtle, size = 36.dp)
                    Box(Modifier.width(6.dp))
                }
                if (!editing) {
                    val buttons = (if (showSearch) 42.dp else 0.dp) + (if (showReload) 42.dp else 0.dp)
                    ProviderSelector(Modifier.widthIn(max = (actions - buttons - 8.dp).coerceIn(0.dp, 200.dp)).noWindowDrag("provider"))
                    Box(Modifier.width(8.dp))
                }
            }
            if (downloadPill.visible) {
                DownloadPill(downloadPill, Modifier.noWindowDrag("downloadPill"))
                Box(Modifier.width(6.dp))
            }
            AccountAvatar()
            Box(Modifier.width(captionInset))
        }
        }
        // Place in the page direction before the capsule switches to its own LTR coordinate system.
        val compact = maxWidth < 1308.dp
        Box(Modifier.align(Alignment.Center).capsuleBounds(leading, trailing)) {
            NavCapsule(compact = compact, iconsOnly = room < 420.dp, modifier = Modifier)
        }
    }
}

/** Center in the window when possible, then constrain to the actual free span. */
internal fun Modifier.capsuleBounds(leading: Dp, trailing: Dp): Modifier = layout { child, constraints ->
    val start = leading.roundToPx()
    val end = constraints.maxWidth - trailing.roundToPx()
    val capsule = child.measure(constraints.copy(minWidth = 0, maxWidth = (end - start).coerceAtLeast(0)))
    val x = ((constraints.maxWidth - capsule.width) / 2).coerceIn(start, maxOf(start, end - capsule.width))
    layout(constraints.maxWidth, capsule.height) { capsule.placeRelative(x, 0) }
}

/**
 * Home: a search that looks only in the extension shown there (the Search page looks in all of them). A button that opens into a box;
 * Ctrl+K opens it too, and it closes when it loses the focus.
 */
@Composable
internal fun ExtensionSearch(provider: String?, fieldWidth: Dp = 280.dp) {
    val active = !LocalWarmup.current && LocalPageActive.current
    if (active) {
        androidx.compose.runtime.DisposableEffect(Unit) {
            val unregister = ShellState.registerExtensionSearchTarget()
            onDispose { unregister() }
        }
    }
    if (ShellState.homeSearchOpen) {
        androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { ShellState.searchFocus.requestFocus() } }
        // it closes with its button, Esc, a search, or by itself when it loses the focus with nothing typed
        val entrance = if (Appearance.motion == com.lagradost.desktop.ui.fluent.Motion.Off) Modifier else {
            val progress = remember { androidx.compose.animation.core.Animatable(0f) }
            androidx.compose.runtime.LaunchedEffect(progress) { progress.animateTo(1f, FluentMotion.tweenIn(180)) }
            Modifier.graphicsLayer { alpha = 0.45f + 0.55f * progress.value }
        }
        GlobalSearchBox(Modifier.width(fieldWidth).then(entrance).noWindowDrag("extSearch"), only = provider, onBlur = { if (ShellState.searchText.isBlank()) ShellState.homeSearchOpen = false }, onDone = { ShellState.homeSearchOpen = false })
        Box(Modifier.width(4.dp))
        IconButton(Icons.Close, { ShellState.homeSearchOpen = false }, Modifier.noWindowDrag("extSearchClose"), tooltip = "Close the search (Esc)", kind = ButtonKind.Subtle, size = 36.dp)
    } else {
        IconButton(Icons.Search, { ShellState.homeSearchOpen = true }, Modifier.noWindowDrag("extSearchButton"), tooltip = if (provider != null) "Search in $provider (Ctrl+K)" else "Search all extensions (Ctrl+K)", kind = ButtonKind.Subtle, size = 36.dp)
    }
    Box(Modifier.width(6.dp))
}

/** The pages in one capsule: a pill glides (spring) from the page you leave to the one you open; names show beside the icons while there is room */
private val CapsuleOuterShape = RoundedCornerShape(26.dp)
private val CapsuleItemShape = RoundedCornerShape(19.dp)

@Composable
internal fun NavCapsule(
    compact: Boolean,
    modifier: Modifier,
    iconsOnly: Boolean = false,
    onCompose: (() -> Unit)? = null,
    onItemCompose: ((String) -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val c = Fluent.colors
    val items = remember(navItems, footerItems) { navItems + footerItems }
    val selected = items.indexOfFirst { it.id == Navigator.selectedTab.id() }
    val glide = Appearance.motion != com.lagradost.desktop.ui.fluent.Motion.Off
    // Store measured item bounds in plain arrays and push target updates through a StateFlow so
    // neither initial layout nor compact-mode expand/shrink frames ever trigger NavCapsule recompositions.
    val spotX = remember(items.size) { FloatArray(items.size) }
    val spotW = remember(items.size) { FloatArray(items.size) }
    val spotReady = remember(items.size) { BooleanArray(items.size) }
    val targetFlow = remember(items.size) { MutableStateFlow<Pair<Float, Float>?>(null) }
    val pillX = remember { androidx.compose.animation.core.Animatable(0f) }
    val pillW = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(selected, glide) {
        if (glide && selected in items.indices && spotReady[selected]) {
            targetFlow.value = spotX[selected] to spotW[selected]
        }
    }
    androidx.compose.runtime.LaunchedEffect(glide) {
        if (!glide) return@LaunchedEffect
        var snapped = false
        targetFlow.collectLatest { pair ->
            if (pair == null) return@collectLatest
            val (tx, tw) = pair
            if (!snapped) {
                snapped = true
                pillX.snapTo(tx)
                pillW.snapTo(tw)
            } else {
                val spec = if (Appearance.light || Appearance.motion == com.lagradost.desktop.ui.fluent.Motion.Reduced) {
                    FluentMotion.tweenStd<Float>(FluentMotion.BASE)
                } else {
                    FluentMotion.springSoft<Float>()
                }
                coroutineScope {
                    launch { pillX.animateTo(tx, spec) }
                    launch { pillW.animateTo(tw, spec) }
                }
            }
        }
    }
    val shape = CapsuleOuterShape
    val coloredPill = Appearance.navAccentPill
    // the default (classic) look is a dark glass capsule; in Light mode it is white glass with dark ink and a dark selected pill (a dark slab on a light page looked heavy)
    val light = !c.dark
    val isClassic = Appearance.theme == "classic" && !light
    val pillColor = if (coloredPill) c.button else if (light) Color(0xFF16171C) else Color(0x2EFFFFFF)
    // laid out left to right in every language (the pill glides to a measured x); in Arabic the items come in the opposite order
    LeftToRight { rtl ->
    Box(
        // a maximized window has no title bar of its own: the top band answers Windows as a caption (drag, double click) unless a control says otherwise
        modifier
            .noWindowDrag("capsule")
            .fluentShadow(
                if (light) 14.dp else 24.dp,
                shape,
                clip = false,
                ambientColor = if (light) Color(0x40000000) else Color.Black,
                spotColor = if (light) Color(0x40000000) else Color.Black,
            )
            .clip(shape)
            .background(if (isClassic) Color(0xD90B0B10) else c.flyout.copy(alpha = if (light) 0.94f else if (Appearance.glass) 0.88f else 0.98f), shape)
            .hairBorder(if (isClassic) Color(0x2BFFFFFF) else if (light) c.stroke else c.strokeStrong.copy(alpha = 0.55f), shape)
            .padding(4.dp),
    ) {
        if (glide && selected >= 0) {
            Box(
                Modifier
                    .matchParentSize()
                    .drawBehind {
                        val w = pillW.value.coerceAtLeast(0f)
                        if (w > 0f) {
                            val h = 38.dp.toPx()
                            val r = 19.dp.toPx()
                            drawRoundRect(
                                color = pillColor,
                                topLeft = Offset(pillX.value, (size.height - h) / 2f),
                                size = Size(w, h),
                                cornerRadius = CornerRadius(r, r),
                            )
                        }
                    },
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            visual(items.size, rtl).forEach { i ->
                val item = items[i]
                // the divider stands between the pages and the utility pages, whichever side they are on
                if (!rtl && i == navItems.size) Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(18.dp).background(if (light) c.divider else Color(0x26FFFFFF)))
                CapsuleItem(
                    item,
                    selected = i == selected,
                    showName = !iconsOnly && i < navItems.size && (!compact || i == selected),
                    useTooltip = compact || i >= navItems.size,
                    staticFill = if (!glide && i == selected) pillColor else Color.Transparent,
                    onPlace = if (!glide) null else { x, w ->
                        val changed = !spotReady[i] || spotX[i] != x || spotW[i] != w
                        if (changed) {
                            spotX[i] = x
                            spotW[i] = w
                            spotReady[i] = true
                            if (i == selected) {
                                targetFlow.value = x to w
                            }
                        }
                    },
                    onCompose = onItemCompose?.let { cb -> { cb(item.id) } },
                )
                if (rtl && i == navItems.size) Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(18.dp).background(if (light) c.divider else Color(0x26FFFFFF)))
            }
        }
    }
    }
}

@Composable
private fun CapsuleItem(
    item: NavItem,
    selected: Boolean,
    showName: Boolean,
    useTooltip: Boolean,
    staticFill: Color,
    onPlace: ((Float, Float) -> Unit)?,
    onCompose: (() -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = CapsuleItemShape
    val light = !c.dark
    val activeFg = if (Appearance.navAccentPill) c.onButton else Color.White
    val tint = if (selected) activeFg else if (light) (if (hovered) c.text else c.textSecondary) else if (hovered) Color(0xE6FFFFFF) else Color(0x99FFFFFF)
    val tintState = if (onPlace != null) androidx.compose.animation.animateColorAsState(
        tint, FluentMotion.tweenStd(160), label = "tint",
    ) else null
    val body = @Composable {
        Row(
            Modifier
                .height(38.dp)
                .clip(shape)
                .background(if (hovered && !selected) (if (light) c.subtleHover else Color(0x14FFFFFF)) else staticFill, shape)
                .iconLabel(if (showName) null else item.label)
                .semantics { this.selected = selected }
                .fluentClickable(source, true, shape, Role.Tab) { Navigator.goTab(tabOf(item.id)) }
                .padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (tintState != null) CapsuleItemVisual(item, showName, tintState)
            else {
                NavIcon(item, size = 18.dp, tint = tint)
                if (showName) FText(item.label, Modifier.padding(start = 8.dp), color = tint, style = Fluent.type.bodyStrong, maxLines = 1, softWrap = false)
            }
        }
    }
    // names that are not shown (a narrow window, the two utility pages) are in a tip
    // the place is reported by a box that is a direct child of the capsule row: inside the tooltip wrapper the position is relative to the wrapper, which put the
    // light pill at the left end (over Home) for every item that shows no name, Settings always
    Box(if (onPlace == null) Modifier else Modifier.onGloballyPositioned { onPlace(it.positionInParent().x, it.size.width.toFloat()) }) {
        // Keep a stable parent when selection changes, otherwise the label animation restarts at its end.
        if (useTooltip) Tooltip(item.label) { body() } else body()
    }
}

@Composable
private fun CapsuleItemVisual(
    item: NavItem,
    showName: Boolean,
    tintState: androidx.compose.runtime.State<Color>,
) {
    // Defer tintState.value reads to BasicText's ColorProducer draw phase so color fade frames never recompose.
    val tintProvider = remember(tintState) { { tintState.value } }
    NavIcon(item, size = 18.dp, tintProvider = tintProvider)
    AnimatedVisibility(
        showName,
        enter = fadeIn(FluentMotion.tweenIn(180)) + expandHorizontally(FluentMotion.tweenStd(200), expandFrom = Alignment.Start),
        exit = fadeOut(FluentMotion.tweenOut(100)) + shrinkHorizontally(FluentMotion.tweenStd(200), shrinkTowards = Alignment.Start),
    ) {
        Row {
            Box(Modifier.width(8.dp))
            FText(item.label, colorProvider = tintProvider, style = Fluent.type.bodyStrong, maxLines = 1, softWrap = false)
        }
    }
}
