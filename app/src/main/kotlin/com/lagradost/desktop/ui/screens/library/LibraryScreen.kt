package com.lagradost.desktop.ui.screens.library

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.glass
import com.lagradost.desktop.ui.fluent.hairBorder
import androidx.compose.ui.unit.dp
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.cloudstream3.ui.library.LibraryViewModel
import com.lagradost.cloudstream3.ui.library.ListSorting
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.ComboBox
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.PosterCard
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.TabBar
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.screens.common.PosterGrid
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.shell.TopBarHeight

/** What the library shows: everything, or only films, only series, or only anime (the filter button in the toolbar) */
internal enum class Kind(val label: String, val glyph: String) { All("All titles", Icons.Library), Movies("Movies", Icons.Video), Shows("TV shows", Icons.List), Anime("Anime", Icons.Star) }

private val WeeklyGoalOptions = listOf(0, 1, 3, 5, 7, 10, 14, 21)

@Composable
private fun LibraryPlanner(tags: List<String>, tag: String?, onTag: (String?) -> Unit) {
    val prefs = remember { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context) }
    var goal by remember { mutableStateOf(prefs.getInt("weekly_episode_goal", 0)) }
    var done by remember { mutableStateOf(0) }
    LaunchedEffect(goal) {
        if (goal > 0) done = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.lagradost.desktop.stats.WatchLog.episodesThisWeek()
        }
    }
    val tagOptions = remember(tags) { if (tags.isEmpty()) emptyList() else listOf("") + tags }
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        ComboBox(WeeklyGoalOptions, goal,
            { if (it == 0) "Weekly goal" else com.lagradost.desktop.i18n.Tr.f("{0} episodes per week", it) },
            { goal = it; prefs.edit().putInt("weekly_episode_goal", it).apply() }, minWidth = 140.dp)
        if (goal > 0) FText(com.lagradost.desktop.i18n.Tr.f("{0} of {1} this week", done, goal),
            color = Fluent.colors.textSecondary)
        if (tagOptions.isNotEmpty()) ComboBox(tagOptions, tag.orEmpty(), { it.ifEmpty { "All tags" } },
            { onTag(it.ifEmpty { null }) }, minWidth = 120.dp)
        Button("Schedule", { Navigator.go(com.lagradost.desktop.core.Route.Schedule) }, kind = ButtonKind.Standard)
    }
}

private const val KIND_KEY = "desktop_library_kind"

private fun savedKind(): Kind = runCatching {
    Kind.valueOf(PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).getString(KIND_KEY, null) ?: "All")
}.getOrDefault(Kind.All)

private fun saveKind(kind: Kind) {
    runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context).edit().putString(KIND_KEY, kind.name).apply() }
}

/** What the page says when a list fails: a service's own words when they are short, else one plain sentence (a parser's stack message is no help to read) */
private fun readableError(raw: String): String {
    val text = raw.trim()
    return when {
        text.isEmpty() -> "Unknown error"
        text.length > 140 || text.contains("com.lagradost") || text.contains("Instantiation of") || text.contains("Exception") ->
            "The service answered with something this app could not read. Try again in a moment, or open another list."
        else -> text
    }
}

internal fun libraryKind(type: TvType?): Kind = when (type) {
    TvType.Anime, TvType.AnimeMovie, TvType.OVA -> Kind.Anime
    TvType.Movie -> Kind.Movies
    else -> Kind.Shows
}

/** Count every kind together, once per library snapshot, only when a filter is used. */
internal class LibraryCounts(pages: List<List<SearchResponse>>) {
    private val totals = IntArray(Kind.entries.size)
    private val tabs = pages.map { items ->
        val counts = IntArray(Kind.entries.size)
        counts[Kind.All.ordinal] = items.size
        for (item in items) counts[libraryKind(item.type).ordinal]++
        for (i in counts.indices) totals[i] += counts[i]
        counts
    }

    fun total(kind: Kind) = totals[kind.ordinal]
    fun perTab(kind: Kind) = tabs.map { it[kind.ordinal] }
}

