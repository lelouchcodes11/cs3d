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
import com.lagradost.desktop.ui.fluent.LeftToRight
import com.lagradost.desktop.ui.fluent.visual
import androidx.compose.ui.layout.onGloballyPositioned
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
    val onHome = Navigator.current.route is com.lagradost.desktop.core.Route.Home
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
        // what is at the right decides how much room the capsule has: on Home the extension chooser is wide
        // the same on every page, so the capsule does not move or change when you go from Home to another page
        val rightNeed = if (ShellState.homeSearchOpen && onHome) 640.dp else 404.dp
        val wide = maxWidth / 2 >= rightNeed + 250.dp
        val tight = maxWidth / 2 < rightNeed + 150.dp
        val narrow = maxWidth < 760.dp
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
            // a window of half a screen (snapped, or the smallest): the search and reload buttons would sit under the capsule; Ctrl+K and the Search page remain
            if (onHome) {
                // no extension chosen yet: the same box searches all of them
                if (!narrow) ExtensionSearch(selectedHomeProvider())
                if (!narrow) ShellState.homeActions?.let { a ->
                    IconButton(Icons.Refresh, a.reload, Modifier.noWindowDrag("reload"), tooltip = "Reload the home page", kind = ButtonKind.Subtle, size = 36.dp)
                    Box(Modifier.width(6.dp))
                }
                ProviderSelector(Modifier.widthIn(max = if (narrow) 176.dp else 200.dp).noWindowDrag("provider"))
                Box(Modifier.width(8.dp))
            }
            AccountAvatar()
            Box(Modifier.width(captionInset))
        }
        }
        NavCapsule(
            compact = !wide,
            modifier = if (tight) Modifier.align(Alignment.CenterStart).padding(start = 64.dp) else Modifier.align(Alignment.Center),
        )
    }
}

/**
 * Home: a search that looks only in the extension shown there (the Search page looks in all of them). A button that opens into a box;
 * Ctrl+K opens it too, and it closes when it loses the focus.
 */
@Composable
internal fun ExtensionSearch(provider: String?) {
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
        GlobalSearchBox(Modifier.width(280.dp).noWindowDrag("extSearch"), only = provider, onBlur = { if (ShellState.searchText.isBlank()) ShellState.homeSearchOpen = false }, onDone = { ShellState.homeSearchOpen = false })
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
    onCompose: (() -> Unit)? = null,
    onItemCompose: ((String) -> Unit)? = null,
) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val c = Fluent.colors
    val items = remember(navItems, footerItems) { navItems + footerItems }
    val selected = items.indexOfFirst { it.id == Navigator.selectedTab.id() }
    val glide = !Appearance.light && Appearance.motion != com.lagradost.desktop.ui.fluent.Motion.Off
    // Store measured item bounds in plain arrays so sibling expand/shrink animations never trigger
    // NavCapsule + 7x CapsuleItem recomposition cascades; only bump selectedSpotVersion when the selected item's rect changes.
    val spotX = remember(items.size) { FloatArray(items.size) }
    val spotW = remember(items.size) { FloatArray(items.size) }
    val spotReady = remember(items.size) { BooleanArray(items.size) }
    val selectedSpotVersion = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    selectedSpotVersion.intValue
    val target = if (glide && selected in items.indices && spotReady[selected]) spotX[selected] to spotW[selected] else null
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
        if (target != null && selected >= 0) {
            val spec = FluentMotion.springSoft<Float>()
            val pillX = animateFloatAsState(target.first, spec, label = "pillX")
            val pillW = animateFloatAsState(target.second, spec, label = "pillW")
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
                    showName = i < navItems.size && (!compact || i == selected),
                    staticFill = if (!glide && i == selected) pillColor else Color.Transparent,
                    onPlace = if (!glide) null else { x, w ->
                        val changed = !spotReady[i] || spotX[i] != x || spotW[i] != w
                        if (changed) {
                            spotX[i] = x
                            spotW[i] = w
                            spotReady[i] = true
                            if (i == selected) {
                                selectedSpotVersion.intValue++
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
        if (showName) body() else Tooltip(item.label) { body() }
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
        enter = fadeIn(FluentMotion.tweenIn(200)) + expandHorizontally(FluentMotion.tweenIn(260)),
        exit = fadeOut(FluentMotion.tweenOut(120)) + shrinkHorizontally(FluentMotion.tweenOut(200)),
    ) {
        Row {
            Box(Modifier.width(8.dp))
            FText(item.label, colorProvider = tintProvider, style = Fluent.type.bodyStrong, maxLines = 1, softWrap = false)
        }
    }
}
