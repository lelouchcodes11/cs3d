package com.lagradost.desktop.ui.screens.settings

import com.lagradost.desktop.ui.fluent.cardSurface
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.hoverEdge

import com.lagradost.desktop.ui.fluent.smoothWheel
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll as verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.ui.LegacyContent
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.lightShadow
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.lagradost.desktop.ui.fluent.FluentScrollbar
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.shell.TopBarHeight

/** The groups of the list on the left: a caption over the pages that belong together */
private enum class Section(val title: String) {
    App("App"),
    Content("Content and accounts"),
    System("System"),
}

/**
 * A page of Settings. [hidden]: a page of its own kind (no rows to search). [folded]: not in the list on the left nor on the overview (a short list,
 * Nuvio-style), reached from its [home] page, and found by the search like every other page.
 */
private enum class Page(val id: String, val title: String, val glyph: String, val tint: Long, val about: String, val section: Section? = null, val hidden: Boolean = false, val folded: Boolean = false) {
    /** The page Settings opens on: what is worth a look right now, the settings people change most, and a card for every page */
    Overview("overview", "Overview", Icons.Home, 0xFF8B95A7, "What needs a look, the settings you change most, and every page"),

    General("general", "General", Icons.Settings, 0xFF6E7BF2, "App language, downloads, the window and performance", Section.App),
    Appearance("ui", "Appearance", Icons.Personalize, 0xFFD6409F, "Themes, colours, layout and what the pages show", Section.App),
    Colors("colors", "Colors", Icons.Theme, 0xFFAF52DE, "Colour palettes, the accent colour and the colour of buttons", Section.App, folded = true),
    Player("player", "Player", Icons.Play, 0xFFE5484D, "Playback, sources, subtitles, video and audio", Section.App),
    PlayerAdvanced("playeradvanced", "Advanced player settings", Icons.Video, 0xFFE5484D, "Video decoding and upscaling, audio output and sound, the controls and the cache", Section.App, folded = true),

    Sources("sources", "Extensions and sources", Icons.Extensions, 0xFF8E4EC6, "Extension languages and order, extension updates, Stremio add-ons and torrents", Section.Content),
    Accounts("account", "Accounts and sync", Icons.Person, 0xFFF76B15, "Sign in to your services, keep your lists up to date, lock the app", Section.Content),

    Advanced("advanced", "Advanced", Icons.Code, 0xFF8B95A7, "Network and security, keyboard shortcuts, backup and reset", Section.System),
    Security("security", "Network and security", Icons.Lock, 0xFF2F9E8F, "DNS and blocked sites, Cloudflare checks and the sandbox that keeps extensions in check", Section.System, folded = true),
    Shortcuts("shortcuts", "Keyboard shortcuts", Icons.Help, 0xFF5B6CFF, "Change the keys of the player, and see the keys of the whole app", Section.System, folded = true),
    Backup("backup", "Backup and reset", Icons.Backup, 0xFF3E8FD0, "Save and restore your data, set up again or start over", Section.System, folded = true),
    About("about", "About", Icons.Info, 0xFF00A2C7, "Version, updates, help and links", Section.System),
    Updates("updates", "Updates", Icons.Update, 0xFF30A46C, "This version and the newest release", Section.System, folded = true),

    /** Reached from Extensions and sources; no entry of its own in the list */
    Stremio("stremio", "Stremio, TV playlists and torrents", Icons.Link, 0xFF8E4EC6, "Add-ons and IPTV playlists as sources, torrent streaming", hidden = true),
    /** Reached from Player; no entry of its own in the list */
    Subtitles("subtitles", "Subtitles", Icons.Subtitles, 0xFFFFB224, "How subtitles look", hidden = true),
}

/** Where a page that is not in the list is reached from: that page stays lit in the list, and the back button goes to it */
private fun Page.home(): Page = when (this) {
    Page.Colors -> Page.Appearance
    Page.PlayerAdvanced, Page.Subtitles -> Page.Player
    Page.Stremio -> Page.Sources
    Page.Security, Page.Shortcuts, Page.Backup -> Page.Advanced
    Page.Updates -> Page.About
    else -> this
}

/** In the list on the left and on the overview */
private val Page.listed get() = !hidden && !folded

