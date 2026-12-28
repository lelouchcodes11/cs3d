package com.lagradost.desktop.ui.screens.search

import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ui.search.ExpandableSearchList
import com.lagradost.desktop.ui.fluent.hairBorder

import com.lagradost.desktop.ui.fluent.smoothWheel
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.widthIn
import com.lagradost.desktop.ui.Toasts
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.shadow
import com.lagradost.desktop.ui.fluent.hairBorder
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKeys
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.search.SEARCH_HISTORY_KEY
import com.lagradost.cloudstream3.ui.search.SearchHistoryItem
import com.lagradost.cloudstream3.ui.search.SearchViewModel
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiSettings
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.CheckBox
import com.lagradost.desktop.ui.fluent.Chip
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.lagradost.desktop.ui.fluent.Motion
import com.lagradost.desktop.ui.fluent.ScrollActivity
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.PosterCard
import com.lagradost.desktop.ui.fluent.PosterSkeletonRow
import com.lagradost.desktop.ui.fluent.ProgressBar
import com.lagradost.desktop.ui.fluent.SectionHeader
import com.lagradost.desktop.ui.fluent.Shelf
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.screens.common.PosterGrid
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.shell.ShellState
import com.lagradost.desktop.ui.shell.TopBarHeight
import androidx.compose.ui.semantics.Role
import com.lagradost.desktop.ui.screens.explore.exploreSections
import kotlinx.coroutines.launch

private val gutter = 36.dp

private fun typeName(t: TvType): String = when (t) {
    TvType.Movie -> "Movies"
    TvType.TvSeries -> "TV series"
    TvType.Anime -> "Anime"
    TvType.AnimeMovie -> "Anime movies"
    TvType.OVA -> "OVA"
    TvType.Cartoon -> "Cartoons"
    TvType.AsianDrama -> "Asian dramas"
    TvType.Documentary -> "Documentaries"
    TvType.Live -> "Live streams"
    TvType.Torrent -> "Torrents"
    TvType.NSFW -> "NSFW"
    TvType.Others -> "Others"
    TvType.Music -> "Music"
    TvType.AudioBook -> "Audiobooks"
    TvType.CustomMedia -> "Media"
    TvType.Audio -> "Audio"
    TvType.Podcast -> "Podcasts"
    TvType.Video -> "Videos"
}

/** Same provider selection as the Android search: preferred media types, language, chosen types and providers */
private fun activeProviders(types: List<TvType>, selectedApis: Set<String>): Set<String> {
    val ctx = DesktopBootstrap.activityOrNull() ?: return selectedApis
    val default = enumValues<TvType>().sorted().filter { it != TvType.NSFW }.map { it.ordinal.toString() }.toSet()
    val preferredTypes = (androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
        .getStringSet(ctx.getString(R.string.prefer_media_type_key), default)
        ?.ifEmpty { default } ?: default).mapNotNull { it.toIntOrNull() }
    val settings = ctx.getApiSettings()
    val notFiltered = selectedApis.filter { settings.contains(it) }
        .map { name -> name to getApiFromNameNull(name)?.supportedTypes }
        .filter { (_, t) -> t?.any { preferredTypes.contains(it.ordinal) } == true }
    return notFiltered.filter { (_, t) -> t?.any { types.contains(it) } == true }
        .ifEmpty { notFiltered }.map { it.first }.toSet()
}

/** Per-entry search page state: whether the initial search ran, which rows already faded in, and the vertical list scroll state */
private class SearchPageState {
    var initialized = false
    val seen = HashSet<String>()
    val listState = androidx.compose.foundation.lazy.LazyListState()
}

