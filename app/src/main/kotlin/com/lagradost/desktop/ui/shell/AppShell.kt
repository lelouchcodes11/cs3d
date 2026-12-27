package com.lagradost.desktop.ui.shell

import com.lagradost.desktop.ui.fluent.fluentShadow
import com.lagradost.desktop.ui.fluent.hairBorder

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import kotlinx.coroutines.launch
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.ui.Toasts
import com.lagradost.desktop.ui.components.SoftImage
import com.lagradost.desktop.ui.components.UiImageView
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Backdrop
import com.lagradost.desktop.ui.fluent.Themes
import com.lagradost.desktop.ui.fluent.Skins
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.NavItem
import com.lagradost.desktop.ui.fluent.NavIcon
import com.lagradost.desktop.ui.fluent.NavPaneCompact
import com.lagradost.desktop.ui.fluent.NavPaneOpen
import com.lagradost.desktop.ui.fluent.NavPosition
import com.lagradost.desktop.ui.fluent.NavStyle
import com.lagradost.desktop.ui.fluent.NavigationPane
import com.lagradost.desktop.ui.fluent.FluentSettings
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.primaryBorder
import com.lagradost.desktop.ui.fluent.primaryContent
import com.lagradost.desktop.ui.fluent.primaryFill
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.screens.details.DetailsScreen
import com.lagradost.desktop.ui.screens.downloads.DownloadsScreen
import com.lagradost.desktop.ui.screens.extensions.ExtensionsScreen
import com.lagradost.desktop.ui.screens.home.HomeScreen
import com.lagradost.desktop.ui.screens.library.LibraryScreen
import com.lagradost.desktop.ui.screens.player.PlayerScreen
import com.lagradost.desktop.ui.screens.search.SearchScreen
import com.lagradost.desktop.ui.screens.settings.SettingsScreen
import com.lagradost.desktop.ui.screens.common.SectionPage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Cross page UI state of the shell */
val TopBarHeight = 52.dp

object ShellState {
    /** The top bar is see-through (pages with a full-bleed header) until the page scrolls */
    var topBarSolid by mutableStateOf(true)

    val searchFocus = FocusRequester()
    val settingsSearchFocus = FocusRequester()

    private val searchFocusTargets = HashSet<Any>()
    private val extensionSearchTargets = HashSet<Any>()
    private val openSearchSuggestionPopups = HashSet<Any>()

    val hasMountedSearchFocus: Boolean get() = searchFocusTargets.isNotEmpty()
    val hasMountedExtensionSearch: Boolean get() = extensionSearchTargets.isNotEmpty()
    val hasOpenSearchSuggestions: Boolean get() = openSearchSuggestionPopups.isNotEmpty()

    fun registerSearchFocusTarget(): () -> Unit {
        val token = Any()
        searchFocusTargets.add(token)
        return { searchFocusTargets.remove(token) }
    }

    fun registerExtensionSearchTarget(): () -> Unit {
        val token = Any()
        extensionSearchTargets.add(token)
        return { extensionSearchTargets.remove(token) }
    }

    fun registerOpenSearchSuggestions(): () -> Unit {
        val token = Any()
        openSearchSuggestionPopups.add(token)
        return { openSearchSuggestionPopups.remove(token) }
    }

    /** Home (floating bar look): the search of the extension shown there is open as a box instead of a button */
    var homeSearchOpen by mutableStateOf(false)

    /** The bottom dock slides away while a page is scrolled down and comes back when it is scrolled up (or the pointer goes to the bottom edge) */
    var dockHidden by mutableStateOf(false)

    /** The window title (the player shows what is playing) */
    var windowTitle by mutableStateOf(if (com.lagradost.desktop.platform.MultiInstance.number > 1) "CloudStream (${com.lagradost.desktop.platform.MultiInstance.number})" else "CloudStream")
    var searchText by mutableStateOf("")

    /** Artwork whose colours tint the window behind the pages (Appearance > Backdrop > Ambient) */
    var ambientUrl by mutableStateOf<String?>(null)
    var ambientHeaders by mutableStateOf<Map<String, String>?>(null)

    /** What the Home page offers the top bar (the floating-dock look has no header of its own on Home) */
    var homeActions by mutableStateOf<HomeActions?>(null)
}

class HomeActions(val customise: (() -> Unit)?, val reload: () -> Unit)

/** The floating dock's width plus its margins: pages without artwork under the dock start after it, full-bleed pages use [LocalDockStart] for their text */
val DockRoom = 92.dp

/** How far from the window's left edge a full-bleed page (Home, a title page) starts its content: 0 unless the floating dock floats over the artwork */
val LocalDockStart = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

/** Pages with a full-bleed header call this: the top bar becomes solid once [scrolled] */
@Composable
fun TopBarOverlay(scrolled: Boolean) {
    if (!LocalPageActive.current) return
    // two pages are composed while one replaces the other: the one that goes must not hand the bar back to "solid" after the new one made it see-through
    val token = remember { Any() }
    LaunchedEffect(scrolled) { overlayOwner = token; ShellState.topBarSolid = scrolled }
    DisposableEffect(Unit) { onDispose { if (overlayOwner === token) { overlayOwner = null; ShellState.topBarSolid = true } } }
}

private var overlayOwner: Any? = null

/** A page names the artwork it shows; the ambient backdrop takes its colours */
@Composable
fun AmbientArtwork(url: String?, headers: Map<String, String>? = null) {
    if (!LocalPageActive.current) return
    LaunchedEffect(url) {
        if (url.isNullOrBlank()) return@LaunchedEffect
        ShellState.ambientUrl = url
        ShellState.ambientHeaders = headers
    }
}

internal val navItems = listOf(
    NavItem("home", "Home", Icons.Home),
    NavItem("search", "Search", Icons.Search),
    NavItem("library", "Library", Icons.Library),
    NavItem("schedule", "Schedule", Icons.Calendar, badge = { com.lagradost.desktop.notify.UpdateNotices.unread > 0 }),
    NavItem("downloads", "Downloads", Icons.Download),
)
internal val footerItems = listOf(
    NavItem("settings", "Settings", Icons.Settings),
)