private val PAGES_BY_SECTION: Map<Section, List<Page>> =
    Section.entries.associateWith { s -> Page.entries.filter { it.section == s && it.listed } }

/** Lets a preference row (built by upstream code) ask the settings screen to open a page */
object SettingsNav {
    var page by androidx.compose.runtime.mutableStateOf<String?>(null)

    /**
     * What each Settings page of the history shows (page, search, scroll), kept in Entry UI state: a change that rebuilds the page host
     * (the navigation position, a theme) must not send the user back to General.
     */
    class View(var page: String, var query: String = "", var scroll: Int = 0) {
        val overview by lazy { LazyListState() }
    }
}

internal const val SETTINGS_SEARCH_DEBOUNCE_MS = 150L

/** The rows of a page, in groups. Only what means something in this app is listed: the phone's gestures, TV and APK settings are not. */
@Composable
private fun groupsOf(page: Page, bundle: SettingsUpstreamBundle? = null): List<SettingGroup> = when (page) {
    Page.General -> generalGroups(bundle)
    Page.Player -> playerGroups(bundle)
    Page.PlayerAdvanced -> playerAdvancedGroups(bundle)
    Page.Advanced -> advancedGroups()
    Page.Shortcuts -> shortcutGroups()
    Page.Appearance -> appearanceGroups()
    Page.Colors -> colorGroups()
    Page.Sources -> sourcesGroups(bundle)
    Page.Security -> securityGroups(bundle)
    Page.Updates -> updateGroups()
    Page.Backup -> backupGroups(bundle)
    Page.Accounts -> accountGroups()
    Page.About -> aboutGroups()
    // pages of their own (not lists of rows)
    Page.Subtitles, Page.Stremio, Page.Overview -> emptyList()
}

