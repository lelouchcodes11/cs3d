package com.lagradost.desktop.ui.screens.home

import com.lagradost.desktop.ui.fluent.shown
import com.lagradost.desktop.ui.fluent.fadeIntoPage
import com.lagradost.desktop.ui.fluent.reveal
import com.lagradost.desktop.ui.fluent.composeAhead
import com.lagradost.desktop.ui.fluent.followKeyboardFocus
import com.lagradost.desktop.ui.fluent.collectIsHoveredWhenStillAsState
import com.lagradost.desktop.ui.fluent.smoothWheel
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.aspectRatio
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.launch
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.border
import com.lagradost.desktop.ui.fluent.focusRing
import com.lagradost.desktop.ui.fluent.fluentClickable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.ui.fluent.watchedFraction
import com.lagradost.desktop.ui.fluent.shimmer
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.result.START_ACTION_LOAD_EP
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.FluentScrollbar
import com.lagradost.desktop.ui.fluent.Badge
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.Chip
import com.lagradost.desktop.ui.fluent.ComboBox
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.artScrim
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.PosterCard
import com.lagradost.desktop.ui.fluent.PosterSkeletonRow
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.SectionHeader
import com.lagradost.desktop.ui.fluent.Shelf
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.typeLabel
import com.lagradost.desktop.ui.shell.TopBarOverlay
import kotlinx.coroutines.delay
import com.lagradost.desktop.ui.screens.explore.discoverSections
import kotlinx.coroutines.ensureActive

/** Where the text of the page starts: 36 dp, and after the floating dock when that floats over the artwork */
private val gutter: Dp
    @Composable get() = 36.dp + com.lagradost.desktop.ui.shell.LocalDockStart.current

private val titleYearRegex = Regex("""\((19|20)\d\d\)""")
private val titleNonAlphaNumRegex = Regex("""[^\p{L}\p{N}]+""")

/** The same title from any source: its name without the year and punctuation, and whether it is a film (null: no name to go by) */
private fun titleKey(card: SearchResponse): String? {
    val name = card.name.lowercase().replace(titleYearRegex, "").replace(titleNonAlphaNumRegex, "")
    return if (name.isEmpty()) null else name + "|" + (card.type?.isMovieType() ?: "?")
}

/**
 * Continue watching on Home: one card per title. A film played from two sources (FibWatch, then MovieBoxIN) has a resume point in each, and the
 * row showed the same poster twice; the newest one stays (the list comes newest first). The History page keeps every one of them.
 */
internal fun oneCardPerTitle(list: List<SearchResponse>): List<SearchResponse> {
    if (list.size < 2) return list
    val seen = HashSet<String>()
    return list.filter { card -> titleKey(card)?.let { seen.add(it) } ?: true }
}

/** Removing a card of Continue watching removes the title's resume points of every source, or the hidden one of another source took its place */
private fun removeResumeOfTitle(card: SearchResponse, all: List<SearchResponse>?) {
    val key = titleKey(card)
    val same = if (key == null) listOf(card) else all.orEmpty().filter { titleKey(it) == key }.ifEmpty { listOf(card) }
    same.forEach { (it as? DataStoreHelper.ResumeWatchingResult)?.let { r -> DataStoreHelper.removeLastWatched(r.parentId) } }
}

/** Opens a card: a continue-watching entry resumes its episode, anything else opens the title page */
fun openCard(card: SearchResponse) {
    // a title from TMDB or the Explore lists belongs to no extension: the extensions are searched for it
    if (card is com.lagradost.desktop.tmdb.TmdbCard) { Navigator.search(card.name); return }
    if (card is DataStoreHelper.ResumeWatchingResult && !card.isFromDownload && card.id != null) {
        Navigator.openDetails(card, START_ACTION_LOAD_EP, card.id)
    } else Navigator.openDetails(card)
}

/**
 * Only a row that says it is a short chart ("Top 10 in India", "Top 5 today") gets big rank numbers. Matching "top", "popular", "hot" ...
 * anywhere in a name numbered nearly every row of StreamPlay and CineStream ("Hotstar", "Top Rated", "Popular on Netflix"), which are long lists.
 */
private val chartName = Regex("""\btop[\s-]*(\d{1,2}|five|ten|twenty)\b""", RegexOption.IGNORE_CASE)

private fun chartSize(name: String): Int? {
    val word = chartName.find(name)?.groupValues?.get(1)?.lowercase() ?: return null
    return when (word) { "five" -> 5; "ten" -> 10; "twenty" -> 20; else -> word.toIntOrNull() }?.takeIf { it in 3..20 }
}

/** The play button of a card: the title page opens and starts the episode or film at once (a continue-watching entry resumes it, a TMDB title is searched for) */
fun playCard(card: SearchResponse) {
    if (card is com.lagradost.desktop.tmdb.TmdbCard || (card is DataStoreHelper.ResumeWatchingResult && !card.isFromDownload && card.id != null)) { openCard(card); return }
    Navigator.go(Route.Details(card.url, card.apiName, card.name, card.posterUrl, START_ACTION_RESUME_LATEST))
}

/** Isolated leaf reading [listState] so crossing the hero scroll threshold never recomposes HomeScreen's LazyColumn. */
@Composable
private fun HomeScrollTopBarOverlay(listState: androidx.compose.foundation.lazy.LazyListState, hasTopHero: Boolean) {
    val scrolled by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 160 }
    }
    TopBarOverlay(scrolled || !hasTopHero)
}