internal fun tabOf(id: String): Tab = when (id) {
    "home" -> Tab.Home
    "search" -> Tab.Search
    "library" -> Tab.Library
    "schedule" -> Tab.Schedule
    "downloads" -> Tab.Downloads
    "extensions" -> Tab.Extensions
    else -> Tab.Settings
}

internal fun Tab.id(): String = when (this) {
    Tab.Home -> "home"
    Tab.Search -> "search"
    Tab.Library -> "library"
    Tab.Schedule -> "schedule"
    Tab.Downloads -> "downloads"
    Tab.Extensions -> "extensions"
    Tab.Settings -> "settings"
}

/** Room the floating bottom dock takes at the bottom of a page (0 with any other navigation): scrolling pages add it to their end padding so the last row can be lifted clear of the dock */
val LocalDockInset = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

private val DockInset = 78.dp

@Composable
fun AppShell() {
    val c = Fluent.colors
    // Isolate Navigator.current reads behind derivedStateOf booleans so regular route changes
    // (Home <-> Search <-> Library <-> Details <-> Settings) do not recompose AppShell itself.
    val isFullWindow by remember {
        androidx.compose.runtime.derivedStateOf {
            val r = Navigator.current.route
            r is Route.Player || r is Route.Setup
        }
    }
    val isPlayerRoute by remember {
        androidx.compose.runtime.derivedStateOf { Navigator.current.route is Route.Player }
    }
    val showNewEpisodesPopup by remember {
        androidx.compose.runtime.derivedStateOf {
            val r = Navigator.current.route
            r !is Route.Player && r != Route.Schedule
        }
    }
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow { Navigator.current.id }.collect {
            ShellState.dockHidden = false
            ShellState.homeSearchOpen = false
        }
    }
    // Arabic (and the other right-to-left languages): the screens are laid out from the right; the title bar above stays as Windows draws it
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalLayoutDirection provides if (com.lagradost.desktop.i18n.Tr.rtl) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr,
        LocalPageStates provides rememberSaveableStateHolder(),
    ) {
    Box(Modifier.fillMaxSize().background(c.bg)) {
        ScreenWarmup()
        SupportPrompt.Effect()
        if (isFullWindow) {
            // the player and the setup wizard own the whole window; the player keeps the usual left-to-right order of a video player (time line, buttons)
            if (isPlayerRoute) androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
            ) { PageHost() } else PageHost()
        } else {
            AmbientBackdrop()
            val position = Appearance.navPosition
            val style = Appearance.navStyle
            val railRoom = if (style == NavStyle.Labels) NavPaneOpen.dp else NavPaneCompact.dp
            val skin = Skins.spec
            // the complete interface of a special theme (Netflix): its own navigation over a page that runs edge to edge
            if (skin != null) {
                ContentArea(RoundedCornerShape(0.dp), edge = true)
            } else when (position) {
                // edge to edge: the page runs under the floating bar (a capsule at the top) or the floating dock (a pill at the left)
                NavPosition.Floating -> ContentArea(RoundedCornerShape(0.dp), edge = true)
                NavPosition.Dock -> {
                    ContentArea(RoundedCornerShape(0.dp), edge = true)
                    FloatingDock(Modifier.align(Alignment.CenterStart).padding(start = 16.dp))
                }
                NavPosition.Left -> {
                    Row(Modifier.fillMaxSize()) {
                        // the rail keeps its room all the time; the hover pane opens over the page, so the page never jumps
                        Box(Modifier.width(railRoom))
                        ContentArea(RoundedCornerShape(topStart = FluentShapes.overlay))
                    }
                    SideRail(Modifier.align(Alignment.CenterStart), end = false)
                }
                NavPosition.Right -> {
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f)) { ContentArea(RoundedCornerShape(topEnd = FluentShapes.overlay)) }
                        Box(Modifier.width(railRoom))
                    }
                    SideRail(Modifier.align(Alignment.CenterEnd), end = true)
                }
                NavPosition.Top -> ContentArea(RoundedCornerShape(0.dp), topNav = true)
                NavPosition.Bottom -> {
                    ContentArea(RoundedCornerShape(0.dp))
                    // with auto hide the dock comes back when the pointer goes to the bottom edge (and stays while it is on the dock)
                    if (Appearance.dockAutoHide) Box(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(40.dp).pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                                    if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Move || e.type == androidx.compose.ui.input.pointer.PointerEventType.Enter) ShellState.dockHidden = false
                                }
                            }
                        },
                    )
                    BottomDock(Modifier.align(Alignment.BottomCenter))
                }
            }
        }
        ToastLayer()
        if (showNewEpisodesPopup) NewEpisodesPopup()
        if (com.lagradost.desktop.tools.FrameStats.enabled) com.lagradost.desktop.tools.GpuBenchLayer()
        com.lagradost.desktop.ui.CloudflareSolveBar()
        com.lagradost.desktop.update.UpdateUi.Banner()
    }
    }
}