@Composable
fun SettingsScreen(route: Route.Settings) {
    val c = Fluent.colors
    val warming = com.lagradost.desktop.ui.shell.LocalWarmup.current
    val entryId = if (warming) null else com.lagradost.desktop.core.LocalNavEntry.current?.id
    val view = com.lagradost.desktop.core.rememberEntryState("settings:view") { SettingsNav.View(route.page ?: Page.Overview.id) }
    var page by remember(entryId) { mutableStateOf(Page.entries.firstOrNull { it.id == view.page } ?: Page.Overview) }
    var query by remember(entryId) { mutableStateOf(view.query) }
    var searchQuery by remember(entryId) { mutableStateOf(view.query) }
    val scroll = rememberScrollState(view.scroll)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun show(p: Page, q: String = "") {
        page = p; query = q; searchQuery = q; view.page = p.id; view.query = q
        if (p == Page.Overview) view.overview.requestScrollToItem(0)
        scope.launch { scroll.scrollTo(0) }
    }
    androidx.compose.runtime.LaunchedEffect(query) {
        if (query.isBlank()) {
            if (searchQuery.isNotEmpty()) {
                searchQuery = ""
                scroll.scrollTo(0)
            }
            return@LaunchedEffect
        }
        if (query == searchQuery) return@LaunchedEffect
        kotlinx.coroutines.delay(SETTINGS_SEARCH_DEBOUNCE_MS)
        searchQuery = query
        scroll.scrollTo(0)
    }
    val pageActive = com.lagradost.desktop.ui.shell.LocalPageActive.current
    if (!warming && pageActive) {
        androidx.compose.runtime.DisposableEffect(entryId) {
            val unregister = Navigator.registerBackInterceptor(
                enabled = { query.isNotBlank() || page != page.home() },
                onBack = {
                    when {
                        query.isNotBlank() -> {
                            query = ""
                            searchQuery = ""
                            view.query = ""
                            scope.launch { scroll.scrollTo(0) }
                            true
                        }
                        page != page.home() -> {
                            show(page.home())
                            true
                        }
                        else -> false
                    }
                },
            )
            onDispose { unregister() }
        }
    }
    androidx.compose.runtime.LaunchedEffect(scroll) { androidx.compose.runtime.snapshotFlow { scroll.value }.collect { view.scroll = it } }
    androidx.compose.runtime.LaunchedEffect(SettingsNav.page, pageActive) {
        if (!pageActive || warming) return@LaunchedEffect
        val id = SettingsNav.page ?: return@LaunchedEffect
        Page.entries.firstOrNull { it.id == id }?.let { show(it) }
        SettingsNav.page = null
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 800.dp
        val sidebarWidth = if (compact) 220.dp else 290.dp
        val overviewColumns = if ((maxWidth - sidebarWidth - 48.dp).coerceAtMost(940.dp) >= 620.dp) 2 else 1
        Row(Modifier.fillMaxSize().padding(top = TopBarHeight)) {
            Column(Modifier.width(sidebarWidth).fillMaxHeight().padding(start = 20.dp, end = 8.dp, top = 12.dp)) {
                AccountHeader()
                Box(Modifier.height(12.dp))
                TextBox(
                    query,
                    { query = it; view.query = it },
                    Modifier.fillMaxWidth(),
                    placeholder = "Search settings",
                    leadingIcon = Icons.Search,
                    focusRequester = if (warming || !pageActive) null else com.lagradost.desktop.ui.shell.ShellState.settingsSearchFocus,
                )
                Box(Modifier.height(12.dp))
                // a long list scrolls inside its own column: a short window must still reach About
                Column(Modifier.weight(1f).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    val activeHome = page.home()
                    val noQuery = query.isBlank()
                    CategoryRow(Page.Overview.title, Page.Overview.glyph, Color(Page.Overview.tint), selected = noQuery && Page.Overview == activeHome) { show(Page.Overview) }
                    for (section in Section.entries) {
                        SectionCaption(section.title)
                        PAGES_BY_SECTION[section].orEmpty().forEach { p ->
                            CategoryRow(p.title, p.glyph, Color(p.tint), selected = noQuery && p == activeHome) { show(p) }
                        }
                    }
                }
            }
            if (page == Page.Overview && searchQuery.isBlank()) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    com.lagradost.desktop.ui.LegacyContextLocals { OverviewPage(overviewColumns, view.overview) }
                    FluentScrollbar(view.overview)
                }
            } else Box(Modifier.weight(1f).fillMaxHeight()) {
            FluentScrollbar(scroll)
            Column(Modifier.fillMaxSize().smoothWheel(scroll).verticalScroll(scroll).padding(bottom = com.lagradost.desktop.ui.shell.LocalDockInset.current), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(Modifier.widthIn(max = 940.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
                    com.lagradost.desktop.ui.LegacyContextLocals {
                        // a page comes in with a short fade (the old one goes at once: composing two settings pages at the same time would be a stall of its own);
                        // typing in the search keeps the same "search" target, so the results do not fade on every key
                        val shown: Any = if (searchQuery.isNotBlank()) "search" else page
                        if (com.lagradost.desktop.ui.fluent.Appearance.light || com.lagradost.desktop.ui.fluent.Appearance.motion == com.lagradost.desktop.ui.fluent.Motion.Off) {
                            androidx.compose.runtime.key(shown) {
                                if (shown == "search") SearchResults(searchQuery) else PageContent(page)
                            }
                        } else androidx.compose.animation.AnimatedContent(
                            shown,
                            transitionSpec = {
                                androidx.compose.animation.fadeIn(com.lagradost.desktop.ui.fluent.FluentMotion.tweenInAfter(180, 40)) togetherWith androidx.compose.animation.ExitTransition.None using androidx.compose.animation.SizeTransform(clip = false) { _, _ -> androidx.compose.animation.core.snap() }
                            },
                            label = "settings page",
                        ) { target ->
                            Column(Modifier.fillMaxWidth()) {
                                if (target == "search") SearchResults(searchQuery) else PageContent(target as Page)
                            }
                        }
                    }
                    Box(Modifier.height(32.dp))
                }
            }
            }
        }
    }
}

@Composable
private fun PageContent(page: Page) {
    // a page reached from another one: the way back to it over the title
    page.home().takeIf { it != page }?.let { home ->
        Button(home.title, { SettingsNav.page = home.id }, kind = com.lagradost.desktop.ui.fluent.ButtonKind.Subtle, icon = Icons.ChevronLeft, modifier = Modifier.padding(bottom = 4.dp))
    }
    // a large title and its line, like every page (the coloured square stays where the page is listed, and in front of its rows)
    Box(Modifier.padding(bottom = 22.dp, top = 4.dp)) { com.lagradost.desktop.ui.fluent.PageHeader(page.title) }
    androidx.compose.runtime.CompositionLocalProvider(LocalSettingsTint provides Color(page.tint)) {
        when (page) {
            // a service that says it is down (or no longer accepts the sign-in) is said at the top of the page where it is signed in
            Page.Accounts -> { OutageNotices(); GroupList(groupsOf(page)) }
            Page.Stremio -> StremioPage()
            Page.Subtitles -> SubtitleStyleEditor()
            else -> GroupList(groupsOf(page))
        }
    }
}