private fun List<SearchResponse>.ofKind(kind: Kind) =
    if (kind == Kind.All) this else filter { libraryKind(it.type) == kind }

/**
 * A title of an AniList / MyAnimeList / Simkl list is no extension's page. It used to open only when some installed extension happened to claim
 * the address (StreamPlay's anime provider claims anilist.co; without it the page said "This provider does not exist"). Now: an extension that
 * claims the address opens it as before, and when none does the extensions are searched for the title, as Android does.
 */
private fun openLibraryItem(card: SearchResponse) {
    if (card is SyncAPI.LibraryItem && !opensDirectly(card)) Navigator.search(card.name) else openCard(card)
}

// only when the list's own name is an extension (its items are that extension's pages). An AniList, MAL or Simkl item is a title of that site: an extension that
// claims the address (StreamPlay-Anime does for anilist.co) opened it as its own page, and StreamPlay is not the one the viewer is using; the extensions are searched instead
private fun opensDirectly(card: SyncAPI.LibraryItem): Boolean = APIHolder.getApiFromNameNull(card.apiName) != null

@Composable
fun LibraryScreen() {
    val c = Fluent.colors
    val ctx = DesktopBootstrap.activity
    val vm = appVm<LibraryViewModel>()
    val homeVm = appVm<com.lagradost.cloudstream3.ui.home.HomeViewModel>()
    val resumeItems by homeVm.resumeWatching.observeAsState()
    val pages by vm.pages.observeAsState()
    val pageIndex by vm.currentPage.observeAsState()
    val apiName by vm.currentApiName.observeAsState()
    val warming = com.lagradost.desktop.ui.shell.LocalWarmup.current
    var query by com.lagradost.desktop.core.rememberEntryState("library:query") { mutableStateOf("") }
    var kind by remember { mutableStateOf(savedKind()) }

    LaunchedEffect(Unit) { vm.reloadPages(false) }
    // the library changed under the open page (a sync extension such as Ultima pulled bookmarks from the phone, a title page changed a status):
    // upstream's page only listens for reloadLibraryEvent and otherwise reloads when the Android screen resumes, which the desktop page never does
    androidx.compose.runtime.DisposableEffect(vm) {
        val reload: (Boolean) -> Unit = { com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread { vm.reloadPages(true) } }
        com.lagradost.cloudstream3.MainActivity.bookmarksUpdatedEvent += reload
        com.lagradost.cloudstream3.MainActivity.reloadHomeEvent += reload
        onDispose {
            com.lagradost.cloudstream3.MainActivity.bookmarksUpdatedEvent -= reload
            com.lagradost.cloudstream3.MainActivity.reloadHomeEvent -= reload
        }
    }

    val res = pages
    LaunchedEffect(res is Resource.Success) {
        if (warming || res !is Resource.Success) return@LaunchedEffect
        val desired = query.ifBlank { null }
        if (desired != null) {
            if (vm.activeQuery != desired) vm.sort(ListSorting.Query, desired)
        } else if (vm.activeQuery != null) {
            vm.sort(vm.currentSortingMethod ?: ListSorting.Query, null)
        }
    }
    val pagesFromTracker = (res as? Resource.Success)?.value
    val tags = remember(pagesFromTracker) {
        pagesFromTracker.orEmpty().flatMap { it.items }
            .flatMap { it.tags.orEmpty() }.filter { it.isNotBlank() }.distinct().sorted()
    }
    var tag by remember(apiName) { mutableStateOf<String?>(null) }
    val activeTag = tag?.takeIf { it in tags }
    val titles = remember(pagesFromTracker, activeTag) {
        if (activeTag == null) pagesFromTracker else pagesFromTracker?.map { page ->
            page.copy(items = page.items.filter { it.tags?.contains(activeTag) == true })
        }
    }
    val index = (pageIndex ?: 0).coerceIn(0, ((titles?.size ?: 1) - 1).coerceAtLeast(0))
    val everything = titles?.getOrNull(index)?.items.orEmpty()
    val items = remember(everything, kind) { everything.ofKind(kind) }
    val apis = vm.availableApiNames
    // how many titles of each kind the whole list has (the switch shows them; one without any anime hides the switch's Anime count as 0)
    val total = remember(titles) { titles.orEmpty().sumOf { it.items.size } }
    val tabTitles = remember(titles, ctx) { titles?.map { it.title.asStringNull(ctx) ?: "" }.orEmpty() }
    val counts = remember(titles) { lazy { LibraryCounts(titles.orEmpty().map { it.items }) } }
    val tabCounts = remember(titles, kind) {
        if (kind == Kind.All) titles.orEmpty().map { it.items.size } else counts.value.perTab(kind)
    }
    val kindTotal = remember(tabCounts) { tabCounts.sum() }
    // the page opened on Watching, empty ("Nothing here yet"), with every title under Plan to Watch: once per provider visit, when the list comes in, an empty
    // tab gives way to the first one with titles (a tab picked by hand later stays picked, even when empty)
    var autoPicked by remember(apiName) { mutableStateOf(false) }
    LaunchedEffect(apiName, titles) {
        if (autoPicked || titles.isNullOrEmpty()) return@LaunchedEffect
        autoPicked = true
        if (items.isEmpty()) tabCounts.indexOfFirst { it > 0 }.takeIf { it >= 0 }?.let { vm.switchPage(it) }
    }

    Box(Modifier.fillMaxSize()) {
        when {
            res == null || res is Resource.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ProgressRing() }
            res is Resource.Failure -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(Icons.Warning, size = 40.dp, tint = c.caution)
                Box(Modifier.height(12.dp))
                FText("The library could not be loaded", style = Fluent.type.subtitle)
                FText(
                    (apiName?.takeIf { it.isNotBlank() }?.let { "$it: " } ?: "") + readableError(res.errorString),
                    color = c.textSecondary, maxLines = 4, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(horizontal = 40.dp).widthIn(max = 640.dp),
                )
                Box(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button("Try again", { vm.reloadPages(true) }, kind = ButtonKind.Accent, icon = Icons.Refresh)
                    // one service that fails (a signed-out account, no connection to it) must not lock the whole library: the others stay one click away
                    val others = apis.filter { it != apiName }
                    if (others.isNotEmpty()) ComboBox(others, null, { it }, { vm.switchList(it) }, placeholder = "Open another list", icon = Icons.Cloud, minWidth = 190.dp, height = 36.dp)
                }
            }
            else -> PosterGrid(
                items = items,
                onOpen = ::openLibraryItem,
                // "12 / 24 episodes" under a title of AniList or MyAnimeList (and a bar along the poster)
                subtitle = { card ->
                    (card as? SyncAPI.LibraryItem)?.let { li ->
                        val done = li.episodesCompleted ?: 0
                        val total = li.episodesTotal ?: 0
                        if (total > 0) "$done / $total episodes" else if (done > 0) com.lagradost.desktop.ui.counted(done, "episode") else null
                    }
                },
                menu = { card ->
                    val sync = card as? SyncAPI.LibraryItem
                    buildList<com.lagradost.desktop.ui.fluent.MenuEntry> {
                        add(MenuItem("Open", Icons.Play) { openLibraryItem(card) })
                        if (sync != null) add(MenuItem("Search all extensions", Icons.Search) { Navigator.search(sync.name) })
                        if (sync != null && sync.url.startsWith("http")) add(MenuItem("Open on ${sync.apiName}", Icons.Globe) { DesktopPlatform.openExternalBrowser(sync.url) })
                    }
                },
                header = {
                    item(key = "library-header", span = { GridItemSpan(maxLineSpan) }) {
                        Column(Modifier.padding(bottom = 0.dp)) {
                            // the service said it is down (AniList was switched off, MyAnimeList in maintenance): the list below is the one saved by the last good answer
                            apiName?.let { n -> com.lagradost.desktop.net.ServiceOutage.notes[n] }?.let { note ->
                                com.lagradost.desktop.ui.fluent.NoticeBar(
                                    com.lagradost.desktop.i18n.Tr.t(note.message) + if (total > 0) " " + com.lagradost.desktop.i18n.Tr.t("This is the list saved the last time it loaded.") else "",
                                    action = "Try again", onAction = { vm.reloadPages(true) },
                                )
                                Box(Modifier.height(16.dp))
                            }
                            com.lagradost.desktop.ui.fluent.PageHeader("Library", icon = Icons.Library, tint = androidx.compose.ui.graphics.Color(0xFF4C8DFF), subtitle = if (total == 0) null else "${if (kind == Kind.All) (if (total == 1) "1 title" else "$total titles") else "${items.size} of $kindTotal · ${kind.label}"}${apiName?.takeIf { apis.size > 1 }?.let { " · $it" } ?: ""}", trailing = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    // an empty library has no toolbar row below: list switcher and Refresh sit neatly beside Stats
                                    if (total == 0) {
                                        if (apis.size > 1) ComboBox(apis, apiName?.takeIf { it in apis } ?: apis.firstOrNull(), { it }, { vm.switchList(it) }, icon = Icons.Cloud, minWidth = 140.dp)
                                        IconButton(Icons.Refresh, { vm.reloadPages(true) }, tooltip = "Refresh", kind = ButtonKind.Standard)
                                    }
                                    Button("Stats", { Navigator.go(com.lagradost.desktop.core.Route.Stats) }, kind = ButtonKind.Standard, icon = Icons.Chart)
                                }
                            })
                            LibraryPlanner(tags, activeTag) { tag = it }
                            val upNext = remember(resumeItems, query) {
                                if (query.isNotBlank()) emptyList() else resumeItems.orEmpty().take(6)
                            }
                            if (upNext.isNotEmpty()) {
                                LibraryUpNextStrip(upNext)
                            }
                            if (total > 0) Box(Modifier.height(18.dp))
                            if (total > 0) BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val controls: @Composable () -> Unit = {
                                    if (vm.sortingMethods.size > 1) ComboBox(
                                        vm.sortingMethods, vm.currentSortingMethod, { ctx.getString(it.stringRes) },
                                        { vm.sort(it, query.ifBlank { null }) }, icon = Icons.Sort, minWidth = 150.dp,
                                    )
                                    if (apis.size > 1) ComboBox(apis, apiName?.takeIf { it in apis } ?: apis.firstOrNull(), { it }, { vm.switchList(it) }, icon = Icons.Cloud, minWidth = 140.dp)
                                    // movies / TV shows / anime: one button with a menu (it is lit while a filter is on); the counts are those of the whole list
                                    var filterOpen by remember { mutableStateOf(false) }
                                    Box {
                                        IconButton(Icons.Filter, { filterOpen = true }, tooltip = "Show: ${kind.label}", kind = if (kind == Kind.All) ButtonKind.Standard else ButtonKind.Accent)
                                        if (filterOpen) com.lagradost.desktop.ui.fluent.MenuFlyout(
                                            Kind.entries.map { k -> MenuItem(k.label + "   " + counts.value.total(k), k.glyph, checked = k == kind) { kind = k; saveKind(k) } },
                                            onDismiss = { filterOpen = false },
                                        )
                                    }
                                    var lastSurpriseUrl by remember(apiName, index, kind, activeTag) { mutableStateOf<String?>(null) }
                                    if (items.size >= 2) {
                                        IconButton(
                                            Icons.Shuffle,
                                            {
                                                com.lagradost.desktop.ui.screens.details.EpisodeShuffle.pickTitle(items, lastSurpriseUrl)?.let { picked ->
                                                    lastSurpriseUrl = picked.url
                                                    openLibraryItem(picked)
                                                }
                                            },
                                            tooltip = "Surprise me",
                                            kind = ButtonKind.Standard,
                                        )
                                    }
                                    IconButton(Icons.Refresh, { vm.reloadPages(true) }, tooltip = "Refresh", kind = ButtonKind.Standard)
                                }
                                if (maxWidth >= 720.dp) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextBox(query, { query = it; if (it.isBlank()) vm.sort(vm.currentSortingMethod ?: ListSorting.Query, null) else vm.sort(ListSorting.Query, it) }, Modifier.weight(1f).widthIn(max = 420.dp), placeholder = "Search your library", leadingIcon = Icons.Search)
                                        Box(Modifier.weight(0.01f))
                                        controls()
                                    }
                                } else {
                                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextBox(query, { query = it; if (it.isBlank()) vm.sort(vm.currentSortingMethod ?: ListSorting.Query, null) else vm.sort(ListSorting.Query, it) }, Modifier.fillMaxWidth(), placeholder = "Search your library", leadingIcon = Icons.Search)
                                        FlowRow(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                            itemVerticalAlignment = Alignment.CenterVertically,
                                        ) { controls() }
                                    }
                                }
                            }
                            Box(Modifier.height(18.dp))
                            // the statuses (Watching, Completed ...)
                            if (titles != null && titles.isNotEmpty() && total > 0) {
                                Box(Modifier.fillMaxWidth()) {
                                    com.lagradost.desktop.ui.fluent.UnderlineTabs(tabTitles, index, { vm.switchPage(it) }, counts = tabCounts)
                                }
                                Box(Modifier.height(8.dp))
                            }
                            if (items.isEmpty()) {
                                if (everything.isNotEmpty()) {
                                    com.lagradost.desktop.ui.fluent.EmptyState(Icons.Library, when (kind) { Kind.Anime -> "No anime in this list"; Kind.Movies -> "No movies in this list"; else -> "No TV shows in this list" }, "The other titles of this list are under “All”.") {
                                        Button("Show all", { kind = Kind.All; saveKind(kind) }, kind = ButtonKind.Accent, height = 36.dp)
                                    }
                                } else com.lagradost.desktop.ui.fluent.EmptyState(Icons.Library, "Nothing here yet", if (total == 0) "Use “Add to library” on a title page, or sign in to AniList or MyAnimeList (Settings > Accounts and sync) to bring your lists here." else "Use “Add to library” on a title to collect it in this list.") {
                                    Button("Browse titles", { Navigator.goTab(Tab.Home) }, kind = ButtonKind.Accent, icon = Icons.Home, height = 36.dp)
                                }
                            }
                        }
                    }
                },
            )
        }
    }
}