/** Artwork colours behind everything: the page's artwork decoded tiny and stretched, under a scrim */
@Composable
internal fun AmbientBackdrop() {
    val c = Fluent.colors
    if (Appearance.backdrop != Backdrop.Ambient) return
    val renderPolicy = com.lagradost.desktop.ui.fluent.LocalImageRenderPolicy.current
    val light = renderPolicy?.light ?: LocalUiMotionPolicy.current.light
    val softwareRenderer = renderPolicy?.softwareRenderer ?: LocalUiMotionPolicy.current.softwareRenderer
    val crossfadeMs = renderPolicy?.imageCrossfadeMs ?: LocalUiMotionPolicy.current.imageCrossfadeMs
    if (!light && !softwareRenderer) {
        Crossfade(
            ShellState.ambientUrl,
            animationSpec = if (crossfadeMs == 0) snap() else FluentMotion.tweenStd(700),
            label = "ambient",
        ) { url ->
            if (url != null) SoftImage(
                url,
                ShellState.ambientHeaders,
                Modifier.fillMaxSize().testTag("ambient-soft-backdrop").graphicsLayer { scaleX = 1.3f; scaleY = 1.3f },
                alpha = if (c.dark) 0.5f else 0.35f,
                tiny = true,
            )
        }
    }
    val scrimBrush = remember(c.bg) {
        Brush.verticalGradient(listOf(c.bg.copy(alpha = 0.5f), c.bg.copy(alpha = 0.8f), c.bg.copy(alpha = 0.92f)))
    }
    Box(Modifier.fillMaxSize().background(scrimBrush))
}

/** The page layer: rounded where it meets the navigation, see-through to the ambient backdrop */
@Composable
private fun ContentArea(shape: Shape, topNav: Boolean = false, edge: Boolean = false) {
    val c = Fluent.colors
    val layer = if (Appearance.backdrop == Backdrop.Ambient) c.layer.copy(alpha = if (c.dark) 0.62f else 0.7f) else if (edge) c.bg else c.layer
    Box(
        Modifier
            .fillMaxSize()
            .clip(shape)
            .background(layer, shape)
            .let { if (edge) it else it.hairBorder(c.stroke, shape) },
    ) {
        // the user's own picture, dimmed with the page colour so the text stays readable
        if (Appearance.wallpaper.isNotBlank()) {
            val ctx = coil3.compose.LocalPlatformContext.current
            val request = remember(Appearance.wallpaper) {
                coil3.request.ImageRequest.Builder(ctx)
                    .data(java.io.File(Appearance.wallpaper))
                    .size(1920, 1080)
                    .precision(coil3.size.Precision.INEXACT)
                    .build()
            }
            coil3.compose.AsyncImage(
                request,
                null,
                Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                filterQuality = androidx.compose.ui.graphics.FilterQuality.Low,
            )
            Box(Modifier.fillMaxSize().background(layer.copy(alpha = Appearance.wallpaperDim)))
        }
        // with the dock the page runs the whole height and scrolls under the floating dock (a page that ended above it left a flat band across the bottom);
        // scrolling pages add LocalDockInset to their end padding
        val dock = Appearance.navPosition == NavPosition.Bottom
        Box(
            Modifier.fillMaxSize()
                .let { if (dock && Appearance.dockAutoHide) it.nestedScroll(dockScroll) else it },
        ) {
            androidx.compose.runtime.CompositionLocalProvider(LocalDockInset provides (if (dock) DockInset else 0.dp)) { PageHost() }
        }
        val skin = Skins.spec
        if (skin != null) SkinTopBar(skin) else if (Appearance.navPosition == NavPosition.Floating) FloatingTopBar() else TopBar(topNav)
    }
}

/**
 * Side rail (left or right). Hover style: a narrow icon rail that opens (with the names) over the page while the pointer is
 * on it; Icons: never opens; Labels: always open, the page leaves room for it.
 */
@Composable
internal fun SideRail(modifier: Modifier, end: Boolean) {
    val c = Fluent.colors
    val style = Appearance.navStyle
    var hovered by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    // a short delay each way: sweeping the pointer across the edge does not flash the pane
    LaunchedEffect(hovered, style) {
        when (style) {
            NavStyle.Labels -> open = true
            NavStyle.Icons -> open = false
            NavStyle.Hover -> if (hovered) { delay(150); open = true } else { delay(250); open = false }
        }
    }
    val floating = open && style == NavStyle.Hover
    val shape = if (end) RoundedCornerShape(topStart = FluentShapes.overlay, bottomStart = FluentShapes.overlay) else RoundedCornerShape(topEnd = FluentShapes.overlay, bottomEnd = FluentShapes.overlay)
    val glass = Appearance.glass
    NavigationPane(
        items = navItems,
        footerItems = footerItems,
        selectedId = Navigator.selectedTab.id(),
        expanded = open,
        canGoBack = Navigator.canGoBack,
        onBack = { Navigator.back() },
        onToggle = {},
        onSelect = { Navigator.goTab(tabOf(it.id)) },
        footer = { AccountButton(open) },
        showMenuButton = false,
        showBack = !com.lagradost.desktop.platform.WinChrome.windowedBar,
        header = { BrandMark(open) },
        modifier = modifier
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        when (e.type) {
                            PointerEventType.Enter, PointerEventType.Move -> hovered = true
                            PointerEventType.Exit -> hovered = false
                        }
                    }
                }
            }
            .let { if (floating) it.fluentShadow(24.dp, shape, clip = false) else it }
            .background(if (floating) c.flyout else Color.Transparent, shape)
            .then(if (floating) Modifier.hairBorder(c.stroke, shape) else Modifier),
    )
}

/** What the pages in the history remember while another page is shown (where a list stands, what is open) */
private val LocalPageStates = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.saveable.SaveableStateHolder?> { null }

/** True only for the currently visible page; false for top-level tabs kept warm offstage. */
// Tab activation changes frequently. Only observers of visibility should recompose.
val LocalPageActive = androidx.compose.runtime.compositionLocalOf { true }

private val InactiveTabMotionPolicy = com.lagradost.desktop.ui.fluent.UiMotionPolicy(
    windowActive = false,
    motion = com.lagradost.desktop.ui.fluent.Motion.Off,
    light = true,
)

/**
 * Keeps up to [MAX_WARM_TABS] visited top-level tab compositions mounted offstage (0 measure, 0 layout, 0 draw,
 * paused animations/timers) so switching between Home, Search, Library, Schedule, Downloads, Extensions, and Settings
 * is instantaneous (< 5 ms) instead of tearing down and rebuilding entire screens (150–300 ms stalls).
 */