@Composable
fun HomeScreen() {
    val vm = appVm<HomeViewModel>()
    val warming = com.lagradost.desktop.ui.shell.LocalWarmup.current
    val pageActive = com.lagradost.desktop.ui.shell.LocalPageActive.current
    if (!warming && pageActive) {
        androidx.compose.runtime.DisposableEffect(Route.Home) {
            val unregister = Navigator.registerRetryHandler(Route.Home) {
                HomeLayout.clearMixedCache()
                vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false)
            }
            onDispose { unregister() }
        }
    }
    LaunchedEffect(Unit) {
        vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = false)
        vm.reloadStored()
    }
    val showBanner = com.lagradost.desktop.ui.fluent.Appearance.homeBanner
    LaunchedEffect(vm, showBanner) {
        if (showBanner) vm.resumeDeferredBanner()
    }
    val page by vm.page.observeAsState()
    val preview by vm.preview.observeAsState()
    val pendingHero by vm.pendingHero.observeAsState()
    if (!warming && (pendingHero != null || preview is Resource.Success || page is Resource.Success)) {
        androidx.compose.runtime.SideEffect { com.lagradost.desktop.ui.Startup.homeReady.complete(Unit) }
    }
    val apiName by vm.apiName.observeAsState()
    val mixedSources = HomeLayout.mixed()
    val kidsVersion = com.lagradost.desktop.core.Kids.version
    val initialMixed = if (page is Resource.Success && mixedSources.isNotEmpty()) HomeLayout.cachedMixed(apiName) else emptyList()
    // rows of other sources chosen in Customise Home: asked for only once the source's own rows are there, so they never hold those up
    val mixedRows by androidx.compose.runtime.produceState(initialMixed, apiName, mixedSources, kidsVersion, page is Resource.Success) {
        if (page is Resource.Success && mixedSources.isNotEmpty()) {
            val cached = HomeLayout.cachedMixed(apiName)
            value = cached
            if (cached.isEmpty()) {
                val got = runCatching { HomeLayout.loadMixed(apiName) }.getOrDefault(emptyList())
                // a load that was replaced (reload, another source) ends with the cancellation runCatching swallowed: its empty answer wiped the rows of the newer one
                ensureActive()
                value = got
            }
        } else {
            value = emptyList()
        }
    }
    val resume by vm.resumeWatching.observeAsState()
    val bookmarks by vm.bookmarks.observeAsState()
    val statusTypes by vm.availableWatchStatusTypes.observeAsState()
    // the page of the last visit is on screen because the fresh one could not be loaded

    // customise and reload live in the top bar of the floating-dock look (no "Browse" header on Home)
    val rowNames = remember(page) { (page as? Resource.Success)?.value?.entries?.filter { it.value.list.list.isNotEmpty() }?.map { it.key }.orEmpty() }
    androidx.compose.runtime.DisposableEffect(apiName, rowNames) {
        val name = apiName
        com.lagradost.desktop.ui.shell.ShellState.homeActions = com.lagradost.desktop.ui.shell.HomeActions(
            customise = if (rowNames.isNotEmpty() && !name.isNullOrBlank()) ({ HomeLayout.showDialog(name, rowNames) }) else null,
            reload = {
                HomeLayout.clearMixedCache()
                vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false)
            },
        )
        onDispose { com.lagradost.desktop.ui.shell.ShellState.homeActions = null }
    }

    val listState = rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // the interface of a special theme (Netflix) has its own billboard, row titles and spacing
        val skin = com.lagradost.desktop.ui.fluent.Skins.spec
        val heroHeight = if (skin != null) skinHeroHeight(maxHeight) else (maxHeight * 0.8f).coerceIn(440.dp, 840.dp)
        // Netflix lays its first row over the foot of the banner
        val overlap = if (skin != null) SkinRowOverlap else 0.dp
        fun Modifier.climb(): Modifier = if (overlap == 0.dp) this else this.layout { measurable, constraints ->
            val p = measurable.measure(constraints)
            val up = overlap.roundToPx().coerceAtMost(p.height)
            layout(p.width, p.height - up) { p.place(0, -up) }
        }
        val heroItems = (preview as? Resource.Success)?.value?.second.orEmpty()
        val hasTopHero = showBanner && (heroItems.isNotEmpty() || ((preview == null || preview is Resource.Loading) && page !is Resource.Failure))
        HomeScrollTopBarOverlay(listState, hasTopHero)
        val cardWidth = com.lagradost.desktop.ui.fluent.Appearance.posterSize.width * (if (maxWidth >= 1008.dp) 1.05f else 0.92f)
        val space = com.lagradost.desktop.ui.fluent.Appearance.space(38.dp)
        val showDiscoveryHero = showBanner && !com.lagradost.desktop.ui.fluent.Appearance.light

        FluentScrollbar(listState, com.lagradost.desktop.ui.shell.TopBarHeight)
        // the rows of the next screenful are composed while the page is idle (see composeAhead), not in the frames of the first scroll
        val ahead = com.lagradost.desktop.ui.fluent.rememberComposeAhead()
        val resumeList = remember(resume) { oneCardPerTitle(resume.orEmpty()) }
        val successPage = page as? Resource.Success
        val layoutHidden = if (successPage != null) HomeLayout.hidden(apiName.orEmpty()) else emptySet()
        val layoutOrder = if (successPage != null) HomeLayout.order(apiName.orEmpty()) else emptyList()
        val (ownRows, allRows) = remember(successPage, apiName, mixedRows, layoutHidden, layoutOrder) {
            if (successPage == null) emptyList<Pair<String, com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList>>() to emptyList()
            else {
                val own = HomeLayout.rowsFor(apiName.orEmpty(), successPage.value.entries.filter { it.value.list.list.isNotEmpty() }.map { it.key to it.value })
                val ownNames = own.mapTo(HashSet(own.size)) { it.first }
                own to (own + mixedRows.filter { it.first !in ownNames })
            }
        }
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().followKeyboardFocus(listState).composeAhead(ahead).smoothWheel(listState), contentPadding = com.lagradost.desktop.ui.fluent.lazyPadding(ahead, bottom = com.lagradost.desktop.ui.shell.LocalDockInset.current)) {
            item(key = "hero", contentType = "hero") {
                val res = preview
                val items = (res as? Resource.Success)?.value?.second.orEmpty()
                if (!showBanner) {
                    Box(Modifier.height(com.lagradost.desktop.ui.shell.TopBarHeight + 8.dp))
                } else if (items.isNotEmpty()) {
                    val heroScroll = { if (listState.firstVisibleItemIndex == 0) listState.firstVisibleItemScrollOffset.toFloat() else Float.MAX_VALUE }
                    if (skin != null) SkinHero(skin, items, heroHeight, maxWidth, heroScroll)
                    else HomeHero(items, heroHeight, compact = maxWidth < 900.dp, width = maxWidth, scroll = heroScroll)
                } else if ((res == null || res is Resource.Loading) && page !is Resource.Failure) {
                    HeroSkeleton(heroHeight, pendingHero)
                } else Box(Modifier.height(72.dp))
            }
            // the other looks keep their "Browse" header with the customise and reload buttons
            if (skin == null && com.lagradost.desktop.ui.fluent.Appearance.navPosition.let { it != com.lagradost.desktop.ui.fluent.NavPosition.Floating && it != com.lagradost.desktop.ui.fluent.NavPosition.Dock }) item(key = "header", contentType = "header") {
                HomeHeader(vm, apiName, rowNames)
            }
            val resumeShown = resumeList.isNotEmpty() && com.lagradost.desktop.ui.fluent.Appearance.homeContinue
            val bookmarksShown = bookmarks?.second?.isNotEmpty() == true
            if (resumeShown) {
                item(key = "resume", contentType = "resume") {
                    LaunchedEffect(Unit) { com.lagradost.desktop.stats.ResumeExtras.loadAsync() }
                    Column(Modifier.let { if (resumeShown) it.climb() else it }.reveal("home/$apiName/resume", 60).padding(bottom = space)) {
                        if (skin != null) com.lagradost.desktop.ui.fluent.SkinRowHeader(skin, "Continue watching", Modifier.padding(horizontal = gutter), onSeeAll = { Navigator.go(Route.History) })
                        else com.lagradost.desktop.ui.fluent.RichSectionHeader("Continue watching", Modifier.padding(horizontal = gutter), onSeeAll = { Navigator.go(Route.History) })
                        Box(Modifier.height(12.dp))
                        // wide cards: the still of the episode, what is next and how long is left, the source it was watched with, the bar along the bottom is how far you got
                        val resumeWidth = (cardWidth * 1.75f).coerceIn(250.dp, 340.dp)
                        Shelf(resumeList, resumeWidth, gutter = gutter, spacing = 14.dp, key = { (it.id ?: it.url.hashCode()).toString() + it.name }) { card ->
                            val r = card as? DataStoreHelper.ResumeWatchingResult
                            ResumeCard(
                                card, resumeWidth, resumeSubtitle(card),
                                remove = { if (r != null) { removeResumeOfTitle(card, resume); vm.loadResumeWatching() } },
                                menu = {
                                    listOf(
                                        MenuItem("Resume", Icons.Play) { openCard(card) },
                                        MenuItem("Open title page", Icons.Info) { Navigator.openDetails(card) },
                                        MenuItem("Remove from list", Icons.Delete, destructive = true) {
                                            if (r != null) {
                                                removeResumeOfTitle(card, resume)
                                                vm.loadResumeWatching()
                                            }
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }
            val bm = bookmarks
            if (bm != null && bm.second.isNotEmpty()) {
                item(key = "bookmarks", contentType = "shelf") {
                    Column(Modifier.let { if (!resumeShown) it.climb() else it }.reveal("home/$apiName/bookmarks", 120).padding(bottom = space)) {
                        BookmarksHeader(vm, statusTypes, skin, compact = this@BoxWithConstraints.maxWidth < 900.dp)
                        Box(Modifier.height(12.dp))
                        Shelf(bm.second, cardWidth, gutter = gutter, spacing = 14.dp, key = { it.url }) { card ->
                            PosterCard(card, { openCard(card) }, cardWidth, onPlay = { playCard(card) })
                        }
                    }
                }
            }
            when (val res = page) {
                null, is Resource.Loading -> items(3, key = { "sk$it" }, contentType = { "skeleton" }) { SkeletonRow(cardWidth) }
                is Resource.Failure -> {
                    item(key = "error", contentType = "notice") {
                        val problems = com.lagradost.desktop.ui.components.ProblemText
                        // a source that only needs setting up (Ultima before its sections are chosen) was announced as "could not be reached", with a
                        // "Try again" that could never help: it says what to do and opens its settings page
                        val setup = problems.asksForSettings(res.errorString)
                        // no internet at all: it said "<source> could not be reached", which sent people to look at the source; it says what it is,
                        // and Home loads again by itself when the connection is back
                        com.lagradost.desktop.net.Online.Watch { vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false) }
                        if (!setup && com.lagradost.desktop.net.Online.offline) com.lagradost.desktop.ui.fluent.NoticeBar(
                            com.lagradost.desktop.net.Online.TITLE + ". " + com.lagradost.desktop.net.Online.TEXT,
                            Modifier.padding(horizontal = gutter).padding(bottom = 22.dp),
                            action = "Try again", onAction = { vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true) },
                        ) else com.lagradost.desktop.ui.fluent.NoticeBar(
                            if (setup) "${apiName ?: "This source"} has nothing to show yet. ${res.errorString}"
                            else "${apiName ?: "This source"} could not be reached. ${problems.of(res.errorString).text}",
                            Modifier.padding(horizontal = gutter).padding(bottom = 22.dp),
                            action = if (setup) "Open its settings" else "Try again",
                            onAction = {
                                if (!setup || !problems.openProviderSettings(apiName)) vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true)
                            },
                        )
                    }
                    // not an empty page: what is trending meanwhile
                    discoverSections(cardWidth, showDiscoveryHero)
                }
                is Resource.Success -> {
                    val own = ownRows
                    val rows = allRows
                    if (own.isEmpty()) {
                        item(key = "empty", contentType = "notice") {
                            // extensions that are not loaded because the sandbox cannot start: say that, not "install an extension"
                            val held = com.lagradost.desktop.isolate.Isolation.blockedNames()
                            // no internet at all: say that, not "pick another source" (Home loads again by itself when it is back)
                            com.lagradost.desktop.net.Online.Watch { vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false) }
                            if (com.lagradost.desktop.net.Online.offline) com.lagradost.desktop.ui.fluent.NoticeBar(
                                com.lagradost.desktop.net.Online.TITLE + ". " + com.lagradost.desktop.net.Online.TEXT,
                                Modifier.padding(horizontal = gutter).padding(bottom = 22.dp),
                                action = "Try again", onAction = { vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false) },
                            ) else if (held.isNotEmpty()) com.lagradost.desktop.ui.fluent.NoticeBar(
                                com.lagradost.desktop.i18n.Tr.f("{0} extensions are not loaded because the sandbox could not start: {1}", held.size, com.lagradost.desktop.isolate.IsolatedHost.startFailure() ?: "?"),
                                Modifier.padding(horizontal = gutter).padding(bottom = 22.dp),
                                action = "Open Settings", onAction = { Navigator.goTab(com.lagradost.desktop.core.Tab.Settings) },
                            ) else com.lagradost.desktop.ui.fluent.NoticeBar(
                                // no extension chosen at all reads "from None" otherwise
                                if (apiName.isNullOrBlank() || apiName.equals("none", ignoreCase = true)) {
                                    // installed ones are only waiting to be picked: "install one" read wrong then
                                    if (com.lagradost.cloudstream3.APIHolder.allProviders.isNotEmpty()) "No source is chosen yet. Pick one at the top right to fill Home."
                                    else "No extension is installed yet. Install one in Extensions to get catalogues here."
                                }
                                else "Nothing to show from $apiName yet. Pick another source at the top right, or install an extension.",
                                Modifier.padding(horizontal = gutter).padding(bottom = 22.dp),
                                action = "Open Extensions", onAction = { Navigator.goTab(com.lagradost.desktop.core.Tab.Extensions) },
                            )
                        }
                        discoverSections(cardWidth, showDiscoveryHero)
                    }
                    rows.forEachIndexed { rowIndex, (name, row) ->
                        item(key = "row-$name", contentType = "shelf") {
                            Column(Modifier.let { if (rowIndex == 0 && !resumeShown && !bookmarksShown) it.climb() else it }.reveal("home/$apiName/row-$name", 60 + rowIndex.coerceAtMost(4) * 70).padding(bottom = space)) {
                                val chart = chartSize(name)
                                val ranked = chart != null && !row.list.isHorizontalImages
                                val seeAll: () -> Unit = {
                                        // the row's own pages go on in the full list: the next page is asked for as the list is scrolled to its end
                                        val more: (suspend () -> Pair<List<SearchResponse>, Boolean>)? = if (!row.hasNext) null else ({
                                            val expanded = vm.expandAndReturn(name)
                                            // null: the row is being extended by the shelf at this moment; the list so far, asked again shortly
                                            (expanded?.list?.list ?: row.list.list).toList() to (expanded?.hasNext ?: true)
                                        })
                                        Navigator.go(Route.Section(name, row.list.list.toList(), more))
                                }
                                if (skin != null) com.lagradost.desktop.ui.fluent.SkinRowHeader(skin, name, Modifier.padding(horizontal = gutter), onSeeAll = seeAll)
                                else com.lagradost.desktop.ui.fluent.RichSectionHeader(name, Modifier.padding(horizontal = gutter), onSeeAll = seeAll)
                                Box(Modifier.height(12.dp))
                                val landscape = row.list.isHorizontalImages
                                val w = if (landscape) (cardWidth * 1.6f).coerceIn(230.dp, 300.dp) else cardWidth
                                val state = rememberLazyListState()
                                if (row.hasNext) {
                                    LaunchedEffect(state, row.list.list.size) {
                                        snapshotFlow { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
                                            if (last >= row.list.list.size - 3 && row.hasNext) vm.expand(name)
                                        }
                                    }
                                }
                                if (ranked) {
                                    val shown = remember(row.list.list, chart) { row.list.list.take(chart).withIndex().toList() }
                                    Shelf(shown, w, gutter = gutter, spacing = 6.dp, state = state, key = { it.value.url }) { (rankIdx, card) ->
                                        com.lagradost.desktop.ui.fluent.RankedPoster(rankIdx + 1, w) {
                                            PosterCard(card, { openCard(card) }, null)
                                        }
                                    }
                                } else {
                                    Shelf(row.list.list, w, gutter = gutter, spacing = 14.dp, state = state, key = { it.url }) { card ->
                                        PosterCard(card, { openCard(card) }, w, landscape = landscape, onPlay = { playCard(card) })
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item(key = "end", contentType = "footer") {
                // choosing and ordering the rows: at the foot of the page, not in the top bar (the other looks have it in their Browse header)
                val customise = com.lagradost.desktop.ui.shell.ShellState.homeActions?.customise
                val inHeader = skin == null && com.lagradost.desktop.ui.fluent.Appearance.navPosition.let { it != com.lagradost.desktop.ui.fluent.NavPosition.Floating && it != com.lagradost.desktop.ui.fluent.NavPosition.Dock }
                Box(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 40.dp), contentAlignment = Alignment.Center) {
                    if (customise != null && !inHeader) Button("Customise Home rows", customise, kind = ButtonKind.Subtle, icon = Icons.Edit, height = 34.dp)
                }
            }
        }
    }
}

/** "S1 · E3 · 40 min left" (a film: "26 min left") */
internal fun resumeSubtitle(card: SearchResponse): String? {
    val r = card as? DataStoreHelper.ResumeWatchingResult ?: return typeLabel(card.type)
    val parts = ArrayList<String>()
    val ep = r.episode
    val season = r.season
    // a film has episode 0 and no season; some extensions (Netflix, Prime Video mirrors) give a film one "episode 1": its type says it is a film
    val film = r.type?.isMovieType() == true
    if (!film && ep != null && (ep > 0 || season != null)) parts +=if (season != null) "S$season · E$ep" else "E$ep"
    resumeLeft(card)?.let { parts += it }
    return parts.joinToString(" · ").ifEmpty { typeLabel(r.type) }
}

private fun resumeLeft(card: SearchResponse): String? {
    val r = card as? DataStoreHelper.ResumeWatchingResult ?: return null
    val left = r.watchPos?.let { ((it.duration - it.position) / 60_000L).coerceAtLeast(0) } ?: return null
    if (left <= 0) return null
    return if (left >= 60) "${left / 60} h ${left % 60} min left" else "$left min left"
}

// -------------------------------------------------------------------------------------------
// Header (provider switcher)
// -------------------------------------------------------------------------------------------

@Composable
private fun HomeHeader(vm: HomeViewModel, apiName: String?, rowNames: List<String>) {
    Row(
        Modifier.fillMaxWidth().padding(start = gutter, end = gutter, top = 8.dp, bottom = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        com.lagradost.desktop.ui.fluent.PageHeader(
            "Browse", Modifier.weight(1f),
            subtitle = apiName?.takeIf { it.isNotBlank() && it != "NONE" }?.let { "From $it" },
        ) {
            if (rowNames.isNotEmpty() && !apiName.isNullOrBlank()) IconButton(Icons.Edit, { HomeLayout.showDialog(apiName, rowNames) }, tooltip = "Customise Home: choose and order the rows", kind = ButtonKind.Standard, size = 36.dp)
            IconButton(Icons.Refresh, {
                // a check window (captcha) of an extension and a hidden Cloudflare check that hold the page up are closed first, then the page loads again
                com.lagradost.desktop.runtime.web.CloudflareGate.cancelSolves()
                com.lagradost.desktop.runtime.web.CloudflareGate.clearRetryCooldowns()
                com.lagradost.desktop.isolate.RemoteBrowserHost.cancelWindows(fromReload = true)
                com.lagradost.desktop.ui.DesktopUiHost.cancelPageDialogs()
                HomeLayout.clearMixedCache()
                vm.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true, fromUI = false)
            }, tooltip = "Reload home page", kind = ButtonKind.Standard, size = 36.dp)
        }
    }
}

@Composable
private fun BookmarksHeader(vm: HomeViewModel, statusTypes: Pair<Set<WatchType>, Set<WatchType>>?, skin: com.lagradost.desktop.ui.fluent.SkinSpec? = null, compact: Boolean = false) {
    val ctx = DesktopBootstrap.activityOrNull()
    val selected = statusTypes?.first.orEmpty()
    val types = statusTypes?.second?.sortedBy { it.internalId }.orEmpty()
    val chips: @Composable () -> Unit = {
        types.forEach { type ->
            Chip(
                ctx?.getString(type.stringRes) ?: type.name, type in selected,
                onClick = {
                    val next = if (type in selected) selected - type else selected + type
                    vm.loadStoredData(if (next.isEmpty()) setOf(type) else next)
                },
            )
        }
    }
    val trailing: @Composable () -> Unit = {
        if (!compact) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) { chips() }
    }
    if (skin != null) com.lagradost.desktop.ui.fluent.SkinRowHeader(skin, "Your library", Modifier.padding(horizontal = gutter), trailing = trailing)
    else com.lagradost.desktop.ui.fluent.RichSectionHeader("Your library", Modifier.padding(horizontal = gutter), trailing = trailing)
    if (compact && types.isNotEmpty()) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = gutter).padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) { chips() }
    }
}

// -------------------------------------------------------------------------------------------
// States
// -------------------------------------------------------------------------------------------

@Composable
private fun SkeletonRow(cardWidth: Dp) {
    Column(Modifier.padding(bottom = 30.dp, start = gutter)) {
        Box(Modifier.size(220.dp, 24.dp).clip(RoundedCornerShape(com.lagradost.desktop.ui.fluent.FluentShapes.control)).shimmer())
        Box(Modifier.height(14.dp))
        PosterSkeletonRow(cardWidth)
    }
}

// -------------------------------------------------------------------------------------------
// Hero
// -------------------------------------------------------------------------------------------

private val HeroTopScrim = Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))