private val UpNextThumbShape = RoundedCornerShape(6.dp)

@Composable
private fun LibraryUpNextStrip(items: List<SearchResponse>) {
    val c = Fluent.colors
    Column(Modifier.fillMaxWidth().padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FText("Up next", style = Fluent.type.bodyStrong, color = c.textSecondary)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            for (card in items) {
                LibraryUpNextCard(card)
            }
        }
    }
}

@Composable
private fun LibraryUpNextCard(card: SearchResponse) {
    val c = Fluent.colors
    val source = com.lagradost.desktop.ui.fluent.rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.cardShape
    val r = card as? com.lagradost.cloudstream3.utils.DataStoreHelper.ResumeWatchingResult
    val frac = r?.watchPos?.let { if (it.duration > 0L) (it.position.toFloat() / it.duration.toFloat()).coerceIn(0f, 1f) else null }
    val sub = remember(card) { com.lagradost.desktop.ui.screens.home.resumeSubtitle(card) }
    Row(
        Modifier
            .width(248.dp)
            .clip(shape)
            .background(if (hovered) c.cardHover else c.card, shape)
            .hairBorder(c.stroke, shape)
            .fluentClickable(source, true, shape, Role.Button) {
                com.lagradost.desktop.ui.screens.home.openCard(card)
            }
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(36.dp, 52.dp).clip(UpNextThumbShape).background(c.control)) {
            com.lagradost.desktop.ui.components.RemoteImage(card.posterUrl, card.posterHeaders, card.name, Modifier.fillMaxSize(), ContentScale.Crop)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            FText(card.name, style = Fluent.type.bodyStrong, maxLines = 1, translate = false)
            if (!sub.isNullOrBlank()) {
                FText(sub, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
            }
            if (frac != null && frac > 0f) {
                com.lagradost.desktop.ui.fluent.ProgressBar(frac, Modifier.fillMaxWidth().padding(top = 2.dp), height = 3.dp, color = c.accent)
            }
        }
        Icon(Icons.Play, size = 13.dp, tint = if (hovered) c.text else c.textTertiary)
    }
}