internal object PageHostCache {
    private const val MAX_WARM_TABS = 7
    private val trimVersion = androidx.compose.runtime.mutableIntStateOf(0)

    internal fun version(): Int = trimVersion.intValue

    /** Evicts all inactive cached tab compositions (called on minimize, playback entry, or memory pressure). */
    fun trim() {
        if (java.awt.EventQueue.isDispatchThread()) {
            trimVersion.intValue++
        } else {
            java.awt.EventQueue.invokeLater { trimVersion.intValue++ }
        }
    }

    internal fun cacheKeyFor(route: Route): String? = when (route) {
        Route.Home -> "tab:Home"
        Route.Library -> "tab:Library"
        Route.Schedule -> "tab:Schedule"
        Route.Downloads -> "tab:Downloads"
        Route.Extensions -> "tab:Extensions"
        is Route.Search -> if (route.query.isNullOrBlank() && route.only == null) "tab:Search" else null
        is Route.Settings -> if (route.page == null) "tab:Settings" else null
        else -> null
    }

    internal fun maxSlots(): Int = when {
        Appearance.light || lowOnMemory() -> 0
        Appearance.limitPreloading -> 2 // Home and the foreground tab
        else -> MAX_WARM_TABS
    }
}

/**
 * Skips measure, layout, draw, and pointer hit-testing completely while [hidden] is true,
 * keeping the Compose tree and lazy list state warm in memory at zero frame cost.
 */
private fun Modifier.offstage(hidden: Boolean): Modifier = if (!hidden) this else layout { _, _ -> layout(0, 0) {} }

@Composable
private fun PageHost() {
    // kept by the shell, not here: the video page is shown by another copy of this host (it owns the whole window), and with a holder of its own
    // every page forgot where it stood once a video had played (Home back at its top, a series back above its episodes)
    val holder = LocalPageStates.current ?: rememberSaveableStateHolder()
    val entry = Navigator.current
    val currentRoute = entry.route
    val isPlayer = currentRoute is Route.Player

    val currentWarmKey = PageHostCache.cacheKeyFor(currentRoute)
    val maxSlots = PageHostCache.maxSlots()
    // Rebuild the set on every trim, even when the slot budget is unchanged.
    // The visible tab keeps its Compose key. A zero budget must never mount it twice.
    val trimTick = PageHostCache.version()
    val warmSlots = remember(trimTick, isPlayer, maxSlots) { androidx.compose.runtime.mutableStateMapOf<String, Entry>() }
    val warmOrder = remember(trimTick, isPlayer, maxSlots) { ArrayDeque<String>() }

    if (currentWarmKey != null && !isPlayer && maxSlots > 0) {
        val existing = warmSlots[currentWarmKey]
        if (existing == null || existing.route != entry.route) {
            warmSlots[currentWarmKey] = entry
        }
        warmOrder.remove(currentWarmKey)
        warmOrder.addLast(currentWarmKey)
        while (warmOrder.size > maxSlots) {
            // Keep Home cached whenever possible since returning to Home is the most frequent transition
            val evictIdx = warmOrder.indexOfFirst { it != "tab:Home" && it != currentWarmKey }
            if (evictIdx < 0) break
            val evictKey = warmOrder.removeAt(evictIdx)
            warmSlots.remove(evictKey)
        }
    }

    val animatePage = !isPlayer && !com.lagradost.desktop.platform.Graphics.isSoftwareRenderer && Appearance.motion != com.lagradost.desktop.ui.fluent.Motion.Off
    // Seed the first frame before layout. Resetting opacity from a launched effect flashed the
    // new page at full brightness and then blanked it, especially during rapid tab switches.
    val pageModifier = if (animatePage) {
        val progress = remember(entry.id) { androidx.compose.animation.core.Animatable(0f) }
        val back = remember(entry.id) { Navigator.lastWasBack }
        val slide = !back && Appearance.motion == com.lagradost.desktop.ui.fluent.Motion.Full
        LaunchedEffect(progress) {
            progress.animateTo(1f, FluentMotion.tweenIn(if (back) 160 else 235))
        }
        Modifier.fillMaxSize().graphicsLayer {
            val p = progress.value
            alpha = 0.68f + 0.32f * p
            translationY = if (slide) (1f - p) * 7.dp.toPx() else 0f
        }
    } else Modifier.fillMaxSize()

    Box(Modifier.fillMaxSize()) {
        // Mounted warm top-level tab slots (inactive slots run offstage at 0 layout/draw/animation cost)
        if (!isPlayer && warmSlots.isNotEmpty()) {
            warmSlots.entries.forEach { (slotKey, slotEntry) ->
                val isActive = currentWarmKey == slotKey
                androidx.compose.runtime.key(slotKey) {
                    val slotMod = if (isActive) pageModifier else Modifier.offstage(hidden = true)
                    Box(slotMod) {
                        val basePolicy = com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current
                        androidx.compose.runtime.CompositionLocalProvider(
                            com.lagradost.desktop.core.LocalNavEntry provides slotEntry,
                            LocalPageActive provides isActive,
                            com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy provides if (isActive) basePolicy else InactiveTabMotionPolicy,
                        ) {
                            holder.SaveableStateProvider(slotKey) {
                                Page(slotEntry)
                            }
                        }
                    }
                }
            }
        }

        // Active non-cached page (Details, Person, Section, Player, Setup, query Search, subpage Settings)
        if (currentWarmKey == null || isPlayer || maxSlots <= 0) {
            androidx.compose.runtime.key(entry.id) {
                Box(pageModifier) {
                    holder.SaveableStateProvider(entry.id) {
                        androidx.compose.runtime.CompositionLocalProvider(
                            com.lagradost.desktop.core.LocalNavEntry provides entry,
                            LocalPageActive provides true,
                        ) {
                            Page(entry)
                        }
                    }
                }
            }
        }
    }

    // pages that left the stack drop their saved state
    val ids = Navigator.stack.map { it.id }
    LaunchedEffect(ids) {
        // SaveableStateHolder keeps what it has seen; popped entries are removed here
        lastSeen.filter { it !in ids }.forEach { holder.removeState(it) }
        lastSeen = ids
    }
}