internal fun heroHorizontalScrim(artScrim: Color, rtl: Boolean): Brush = if (rtl) {
    Brush.horizontalGradient(
        0f to Color.Transparent,
        0.3f to artScrim.copy(alpha = 0.2f),
        0.62f to artScrim.copy(alpha = 0.7f),
        1f to artScrim.copy(alpha = 0.95f),
    )
} else {
    Brush.horizontalGradient(
        0f to artScrim.copy(alpha = 0.95f),
        0.38f to artScrim.copy(alpha = 0.7f),
        0.7f to artScrim.copy(alpha = 0.2f),
        1f to Color.Transparent,
    )
}

@Composable
private fun HeroSkeleton(height: Dp, pending: SearchResponse?) {
    // Soft full-bleed atmospheric backdrop while Home rows / hero details are loading — never a half-screen vertical poster.
    val c = Fluent.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val fadeStart = if (c.dark) 0.6f else 0.79f
    val hScrim = remember(c.artScrim, rtl) { heroHorizontalScrim(c.artScrim, rtl) }
    Box(Modifier.fillMaxWidth().height(height)) {
        Box(Modifier.fillMaxSize().fadeIntoPage(fadeStart)) {
            Box(Modifier.fillMaxSize().background(c.card.copy(alpha = 0.4f)))
            if (pending != null && !pending.posterUrl.isNullOrBlank()) {
                com.lagradost.desktop.ui.components.SoftImage(
                    pending.posterUrl, pending.posterHeaders,
                    Modifier.fillMaxSize(), alpha = 0.55f,
                )
            }
            Box(Modifier.fillMaxSize().background(hScrim))
            Box(Modifier.fillMaxWidth().height(120.dp).background(HeroTopScrim))
        }
        Column(Modifier.align(Alignment.BottomStart).padding(start = gutter, end = gutter, bottom = 80.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(90.dp, 22.dp).clip(RoundedCornerShape(50)).shimmer())
            Box(Modifier.widthIn(max = 420.dp).fillMaxWidth().height(52.dp).clip(RoundedCornerShape(com.lagradost.desktop.ui.fluent.FluentShapes.control)).shimmer())
            Box(Modifier.widthIn(max = 520.dp).fillMaxWidth().height(18.dp).clip(RoundedCornerShape(com.lagradost.desktop.ui.fluent.FluentShapes.control)).shimmer())
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(130.dp, 44.dp).clip(RoundedCornerShape(50)).shimmer())
                Box(Modifier.size(150.dp, 44.dp).clip(RoundedCornerShape(50)).shimmer())
            }
        }
    }
}