@Composable
fun SearchScreen(route: Route.Search) {
    val c = Fluent.colors
    val vm = appVm<SearchViewModel>()
    val scope = rememberCoroutineScope()
    var types by remember { mutableStateOf(DataStoreHelper.searchPreferenceTags) }
    var apis by remember { mutableStateOf(DataStoreHelper.searchPreferenceProviders.toSet()) }
    var viewMode by com.lagradost.desktop.core.rememberEntryState("search:viewMode") { mutableStateOf(Appearance.searchViewMode) }
    val pageState = com.lagradost.desktop.core.rememberEntryState("search:pageState") { SearchPageState() }
    val query = route.query?.trim().orEmpty()

    fun run() {
        if (query.length > 1) {
            // from the Home page: only the extension chosen there (the provider filters of the Search page do not apply)
            if (route.only != null) vm.searchAndCancel(query, setOf(route.only))
            else vm.searchAndCancel(query, activeProviders(types, apis))
        } else {
            // one letter is not searched: the results of the search before it stayed on the page under this query
            vm.clearSearch()
        }
    }
    val warming = com.lagradost.desktop.ui.shell.LocalWarmup.current
    val pageActive = com.lagradost.desktop.ui.shell.LocalPageActive.current
    if (!warming && pageActive) {
        androidx.compose.runtime.DisposableEffect(route) {
            val unregister = Navigator.registerRetryHandler(route) { run() }
            onDispose { unregister() }
        }
    }
    LaunchedEffect(route.nonce) {
        // built off-screen by the warm-up: the real Search page's text and results are left as they are
        if (warming) return@LaunchedEffect
        ShellState.searchText = query
        if (query.isEmpty()) vm.updateHistory()
        // coming back to this page (Back from a title that was opened from it) shows the results it already has: the search is not made again
        if (pageState.initialized && query.isNotEmpty() && vm.lastQuery == query) {
            android.util.Log.i("SearchScreen", "back on the results of \"$query\": not searched again")
            return@LaunchedEffect
        }
        pageState.initialized = true
        if (query.isNotEmpty()) run() else vm.clearSearch()
    }


    val validTypes = remember(route.nonce) {
        DesktopBootstrap.activityOrNull()?.let { runCatching { it.filterProviderByPreferredMedia().flatMap { api -> api.supportedTypes }.distinct().filter { t -> t != TvType.Torrent }.sorted() }.getOrNull() }.orEmpty()
    }
    // rows that were already shown do not fade in again when they scroll back into view;
    // both live in Entry state so Back from a title lands where the list was left (never clobbered by off-screen warmup)
    val seen = pageState.seen
    val listState = pageState.listState

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cardWidth = com.lagradost.desktop.ui.fluent.Appearance.posterSize.width * (if (maxWidth >= 1008.dp) 1.05f else 0.92f)
        if (query.isEmpty()) {
            val history by vm.currentHistory.observeAsState()
            HistoryPage(history.orEmpty(), vm, validTypes, types, cardWidth, maxWidth) { types = it; DataStoreHelper.searchPreferenceTags = it }
            return@BoxWithConstraints
        }
        // The cached Explore page must not observe every progress tick of another tab's search.
        val current by vm.currentSearch.observeAsState()
        val response by vm.searchResponse.observeAsState()
        val progress by vm.progress.observeAsState()
        val loading = response is Resource.Loading
        val pending = progress?.pending.orEmpty()
        val total = progress?.total ?: 0
        // Retry an empty search once newly loaded extensions have settled.
        if (query.length > 1 && pageActive && !warming) {
            var loadedEpoch by remember(query) { mutableStateOf(0) }
            androidx.compose.runtime.DisposableEffect(query) {
                val onLoaded: (Boolean) -> Unit = { java.awt.EventQueue.invokeLater { loadedEpoch++ } }
                com.lagradost.cloudstream3.MainActivity.afterPluginsLoadedEvent += onLoaded
                onDispose { com.lagradost.cloudstream3.MainActivity.afterPluginsLoadedEvent -= onLoaded }
            }
            LaunchedEffect(query, loadedEpoch) {
                if (loadedEpoch == 0) return@LaunchedEffect
                kotlinx.coroutines.delay(2_000)
                if (response !is Resource.Loading && current.orEmpty().values.none { it.list.isNotEmpty() }) run()
            }
        }
        val homeProvider = com.lagradost.desktop.ui.shell.selectedHomeProvider()
        val pinnedNames = com.lagradost.desktop.net.ExtensionPriority.names
        // every extension shows up as soon as it answers; the ones without results are left out
        val ranks = remember(query) { SearchRankCache(query) }
        val results = remember(current, query, route.only, homeProvider, pinnedNames) {
            rankSearchResults(current.orEmpty(), query, route.only, homeProvider, pinnedNames, ranks)
        }
        val searched = (total - pending.size).coerceAtLeast(0)
        val compactHeader = maxWidth < 720.dp
        val effectiveMode = if (route.only != null) SearchViewMode.ByExtension else viewMode
        val header: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { inset ->
            ResultsHeader(
                query, loading, searched, total, route.only,
                { Navigator.search(query) }, types, validTypes, effectiveMode,
                { types = it; DataStoreHelper.searchPreferenceTags = it; run() },
                { mode -> viewMode = mode; Appearance.searchViewMode = mode; Appearance.save() },
                { chooseProviders(apis) { apis = it; DataStoreHelper.searchPreferenceProviders = it.toList(); run() } },
                inset = inset, compact = compactHeader,
            )
        }

        // one grid of every extension: titles named as typed first, then those with every word in them, then the rest (each group keeps the
        // extensions' turn-about order); in answer order alone an unrelated first answer of the first extension led the grid
        val mergedList = remember(effectiveMode, results, query, route.only, homeProvider, pinnedNames) {
            if (effectiveMode != SearchViewMode.ByExtension) buildMergedSearchResults(results, query, ranks) else emptyList()
        }
        val groupedItems = remember(effectiveMode, mergedList) {
            if (effectiveMode == SearchViewMode.Grouped) SearchDedupe.deduplicate(mergedList) else emptyList()
        }
        val groupedByKey = remember(groupedItems) {
            groupedItems.associateBy { it.primary.url to it.primary.apiName }
        }
        if (effectiveMode == SearchViewMode.Grouped && groupedItems.isNotEmpty()) {
            val groupedCards = remember(groupedItems) { groupedItems.map { it.primary } }
            PosterGrid(
                groupedCards,
                uniqueByUrl = true,
                showType = true,
                subtitle = { card ->
                    val group = groupedByKey[card.url to card.apiName]
                    val sourcePart = when {
                        group != null && group.sourceCount > 1 -> SearchDedupe.sourceCountLabel(group.sourceCount)
                        else -> card.apiName.takeIf { it.isNotBlank() }
                    }
                    listOfNotNull(com.lagradost.desktop.ui.fluent.typeLabel(card.type), sourcePart)
                        .joinToString("  ·  ").ifEmpty { null }
                },
                menu = { card ->
                    val group = groupedByKey[card.url to card.apiName]
                    if (group != null && group.sourceCount > 1) {
                        listOf(
                            com.lagradost.desktop.ui.fluent.MenuSub(
                                "Open from source",
                                Icons.Link,
                                group.sources.map { src ->
                                    com.lagradost.desktop.ui.fluent.MenuItem(
                                        src.apiName.ifBlank { src.name },
                                        Icons.Play,
                                    ) { openCard(src) }
                                },
                            ),
                        )
                    } else {
                        emptyList()
                    }
                },
                header = {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.layout { m, c -> val p = m.measure(c); val lift = 12.dp.roundToPx(); layout(p.width, (p.height - lift).coerceAtLeast(0)) { p.place(0, -lift) } }) { header(0.dp) }
                    }
                },
            )
        } else if (effectiveMode == SearchViewMode.AllResults && mergedList.isNotEmpty()) {
            // all extensions in one grid: each card says which extension it is from (the same title came five times, "ONE PIECE · Anime", with no way to tell them apart)
            PosterGrid(mergedList, uniqueByUrl = true, showType = true, subtitle = { card ->
                listOfNotNull(com.lagradost.desktop.ui.fluent.typeLabel(card.type), card.apiName.takeIf { it.isNotBlank() }).joinToString("  ·  ").ifEmpty { null }
            }, header = {
                // the grid starts 12 dp lower than the list (TopBarHeight + 20 against + 8): lifted by that, the header and its view mode
                // switch stay where they were when the view is switched (the switch moved away from under the pointer)
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.layout { m, c -> val p = m.measure(c); val lift = 12.dp.roundToPx(); layout(p.width, (p.height - lift).coerceAtLeast(0)) { p.place(0, -lift) } }) { header(0.dp) }
                }
            })
        } else {
            val runs = remember(results) {
                ArrayList<MutableList<Map.Entry<String, ExpandableSearchList>>>().apply {
                    results.entries.forEach { e ->
                        val small = e.value.list.size <= 2
                        val last = lastOrNull()
                        val lastSmall = last?.first()?.value?.let { it.list.size <= 2 } == true
                        if (small && lastSmall) last.add(e) else add(mutableListOf(e))
                    }
                }
            }
            LazyColumn(Modifier.fillMaxSize().smoothWheel(listState), state = listState, contentPadding = PaddingValues(top = TopBarHeight + 8.dp, bottom = 32.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current)) {
                item(key = "header", contentType = "header") { header(gutter) }
                // extensions that found only one or two titles (a search for one film: most of them) sit side by side, a run of them in one area;
                // each had a full-width row with one poster in it, and the page was mostly empty space to scroll through
                runs.forEach { run ->
                    if (run.size >= 2) item(key = "pack-${run.first().key}", contentType = "pack") {
                        SmallResults(run.map { it.key to it.value }, query, cardWidth, gutter, seen) { name -> { val expanded = vm.expandAndReturn(name, query); (expanded?.list?.list ?: results[name]?.list.orEmpty()).toList() to (expanded?.hasNext ?: (vm.lastQuery == query)) } }
                    } else run.first().let { (name, list) ->
                    item(key = "p-$name", contentType = "provider") {
                        Column(Modifier.padding(bottom = 30.dp).providerEntrance(name, seen)) {
                            val isStremio = com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(name) is com.lagradost.desktop.stremio.StremioApi
                            com.lagradost.desktop.ui.fluent.RichSectionHeader(
                                name, Modifier.padding(horizontal = gutter),
                                subtitle = "${list.list.size}${if (list.hasNext) "+" else ""} result${if (list.list.size == 1) "" else "s"}",
                                onSeeAll = {
                                    val more: (suspend () -> Pair<List<SearchResponse>, Boolean>)? = if (!list.hasNext) null else ({
                                        // the query this page shows: a "See all" reached with Back after another search pages no further
                                        val expanded = vm.expandAndReturn(name, query)
                                        (expanded?.list?.list ?: list.list).toList() to (expanded?.hasNext ?: (vm.lastQuery == query))
                                    })
                                    Navigator.go(Route.Section("$query · $name", list.list.toList(), more))
                                },
                                trailing = {
                                    if (isStremio) {
                                        Box(Modifier.padding(end = 12.dp)) {
                                            com.lagradost.desktop.ui.fluent.StremioBadge()
                                        }
                                    }
                                }
                            )
                            Box(Modifier.height(12.dp))
                            val state = rememberLazyListState()
                            if (list.hasNext) {
                                LaunchedEffect(state, name, query, list.list.size) {
                                    snapshotFlow { (state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= list.list.size - 3 }
                                        .collect { nearEnd ->
                                            if (nearEnd && list.hasNext) vm.expandAndReturn(name, query)
                                        }
                                }
                            }
                            Shelf(list.list, cardWidth, gutter = gutter, spacing = 14.dp, state = state, key = { it.url }) { card ->
                                PosterCard(card, { openCard(card) }, cardWidth)
                            }
                        }
                    }
                    }
                }
                // a placeholder for the extensions that are still searching (a few of them, the rest is counted)
                if (pending.isNotEmpty()) {
                    items(pending.take(3), key = { "sk-$it" }, contentType = { "skeleton" }) { name -> SkeletonRow(name, cardWidth) }
                    if (pending.size > 3) item(key = "more", contentType = "more") {
                        FText("${pending.size - 3} more extension${if (pending.size - 3 == 1) "" else "s"} still searching…", Modifier.padding(horizontal = gutter), color = Fluent.colors.textTertiary)
                    }
                } else if (!loading && results.isEmpty()) {
                    item(key = "none", contentType = "none") { NoResults(query) { run() } }
                }
            }
        }
    }
}