private var lastSeen: List<Long> = emptyList()


/** Scrolling a page down (some distance, so a nudge does not count) hides the bottom dock, scrolling up brings it back; nothing is consumed */
private val dockScroll = object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
    private var travelled = 0f
    override fun onPreScroll(available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
        val dy = available.y
        if (dy < 0f) {
            travelled = minOf(travelled, 0f) + dy
            if (travelled < -48f) ShellState.dockHidden = true
        } else if (dy > 0f) {
            travelled = maxOf(travelled, 0f) + dy
            if (travelled > 24f) ShellState.dockHidden = false
        }
        return androidx.compose.ui.geometry.Offset.Zero
    }
}

/** Less than 1.5 GB of the PC's memory is free: the app should not take more for work nobody asked for */
private fun lowOnMemory(): Boolean = runCatching {
    (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).freeMemorySize < 1_500L * 1024 * 1024
}.getOrDefault(false)

@Composable
private fun ScreenWarmup() {
    if (System.getProperty("cloudstream.warmup") == "false") return
    // On smaller machines wait for real playback before starting proxy servers, mpv and the overlay.
    if (Appearance.light || Appearance.limitPreloading) return
    LaunchedEffect(Unit) {
        val startup = com.lagradost.desktop.ui.Startup
        val pm = com.lagradost.cloudstream3.plugins.PluginManager
        startup.revealed.await()
        if (Appearance.light || lowOnMemory()) return@LaunchedEffect
        withTimeoutOrNull(60_000L) {
            pm.localPluginsReady.await()
            pm.onlinePluginsReady.await()
        }
        delay(2500)
        // Off-EDT warmup only: pre-load heavy screen & player classes + native proxies without touching the UI thread
        // (eliminates the 60-frame awaitCalmFrames idle spin and 100–250 ms offscreen EDT composition stalls on Home).
        if (Appearance.light || lowOnMemory() || Navigator.current.route is Route.Player) return@LaunchedEffect
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.lagradost.desktop.player.HlsProxy.warmUp(); com.lagradost.desktop.player.DashProxy.warmUp(); com.lagradost.desktop.player.RangeProxy.warmUp() }
            runCatching { com.lagradost.desktop.torrent.TorrentEngine.isTorrent(null) }
            runCatching {
                val m = com.lagradost.desktop.player.Mpv.INSTANCE
                m.mpv_create()?.let { core ->
                    try {
                        for ((k, v) in listOf("vo" to "null", "ao" to "null", "idle" to "yes", "config" to "no")) m.mpv_set_option_string(core, k, v)
                        m.mpv_initialize(core)
                    } finally {
                        m.mpv_terminate_destroy(core)
                    }
                }
            }
        }
        // Prewarm the pooled GPU overlay window once the user has been idle for 3 s without spinning withFrameNanos
        if (com.lagradost.desktop.ui.screens.player.NativeVideo.available() && !Appearance.light && !lowOnMemory()) {
            val deadline = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < deadline) {
                if (Navigator.current.route is Route.Player || Appearance.light || lowOnMemory()) return@LaunchedEffect
                val idleMs = System.currentTimeMillis() - com.lagradost.desktop.ui.fluent.InputMode.lastInputAt
                if (Navigator.current.route == Route.Home && idleMs >= 3_000L) {
                    java.awt.Window.getWindows().firstOrNull { it is androidx.compose.ui.awt.ComposeWindow && it.isShowing }
                        ?.let { runCatching { com.lagradost.desktop.ui.screens.player.OverlayPool.prewarm(it) } }
                    break
                }
                delay((3_000L - idleMs).coerceIn(500L, 3_000L))
            }
        }
    }
}

/**
 * True for a page built off-screen by the warm-up: it must not act as the page in front. The Search page built that way took the keyboard focus
 * into its hidden box while Home was in front (typed keys went nowhere) and cleared the search text and the remembered results.
 */
val LocalWarmup = androidx.compose.runtime.staticCompositionLocalOf { false }

@Composable
private fun Page(entry: Entry) {
    val r = entry.route
    // floating dock: pages with artwork (Home, a title) run under it and keep their text clear of it; the others start after it
    val floating = Appearance.navPosition == NavPosition.Dock && r !is Route.Player && r !is Route.Setup
    val bleed = r is Route.Home || r is Route.Details
    if (floating && bleed) androidx.compose.runtime.CompositionLocalProvider(LocalDockStart provides DockRoom) { PageBody(entry) }
    else if (floating) Box(Modifier.fillMaxSize().padding(start = DockRoom)) { PageBody(entry) }
    else PageBody(entry)
}

@Composable
private fun PageBody(entry: Entry) {
    when (val r = entry.route) {
        Route.Home -> HomeScreen()
        is Route.Search -> SearchScreen(r)
        is Route.Person -> com.lagradost.desktop.ui.screens.person.PersonScreen(r)
        is Route.FullCast -> com.lagradost.desktop.ui.screens.details.FullCastScreen(r)
        Route.History -> com.lagradost.desktop.ui.screens.history.HistoryScreen()
        Route.Library -> LibraryScreen()
        Route.Schedule -> com.lagradost.desktop.ui.screens.schedule.ScheduleScreen()
        Route.Stats -> com.lagradost.desktop.ui.screens.stats.StatsScreen()
        Route.Downloads -> DownloadsScreen()
        Route.Extensions -> ExtensionsScreen()
        is Route.Settings -> SettingsScreen(r)
        is Route.Details -> DetailsScreen(entry, r)
        is Route.Section -> SectionPage(r)
        is Route.Player -> PlayerScreen(entry, r)
        is Route.Icons -> com.lagradost.desktop.ui.screens.IconGalleryPage(r.start)
        Route.Setup -> com.lagradost.desktop.ui.screens.setup.SetupScreen()
    }
}