@Composable
internal fun HomeHero(all: List<LoadResponse>, height: Dp, compact: Boolean, width: Dp, scroll: () -> Float, onCompose: (() -> Unit)? = null) {
    if (onCompose != null) androidx.compose.runtime.SideEffect(onCompose)
    // as many titles as the strip has room for (the slices stay clear of the buttons at the left), at most the eight the page loads
    val cap = if (compact) 8 else (((width - gutter * 2 - 300.dp - 168.dp) / 62.dp).toInt() + 1).coerceIn(3, 8)
    val items = remember(all, all.size, cap) { all.take(cap) }
    val first = items.firstOrNull() ?: return
    val heroKey = remember(first.apiName, first.url) { first.apiName to first.url }
    var index by remember(heroKey) { mutableStateOf(0) }
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    // the shown item's thumbnail fills while it is on screen; hovering the hero pauses the rotation
    // in steps of a few frames a second, not one per frame: an animation that runs all the time makes the whole window redraw 60 times a second
    // (a third of a core and the GPU for a thin line), and the pages are redrawn as a whole
    val progress = remember(heroKey) { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // and while the window is not the active one (minimised, another app in front), or in Motion.Off/light/software mode: hold the slide
    val policy = com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current
    val active = policy.heroAutoRotateActive
    val snapHero = policy.imageCrossfadeMs == 0
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    LaunchedEffect(heroKey, index, hovered, items.size, active) {
        if (items.size <= 1) return@LaunchedEffect
        if (hovered || !active) return@LaunchedEffect
        while (progress.floatValue < 1f) {
            kotlinx.coroutines.delay(HERO_TICK_MS.toLong())
            // and while nobody uses the app (no press, wheel or key for a minute): the progress line redrew the whole window 8 times a second,
            // most of what an app left open on Home cost (about 2 s of processor time a minute). It goes on at the next input
            waitWhileHeroIdle()
            progress.floatValue = (progress.floatValue + HERO_TICK_MS / HERO_MS.toFloat()).coerceAtMost(1f)
        }
        progress.floatValue = 0f
        index = (index + 1) % items.size
    }
    val activeIndex = index.coerceIn(0, items.lastIndex)
    val current = items[activeIndex]
    val art = rememberHeroArt(items, activeIndex, width, height, active)
    com.lagradost.desktop.ui.shell.AmbientArtwork(current.backgroundPosterUrl ?: current.posterUrl, current.posterHeaders)
    Box(Modifier.fillMaxWidth().height(height).hoverable(source)) {
        if (snapHero) {
            androidx.compose.runtime.key(current.apiName, current.url) {
                HeroBackdrop(current, art[current.url]?.backdrop, tmdbPending = art.isPending(current.url))
                HeroText(current, compact, height, art[current.url]?.logo)
            }
        } else {
            Crossfade(current, animationSpec = com.lagradost.desktop.ui.fluent.FluentMotion.tweenStd(900), label = "heroBackdrop") { item ->
                HeroBackdrop(item, art[item.url]?.backdrop, scroll, tmdbPending = art.isPending(item.url))
            }
            AnimatedContent(
                current,
                modifier = Modifier.graphicsLayer { val s = scroll().coerceAtMost(height.toPx()); translationY = s * 0.18f; alpha = (1f - s / (height.toPx() * 0.5f)).coerceIn(0f, 1f) },
                transitionSpec = {
                    (fadeIn(com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(420)) + androidx.compose.animation.slideInHorizontally(com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(520)) { if (rtl) it / 14 else -it / 14 }) togetherWith
                        fadeOut(com.lagradost.desktop.ui.fluent.FluentMotion.tweenOut(160))
                },
                label = "heroText",
            ) { item -> HeroText(item, compact, height, art[item.url]?.logo) }
        }
        if (items.size > 1) {
            if (compact || policy.light || policy.softwareRenderer) {
                // slim segments at the right: the shown one fills while it is on screen (hovering the banner holds it)
                Row(Modifier.align(Alignment.BottomEnd).padding(end = gutter, bottom = 22.dp)) {
                    items.forEachIndexed { i, slide ->
                        val activeSlide = i == activeIndex
                        val interaction = rememberInteraction()
                        val over by interaction.collectIsHoveredAsState()
                        com.lagradost.desktop.ui.fluent.Tooltip(slide.name) {
                            Box(
                                Modifier.size(28.dp, 30.dp)
                                    .semantics { contentDescription = slide.name; selected = activeSlide }
                                    .fluentClickable(interaction) { progress.floatValue = 0f; index = i },
                                contentAlignment = Alignment.Center,
                            ) {
                                HeroProgressSegment(
                                    active = activeSlide || over,
                                    progress = { if (!active || hovered || over) 1f else progress.floatValue },
                                    modifier = Modifier.width(if (activeSlide) 26.dp else 18.dp),
                                    ink = Fluent.colors.text,
                                )
                            }
                        }
                    }
                }
            } else {
                // the next titles as a strip: the shown one is open, the rest are slices of their artwork
                com.lagradost.desktop.ui.fluent.FeaturedStrip(
                    count = items.size, selected = activeIndex, progress = { if (hovered) 1f else progress.floatValue },
                    image = { i ->
                        val slide = items[i]
                        val extra = art[slide.url]?.backdrop.takeIf { slide.backgroundPosterUrl == null }
                        if (extra != null) extra to null else (slide.backgroundPosterUrl ?: slide.posterUrl) to slide.posterHeaders
                    },
                    onSelect = { i -> progress.floatValue = 0f; index = i },
                    label = { i -> items[i].name },
                    // the hero's text is at the left: the strip takes what is right of it
                    maxWidth = (width * 0.56f).coerceAtMost(760.dp),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = gutter, bottom = 34.dp).graphicsLayer { alpha = (1f - scroll() / (height.toPx() * 0.4f)).coerceIn(0f, 1f) },
                )
            }
        }
    }
}