@Composable
private fun ResultsHeader(
    query: String,
    loading: Boolean,
    searched: Int,
    total: Int,
    only: String?,
    onSearchAll: () -> Unit,
    types: List<TvType>,
    validTypes: List<TvType>,
    viewMode: SearchViewMode,
    onTypes: (List<TvType>) -> Unit,
    onViewMode: (SearchViewMode) -> Unit,
    onProviders: () -> Unit,
    // 0 inside the poster grid of "All results", which has the same margin of its own (the header stood 36 dp further in than the posters)
    inset: androidx.compose.ui.unit.Dp = gutter,
    compact: Boolean = false,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = inset).padding(bottom = 22.dp)) {
        val subtitle = when {
            only != null -> "Only in $only"
            loading && total > 0 -> "Searched $searched of $total extensions"
            loading -> "Searching…"
            else -> null
        }
        val modes = SearchViewMode.entries
        val controls: @Composable () -> Unit = {
            if (only == null) {
                com.lagradost.desktop.ui.fluent.PillTabs(
                    modes.map { it.label },
                    modes.indexOf(viewMode).coerceAtLeast(0),
                    { onViewMode(modes[it]) },
                )
                Button("Extensions", onProviders, icon = Icons.Filter, height = 36.dp)
            } else {
                Button("Search all extensions", onSearchAll, icon = Icons.Search, height = 36.dp)
            }
        }
        com.lagradost.desktop.ui.fluent.PageHeader("“$query”", subtitle = subtitle) {
            if (!compact) controls()
        }
        if (compact) {
            Box(Modifier.height(10.dp))
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) { controls() }
        }
        // the looks whose bar has no search box (the floating bar, the dock, the skins) show one here: the search is changed where its results are
        if (!com.lagradost.desktop.ui.shell.barHasSearchBox()) {
            Box(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                com.lagradost.desktop.ui.shell.GlobalSearchBox(Modifier.widthIn(max = landingWidth).fillMaxWidth(), only = only)
            }
        }
        Box(Modifier.height(14.dp))
        // a slot of fixed height, so nothing below moves when the search ends
        Box(Modifier.fillMaxWidth().height(3.dp)) {
            if (loading) {
                val shown = androidx.compose.animation.core.animateFloatAsState(if (total > 0) (searched.toFloat() / total).coerceIn(0.04f, 1f) else 0.04f, FluentMotion.tweenStd(FluentMotion.BASE))
                ProgressBar({ shown.value })
            }
        }
        if (only != null) return
        Box(Modifier.height(14.dp))
        // "All" first: with every kind on, eight white chips in a row looked like eight buttons pressed at once. While All is on the kinds are plain, and a
        // click on one shows only that kind; taking the last kind off (or adding the last one) is All again
        val allOn = types.isEmpty() || validTypes.all { it in types }
        com.lagradost.desktop.ui.fluent.TouchLazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "all") { Chip("All", allOn, onClick = { if (!allOn) onTypes(validTypes) }) }
            items(validTypes, key = { it.name }) { t ->
                Chip(typeName(t), !allOn && t in types, onClick = {
                    val next = when {
                        allOn -> listOf(t)
                        t in types -> types - t
                        else -> types + t
                    }
                    onTypes(if (next.isEmpty() || validTypes.all { it in next }) validTypes else next)
                })
            }
        }
    }
}