private fun titleOf(route: Route): String? = when (route) {
    Route.Home -> null
    is Route.Search -> null
    // these pages have a big header of their own
    is Route.Person -> null
    is Route.FullCast -> null
    Route.History -> null
    Route.Library -> null
    Route.Schedule -> null
    Route.Stats -> null
    Route.Downloads -> null
    Route.Extensions -> null
    is Route.Settings -> null
    is Route.Details -> null
    is Route.Section -> null
    is Route.Player -> null
    is Route.Icons -> "Icons"
    Route.Setup -> null
}

/**
 * The bar over the page: title, global search, the Home provider. With the navigation at the top it also carries the
 * page tabs; with the dock at the bottom it carries Back and the profile.
 */
@Composable
internal fun TopBar(topNav: Boolean, onCompose: (() -> Unit)? = null) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    val c = Fluent.colors
    val solid = ShellState.topBarSolid
    val glass = Appearance.glass
    val bgState = androidx.compose.animation.animateColorAsState(
        if (solid) (if (glass && Appearance.navPosition != NavPosition.Floating) c.layer.copy(alpha = 0.86f) else (if (Appearance.navPosition == NavPosition.Floating) c.bg else c.layer).copy(alpha = 0.96f)) else Color.Transparent,
        FluentMotion.tweenStd(220), label = "topbar",
    )
    val dock = Appearance.navPosition == NavPosition.Bottom
    val floating = Appearance.navPosition == NavPosition.Dock
    val onHome by remember { androidx.compose.runtime.derivedStateOf { Navigator.current.route is Route.Home } }
    // the Search page has its own big box until a search is made: a second one at the top would only repeat it
    val searchLanding by remember {
        androidx.compose.runtime.derivedStateOf {
            (Navigator.current.route as? Route.Search)?.let { it.query.isNullOrBlank() } == true
        }
    }
    val routeTitle by remember { androidx.compose.runtime.derivedStateOf { titleOf(Navigator.current.route) } }
    val searchOnly by remember {
        androidx.compose.runtime.derivedStateOf { (Navigator.current.route as? Route.Search)?.only }
    }
    val downloadPill = rememberDownloadPillState()
    Box(
        Modifier
            .fillMaxWidth()
            .height(TopBarHeight)
            .drawBehind { drawRect(bgState.value) }
            .padding(horizontal = 12.dp),
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            // the title bar above the app has Back while the window is not maximized
            if ((topNav || dock || floating) && !com.lagradost.desktop.platform.WinChrome.windowedBar) {
                IconButton(Icons.Back, { Navigator.back() }, Modifier.noWindowDrag("topBack"), enabled = Navigator.canGoBack, tooltip = "Back (Alt+Left)", size = com.lagradost.desktop.ui.fluent.BackMetrics.bar, iconSize = com.lagradost.desktop.ui.fluent.BackMetrics.icon)
                Box(Modifier.width(6.dp))
            }
            if (topNav) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (item in navItems) TopTab(item)
                }
                Box(Modifier.width(12.dp))
            } else {
                val title = routeTitle
                if (title != null) FText(title, style = Fluent.type.subtitle, maxLines = 1, modifier = Modifier.widthIn(max = 320.dp))
            }
            Box(Modifier.weight(1f))
            // the floating-dock look has no search box up here (Search is in the dock, Ctrl+K reaches it); every other look keeps it:
            // on the Home page the box searches the extension chosen at the right, everywhere else all of them
            if (!floating) {
                Box(Modifier.weight(3f).widthIn(min = 180.dp, max = 520.dp)) {
                    if (!searchLanding) GlobalSearchBox(Modifier.fillMaxWidth().noWindowDrag("search"), only = if (onHome) selectedHomeProvider() else searchOnly)
                }
                Box(Modifier.weight(1f))
            }
            if (onHome) {
                if (floating) ShellState.homeActions?.let { a ->
                    IconButton(Icons.Refresh, a.reload, Modifier.noWindowDrag("reload"), tooltip = "Reload the home page", kind = com.lagradost.desktop.ui.fluent.ButtonKind.Subtle, size = 36.dp)
                    Box(Modifier.width(6.dp))
                }
                ProviderSelector(Modifier.widthIn(max = 230.dp).noWindowDrag("provider"))
            }
            if (downloadPill.visible) {
                Box(Modifier.width(6.dp))
                DownloadPill(downloadPill, Modifier.noWindowDrag("downloadPill"))
            }
            if (topNav) {
                Box(Modifier.width(6.dp))
                for (item in footerItems) TopTab(item, iconOnly = true)
            }
            if (topNav || dock || floating) {
                Box(Modifier.width(6.dp))
                AccountAvatar()
            }
            // the caption buttons sit over a right-hand rail: only what the rail does not cover is left free
            val railRoom = if (Appearance.navStyle == NavStyle.Labels) NavPaneOpen.dp else NavPaneCompact.dp
            Box(Modifier.width(if (Appearance.navPosition == NavPosition.Right) (captionInset - railRoom).coerceAtLeast(0.dp) else captionInset))
        }
    }
}