// how long a banner slide stays: each change redraws the whole window for about a second (0.9 s fade), the main cost of an idle Home (measured:
// about 8-10 % of a core at 9 s, 2 % with the slides held; 15 s: 7.7 %, A/B on one build), so 15 s; -Dcloudstream.heroms=<ms> for A/B
internal var HERO_MS = System.getProperty("cloudstream.heroms")?.toIntOrNull()?.coerceAtLeast(2000) ?: 15_000
internal const val HERO_TICK_MS = 120

internal const val HERO_IDLE_MS = 60_000L
internal const val HERO_IDLE_POLL_MS = 1_000L

/** When Home was first shown: the hero counts the minute without input from then (each slide restarts its own timer) */
internal var heroShownSince = System.currentTimeMillis()

internal fun isHeroIdle(now: Long = System.currentTimeMillis()): Boolean =
    now - maxOf(com.lagradost.desktop.ui.fluent.InputMode.lastInputAt, heroShownSince) > HERO_IDLE_MS

internal suspend fun waitWhileHeroIdle() {
    while (isHeroIdle()) kotlinx.coroutines.delay(HERO_IDLE_POLL_MS)
}

/** Slim 3 dp rounded hero progress bar whose active fill reads [progress] in the draw phase so 120 ms ticks do not recompose the hero. */
@Composable
internal fun HeroProgressSegment(active: Boolean, progress: () -> Float, modifier: Modifier = Modifier, ink: Color = Color.White) {
    Box(
        modifier
            .fillMaxWidth()
            .height(3.dp)
            .drawBehind {
                val radius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx())
                drawRoundRect(ink.copy(alpha = if (active) 0.55f else 0.30f), cornerRadius = radius)
                if (active) {
                    val fraction = progress().coerceIn(0f, 1f)
                    if (fraction > 0f) {
                        val fillWidth = size.width * fraction
                        val x = if (layoutDirection == LayoutDirection.Rtl) size.width - fillWidth else 0f
                        drawRoundRect(ink, topLeft = androidx.compose.ui.geometry.Offset(x, 0f), size = androidx.compose.ui.geometry.Size(fillWidth, size.height), cornerRadius = radius)
                    }
                }
            },
    )
}