private fun chooseProviders(selected: Set<String>, onDone: (Set<String>) -> Unit) {
    val ctx = DesktopBootstrap.activityOrNull() ?: return
    // the pinned ones first (in their order), the rest by name
    val all = runCatching { ctx.filterProviderByPreferredMedia().map { it.name }.distinct().sorted() }.getOrNull().orEmpty() // one extension from two repos: one row (a repeated key crashes the list)
        .let { names -> com.lagradost.desktop.net.ExtensionPriority.ordered(names) { it } }
    val working = androidx.compose.runtime.mutableStateListOf<String>().apply { addAll(selected.filter { it in all }) }
    Overlays.show(
        Overlays.Dialog(
            title = "Search extensions",
            primary = "Apply",
            close = "Cancel",
            onPrimary = { onDone(working.toSet()) },
            width = 480.dp,
        ) {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button("Select all", { working.clear(); working.addAll(all) }, kind = ButtonKind.Subtle)
                    Button("Select none", { working.clear() }, kind = ButtonKind.Subtle)
                }
                Box(Modifier.height(4.dp))
                FText("The star keeps an extension on top: its results come first.", style = Fluent.type.caption, color = Fluent.colors.textSecondary)
                Box(Modifier.height(6.dp))
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(all, key = { it }) { name ->
                        val isStremio = com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(name) is com.lagradost.desktop.stremio.StremioApi
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            // the name takes the room, the badge and the star stay at the right edge in one column
                            CheckBox(name in working, { on -> if (on) working.add(name) else working.remove(name) }, Modifier.weight(1f), label = name)
                            if (isStremio) {
                                com.lagradost.desktop.ui.fluent.StremioBadge()
                                Box(Modifier.width(8.dp))
                            }
                            val pinned = com.lagradost.desktop.net.ExtensionPriority.isPinned(name)
                            IconButton(
                                if (pinned) Icons.StarFilled else Icons.Star, { com.lagradost.desktop.net.ExtensionPriority.toggle(name) },
                                tooltip = if (pinned) "Pinned: its results come first. Click to unpin" else "Keep on top: its results come first",
                                size = 28.dp, iconSize = 14.dp, tint = if (pinned) Fluent.colors.accentText else Fluent.colors.textTertiary,
                            )
                        }
                    }
                }
            }
        },
    )
}