@Composable
private fun OutageNotices() {
    val notes = com.lagradost.desktop.net.ServiceOutage.notes
    if (notes.isEmpty()) return
    Column(Modifier.padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        notes.entries.sortedBy { it.key }.forEach { (_, note) -> com.lagradost.desktop.ui.fluent.NoticeBar(note.message) }
    }
}

/** A new version (or one that is downloaded) is said at the top of the overview, with the way to the Updates page */
@Composable
private fun UpdateNotice() {
    val status = com.lagradost.desktop.update.UpdateCheck.status
    val release = when (status) {
        is com.lagradost.desktop.update.UpdateCheck.Status.Available -> status.release
        is com.lagradost.desktop.update.UpdateCheck.Status.Ready -> status.release
        is com.lagradost.desktop.update.UpdateCheck.Status.Downloading -> status.release
        else -> null
    } ?: return
    Box(Modifier.padding(bottom = 20.dp)) {
        com.lagradost.desktop.ui.fluent.NoticeBar(
            if (status is com.lagradost.desktop.update.UpdateCheck.Status.Ready) "Version ${release.label} is downloaded and ready to install." else "Version ${release.label} is available (you have ${com.lagradost.desktop.update.UpdateCheck.currentVersion}).",
            action = "Open Updates", onAction = { SettingsNav.page = Page.Updates.id },
        )
    }
}

/** The small grey line over a group of pages in the list on the left */
@Composable
private fun SectionCaption(title: String) {
    FText(com.lagradost.desktop.i18n.Tr.upper(com.lagradost.desktop.i18n.Tr.t(title)), Modifier.padding(start = 14.dp, top = 16.dp, bottom = 4.dp), style = Fluent.type.caption, color = Fluent.colors.textTertiary, maxLines = 1)
}

/** The settings people reach for most, pulled from their own pages (the same rows, so they work and are found by the search exactly alike) */
@Composable
internal fun quickItems(): List<SettingItem> {
    val rows = GroupBuilder()
    rows.appModeItem()
    rows.motionItems()
    rows.posterSizeItem()
    rows.spoilerItem()
    rows.pref(com.lagradost.cloudstream3.ui.settings.SettingsPlayerScreen.autoplayPreference(includeIcon = false), "next episode continue")
    rows.smoothMotionItem()
    return rows.items
}