/** A page tab of the top navigation: icon + name, the selected one on an accent pill */
@Composable
private fun TopTab(item: NavItem, iconOnly: Boolean = false) {
    val c = Fluent.colors
    val selected = Navigator.selectedTab.id() == item.id
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.pill
    val colored = Appearance.navAccentPill
    val hoverBgState = androidx.compose.animation.animateColorAsState(
        when {
            selected && colored -> c.button
            selected -> if (c.dark) Color(0x24FFFFFF) else Color(0x14000000)
            hovered -> c.subtleHover
            else -> Color.Transparent
        }, FluentMotion.tweenStd(160), label = "tab",
    )
    val fg = if (selected && colored) c.onButton else if (selected) c.text else c.textSecondary
    val body = @Composable {
        Row(
            Modifier.height(34.dp).clip(shape)
                .drawBehind { val col = hoverBgState.value; if (col.alpha > 0f) drawRect(col) }
                .noWindowDrag("tab-" + item.id)
                .fluentClickable(source, true, shape, Role.Tab) { Navigator.goTab(tabOf(item.id)) }
                .padding(horizontal = if (iconOnly) 9.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NavIcon(item, size = 16.dp, tint = fg)
            if (!iconOnly) {
                Box(Modifier.width(8.dp))
                FText(item.label, style = if (selected) Fluent.type.bodyStrong else Fluent.type.body, color = fg, maxLines = 1, softWrap = false)
            }
        }
    }
    if (iconOnly) Tooltip(item.label) { body() } else body()
}

/**
 * The floating dock: one tall dark pill at the left, icons only (the name shows beside the icon on hover), vertically centred over the page. The page
 * runs under it; the selected page has a thin accent bar at the pill's edge and a white icon.
 */
@Composable
internal fun FloatingDock(modifier: Modifier) {
    val c = Fluent.colors
    val light = !c.dark
    val isClassic = Appearance.theme == "classic" && !light
    val shape = RoundedCornerShape(28.dp)
    Column(
        modifier
            .width(56.dp)
            .fluentShadow(
                if (light) 12.dp else 18.dp,
                shape,
                clip = false,
                ambientColor = if (light) Color(0x40000000) else Color.Black,
                spotColor = if (light) Color(0x40000000) else Color.Black,
            )
            .clip(shape)
            .background(if (isClassic) Color(0xD90B0B10) else if (Appearance.glass) c.flyout.copy(alpha = 0.90f) else c.flyout, shape)
            .hairBorder(if (isClassic) Color(0x2BFFFFFF) else if (light) c.stroke else c.strokeStrong.copy(alpha = 0.5f), shape)
            .padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (item in navItems + footerItems) FloatingDockItem(item)
    }
}

@Composable
private fun FloatingDockItem(item: NavItem) {
    val c = Fluent.colors
    val selected = Navigator.selectedTab.id() == item.id
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val barState = animateDpAsState(if (selected) 20.dp else 0.dp, FluentMotion.tweenIn(220), label = "dockBar")
    val shape = RoundedCornerShape(14.dp)
    val colored = Appearance.navAccentPill
    val barColor = if (colored) c.button else c.accent
    Tooltip(item.label, side = true) {
        Box(
            Modifier.width(56.dp).height(46.dp).drawBehind {
                val h = barState.value.toPx()
                if (h > 0.5f) {
                    val w = 3.dp.toPx()
                    val x = 4.dp.toPx()
                    val r = 2.dp.toPx()
                    drawRoundRect(
                        color = barColor,
                        topLeft = androidx.compose.ui.geometry.Offset(x, (size.height - h) / 2f),
                        size = androidx.compose.ui.geometry.Size(w, h),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
                    )
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(40.dp).clip(shape)
                    .background(if (selected && colored) c.button.copy(alpha = 0.22f) else if (hovered) (if (c.dark) Color(0x18FFFFFF) else c.subtleHover) else Color.Transparent, shape)
                    .fluentClickable(source, true, shape, Role.Tab) { Navigator.goTab(tabOf(item.id)) },
                contentAlignment = Alignment.Center,
            ) {
                val ink = if (c.dark) Color.White else c.text
                NavIcon(item, size = 20.dp, tint = if (selected) (if (colored) c.accentText else ink) else if (hovered) ink.copy(alpha = 0.9f) else if (c.dark) Color(0x99FFFFFF) else c.textSecondary)
            }
        }
    }
}

/** The floating dock at the bottom: a glass pill with every page, the selected one on a quiet neutral pill */
@Composable
internal fun BottomDock(modifier: Modifier) {
    val c = Fluent.colors
    // 1 = the bottom dock is shown, 0 = it has slid away (only when "Hide the dock while scrolling" is on in Settings)
    val shownState = animateFloatAsState(if (Appearance.dockAutoHide && ShellState.dockHidden && !com.lagradost.desktop.ui.fluent.InputMode.touchUi) 0f else 1f, FluentMotion.tweenIn(220), label = "dockShown")
    val corner = (FluentShapes.overlay * 1.4f).coerceAtLeast(16.dp)
    val shape = RoundedCornerShape(corner)
    Row(
        modifier
            .padding(bottom = 14.dp)
            // slides down and fades while it is hidden (read inside the layer: no recomposition per frame)
            .graphicsLayer { val s = shownState.value; translationY = (1f - s) * (size.height + 40.dp.toPx()); alpha = s }
            // a soft shadow drawn by hand: Modifier.shadow with a large elevation drew a hard dark shape around the dock on some windows
            .let {
                if (Appearance.light) it
                else it.drawBehind {
                    val r = corner.toPx()
                    for (i in 1..5) {
                        val grow = i * 3.5f
                        drawRoundRect(
                            Color.Black.copy(alpha = 0.07f), topLeft = androidx.compose.ui.geometry.Offset(-grow, -grow * 0.4f + 5f),
                            size = androidx.compose.ui.geometry.Size(size.width + grow * 2, size.height + grow * 2 * 0.8f),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r + grow),
                        )
                    }
                }
            }
            .clip(shape)
            .background(c.flyout, shape)
            .hairBorder(c.strokeStrong.copy(alpha = 0.35f), shape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (item in navItems + footerItems) DockItem(item)
    }
}

@Composable
private fun DockItem(item: NavItem) {
    val c = Fluent.colors
    val selected = Navigator.selectedTab.id() == item.id
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val liftState = animateFloatAsState(if (hovered && Appearance.hoverZoomOn) 1.12f else 1f, FluentMotion.tweenIn(180), label = "dock")
    val pillState = animateDpAsState(if (selected) 26.dp else 0.dp, FluentMotion.tweenIn(260), label = "pill")
    val shape = RoundedCornerShape(FluentShapes.card.coerceAtLeast(10.dp))
    val colored = Appearance.navAccentPill
    val activeFg = if (colored) c.onButton else c.text
    val pillColor = if (selected) {
        if (colored) c.button
        else if (c.dark) Color(0x24FFFFFF) else Color(0x14000000)
    } else Color.Transparent
    Tooltip(item.label) {
        Column(
            Modifier.width(64.dp).clip(shape)
                .background(if (hovered) c.subtleHover else Color.Transparent, shape)
                .fluentClickable(source, true, shape, Role.Tab) { Navigator.goTab(tabOf(item.id)) }
                .padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.fillMaxWidth().height(30.dp)
                    .graphicsLayer { val s = liftState.value; scaleX = s; scaleY = s }
                    .drawBehind {
                        if (pillColor.alpha > 0f) {
                            val w = (pillState.value + 18.dp).toPx()
                            val h = size.height
                            val r = h / 2f
                            drawRoundRect(
                                color = pillColor,
                                topLeft = androidx.compose.ui.geometry.Offset((size.width - w) / 2f, 0f),
                                size = androidx.compose.ui.geometry.Size(w, h),
                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                NavIcon(item, size = 18.dp, tint = if (selected) activeFg else c.textSecondary)
            }
            FText(item.label, style = Fluent.type.caption, color = if (selected) c.text else c.textTertiary, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
internal fun AccountAvatar(shape: androidx.compose.ui.graphics.Shape = CircleShape, onClick: () -> Unit = { showAccountPicker() }) {
    val c = Fluent.colors
    val vm = appVm<HomeViewModel>()
    val account by vm.currentAccount.observeAsState()
    LaunchedEffect(Unit) { vm.currentAccount.value ?: runCatching { com.lagradost.cloudstream3.utils.DataStoreHelper.getCurrentAccount() }.getOrNull()?.let { vm.currentAccount.postValue(it) } }
    val a = account
    val avatarSource = rememberInteraction()
    val avatarHovered by avatarSource.collectIsHoveredAsState()
    Box(Modifier.size(32.dp).clip(shape).background(c.control).hairBorder(c.stroke, shape).noWindowDrag("avatar").fluentClickable(avatarSource, true, shape, Role.Button, onClick), contentAlignment = Alignment.Center) {
        if (a != null) {
            ProfileAvatar(a, 32.dp, playing = avatarHovered, shape = shape)
        } else {
            FText("?", color = c.textSecondary)
        }
    }
}

@Composable
private fun AccountButton(expanded: Boolean) {
    val c = Fluent.colors
    val vm = appVm<HomeViewModel>()
    val account by vm.currentAccount.observeAsState()
    LaunchedEffect(Unit) { vm.currentAccount.value ?: runCatching { com.lagradost.cloudstream3.utils.DataStoreHelper.getCurrentAccount() }.getOrNull()?.let { vm.currentAccount.postValue(it) } }
    val a = account
    val source = rememberInteraction()
    val shape = RoundedCornerShape(FluentShapes.row)
    Row(
        Modifier.padding(horizontal = 4.dp, vertical = 1.dp).fillMaxWidth().height(44.dp).clip(shape)
            .background(if (source.collectIsHoveredAsState().value) c.subtleHover else Color.Transparent, shape)
            .fluentClickable(source, true, shape, Role.Button) { showAccountPicker() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(c.control).hairBorder(c.stroke, CircleShape), contentAlignment = Alignment.Center) {
                if (a != null) ProfileAvatar(a, 28.dp) else FText("?", color = c.textSecondary)
            }
        }
        if (expanded) FText(a?.name ?: "Profile", Modifier.padding(end = 12.dp), maxLines = 1, softWrap = false)
    }
}

/**
 * The engine's toasts as small rounded bars at the bottom centre (they rise in, then leave on their own). The top right belonged to the pages' own buttons
 * (Refresh, Stats, Update all): a toast over them hid the very button that had just been pressed.
 */
@Composable
internal fun ToastLayer() {
    val c = Fluent.colors
    val dockRoom = if (Appearance.navPosition == NavPosition.Bottom) 84.dp else 0.dp
    Box(Modifier.fillMaxSize().padding(horizontal = 28.dp).padding(bottom = 28.dp + dockRoom), contentAlignment = Alignment.BottomCenter) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            for (toast in Toasts.current.toList()) {
                androidx.compose.runtime.key(toast.id) {
                    LaunchedEffect(toast.id) {
                        delay(if (toast.long) 7000 else 3500)
                        Toasts.dismiss(toast)
                    }
                    val shown = remember { androidx.compose.animation.core.MutableTransitionState(false) }.apply { targetState = true }
                    AnimatedVisibility(shown, enter = fadeIn(FluentMotion.tweenIn(200)) + androidx.compose.animation.slideInVertically(FluentMotion.tweenIn(320)) { it }) {
                        val shape = RoundedCornerShape(20.dp)
                        Row(
                            Modifier
                                .widthIn(max = 420.dp)
                                .fluentShadow(18.dp, shape, clip = false)
                                .background(c.flyout, shape)
                                .hairBorder(c.strokeStrong.copy(alpha = 0.4f), shape)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Info, size = 16.dp, tint = c.accentText)
                            Box(Modifier.width(12.dp))
                            FText(toast.text, maxLines = 6)
                        }
                    }
                }
            }
        }
    }
}

internal val brandLogo get() = com.lagradost.desktop.ui.components.brandLogo()

/** The app's mark at the top of the rail; the name joins it when the rail is open */
@Composable
private fun BrandMark(expanded: Boolean) {
    val c = Fluent.colors
    Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        brandLogo?.let { androidx.compose.foundation.Image(it, "CloudStream", Modifier.size(32.dp)) }
        if (expanded) {
            Box(Modifier.width(12.dp))
            FText("CloudStream", style = Fluent.type.bodyLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), color = c.text, maxLines = 1, softWrap = false)
        }
    }
}