/** Fade a provider in once, then release its shelf-sized layer and animation state. */
@Composable
private fun Modifier.providerEntrance(name: String, seen: MutableSet<String>): Modifier {
    val animate = !Appearance.light && Appearance.motion != Motion.Off
    var pending by remember(name, seen, animate) {
        mutableStateOf(animate && name !in seen && !androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { ScrollActivity.active })
    }
    if (name !in seen) androidx.compose.runtime.SideEffect { seen += name }
    if (!pending || !animate) return this
    val opacity = remember(name) { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(name) {
        opacity.animateTo(1f, FluentMotion.tweenIn(FluentMotion.BASE))
        pending = false
    }
    return graphicsLayer { alpha = opacity.value }
}

/** The placeholder of an extension that is still searching */
@Composable
private fun SkeletonRow(name: String, cardWidth: androidx.compose.ui.unit.Dp) {
    val isStremio = com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(name) is com.lagradost.desktop.stremio.StremioApi
    Column(Modifier.padding(bottom = 30.dp)) {
        Row(Modifier.padding(horizontal = gutter), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FText(name, style = Fluent.type.subtitle.copy(fontSize = 21.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), color = Fluent.colors.textTertiary, maxLines = 1)
            if (isStremio) com.lagradost.desktop.ui.fluent.StremioBadge()
            FText("searching…", style = Fluent.type.caption, color = Fluent.colors.textTertiary)
        }
        Box(Modifier.height(12.dp))
        PosterSkeletonRow(cardWidth, Modifier.padding(start = gutter))
    }
}

@Composable
private fun NoResults(query: String, again: () -> Unit = {}) {
    // every extension failed because there is no internet: "check the spelling" sent people looking in the wrong place
    com.lagradost.desktop.net.Online.Watch(again)
    if (com.lagradost.desktop.net.Online.offline) com.lagradost.desktop.ui.fluent.EmptyState(Icons.Search, com.lagradost.desktop.net.Online.TITLE, "Search needs the internet. Check the network; the search runs again by itself when the connection is back.")
    else com.lagradost.desktop.ui.fluent.EmptyState(Icons.Search, "No results for “$query”", "Check the spelling, pick more extensions, or try fewer filters.")
}

private val landingWidth = 760.dp

/** The kinds of title to search in, in a small window: the Search page itself stays clean until a search is made */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
private fun chooseTypes(validTypes: List<TvType>, current: List<TvType>, onTypes: (List<TvType>) -> Unit) {
    val working = androidx.compose.runtime.mutableStateListOf<TvType>().apply { addAll(current.filter { it in validTypes }) }
    Overlays.show(
        Overlays.Dialog(title = "Filter", primary = "Done", close = "Close", width = 480.dp, onPrimary = {}) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FText("Search only these kinds of title. None selected means all of them.", color = Fluent.colors.textSecondary)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    validTypes.forEach { t ->
                        Chip(typeName(t), t in working, onClick = {
                            if (t in working) working.remove(t) else working.add(t)
                            onTypes(working.toList())
                        })
                    }
                }
            }
        },
    )
}