internal data class HeroBackdropPlan(
    val backdropUrl: String?,
    val usePosterHeaders: Boolean,
    val showFallbackPoster: Boolean,
)

internal fun resolveHeroBackdrop(
    own: String?,
    posterUrl: String?,
    tmdbBackdrop: String?,
    tmdbPending: Boolean,
    ownWidth: Int,
    ownHeight: Int,
    placeWidth: Int,
    placeHeight: Int,
    failed: Set<String>,
): HeroBackdropPlan {
    val ownPortrait = ownWidth > 0 && ownHeight > ownWidth
    val ownSameAsPoster = own != null && !posterUrl.isNullOrBlank() && own == posterUrl
    val deferOwnForTmdb = tmdbPending && (ownSameAsPoster || ownPortrait)
    val lowResSmear = own != null && tmdbBackdrop != null && ownWidth > 0 && ownHeight > 0 &&
        placeWidth > 0 && placeHeight > 0 &&
        maxOf(placeWidth.toFloat() / ownWidth, placeHeight.toFloat() / ownHeight) > 1.8f
    val usableOwn = own?.takeUnless { it in failed || ownPortrait || deferOwnForTmdb }
    val usableTmdb = tmdbBackdrop?.takeUnless { it in failed }
    val backdrop = when {
        (lowResSmear || ownSameAsPoster) && usableTmdb != null -> usableTmdb
        usableOwn != null -> usableOwn
        usableTmdb != null -> usableTmdb
        else -> null
    }
    return HeroBackdropPlan(
        backdropUrl = backdrop,
        usePosterHeaders = backdrop != null && backdrop == own,
        showFallbackPoster = backdrop == null && !tmdbPending,
    )
}