@Composable
private fun OverviewPage(columns: Int, state: LazyListState) {
    val sections = remember(columns) { PAGES_BY_SECTION.mapValues { it.value.chunked(columns) } }
    LazyColumn(
        modifier = Modifier.widthIn(max = 940.dp).fillMaxSize().smoothWheel(state),
        state = state,
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 16.dp,
            bottom = 44.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current),
    ) {
        item(key = "quick") {
            Column(Modifier.fillMaxWidth()) {
                com.lagradost.desktop.ui.fluent.PageHeader("Settings", Modifier.padding(bottom = 22.dp))
                UpdateNotice()
                val quick = quickItems()
                if (quick.isNotEmpty()) {
                    FText("Quick settings", style = Fluent.type.bodyStrong, modifier = Modifier.padding(bottom = 8.dp, start = 2.dp))
                    QuickSettingsRows(quick)
                }
            }
        }
        for ((section, rows) in sections) {
            item(key = section.name, contentType = "heading") {
                FText(section.title, style = Fluent.type.bodyStrong, modifier = Modifier.padding(top = 22.dp, bottom = 8.dp, start = 2.dp))
            }
            items(rows.size, key = { rows[it].first().id }, contentType = { "tiles" }) { index ->
                val tiles = rows[index]
                Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    tiles.forEach { t -> CategoryTile(t.title, t.about, t.glyph, Color(t.tint), Modifier.weight(1f)) { SettingsNav.page = t.id } }
                    repeat(columns - tiles.size) { Box(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** A page of the settings as a card: its square, its name and what is on it */
@Composable
private fun CategoryTile(title: String, about: String, glyph: String, tint: Color, modifier: Modifier, onClick: () -> Unit) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.cardShape
    var everHovered by remember { mutableStateOf(false) }
    if (hovered && !everHovered) everHovered = true
    val fillState = if (everHovered) {
        androidx.compose.animation.animateColorAsState(if (hovered) c.cardHover else c.card, FluentMotion.tweenStd(FluentMotion.FAST), label = "tileFill")
    } else {
        null
    }
    Row(
        modifier.heightIn(min = 84.dp).clip(shape).drawBehind { drawRect(fillState?.value ?: c.card) }.hairBorder(if (hovered) c.hoverEdge else c.stroke, shape)
            .fluentClickable(source, true, shape, Role.Button, onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        IconBadge(48.dp, tint) { col -> Icon(glyph, size = 22.dp, tint = col) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // the tile grows with its text: a translated name or description is longer than the English one, and a narrower window makes it longer still
            FText(title, Modifier.padding(top = 8.dp), style = Fluent.type.bodyStrong, maxLines = 2)
            FText(about, Modifier.padding(bottom = 8.dp), style = Fluent.type.caption, color = c.textSecondary, maxLines = 3)
        }
        Icon(Icons.ChevronRightSmall, size = 12.dp, tint = if (hovered) c.text else c.textSecondary)
    }
}

@Composable
internal fun QuickSettingsRows(items: List<SettingItem>) {
    val policy = com.lagradost.desktop.ui.fluent.LowEndOverridePolicy.current()
    Column {
        androidx.compose.runtime.CompositionLocalProvider(LocalQuickSettings provides true) { RowCard(items) }
        if (policy.animationsOverridden || policy.hoverZoomOverridden || policy.smoothMotionOverridden) {
            Button(
                "Open Performance settings", { SettingsNav.page = "general" },
                modifier = Modifier.align(Alignment.End).padding(top = 4.dp),
                kind = com.lagradost.desktop.ui.fluent.ButtonKind.Subtle, height = 30.dp,
            )
        }
    }
}

/** Rows that share one rounded card, a hairline between them */
@Composable
private fun RowCard(items: List<SettingItem>) {
    val c = Fluent.colors
    val shape = FluentShapes.cardShape
    Column(Modifier.fillMaxWidth().lightShadow(shape).clip(shape).cardSurface(shape)) {
        androidx.compose.runtime.CompositionLocalProvider(LocalRowGroup provides true, LocalReserveIcon provides items.any { it.hasIcon }) {
            items.forEachIndexed { i, item ->
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(c.divider))
                item.content()
            }
        }
    }
}

/** The groups of a page: a title (with its action), then the rows */
@Composable
private fun GroupList(groups: List<SettingGroup>, firstGap: Boolean = false) {
    groups.forEachIndexed { i, g ->
        // a group without a title (the card at the top of About) starts straight with its content
        if (g.title.isNotBlank() || g.action != null) Row(Modifier.fillMaxWidth().padding(top = if (i == 0 && !firstGap) 0.dp else 24.dp, bottom = 8.dp, start = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            FText(g.title, style = Fluent.type.bodyStrong, modifier = Modifier.weight(1f))
            g.action?.invoke()
        } else if (i > 0) Box(Modifier.height(24.dp))
        // plain rows that follow one another share one rounded card, divided by hairlines; a block (a picture grid, a colour picker) stands on its own
        val parts = buildList<Pair<Boolean, List<SettingItem>>> {
            var run = mutableListOf<SettingItem>()
            for (item in g.items) {
                if (item.row) run += item
                else {
                    if (run.isNotEmpty()) { add(true to run); run = mutableListOf() }
                    add(false to listOf(item))
                }
            }
            if (run.isNotEmpty()) add(true to run)
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            parts.forEach { (isRun, items) -> if (isRun) RowCard(items) else items.forEach { it.content() } }
        }
    }
}

private val SettingsWhitespaceRegex = Regex("\\s+")

/** Every row of every page whose title, description or name of its group or page has all the words of [query], working where it stands */
@Composable
private fun SearchResults(query: String) {
    val words = remember(query) { com.lagradost.desktop.i18n.Tr.lower(query.trim()).split(SettingsWhitespaceRegex).filter { it.isNotEmpty() } }
    val bundle = SettingsUpstreamBundle(
        general = Upstream(com.lagradost.cloudstream3.ui.settings.SettingsGeneralScreen.getPreferences()),
        player = Upstream(com.lagradost.cloudstream3.ui.settings.SettingsPlayerScreen.getPreferences()),
        updates = Upstream(com.lagradost.cloudstream3.ui.settings.SettingsUpdatesScreen.getPreferences()),
    )
    val pages = Page.entries.filter { !it.hidden && it != Page.Subtitles }.map { page ->
        val hits = groupsOf(page, bundle).mapNotNull { g ->
            val items = g.items.filter { it.matches(words, g.title, page.title) }
            if (items.isEmpty()) null else SettingGroup(g.title, items)
        }
        page to hits
    }.filter { it.second.isNotEmpty() }
    val count = pages.sumOf { (_, groups) -> groups.sumOf { it.items.size } }
    FText(if (count == 0) "Nothing matches “${query.trim()}”" else if (count == 1) "1 setting matches “${query.trim()}”" else "$count settings match “${query.trim()}”", style = Fluent.type.title, modifier = Modifier.padding(bottom = 16.dp))
    if (count == 0) FText("Try fewer or different words, for example “subtitle”, “cloudflare” or “theme”.", color = Fluent.colors.textSecondary)
    pages.forEachIndexed { i, (page, groups) ->
        FText(page.title, style = Fluent.type.caption, color = Fluent.colors.textSecondary, modifier = Modifier.padding(top = if (i == 0) 0.dp else 28.dp, bottom = 2.dp, start = 2.dp))
        androidx.compose.runtime.CompositionLocalProvider(LocalSettingsTint provides Color(page.tint)) { GroupList(groups, firstGap = false) }
    }
}

@Composable
private fun AccountHeader() {
    val c = Fluent.colors
    val live by appVm<com.lagradost.cloudstream3.ui.home.HomeViewModel>().currentAccount.observeAsState()
    val account = live ?: remember { runCatching { com.lagradost.cloudstream3.utils.DataStoreHelper.getCurrentAccount() }.getOrNull() }
    Row(
        Modifier.fillMaxWidth().background(c.card, FluentShapes.cardShape).hairBorder(c.stroke, FluentShapes.cardShape).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(40.dp)) { account?.let { com.lagradost.desktop.ui.shell.ProfileAvatar(it, 40.dp) } }
        Column {
            FText(account?.name ?: "CloudStream", style = Fluent.type.bodyStrong, maxLines = 1)
            FText("Settings", style = Fluent.type.caption, color = c.textSecondary)
        }
    }
}

@Composable
private fun CategoryRow(title: String, glyph: String, tint: Color, selected: Boolean, onClick: () -> Unit) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    // the selected page is a lit pill like the one in the top bar (no blue edge mark)
    val shape = FluentShapes.pill
    var everActive by remember { mutableStateOf(selected) }
    if ((hovered || selected) && !everActive) everActive = true
    val fillTarget = if (selected) c.controlHover else if (hovered) c.subtleHover else Color.Transparent
    val fillState = if (everActive) {
        androidx.compose.animation.animateColorAsState(fillTarget, FluentMotion.tweenStd(FluentMotion.FAST), label = "settingsNavFill")
    } else {
        null
    }
    Row(
        Modifier.padding(vertical = 1.dp).fillMaxWidth().heightIn(min = 40.dp).clip(shape)
            .drawBehind { val col = fillState?.value ?: fillTarget; if (col.alpha > 0f) drawRect(col) }
            .fluentClickable(source, true, shape, Role.Tab, onClick).padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(8.dp))
        IconBadge(28.dp, tint) { col -> Icon(glyph, size = 15.dp, tint = col) }
        Box(Modifier.width(12.dp))
        // a long translation ("Updates and backup" in Russian, Spanish, French) wraps to a second line instead of ending in an ellipsis
        FText(title, Modifier.padding(vertical = 8.dp), style = if (selected) Fluent.type.bodyStrong else Fluent.type.body, color = if (selected) c.text else c.textSecondary, maxLines = 2)
    }
}