/** The Search page before anything is typed: the search box with a filter button, the last searches in one row, and Explore below them */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun HistoryPage(history: List<SearchHistoryItem>, vm: SearchViewModel, validTypes: List<TvType>, types: List<TvType>, cardWidth: androidx.compose.ui.unit.Dp, width: androidx.compose.ui.unit.Dp, onTypes: (List<TvType>) -> Unit) {
    val c = Fluent.colors
    // Ctrl+K reaches this box too: the one in the top bar is not shown on this page
    val warming = com.lagradost.desktop.ui.shell.LocalWarmup.current
    val pageActive = com.lagradost.desktop.ui.shell.LocalPageActive.current
    val focus = if (pageActive && !warming) ShellState.searchFocus else remember { androidx.compose.ui.focus.FocusRequester() }
    if (!warming && pageActive) {
        androidx.compose.runtime.DisposableEffect(Unit) {
            val unregister = ShellState.registerSearchFocusTarget()
            onDispose { unregister() }
        }
    }
    LaunchedEffect(pageActive) { if (!warming && pageActive) runCatching { focus.requestFocus() } }
    val filters = com.lagradost.desktop.core.rememberEntryState("search:exploreFilters") { com.lagradost.desktop.ui.screens.explore.ExploreFilters() }
    val rows = remember(filters.kind, filters.genre, filters.service, filters.local, filters.activeLanguage, com.lagradost.desktop.tmdb.Tmdb.region, com.lagradost.desktop.tmdb.Tmdb.enabled) { com.lagradost.desktop.ui.screens.explore.ExploreClient.rows(filters.kind, filters.genre, filters.service, filters.local, filters.activeLanguage) }
    // the wheel glides here as on every other page (it jumped a step per notch on this one)
    val pageState = rememberLazyListState()
    val compactPage = if (filters.compact) com.lagradost.desktop.ui.screens.explore.rememberCompactPage(filters, rows, width) else null
    // Keep the field mounted for Ctrl+K, including when the collection is scrolled far down.
    Column(Modifier.fillMaxSize().padding(top = TopBarHeight + 14.dp)) {
        Row(
            Modifier.align(Alignment.CenterHorizontally)
                .padding(horizontal = if (width < 680.dp) 18.dp else gutter)
                .widthIn(max = landingWidth).fillMaxWidth().padding(bottom = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.weight(1f)) {
                SearchDraft(focus)
            }
            if (validTypes.isNotEmpty()) {
                IconButton(Icons.Filter, { chooseTypes(validTypes, types, onTypes) }, size = 40.dp, iconSize = 18.dp,
                    tooltip = "Filter by kind of title",
                    kind = if (types.count { it in validTypes }.let { it == 0 || it == validTypes.size }) ButtonKind.Standard else ButtonKind.Accent)
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).smoothWheel(pageState),
            state = pageState,
            contentPadding = PaddingValues(bottom = 48.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current),
        ) {
            if (history.isNotEmpty()) item(key = "recent") {
                Column(Modifier.fillMaxWidth().padding(horizontal = gutter).padding(bottom = 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FText("Recent searches", Modifier.weight(1f), style = Fluent.type.bodyStrong, color = c.textSecondary)
                        Button("Clear", {
                            Overlays.message("Clear search history?", "All recent searches will be removed.", primary = "Clear", onPrimary = {
                                removeKeys("$currentAccount/$SEARCH_HISTORY_KEY")
                                vm.updateHistory()
                            })
                        }, kind = ButtonKind.Subtle, height = 28.dp)
                    }
                    Box(Modifier.height(8.dp))
                    val recentHistory = remember(history) { history.take(24) }
                    Shelf(recentHistory, 160.dp, gutter = 0.dp, spacing = 8.dp, key = { it.key }) { item ->
                        HistoryChip(item, onOpen = { ShellState.searchText = item.searchText; Navigator.search(item.searchText) }, onRemove = {
                            removeKey("$currentAccount/$SEARCH_HISTORY_KEY", item.key)
                            vm.updateHistory()
                        })
                    }
                }
            }
            exploreSections(filters, rows, cardWidth, compactPage)
        }
    }
}

/** Typing should only invalidate the field, never the catalog below it. */
@Composable
private fun SearchDraft(focus: androidx.compose.ui.focus.FocusRequester) {
    var text by com.lagradost.desktop.core.rememberEntryState("search:draft") { mutableStateOf("") }
    SearchField(text, { text = it }, focus) { q ->
        val query = q.trim()
        if (query.isNotEmpty()) { ShellState.searchText = query; Navigator.search(query) }
    }
}

/** The search box of the Search page: flat, no glow */
@Composable
internal fun SearchField(text: String, onText: (String) -> Unit, focus: androidx.compose.ui.focus.FocusRequester, onSubmit: (String) -> Unit) {
    val c = Fluent.colors
    var focused by remember { mutableStateOf(false) }
    val shape = com.lagradost.desktop.ui.fluent.FluentShapes.pill
    val borderState = androidx.compose.animation.animateColorAsState(if (focused) c.text.copy(alpha = 0.48f) else c.stroke, FluentMotion.tweenStd(FluentMotion.BASE))
    Row(
        Modifier.fillMaxWidth().height(48.dp)
            .clip(shape).background(c.card, shape)
            .hairBorder(shape) { borderState.value }
            .padding(start = 20.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Search, size = 18.dp, tint = if (focused) c.text else c.textSecondary)
        Box(Modifier.width(14.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty()) FText("Search movies, series, anime…", style = Fluent.type.bodyLarge, color = c.textTertiary, maxLines = 1)
            androidx.compose.foundation.text.BasicTextField(
                text, onText,
                Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { e ->
                        if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        if (e.key == androidx.compose.ui.input.key.Key.Escape && text.isNotEmpty()) {
                            onText("")
                            return@onPreviewKeyEvent true
                        }
                        if (e.key != androidx.compose.ui.input.key.Key.Enter && e.key != androidx.compose.ui.input.key.Key.NumPadEnter) return@onPreviewKeyEvent false
                        if (text.isNotBlank()) onSubmit(text)
                        true
                    }.padding(vertical = 10.dp),
                singleLine = true,
                textStyle = Fluent.type.bodyLarge.copy(color = c.text),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(c.text),
            )
        }
        if (text.isNotEmpty()) {
            IconButton(Icons.Close, {
                onText("")
                focus.requestFocus()
            }, tooltip = "Clear", size = 32.dp, iconSize = 12.dp)
        }
        if (text.isNotBlank()) {
            Box(Modifier.width(6.dp))
            com.lagradost.desktop.ui.fluent.PillButton("Search", null, primary = true, onClick = { onSubmit(text) }, height = 34.dp)
        }
    }
}