/** Backdrop of the hero: still artwork, text scrims, and a fade into the page at the bottom (any backdrop style) */
@Composable
internal fun HeroBackdrop(
    item: LoadResponse,
    tmdbBackdrop: String? = null,
    scroll: () -> Float = { 0f },
    scrims: Boolean = true,
    fadeStart: Float = if (Fluent.colors.dark) 0.6f else 0.79f,
    tmdbPending: Boolean = false,
) {
    val parallax = com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current.imageCrossfadeMs > 0
    var place by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    Box(
        Modifier.fillMaxSize().onSizeChanged { place = it }.fadeIntoPage(fadeStart),
    ) {
        // the extension's own picture, unless it must be enlarged a lot to cover the hero (a 640 px still over a 1920 px window, a 1900 x 400 banner) and TMDB has a wide one
        val own = item.backgroundPosterUrl
        var ownSize by remember(own) { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
        var failed by remember(item.url, own, tmdbBackdrop) { mutableStateOf(emptySet<String>()) }
        val plan = resolveHeroBackdrop(
            own = own,
            posterUrl = item.posterUrl,
            tmdbBackdrop = tmdbBackdrop,
            tmdbPending = tmdbPending,
            ownWidth = ownSize.width,
            ownHeight = ownSize.height,
            placeWidth = place.width,
            placeHeight = place.height,
            failed = failed,
        )
        val backdrop = plan.backdropUrl
        var backdropLoaded by remember(backdrop) { mutableStateOf(false) }
        val sizeSeen: ((Int, Int) -> Unit)? = if (plan.usePosterHeaders) { w, h -> ownSize = androidx.compose.ui.unit.IntSize(w, h) } else null
        // the picture trails the page a little (parallax): it is shifted down by a part of the scroll, under the fade at the bottom
        Box(Modifier.fillMaxSize().then(if (parallax) Modifier.graphicsLayer {
            translationY = scroll().coerceAtMost(size.height) * 0.3f
        } else Modifier)) {
            // colour at once, never a black page while the wide picture is on its way: the poster, decoded tiny
            if (item.posterUrl != backdrop && !(backdrop != null && backdropLoaded)) {
                com.lagradost.desktop.ui.components.SoftImage(
                    item.posterUrl,
                    item.posterHeaders,
                    Modifier.fillMaxSize().testTag("hero-soft-backdrop"),
                    alpha = 0.55f,
                )
            }
            if (backdrop != null) RemoteImage(
                backdrop, if (plan.usePosterHeaders) item.posterHeaders else null, null,
                Modifier.fillMaxSize(), ContentScale.Crop, onSize = sizeSeen, inexact = plan.usePosterHeaders || !parallax,
                onSuccess = { backdropLoaded = true },
                onError = {
                    backdropLoaded = false
                    failed = failed + backdrop
                },
            )
        }
        if (plan.showFallbackPoster) BoxWithConstraints(Modifier.fillMaxSize()) {
            // sharp poster on the right only after TMDB confirms no wide backdrop is available
            val full = maxWidth
            val zoneStart = maxOf(full * 0.5f, gutter + 500.dp)
            val zone = full - 96.dp - zoneStart
            if (zone >= 200.dp) Box(Modifier.fillMaxSize().padding(start = zoneStart, end = 96.dp, top = 84.dp, bottom = 150.dp), contentAlignment = Alignment.CenterEnd) {
                val shape = com.lagradost.desktop.ui.fluent.FluentShapes.cardShape
                // a landscape poster (a live event, a wide key art) stays landscape; only a portrait one is shown tall (cropping it to 2:3 cut its text off)
                var ratio by remember(item.posterUrl) { mutableStateOf<Float?>(null) }
                val landscape = (ratio ?: 0f) > 1.15f
                val onPosterSize = remember(item.posterUrl) { { w: Int, h: Int -> if (h > 0) ratio = w.toFloat() / h } }
                RemoteImage(
                    item.posterUrl, item.posterHeaders, null,
                    if (landscape) Modifier.widthIn(max = (full - 96.dp) * 0.46f).fillMaxWidth().aspectRatio((ratio ?: 1.78f).coerceIn(1.15f, 2.4f)).clip(shape)
                    else Modifier.fillMaxHeight().aspectRatio(2f / 3f, matchHeightConstraintsFirst = true).clip(shape),
                    if (landscape) ContentScale.Fit else ContentScale.Crop,
                    onSize = onPosterSize,
                )
            }
        }
        // scrims: start edge for the text (mirrored in RTL), top for the title bar
        if (scrims) {
            val artScrim = Fluent.colors.artScrim
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val hScrim = remember(artScrim, rtl) { heroHorizontalScrim(artScrim, rtl) }
            Box(Modifier.fillMaxSize().background(hScrim))
            Box(Modifier.fillMaxWidth().height(120.dp).background(HeroTopScrim))
        }
    }
}

@Composable
private fun HeroText(item: LoadResponse, compact: Boolean, height: Dp, tmdbLogo: String? = null) {
    val c = Fluent.colors
    val bottomPad = if (compact) 56.dp else 84.dp
    // what is left below the top bar: the block never reaches under it
    val room = height - com.lagradost.desktop.ui.shell.TopBarHeight - bottomPad - 8.dp
    val showPlot = room >= 300.dp
    val tight = room < 230.dp
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.align(Alignment.BottomStart).padding(start = gutter, end = gutter, bottom = bottomPad).widthIn(max = 620.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val logo = item.logoUrl ?: tmdbLogo
            val rawTitles = com.lagradost.desktop.ui.fluent.Appearance.showRawTitles
            com.lagradost.desktop.ui.fluent.TitleMark(logo, item.posterHeaders.takeIf { item.logoUrl != null }, item.name, if (tight) 60.dp else if (compact) 76.dp else 104.dp, 460.dp) {
                FText(
                    item.name,
                    style = (if (compact) Fluent.type.title else Fluent.type.titleLarge).copy(
                        fontSize = if (compact) 30.sp else if (rawTitles) 40.sp else 46.sp,
                        lineHeight = if (compact) 36.sp else if (rawTitles) 46.sp else 52.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Black,
                        shadow = androidx.compose.ui.graphics.Shadow(Color(0x99000000), androidx.compose.ui.geometry.Offset(0f, 2f), 16f),
                    ),
                    color = Color.White,
                    maxLines = if (rawTitles) (if (tight) 2 else 3) else if (tight || !showPlot) 1 else 2,
                    translate = false,
                )
            }
            // one line: score, age rating, what it is
            val chips = buildList {
                com.lagradost.desktop.ui.fluent.typeLabel(item.type)?.let { add(it) }
                // a series: how many episodes it has, and for an anime whether it has sub and dub
                val episodes = when (item) {
                    is com.lagradost.cloudstream3.AnimeLoadResponse -> item.episodes.values.maxOfOrNull { it.size }
                    is com.lagradost.cloudstream3.TvSeriesLoadResponse -> item.episodes.size
                    else -> null
                }?.takeIf { it > 1 }
                episodes?.let { add(com.lagradost.desktop.ui.counted(it, "episode")) }
                (item as? com.lagradost.cloudstream3.AnimeLoadResponse)?.episodes?.keys?.filter { it != com.lagradost.cloudstream3.DubStatus.None }?.let { keys ->
                    val dub = com.lagradost.cloudstream3.DubStatus.Dubbed in keys
                    val sub = com.lagradost.cloudstream3.DubStatus.Subbed in keys
                    (if (dub && sub) "SUB · DUB" else if (dub) "DUB" else if (sub) "SUB" else null)?.let { add(it) }
                }
            }
            val tags = buildList {
                item.year?.let { add(it.toString()) }
                item.duration?.takeIf { it > 0 }?.let { add(if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min") }
                item.tags?.take(3)?.forEach { add(it) }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                item.score.shown()?.let { s ->
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        com.lagradost.desktop.ui.fluent.Icon(Icons.StarFilled, size = 15.dp, tint = Color(0xFFFFC53D))
                        FText(s.toString(10, 1, removeTrailingZeros = false), style = Fluent.type.bodyStrong, color = Color.White, maxLines = 1)
                    }
                }
                item.contentRating?.takeIf { it.isNotBlank() }?.let { com.lagradost.desktop.ui.fluent.ArtChip(it) }
                chips.forEach { com.lagradost.desktop.ui.fluent.ArtChip(it) }
                if (tags.isNotEmpty()) FText(tags.joinToString("  •  "), style = Fluent.type.bodyStrong, color = Color(0xE6FFFFFF), maxLines = 1)
            }
            if (showPlot) item.plot?.takeIf { it.isNotBlank() }?.let { rawPlot ->
                val cleanedPlot = remember(rawPlot) { stripHtml(rawPlot).replace("[more]", "").trim() }
                FText(cleanedPlot, style = Fluent.type.bodyLarge.copy(lineHeight = 26.sp), color = Color(0xCCFFFFFF), maxLines = 2)
            }
            Box(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                com.lagradost.desktop.ui.fluent.PillButton("Watch now", Icons.Play, primary = true, onArt = true, onClick = { Navigator.go(Route.Details(item.url, item.apiName, item.name, item.posterUrl, START_ACTION_RESUME_LATEST)) }, height = 50.dp)
                // add to / take off the library without leaving the page (the mark follows a click at once, the library answers a moment later)
                var savedInLibrary by remember(item.url) { mutableStateOf(false) }
                LaunchedEffect(item.url) {
                    savedInLibrary = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { com.lagradost.desktop.ui.fluent.CardLibrary.statusOf(item) != com.lagradost.cloudstream3.ui.WatchType.NONE }.getOrDefault(false)
                    }
                }
                var flipped by remember(item.url) { mutableStateOf<Boolean?>(null) }
                val saved = flipped ?: savedInLibrary
                com.lagradost.desktop.ui.fluent.GlassCircleButton(
                    if (saved) Icons.Check else Icons.Add, if (saved) "Remove from your library" else "Add to your library",
                    {
                        val target = !saved
                        flipped = target
                        com.lagradost.desktop.ui.fluent.CardLibrary.setStatus(item, if (target) com.lagradost.cloudstream3.ui.WatchType.PLANTOWATCH else com.lagradost.cloudstream3.ui.WatchType.NONE) { changed ->
                            if (changed) savedInLibrary = target
                            if (flipped == target) flipped = null
                        }
                    },
                    size = 50.dp,
                )
                com.lagradost.desktop.ui.fluent.GlassCircleButton(Icons.Info, "More info", { Navigator.go(Route.Details(item.url, item.apiName, item.name, item.posterUrl)) }, size = 50.dp)
            }
        }
    }
}