/** One earlier search as a pill: a click searches it again, the cross takes it off the list */
@Composable
private fun HistoryChip(item: SearchHistoryItem, onOpen: () -> Unit, onRemove: () -> Unit) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = com.lagradost.desktop.ui.fluent.FluentShapes.pill
    Row(
        Modifier.height(36.dp).clip(shape).background(if (hovered) c.cardHover else c.card, shape).hairBorder(c.stroke, shape)
            .fluentClickable(source, true, shape, Role.Button, onOpen).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.History, size = 13.dp, tint = c.textTertiary)
        Box(Modifier.width(8.dp))
        FText(item.searchText, Modifier.widthIn(max = 220.dp), maxLines = 1, softWrap = false)
        Box(Modifier.size(28.dp)) { IconButton(Icons.Close, onRemove, size = 28.dp, iconSize = 9.dp, tooltip = "Remove") }
    }
}

private val SEARCH_WORD_SPLIT_REGEX = Regex("""[^\p{L}\p{N}]+""")

/** The words of a search, as titles are compared: lower case, letters and digits only (accents kept) */
private fun searchWords(text: String): List<String> =
    text.lowercase().split(SEARCH_WORD_SPLIT_REGEX).filter { it.isNotBlank() }

// Same Unicode letter and number groups as searchWords, without splitting every result
// into substrings and lists just to join them again. Preserve supplementary characters.
private fun normalizeTitle(name: String): String {
    val text = name.lowercase()
    return buildString(text.length) {
        var space = false
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            index += Character.charCount(cp)
            when (Character.getType(cp)) {
                in Character.UPPERCASE_LETTER.toInt()..Character.OTHER_LETTER.toInt(),
                in Character.DECIMAL_DIGIT_NUMBER.toInt()..Character.OTHER_NUMBER.toInt() -> {
                    if (space) append(' ')
                    appendCodePoint(cp)
                    space = false
                }
                else -> space = isNotEmpty()
            }
        }
    }
}

/** Match tier for a title against normalized search terms: 0 = exact, 1 = contains all words, 2 = other */
internal fun titleTier(name: String?, words: List<String>, typed: String): Int {
    if (name.isNullOrBlank()) return 2
    val normalized = normalizeTitle(name)
    return when {
        normalized == typed -> 0
        words.all { it in normalized } -> 1
        else -> 2
    }
}

// ViewModel snapshots copy page metadata but keep each unchanged list by identity.
// Limit reuse to the current query and the providers still in its latest snapshot.
internal class SearchRankCache(val query: String) {
    val words = searchWords(query)
    val typed = words.joinToString(" ")
    val rows = HashMap<String, RankedProvider>()
}

internal class RankedProvider(
    val name: String,
    val list: ExpandableSearchList,
    val bestTier: Int,
    val firstMatchIndex: Int,
    val source: List<SearchResponse> = list.list,
    val exactCount: Int = 0,
    val matchCount: Int = 0,
)

/**
 * Ranks non-empty provider search lists by relevance (exact match, all words, then earliest match),
 * boosts the selected Home provider when it has at least one match (and no single-provider filter is active),
 * and places pinned extensions first in their configured priority order.
 */
internal fun rankSearchResults(
    current: Map<String, ExpandableSearchList>,
    query: String,
    only: String?,
    homeProvider: String?,
    pinnedNames: List<String>,
    cache: SearchRankCache? = null,
    tierEvaluator: (name: String?, words: List<String>, typed: String) -> Int = ::titleTier,
): Map<String, ExpandableSearchList> {
    val matchingCache = cache?.takeIf { it.query == query }
    val previous = matchingCache?.rows
    previous?.keys?.retainAll(current.keys)
    if (current.isEmpty()) return emptyMap()
    val words = matchingCache?.words ?: searchWords(query)
    val typed = matchingCache?.typed ?: words.joinToString(" ")

    val ranked = ArrayList<RankedProvider>(current.size)
    var boostedHome: String? = null
    for ((providerName, expandable) in current) {
        val items = expandable.list
        if (items.isEmpty()) {
            previous?.remove(providerName)
            continue
        }
        val cached = previous?.get(providerName)
        if (cached != null && cached.source === items &&
            cached.list.currentPage == expandable.currentPage && cached.list.hasNext == expandable.hasNext
        ) {
            ranked.add(cached)
            if (only == null && providerName == homeProvider && cached.bestTier < 2) boostedHome = providerName
        } else if (words.isEmpty()) {
            ranked.add(RankedProvider(providerName, expandable, bestTier = 0, firstMatchIndex = 0))
            if (only == null && providerName == homeProvider) boostedHome = providerName
        } else {
            // A provider often returns exact matches first already. Keep that list by
            // identity, and only allocate a reordered list when a tier is out of place.
            val tiers = ByteArray(items.size)
            var ordered = true
            var exact = 0
            var matches = 0
            var firstMatchIndex = Int.MAX_VALUE
            items.forEachIndexed { index, item ->
                val tier = tierEvaluator(item.name, words, typed)
                tiers[index] = tier.toByte()
                if (index > 0 && tier < tiers[index - 1]) ordered = false
                if (tier == 0) exact++
                if (tier < 2) {
                    matches++
                    if (firstMatchIndex == Int.MAX_VALUE) firstMatchIndex = index
                }
            }
            val bestTier = if (exact > 0) 0 else if (matches > 0) 1 else 2
            val sortedItems = if (ordered) items else buildList(items.size) {
                for (tier in 0..2) {
                    items.forEachIndexed { index, item -> if (tiers[index].toInt() == tier) add(item) }
                }
            }
            val row = RankedProvider(
                providerName, expandable.copy(list = sortedItems), bestTier, firstMatchIndex,
                items, exact, matches,
            )
            ranked.add(row)
            previous?.put(providerName, row)
            if (only == null && providerName == homeProvider && bestTier < 2) boostedHome = providerName
        }
    }
    if (ranked.isEmpty()) return emptyMap()

    val pinnedRank = if (pinnedNames.isEmpty()) emptyMap() else buildMap(pinnedNames.size) {
        pinnedNames.forEachIndexed { index, name -> putIfAbsent(name, index) }
    }

    if (words.isNotEmpty() || boostedHome != null || pinnedRank.isNotEmpty()) {
        ranked.sortWith(
            compareBy<RankedProvider>(
                { pinnedRank[it.name] ?: Int.MAX_VALUE },
                { if (it.name == boostedHome) 0 else 1 },
                { it.bestTier },
                { it.firstMatchIndex },
            )
        )
    }

    return LinkedHashMap<String, ExpandableSearchList>(ranked.size).apply {
        for (provider in ranked) put(provider.name, provider.list)
    }
}

/**
 * Interleaves provider search lists in round-robin order (deduplicated by URL) and partitions
 * items into exact-match, all-word-match, and remaining buckets in a single linear pass.
 */
internal fun buildMergedSearchResults(
    results: Map<String, ExpandableSearchList>,
    query: String,
    cache: SearchRankCache? = null,
    tierEvaluator: (name: String?, words: List<String>, typed: String) -> Int = ::titleTier,
): List<SearchResponse> {
    if (results.isEmpty()) return emptyList()
    val matchingCache = cache?.takeIf { it.query == query }
    val ranked = matchingCache?.rows
    val words = matchingCache?.words ?: searchWords(query)
    val typed = matchingCache?.typed ?: words.joinToString(" ")
    val active = results.entries.filterTo(ArrayList()) { it.value.list.isNotEmpty() }
    val seen = HashSet<String>()
    val exact = ArrayList<SearchResponse>()
    val matches = ArrayList<SearchResponse>()
    val others = ArrayList<SearchResponse>()
    // Visit each URL in round-robin order before grouping by relevance. A
    // duplicate must keep the first provider's artwork and playback target.
    var index = 0
    while (active.isNotEmpty()) {
        var remaining = 0
        for (i in active.indices) {
            val entry = active[i]
            val items = entry.value.list
            if (index + 1 < items.size) active[remaining++] = entry
            val item = items[index]
            if (!seen.add(item.url)) continue
            val row = ranked?.get(entry.key)
            val tier = when {
                words.isEmpty() -> 0
                row == null || row.list.list !== items -> tierEvaluator(item.name, words, typed)
                index < row.exactCount -> 0
                index < row.matchCount -> 1
                else -> 2
            }
            when (tier) {
                0 -> exact.add(item)
                1 -> matches.add(item)
                else -> others.add(item)
            }
        }
        if (remaining < active.size) active.subList(remaining, active.size).clear()
        index++
    }
    exact.ensureCapacity(seen.size)
    exact.addAll(matches)
    exact.addAll(others)
    return exact
}

/**
 * Several extensions that each found one or two titles, side by side: a block per extension (its name opens all of its results, the count, its
 * posters), the blocks flowing over as many lines as the width needs
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SmallResults(
    run: List<Pair<String, ExpandableSearchList>>,
    query: String,
    cardWidth: androidx.compose.ui.unit.Dp,
    gutter: androidx.compose.ui.unit.Dp,
    seen: MutableSet<String>,
    more: (String) -> (suspend () -> Pair<List<SearchResponse>, Boolean>),
) {
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = gutter).padding(bottom = 30.dp),
        horizontalArrangement = Arrangement.spacedBy(36.dp),
        verticalArrangement = Arrangement.spacedBy(26.dp),
    ) {
        run.forEach { (name, list) ->
            androidx.compose.runtime.key(name) {
                val n = list.list.size
                Column(Modifier.width(cardWidth * n + 14.dp * (n - 1)).providerEntrance(name, seen)) {
                    com.lagradost.desktop.ui.fluent.RichSectionHeader(
                        name, subtitle = "$n${if (list.hasNext) "+" else ""} result${if (n == 1) "" else "s"}",
                        onSeeAll = { Navigator.go(Route.Section("$query · $name", list.list.toList(), if (list.hasNext) more(name) else null)) },
                    )
                    Box(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        list.list.forEach { card -> androidx.compose.runtime.key(card.url) { PosterCard(card, { openCard(card) }, cardWidth) } }
                    }
                }
            }
        }
    }
}