private val htmlBrRegex = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val htmlTagRegex = Regex("<[^>]+>")

internal fun stripHtml(html: String): String =
    html.replace(htmlBrRegex, "\n").replace(htmlTagRegex, "")
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ").trim()

// -------------------------------------------------------------------------------------------
// Continue watching card
// -------------------------------------------------------------------------------------------

/** TMDB's wide picture by title for the Continue watching cards that have no still of their own ("" = looked up, none found) */
private val resumeBackdrops = java.util.concurrent.ConcurrentHashMap<String, String>()

/**
 * One entry of Continue watching as a 16:9 card: the still of the episode (the poster of the title when the extension sent none),
 * the title and what is next at the bottom, the source it was watched with at the top right, how far you got as a bar.
 */
private val ResumeCardScrim = Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color(0xCC000000))

@Composable
private fun ResumeCard(card: SearchResponse, width: Dp, subtitle: String?, menu: () -> List<MenuItem>, remove: (() -> Unit)? = null) {
    val c = Fluent.colors
    val r = card as? DataStoreHelper.ResumeWatchingResult
    val source = com.lagradost.desktop.ui.fluent.rememberInteraction()
    val hovered by source.collectIsHoveredWhenStillAsState()
    val shape = com.lagradost.desktop.ui.fluent.FluentShapes.cardShape
    val zoomOn = com.lagradost.desktop.ui.fluent.Appearance.hoverZoomOn
    var liftAnimated by remember { mutableStateOf(false) }
    if (hovered && zoomOn) liftAnimated = true
    val liftState = if (liftAnimated) {
        androidx.compose.animation.core.animateFloatAsState(
            if (hovered && zoomOn) 1.03f else 1f,
            com.lagradost.desktop.ui.fluent.FluentMotion.tweenStd(160),
            label = "resumeLift",
        )
    } else null
    val stored = com.lagradost.desktop.stats.ResumeExtras.thumbOf(r?.id)
    // nothing stored (a title watched before stills were kept): TMDB's wide picture of the title instead of the tall poster cropped to a strip
    val backdrop by androidx.compose.runtime.produceState<String?>(resumeBackdrops[card.name]?.ifEmpty { null }, card.name, stored) {
        if (stored != null || !com.lagradost.desktop.tmdb.Tmdb.enabled || resumeBackdrops.containsKey(card.name)) return@produceState
        // a lookup that is cut off (the page was left) says nothing: only an answer is kept
        val info = try {
            com.lagradost.desktop.tmdb.Tmdb.info(card.name, null, card.type?.isMovieType() == true, emptyList())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            return@produceState
        }
        // Tmdb swallows a cancellation inside its request and answers null: look again whether this coroutine is still wanted
        ensureActive()
        value = info?.takeIf { com.lagradost.desktop.tmdb.Tmdb.sameTitle(card.name, it.title) }?.backdrop
        resumeBackdrops[card.name] = value ?: ""
    }
    val thumb = stored ?: backdrop ?: card.posterUrl
    val sourceName = com.lagradost.desktop.stats.ResumeExtras.sourceOf(r?.parentId)
    val fraction = card.watchedFraction()
    com.lagradost.desktop.ui.fluent.ContextMenuArea(menu) {
        Column(Modifier.width(width).fluentClickable(source, true, shape, androidx.compose.ui.semantics.Role.Button) { openCard(card) }) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).graphicsLayer { val s = liftState?.value ?: 1f; scaleX = s; scaleY = s }.clip(shape).background(c.card)) {
                var thumbLoaded by remember(thumb) { mutableStateOf(false) }
                // colour at once: the poster, decoded tiny; unmount once the opaque wide picture has loaded
                if (thumb != card.posterUrl && !(thumb != null && thumbLoaded)) {
                    com.lagradost.desktop.ui.components.SoftImage(
                        card.posterUrl,
                        card.posterHeaders,
                        Modifier.fillMaxSize().testTag("resume-soft-backdrop"),
                        alpha = 0.8f,
                    )
                }
                RemoteImage(
                    thumb, if (thumb == card.posterUrl) card.posterHeaders else null, null,
                    Modifier.fillMaxSize(), ContentScale.Crop,
                    alignment = if (thumb == card.posterUrl) Alignment.TopCenter else Alignment.Center,
                    onSuccess = { thumbLoaded = true },
                    onError = { thumbLoaded = false },
                )
                Box(Modifier.fillMaxSize().background(ResumeCardScrim))
                // a quiet play disc on hover
                if (hovered) Box(Modifier.align(Alignment.Center).size(46.dp).background(Color(0x66000000), CircleShape), contentAlignment = Alignment.Center) {
                    com.lagradost.desktop.ui.fluent.Icon(Icons.Play, size = 18.dp, tint = Color.White)
                }
                // under the pointer: a round button to take the title off the list (the source it was watched with is shown otherwise)
                if (hovered && remove != null) {
                    Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                        com.lagradost.desktop.ui.fluent.SkinCircleButton(Icons.Close, "Remove from Continue watching", remove, size = 30.dp)
                    }
                } else sourceName?.let { name ->
                    Box(Modifier.align(Alignment.TopEnd).padding(8.dp).widthIn(max = width * 0.6f).background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(horizontal = 7.dp, vertical = 2.dp)) {
                        FText(name, style = Fluent.type.caption, color = Color.White, maxLines = 1, softWrap = false)
                    }
                }
                val rawTitles = com.lagradost.desktop.ui.fluent.Appearance.showRawTitles
                Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = if (fraction != null) 12.dp else 10.dp)) {
                    val resumeTitle = @Composable {
                        FText(card.name, style = Fluent.type.bodyStrong, color = Color.White, maxLines = if (rawTitles) 2 else 1, translate = false)
                    }
                    if (rawTitles) com.lagradost.desktop.ui.fluent.Tooltip(card.name, translate = false) { resumeTitle() } else resumeTitle()
                    if (!subtitle.isNullOrBlank()) FText(subtitle, style = Fluent.type.caption, color = Color(0xCCFFFFFF), maxLines = 1)
                }
                fraction?.let { f ->
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth()) { com.lagradost.desktop.ui.fluent.ProgressBar(f, height = 3.dp, color = Color.White.copy(alpha = 0.92f)) }
                }
            }
        }
    }
}
