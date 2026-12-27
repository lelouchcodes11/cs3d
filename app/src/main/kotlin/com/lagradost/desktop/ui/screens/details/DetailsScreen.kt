package com.lagradost.desktop.ui.screens.details

import com.lagradost.desktop.ui.fluent.shown
import com.lagradost.desktop.ui.fluent.hairBorder

import com.lagradost.desktop.ui.fluent.collectIsHoveredWhenStillAsState
import com.lagradost.desktop.ui.fluent.smoothWheel
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.heightIn
import com.lagradost.desktop.ui.fluent.Chip
import com.lagradost.desktop.ui.fluent.FluentMotion
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import com.lagradost.desktop.ui.fluent.shimmer
import com.lagradost.desktop.ui.fluent.glass
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.ACTION_CLICK_DEFAULT
import com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_EPISODE
import com.lagradost.cloudstream3.ui.result.ACTION_MARK_AS_WATCHED
import com.lagradost.cloudstream3.ui.result.ACTION_MARK_WATCHED_UP_TO_THIS_EPISODE
import com.lagradost.cloudstream3.ui.result.ACTION_PLAY_EPISODE_IN_PLAYER
import com.lagradost.cloudstream3.ui.result.ACTION_RELOAD_EPISODE
import com.lagradost.cloudstream3.ui.result.ACTION_SHOW_OPTIONS
import com.lagradost.cloudstream3.ui.result.AutoResume
import com.lagradost.cloudstream3.ui.result.EpisodeClickEvent
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.desktop.ui.fluent.fadeIntoPage
import com.lagradost.cloudstream3.ui.result.getWatchProgress
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SelectPopup
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.ui.result.callback
import com.lagradost.cloudstream3.ui.result.getRealPosition
import com.lagradost.cloudstream3.ui.result.getTitle
import com.lagradost.cloudstream3.ui.result.getOptions
import com.lagradost.cloudstream3.ui.result.ResultFragment
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiDubstatusSettings
import com.lagradost.cloudstream3.utils.UiText
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.FluentScrollbar
import com.lagradost.desktop.ui.fluent.Badge
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.ComboBox
import com.lagradost.desktop.ui.fluent.ContextMenuArea
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.artScrim
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.MenuEntry
import com.lagradost.desktop.ui.fluent.MenuFlyout
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.MenuSeparator
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.PosterCard
import com.lagradost.desktop.ui.fluent.ProgressBar
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.SectionHeader
import com.lagradost.desktop.ui.fluent.Shelf
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.reveal
import com.lagradost.desktop.ui.Toasts
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.screens.home.stripHtml
import com.lagradost.desktop.ui.shell.TopBarOverlay

/** Where the text of the page starts: 36 dp, and after the floating dock when that floats over the artwork */
private val gutter: androidx.compose.ui.unit.Dp
    @Composable get() = 36.dp + com.lagradost.desktop.ui.shell.LocalDockStart.current

private val DetailsTopScrim = Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))
private val SourceBadgeShape = RoundedCornerShape(12.dp)
private val SourceBadgeShadow = androidx.compose.ui.graphics.Shadow(Color(0xB3000000), Offset(0f, 1f), 10f)

private fun UiText?.str(): String? = this?.let { runCatching { it.asStringNull(DesktopBootstrap.activity) }.getOrNull() }

@Composable
fun DetailsScreen(entry: Entry, route: Route.Details) {
    val ctx = DesktopBootstrap.activity
    val vm = remember(entry.id) { entry.vms.get<ResultViewModel2>() }
    val sync = remember(entry.id) { entry.vms.get<SyncViewModel>() }

    LaunchedEffect(entry.id) {
        // back on this page (from the player, a cast or person page): it is still loaded. It was cleared when the page left the screen and loaded
        // again from the site on return (the loading page, the scroll place, tab and season lost); now only what playing changed is read again
        if (vm.page.value is Resource.Success) {
            vm.reloadEpisodes()
            sync.updateUserData()
            return@LaunchedEffect
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val fillers = prefs.getBoolean(ctx.getString(R.string.show_fillers_key), false)
        val dub = if (ctx.getApiDubstatusSettings().contains(DubStatus.Dubbed)) DubStatus.Dubbed else DubStatus.Subbed
        val start = if (route.startAction != 0 && !entry.autoStartDone) AutoResume(season = null, episode = null, id = route.startValue, startAction = route.startAction) else null
        entry.autoStartDone = true
        vm.load(ctx, route.url, route.apiName, fillers, dub, start)
        sync.addFromUrl(route.url)
    }
    DisposableEffect(entry.id) {
        val listener = { _: Int? -> sync.updateUserData(); vm.reloadEpisodes() }
        ResultFragment.updateUIEvent += listener
        // the page's data stays while the page is in the history (it is dropped with it: Entry.vms is cleared when the page is let go)
        onDispose { ResultFragment.updateUIEvent -= listener }
    }

    val page by vm.page.observeAsState()
    val popup by vm.selectPopup.observeAsState()
    val links by vm.loadedLinks.observeAsState()
    // the tracker ids of the title (AniList / MAL / Simkl): what the status card below and the player's episode reports use
    val loadedSyncData = (page as? Resource.Success)?.value?.syncData
    LaunchedEffect(loadedSyncData) {
        if (loadedSyncData != null && sync.addSyncs(loadedSyncData)) {
            sync.updateMetaAndUser()
            sync.updateSynced()
        }
    }

    // engine questions ("which source?", "which action?") are Fluent dialogs
    LaunchedEffect(popup) {
        val p = popup ?: return@LaunchedEffect
        showSelectPopup(p)
    }

    // the same load again (a title page that did not answer, or answered with a failure)
    val reload = {
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        vm.load(ctx, route.url, route.apiName, prefs.getBoolean(ctx.getString(R.string.show_fillers_key), false),
            if (ctx.getApiDubstatusSettings().contains(DubStatus.Dubbed)) DubStatus.Dubbed else DubStatus.Subbed, null)
        Unit
    }
    if (!com.lagradost.desktop.ui.shell.LocalWarmup.current) {
        DisposableEffect(route) {
            val unregister = Navigator.registerRetryHandler(route) { reload() }
            onDispose { unregister() }
        }
    }
    Box(Modifier.fillMaxSize()) {
        when (val res = page) {
            null, is Resource.Loading -> LoadingPage(route, reload)
            is Resource.Failure -> FailurePage(route, res.errorString, reload)
            is Resource.Success -> DetailsContent(entry, vm, sync, route, res.value)
        }
        links?.let { LinkLoadingCard(it.linksLoaded, it.subsLoaded, { vm.skipLoading() }, { vm.cancelLinks() }) }
    }
}

private fun showSelectPopup(p: SelectPopup) {
    val ctx = DesktopBootstrap.activity
    val title = p.getTitle(ctx)
    if (p is SelectPopup.SelectLinks) { showLinkPicker(p, title); return }
    val options = p.getOptions(ctx)
    var done = false
    Overlays.show(
        Overlays.Dialog(
            title = title, close = "Cancel", width = 520.dp,
            onClose = { if (!done) { done = true; p.callback(null) } },
        ) { dismiss ->
            LazyColumn(Modifier.fillMaxWidth()) {
                items(options.size, key = { i -> "$i:${options[i]}" }) { i ->
                    val source = rememberInteraction()
                    val hovered by source.collectIsHoveredAsState()
                    val shape = RoundedCornerShape(FluentShapes.row)
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(shape)
                            .background(if (hovered) Fluent.colors.subtleHover else Color.Transparent, shape)
                            .fluentClickable(source, true, shape, Role.Button) { if (!done) { done = true; dismiss(); p.callback(i) } }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) { FText(options[i], maxLines = 2) }
                }
            }
        },
    )
}

// -------------------------------------------------------------------------------------------

@Composable
private fun LoadingPage(route: Route.Details, retry: () -> Unit) {
    val c = Fluent.colors
    // an extension that takes long to answer (StreamPlay asks several services for a title): after a few seconds the page says so and offers a way out
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(6_000); slow = true }
    // the title page is on its way: the poster it was opened with, soft, and in the middle of it the name, a ring and what is happening (the words that
    // used to stand at the bottom left, where the finished page keeps its title, were easy to miss)
    val appear = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, androidx.compose.animation.core.tween(FluentMotion.ms(300))) }
    val backdropScrim = remember(c.dark, c.bg) {
        if (c.dark) Brush.verticalGradient(0f to Color(0x59000000), 0.5f to Color(0x99000000), 1f to c.bg)
        else Brush.verticalGradient(0f to c.bg.copy(alpha = 0.55f), 0.5f to c.bg.copy(alpha = 0.82f), 1f to c.bg)
    }
    Box(Modifier.fillMaxSize()) {
        com.lagradost.desktop.ui.components.SoftImage(route.poster, null, Modifier.fillMaxSize().graphicsLayer { alpha = appear.value }, alpha = 0.5f)
        // the page's own colour over the picture (it was black: in Light mode the dark grey words then stood on mid grey and could hardly be read)
        Box(Modifier.fillMaxSize().background(backdropScrim))
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = gutter, vertical = 40.dp).widthIn(max = 640.dp)
                .graphicsLayer { alpha = appear.value; translationY = (1f - appear.value) * 14.dp.toPx() },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ProgressRing(size = 44.dp, strokeWidth = 4.dp)
            FText(
                route.name,
                style = Fluent.type.titleLarge.copy(fontSize = 38.sp, lineHeight = 44.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Black, shadow = androidx.compose.ui.graphics.Shadow(Color(0x99000000), Offset(0f, 2f), 16f)),
                color = if (c.dark) Color.White else c.text, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            FText("Getting the details from ${route.apiName}…", style = Fluent.type.caption, color = if (c.dark) Color(0xB3FFFFFF) else c.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            if (slow) {
                FText("${route.apiName} is slow to answer. The page opens as soon as it does.", color = if (c.dark) Color(0xCCFFFFFF) else c.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button("Try again", retry, icon = Icons.Refresh)
                    Button("Back", { Navigator.back() })
                }
            }
        }
    }
}

@Composable
private fun FailurePage(route: Route.Details, message: String, retry: () -> Unit) {
    val c = Fluent.colors
    // the poster the page was opened with, soft, behind the words (the same picture the loading page had); the words and the buttons stand in the middle
    val backdropScrim = remember(c.dark, c.bg) {
        if (c.dark) Brush.verticalGradient(0f to Color(0x59000000), 0.5f to Color(0x99000000), 1f to c.bg)
        else Brush.verticalGradient(0f to c.bg.copy(alpha = 0.55f), 0.5f to c.bg.copy(alpha = 0.82f), 1f to c.bg)
    }
    Box(Modifier.fillMaxSize()) {
        com.lagradost.desktop.ui.components.SoftImage(route.poster, null, Modifier.fillMaxSize(), alpha = 0.4f)
        // the page's own colour over the picture (it was black: in Light mode the dark grey words then stood on mid grey and could hardly be read)
        Box(Modifier.fillMaxSize().background(backdropScrim))
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = gutter, vertical = 40.dp).widthIn(max = 640.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(56.dp).background(c.card, CircleShape).hairBorder(c.stroke, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Warning, size = 26.dp, tint = c.caution)
            }
            // no internet at all: said as such, and the page loads again by itself when the connection is back
            com.lagradost.desktop.net.Online.Watch(retry)
            val offline = com.lagradost.desktop.net.Online.offline
            val errorHeading = when {
                offline -> com.lagradost.desktop.net.Online.TITLE
                route.name.isNotBlank() -> "Could not load “${route.name}”"
                route.apiName.isNotBlank() -> "Could not load from ${route.apiName}"
                else -> "Could not load this title"
            }
            FText(errorHeading, style = Fluent.type.titleLarge.copy(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            // the extension's raw exception text ("Unrecognized token ... JsonParser.java 2675") was the whole message: plain words, the original in small print
            val problem = remember(message, offline) {
                if (offline) com.lagradost.desktop.ui.components.ProblemText.Problem(com.lagradost.desktop.net.Online.TEXT, null)
                else com.lagradost.desktop.ui.components.ProblemText.of(message)
            }
            FText(problem.text, color = c.textSecondary, maxLines = 4, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.widthIn(max = 560.dp))
            problem.detail?.let { FText(it, style = Fluent.type.caption, color = c.textTertiary, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.widthIn(max = 520.dp)) }
            Box(Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button("Try again", retry, kind = ButtonKind.Accent, icon = Icons.Refresh)
                if (route.url.startsWith("http")) Button("Open in browser", { DesktopPlatform.openExternalBrowser(route.url) }, icon = Icons.OpenInNewWindow)
                Button("Back", { Navigator.back() })
            }
        }
    }
}

@Composable
private fun LinkLoadingCard(links: Int, subs: Int, skip: () -> Unit, cancel: () -> Unit) {
    val c = Fluent.colors
    Box(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 36.dp), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier.glass(FluentShapes.overlay, elevation = 28.dp, strong = true).padding(horizontal = 22.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ProgressRing(size = 26.dp, strokeWidth = 3.dp)
            Column(Modifier.weight(1f, fill = false)) {
                FText("Finding sources…", style = Fluent.type.bodyStrong, maxLines = 1)
                FText("$links link${if (links == 1) "" else "s"}  ·  $subs subtitle${if (subs == 1) "" else "s"}", style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
            }
            if (links > 0) Button("Play now", skip, kind = ButtonKind.Accent, icon = Icons.Play, height = 36.dp)
            Button("Cancel", cancel, height = 36.dp)
        }
    }
}

// -------------------------------------------------------------------------------------------

/** dev only: a tab to open (see DevServer /details) */
internal object DetailsDev {
    var tab by androidx.compose.runtime.mutableStateOf<String?>(null)
}

// five tabs at most: AniList's recommendations are a part of "More like this", the pictures and reviews are parts of "Details"
private enum class DetailsTab(val label: String) { Episodes("Episodes"), Related("Related"), More("More like this"), Cast("Cast & crew"), About("Details") }

/**
 * A related title from AniList or TMDB belongs to no extension. Opening one searches the extension this page came from (the sources the
 * person is using); the context menu offers the search in every extension. An extension's own recommendation opens as it always did.
 */
private fun openRelated(card: com.lagradost.cloudstream3.SearchResponse, apiName: String) {
    if (card !is com.lagradost.desktop.tmdb.TmdbCard) return openCard(card)
    Navigator.search(card.name, only = apiName.takeIf { com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(it) != null })
}

private fun relatedMenu(card: com.lagradost.cloudstream3.SearchResponse, apiName: String): () -> List<MenuEntry> = {
    if (card is com.lagradost.desktop.tmdb.TmdbCard) listOf(
        MenuItem("Search in $apiName", Icons.Search) { openRelated(card, apiName) },
        MenuItem("Search in all extensions", Icons.Search) { Navigator.search(card.name) },
    ) else listOf(
        MenuItem("Open", Icons.Play) { openCard(card) },
        MenuItem("Search in all extensions", Icons.Search) { Navigator.search(card.name) },
    )
}

private fun isWatched(ep: ResultEpisode): Boolean {
    val progress = if (ep.duration > 0) ep.position.toFloat() / ep.duration else 0f
    return ep.videoWatchState == com.lagradost.cloudstream3.ui.result.VideoWatchState.Watched || progress > 0.95f
}

/**
 * The episodes shown with spoilers hidden: every one up to the furthest watched or started (by its number: in a list sorted newest first the
 * position in the list said the opposite, and every episode ahead was shown), and each one watched or started. Nothing begun: the first one.
 */
internal fun openEpisodeIds(eps: List<ResultEpisode>): Set<Int> {
    val reached = eps.filter { isWatched(it) || it.position > 0 }.maxOfOrNull { it.episode } ?: eps.minOfOrNull { it.episode } ?: return emptySet()
    return eps.filter { it.episode <= reached || isWatched(it) || it.position > 0 }.map { it.id }.toSet()
}

/**
 * What Play opens on a series nobody has started: the lowest numbered episode of the list shown, not its first card (a list sorted newest
 * first, by rating or with a season pack in front put another episode, or an archive, under Play)
 */
internal fun firstToPlay(eps: List<ResultEpisode>): ResultEpisode? =
    eps.filter { !isSeasonPack(it) }.minByOrNull { it.episode } ?: eps.firstOrNull()

/** runCatching that lets a cancellation through: a lookup cancelled because its keys changed must not write its empty answer over the new one */
private inline fun <T> orNullUnlessCancelled(block: () -> T): T? =
    try { block() } catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e } catch (_: Throwable) { null }

// ---- season packs and episode data -------------------------------------------------------------

private val packNameRegex = Regex("""(?i)\.(zip|rar|7z)\b|\b(season|complete)[ ._-]*pack\b""")

/** An entry that is a whole season in one archive ("S01 – Show.S01.1080p.WEB-DL.H.265-Group.Com.zip [1080p, 36 GB]"), not an episode */
internal fun isSeasonPack(ep: ResultEpisode): Boolean = ep.name?.let { packNameRegex.containsMatchIn(it) } == true

private val genericEpisodeNameRegex = Regex("""(?i)^\s*(episode|ep|e)[ .]*\d+\s*$""")

/** "Episode 7", "Ep 7", "E7" and nothing: a name that says no more than the number */
internal fun isGenericEpisodeName(name: String?): Boolean =
    name.isNullOrBlank() || genericEpisodeNameRegex.matches(name)

private fun normalName(s: String?): String = s.orEmpty().lowercase().filter { it.isLetterOrDigit() }

/**
 * The still, title, synopsis, rating and length TMDB has for the episodes an extension sent without them. The extension's own data always
 * wins. A season is only taken when the extension's list really is that season: where it names its episodes at least half of the names must
 * be TMDB's too; where it names none (just "Episode 3") the numbers must fit and the title must not be an anime (anime are split into
 * seasons differently by every site, a wrong match would put another season's synopsis under an episode).
 */
internal fun withTmdbEpisodes(eps: List<ResultEpisode>, bySeason: Map<Int, Map<Int, com.lagradost.desktop.tmdb.Tmdb.TmdbEpisode>>, anime: Boolean): List<ResultEpisode> {
    if (bySeason.isEmpty()) return eps
    val accepted = HashMap<Int, Map<Int, com.lagradost.desktop.tmdb.Tmdb.TmdbEpisode>>()
    for ((season, tm) in bySeason) {
        val mine = eps.filter { it.season == season && !isSeasonPack(it) }
        if (mine.isEmpty()) continue
        val fits = mine.count { it.episode in tm }
        if (fits < mine.size * 0.8) continue
        val named = mine.filter { !isGenericEpisodeName(it.name) && it.episode in tm }
        val ok = if (named.isNotEmpty()) named.count { normalName(it.name) == normalName(tm[it.episode]?.name) } * 2 >= named.size else !anime
        if (ok) accepted[season] = tm
    }
    if (accepted.isEmpty()) return eps
    return eps.map { e ->
        if (isSeasonPack(e)) return@map e
        val t = e.season?.let { accepted[it] }?.get(e.episode) ?: return@map e
        e.copy(
            poster = e.poster?.takeIf { it.isNotBlank() } ?: t.still,
            description = e.description?.takeIf { it.isNotBlank() } ?: t.overview,
            name = if (isGenericEpisodeName(e.name)) t.name ?: e.name else e.name,
            score = e.score ?: com.lagradost.cloudstream3.Score.from10(t.rating),
            runTime = e.runTime ?: t.runtime,
        )
    }
}

/**
 * Distinct seasons in [episodes] that still need TMDB stills, titles or synopses, capped at [limit].
 * When [selectedSeason] is among them it comes first so the season on screen fills in before the rest.
 */
internal fun missingTmdbSeasons(
    episodes: List<ResultEpisode>,
    selectedSeason: Int? = null,
    limit: Int = 12,
): List<Int> {
    if (limit <= 0) return emptyList()
    val missing = episodes
        .filter { !isSeasonPack(it) && (it.poster.isNullOrBlank() || it.description.isNullOrBlank() || isGenericEpisodeName(it.name)) }
        .mapNotNull { it.season }
        .distinct()
        .sorted()
    val prioritized = if (selectedSeason != null && selectedSeason in missing) {
        listOf(selectedSeason) + missing.filter { it != selectedSeason }
    } else {
        missing
    }
    return prioritized.take(limit)
}

/**
 * Fetches [seasons] concurrently with at most [concurrency] requests in flight at once, publishing a
 * monotonically growing snapshot to [onUpdate] as each season completes. Per-season errors are
 * swallowed via [orNullUnlessCancelled] while coroutine cancellation propagates and cancels siblings.
 */
internal suspend fun <T> loadTmdbSeasons(
    seasons: List<Int>,
    concurrency: Int = 4,
    fetch: suspend (Int) -> T?,
    onUpdate: (Map<Int, T>) -> Unit,
): Map<Int, T> {
    if (seasons.isEmpty()) return emptyMap()
    val semaphore = Semaphore(concurrency.coerceAtLeast(1))
    val mutex = Mutex()
    val collected = LinkedHashMap<Int, T>()
    coroutineScope {
        for (season in seasons) {
            launch {
                val data = semaphore.withPermit {
                    orNullUnlessCancelled { fetch(season) }
                }
                if (data != null) {
                    mutex.withLock {
                        ensureActive()
                        collected[season] = data
                        onUpdate(collected.toMap())
                    }
                }
            }
        }
    }
    return collected.toMap()
}

private val PACK_BRACKET_REGEX = Regex("""\[([^\]]*)]\s*$""")
private val PACK_ARCHIVE_EXT_REGEX = Regex("""(?i)\.(zip|rar|7z)\s*$""")
private val PACK_DOMAIN_SUFFIX_REGEX = Regex("""(?i)[-_ ]*[a-z0-9]+\.(com|net|org|in|co|me|to)\s*$""")
private val PACK_SEASON_RELEASE_REGEX = Regex("""(?i)[. ]S\d{1,2}(?:E\d{1,3})?[. ](.+)$""")
private val PACK_H26X_REGEX = Regex("""(?i)\bH\.(26[45])\b""")
private val PACK_ISOLATED_DOT_REGEX = Regex("""(?<!\d)\.|\.(?!\d)""")
private val PACK_WHITESPACE_REGEX = Regex("""\s+""")

/** The release part of a pack's file name and what its brackets say: "1080p NF WEB-DL Multi DDP5.1 HDR-DV H.265" to ["1080p", "36.56 GB"] */
internal fun packParts(name: String): Pair<String, List<String>> {
    val bracket = PACK_BRACKET_REGEX.find(name)
    val meta = bracket?.groupValues?.get(1)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    var t = (if (bracket != null) name.substring(0, bracket.range.first) else name).trim()
    t = t.replace(PACK_ARCHIVE_EXT_REGEX, "").replace(PACK_DOMAIN_SUFFIX_REGEX, "")
    // the part after the show's name and its season tag: "Show.Name.S01.<release>"
    val release = PACK_SEASON_RELEASE_REGEX.find(t)?.groupValues?.get(1) ?: t
    val spaced = release.replace(PACK_H26X_REGEX, "H\u0001$1").replace(PACK_ISOLATED_DOT_REGEX, " ").replace('\u0001', '.').replace(PACK_WHITESPACE_REGEX, " ").trim()
    return spaced.ifBlank { name } to meta
}

/** Isolated leaf reading [listState] so crossing the header scroll threshold never recomposes DetailsContent. */
@Composable
private fun DetailsScrollTopBarOverlay(listState: androidx.compose.foundation.lazy.LazyListState) {
    val scrolled by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 200 }
    }
    TopBarOverlay(scrolled)
}

@Composable
private fun DetailsContent(entry: Entry, vm: ResultViewModel2, sync: SyncViewModel, route: Route.Details, d: ResultData) {
    val c = Fluent.colors
    val episodes by vm.episodes.observeAsState()
    val movie by vm.movie.observeAsState()
    val recommendations by vm.recommendations.observeAsState()
    val resume by vm.resumeWatching.observeAsState()
    val seasons by vm.seasonSelections.observeAsState()
    val dubs by vm.dubSubSelections.observeAsState()
    val ranges by vm.rangeSelections.observeAsState()
    val sorts by vm.sortSelections.observeAsState()
    val seasonIdx by vm.selectedSeasonIndex.observeAsState()
    val dubIdx by vm.selectedDubStatusIndex.observeAsState()
    val rangeIdx by vm.selectedRangeIndex.observeAsState()
    val sortIdx by vm.selectedSortingIndex.observeAsState()
    val watch by vm.watchStatus.observeAsState()
    val favorite by vm.favoriteStatus.observeAsState()
    val subscribed by vm.subscribeStatus.observeAsState()
    val count by vm.episodesCountText.observeAsState()
    val trailers by vm.trailers.observeAsState()
    // TMDB: artwork, cast with photos, reviews, collection and where it streams, found by the ids the extension gave or by name and year
    val isMovieTitle = movie != null
    // a live channel (a TV playlist, a live extension) is not on TMDB: a lookup by its name ("Visir (1080p)") gave unrelated films as "More like this"
    val isLive = (movie as? Resource.Success)?.value?.second?.tvType == TvType.Live
    // anime: its prequels, sequels and side stories (AniList), found by the AniList / MAL id of the page or by the title
    val isAnime = d.typeText.str()?.let { it.contains("anime", true) || it.contains("ova", true) } == true || d.syncData.keys.any { it == "anilist" || it == "mal" }
    val tmdb by com.lagradost.desktop.core.produceEntryState<com.lagradost.desktop.tmdb.TmdbInfo?>("details:tmdb", null, route.url, isMovieTitle, isLive, isAnime, com.lagradost.desktop.tmdb.Tmdb.matchVersion) {
        value = if (isLive) null else orNullUnlessCancelled { com.lagradost.desktop.tmdb.Tmdb.info(d.title, d.yearText.str()?.take(4)?.toIntOrNull(), isMovieTitle, d.syncData.values, anime = isAnime) }
    }
    // the extension's own artwork wins; TMDB fills what it did not send
    val shownData = remember(d, tmdb) { tmdb?.let { t -> d.copy(logoUrl = d.logoUrl ?: t.logo, backgroundPosterUrl = d.backgroundPosterUrl?.takeIf { it != d.posterImage } ?: t.backdrop ?: d.backgroundPosterUrl, posterImage = d.posterImage ?: t.poster) } ?: d }
    // Settings > Appearance > Title pages > Show trailers also decides whether trailers are offered
    val showTrailers = remember { PreferenceManager.getDefaultSharedPreferences(DesktopBootstrap.activity).getBoolean(DesktopBootstrap.activity.getString(R.string.show_trailers_key), true) }
    val preferredTrailerLang = remember(com.lagradost.desktop.i18n.Tr.code, com.lagradost.cloudstream3.ui.player.CS3IPlayer.preferredAudioTrackLanguage) {
        com.lagradost.desktop.tmdb.Tmdb.preferredTrailerLanguage()
    }
    val extensionTrailerUrls = remember(trailers) { trailers.orEmpty().flatMap { t -> t.mirros.map { it.second } }.distinct() }
    val resolvedTrailers by com.lagradost.desktop.core.produceEntryState(
        "details:trailers",
        com.lagradost.desktop.tmdb.ResolvedTrailers(),
        route.url,
        tmdb?.id,
        preferredTrailerLang,
        showTrailers,
        extensionTrailerUrls,
    ) {
        if (!showTrailers || isLive) {
            value = com.lagradost.desktop.tmdb.ResolvedTrailers()
            return@produceEntryState
        }
        val res = orNullUnlessCancelled {
            com.lagradost.desktop.tmdb.TrailerResolver.resolve(
                title = d.title,
                year = d.yearText.str()?.take(4)?.toIntOrNull(),
                tmdb = tmdb,
                preferredLang = preferredTrailerLang,
                preferredRegion = com.lagradost.desktop.tmdb.Tmdb.region,
                extensionUrls = extensionTrailerUrls,
            )
        } ?: com.lagradost.desktop.tmdb.ResolvedTrailers()
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        value = res
    }
    val tmdbLinks = tmdb?.let { t -> listOfNotNull(t.imdbId?.let { "IMDb" to "https://www.imdb.com/title/$it/" }, "TMDB" to "https://www.themoviedb.org/${if (t.isMovie) "movie" else "tv"}/${t.id}") }.orEmpty()
    val animeDetails by com.lagradost.desktop.core.produceEntryState("details:animeDetails", AnimeRelations.Details(), route.url, isAnime) {
        val loaded = if (isAnime && com.lagradost.desktop.ui.fluent.Appearance.tmdbEnabled) {
            runCatching { AnimeRelations.loadAll(d.title, d.syncData) }.getOrDefault(AnimeRelations.Details())
        } else {
            AnimeRelations.Details()
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        value = loaded
    }
    val related = animeDetails.relations
    val anilistRecs = animeDetails.recommendations
    val hideSpoilers = com.lagradost.desktop.ui.fluent.Appearance.hideSpoilers

    // an extension often sends an episode without its still, title or synopsis: TMDB's own are filled in (see withTmdbEpisodes for when)
    val sentEpisodes = (episodes as? Resource.Success)?.value.orEmpty()
    val selectedSeason = seasons.orEmpty().getOrNull(seasonIdx ?: 0)?.second
    val missingSeasons = remember(sentEpisodes, selectedSeason) { missingTmdbSeasons(sentEpisodes, selectedSeason) }
    var lastTmdbEpisodesId by com.lagradost.desktop.core.rememberEntryState("details:tmdbEpisodesId") { mutableStateOf<Int?>(null) }
    val tmdbEpisodes by com.lagradost.desktop.core.produceEntryState<Map<Int, Map<Int, com.lagradost.desktop.tmdb.Tmdb.TmdbEpisode>>>("details:tmdbEpisodes", emptyMap(), tmdb?.id, missingSeasons) {
        val t = tmdb
        if (lastTmdbEpisodesId != t?.id) {
            lastTmdbEpisodesId = t?.id
            value = emptyMap()
        }
        val toFetch = missingSeasons.filter { it !in value }
        if (t != null && !t.isMovie && toFetch.isNotEmpty()) {
            val base = value
            loadTmdbSeasons(toFetch, fetch = { s -> com.lagradost.desktop.tmdb.Tmdb.season(t.id, s) }) { snapshot ->
                value = if (base.isEmpty()) snapshot else base + snapshot
            }
        }
    }
    val shownEpisodes = remember(sentEpisodes, tmdbEpisodes) { withTmdbEpisodes(sentEpisodes, tmdbEpisodes, isAnime) }

    val listState = rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 900.dp
        val headerHeight = (maxHeight * 0.8f).coerceIn(520.dp, 840.dp)
        DetailsScrollTopBarOverlay(listState)
        FluentScrollbar(listState, com.lagradost.desktop.ui.shell.TopBarHeight)
        val cast = d.actors.orEmpty()
        val recs = remember(recommendations, tmdb) { recommendations.orEmpty().ifEmpty { tmdb?.similar.orEmpty() } }
        val tmdbCast = tmdb?.cast.orEmpty()
        val isMovie = movie != null
        val actorsTextStr = d.actorsText.str()
        val defaultPlayEpisode = remember(sentEpisodes) { firstToPlay(sentEpisodes) }
        val tabs = remember(isMovie, related.isNotEmpty(), anilistRecs.isNotEmpty(), recs.isNotEmpty(), cast.isNotEmpty(), tmdbCast.isNotEmpty(), actorsTextStr, tmdb != null) {
            buildList {
                if (!isMovie) add(DetailsTab.Episodes)
                if (related.isNotEmpty()) add(DetailsTab.Related)
                if (anilistRecs.isNotEmpty() || recs.isNotEmpty()) add(DetailsTab.More)
                if (cast.isNotEmpty() || tmdbCast.isNotEmpty() || actorsTextStr != null) add(DetailsTab.Cast)
                if (tmdb != null) add(DetailsTab.About)
            }
        }
        val tabLabels = remember(tabs) { tabs.map { it.label } }
        var tab by com.lagradost.desktop.core.rememberEntryState("details:tab") { mutableStateOf<DetailsTab?>(null) }
        // dev: /details?...&tab=Cast picks a tab (and scrolls down to it)
        LaunchedEffect(DetailsDev.tab, tabs) { DetailsDev.tab?.let { n -> tabs.firstOrNull { it.name.equals(n, true) }?.let { tab = it; DetailsDev.tab = null; listState.scrollToItem(1) } } }
        val shown = tab?.takeIf { it in tabs } ?: tabs.firstOrNull()
        // episode cards per row from the room there is
        val columns = ((maxWidth - gutter * 2 + 18.dp) / (250.dp + 18.dp)).toInt().coerceIn(1, 6)
        val pageWidth = maxWidth
        val pageGutter = gutter
        val posterWidth = com.lagradost.desktop.ui.fluent.Appearance.posterSize.width
        val posterPerRow = ((pageWidth - pageGutter * 2 + 16.dp) / (posterWidth + 16.dp)).toInt().coerceAtLeast(2)
        val relatedRows = remember(related, posterPerRow) { related.chunked(posterPerRow) }
        val anilistRecRows = remember(anilistRecs, posterPerRow) { anilistRecs.chunked(posterPerRow) }
        val (realEpisodes, seasonPacks) = remember(shownEpisodes) { shownEpisodes.partition { !isSeasonPack(it) } }
        val episodeRows = remember(realEpisodes, columns) { realEpisodes.chunked(columns) }
        val packRows = remember(seasonPacks, columns) { seasonPacks.chunked(columns) }
        val openIds = remember(realEpisodes, hideSpoilers) { if (!hideSpoilers) null else openEpisodeIds(realEpisodes) }
        var addedAnilist by com.lagradost.desktop.core.rememberEntryState("details:addedAnilist") { mutableStateOf(setOf<Int>()) }
        val anilistScope = androidx.compose.runtime.rememberCoroutineScope()

        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().smoothWheel(listState), contentPadding = PaddingValues(bottom = 48.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current)) {
            item(key = "header", contentType = "header") {
                Header(
                    entry = entry,
                    vm = vm,
                    d = shownData,
                    route = route,
                    wide = wide,
                    height = headerHeight,
                    watch = watch,
                    favorite = favorite,
                    subscribed = subscribed,
                    playEpisode = resume?.result ?: (movie as? Resource.Success)?.value?.second ?: defaultPlayEpisode,
                    resumeText = resume?.progress?.progressLeft.str(),
                    showTrailers = showTrailers,
                    preferredTrailerLang = preferredTrailerLang,
                    resolvedTrailers = resolvedTrailers,
                    links = tmdbLinks,
                    tmdb = tmdb,
                    scroll = { if (listState.firstVisibleItemIndex == 0) listState.firstVisibleItemScrollOffset.toFloat() else Float.MAX_VALUE },
                    filmLike = (episodes as? Resource.Success)?.value?.size == 1 && seasons.orEmpty().size <= 1 && shownData.onGoingText.str()?.contains("ongoing", true) != true,
                )
            }
            item(key = "trackers", contentType = "trackers") { TrackerCard(sync) }
            if (tabs.isNotEmpty()) item(key = "tabs", contentType = "tabs") {
                // the part under the picture comes up a moment after it (a soft landing for the content of a title page)
                Row(Modifier.reveal("details-tabs/" + route.url, 140).fillMaxWidth().padding(horizontal = gutter).padding(top = 4.dp, bottom = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    com.lagradost.desktop.ui.fluent.UnderlineTabs(tabLabels, tabs.indexOf(shown).coerceAtLeast(0), { tab = tabs[it] }, Modifier.weight(1f))
                }
            }
            when (shown) {
                DetailsTab.Episodes -> {
                    val seasonList = seasons.orEmpty()
                    // the season picker has a line of its own: beside the other pickers it was squeezed out of view in a narrow window
                    if (seasonList.size >= 2) item(key = "ep-seasons") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = gutter).padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.List, size = 16.dp, tint = c.accentText)
                            if (seasonList.size <= 6) {
                                Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    seasonList.forEachIndexed { i, (label, value) ->
                                        Chip(label.str() ?: "Season $value", i == (seasonIdx ?: 0), onClick = { vm.changeSeason(value) })
                                    }
                                }
                            } else {
                                ComboBox(seasonList.map { it.second }, seasonList.getOrNull(seasonIdx ?: 0)?.second, { s -> seasonList.firstOrNull { it.second == s }?.first.str() ?: "Season $s" }, { vm.changeSeason(it) }, minWidth = 190.dp, height = 36.dp)
                                FText(com.lagradost.desktop.ui.counted(seasonList.size, "season"), style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
                            }
                        }
                    }
                    item(key = "ep-tools") {
                        // wraps: with sub/dub, ranges and sort all shown, one row in a half-screen window squeezed the count to nothing and pushed the
                        // last pickers out of reach past the right edge
                        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                        androidx.compose.foundation.layout.FlowRow(
                            Modifier.fillMaxWidth().padding(horizontal = gutter).padding(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            // how many episodes there are: beside the tabs it covered the last of them in a window that was not maximised
                            // (the season packs an extension lists among the episodes are not counted as episodes)
                            val packCount = seasonPacks.size
                            val text = if (packCount > 0 && realEpisodes.isNotEmpty()) "${realEpisodes.size} episodes · $packCount season pack${if (packCount == 1) "" else "s"}" else count.str()
                            Box(Modifier.weight(1f)) { text?.let { FText(it, color = c.textSecondary, maxLines = 1) } }
                            // spoilers: one click hides or shows the stills and descriptions of the episodes ahead
                            com.lagradost.desktop.ui.fluent.Chip(
                                if (hideSpoilers) "Spoilers hidden" else "Spoilers shown", hideSpoilers,
                                onClick = { com.lagradost.desktop.ui.fluent.Appearance.hideSpoilers = !hideSpoilers; com.lagradost.desktop.ui.fluent.Appearance.save() },
                                icon = if (hideSpoilers) Icons.Hide else Icons.Eye,
                            )
                            // the whole season (or the range picked) in one go: one download per episode was the only way
                            val downloadable = realEpisodes
                            var lastShuffledId by remember(route.url) { mutableStateOf<Int?>(null) }
                            if (downloadable.size >= 2 && episodes is Resource.Success) {
                                com.lagradost.desktop.ui.fluent.Chip(
                                    "Shuffle",
                                    false,
                                    onClick = {
                                        EpisodeShuffle.pickEpisode(downloadable, ::isWatched, lastShuffledId)?.let { picked ->
                                            lastShuffledId = picked.id
                                            vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, picked))
                                        }
                                    },
                                    icon = Icons.Shuffle,
                                )
                                val what = d.title + (seasonList.getOrNull(seasonIdx ?: 0)?.first.str()?.let { " · $it" } ?: "")
                                com.lagradost.desktop.ui.fluent.Chip("Download all", false, onClick = { downloadAll(vm, downloadable, what) }, icon = Icons.Download)
                            }
                            if (dubs.orEmpty().size > 1) ComboBox(dubs.orEmpty().map { it.second }, dubs.orEmpty().getOrNull(dubIdx ?: 0)?.second, { dubLabel(dubs.orEmpty(), it) }, { vm.changeDubStatus(it) }, minWidth = 100.dp)
                            if (ranges.orEmpty().size > 1) ComboBox(ranges.orEmpty().map { it.second }, ranges.orEmpty().getOrNull(rangeIdx ?: 0)?.second, { r -> ranges.orEmpty().firstOrNull { it.second == r }?.first.str() ?: "${r.startEpisode}-${r.endEpisode}" }, { vm.changeRange(it) }, minWidth = 120.dp)
                            if (sorts.orEmpty().size > 1) ComboBox(sorts.orEmpty().map { it.second }, sorts.orEmpty().getOrNull(sortIdx ?: 0)?.second, { s -> sorts.orEmpty().firstOrNull { it.second == s }?.first.str() ?: "Sort" }, { vm.setSort(it) }, icon = Icons.Sort, minWidth = 120.dp)
                        }
                    }
                    when (val res = episodes) {
                        null, is Resource.Loading -> item(key = "ep-loading") {
                            Row(Modifier.padding(horizontal = gutter), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                repeat(columns) { Box(Modifier.weight(1f).aspectRatio(16f / 9f).clip(RoundedCornerShape(FluentShapes.card)).shimmer()) }
                            }
                        }
                        is Resource.Failure -> item(key = "ep-failure") {
                            com.lagradost.desktop.ui.fluent.EmptyState(Icons.Warning, "Episodes could not be loaded", res.errorString)
                        }
                        is Resource.Success -> {
                            if (res.value.isEmpty()) item(key = "ep-empty") {
                                com.lagradost.desktop.ui.fluent.EmptyState(Icons.Video, d.noEpisodesFoundText.str() ?: "No episodes found")
                            }
                            // some extensions (4KHDHub) end the list with the whole season as one archive: those are no episodes, they have
                            // no still or synopsis and nothing to spoil, so they are shown apart, under the episodes
                            val rows = episodeRows
                            items(rows.size, key = { i -> "eprow-" + (rows[i].firstOrNull()?.id ?: i) + "-" + i }, contentType = { "episode_row" }) { i ->
                                Row(Modifier.reveal("eprow/" + route.url + "/" + (rows[i].firstOrNull()?.id ?: i), 200 + i.coerceAtMost(6) * 60).fillMaxWidth().padding(horizontal = gutter).padding(bottom = 22.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                    rows[i].forEach { ep -> Box(Modifier.weight(1f)) { EpisodeCard(vm, ep, d.backgroundPosterUrl ?: d.posterImage, d.posterHeaders, spoiler = openIds != null && ep.id !in openIds) } }
                                    repeat(columns - rows[i].size) { Box(Modifier.weight(1f)) }
                                }
                            }
                            if (seasonPacks.isNotEmpty()) {
                                item(key = "pack-head", contentType = "section_head") {
                                    Column(Modifier.padding(horizontal = gutter).padding(top = 6.dp, bottom = 14.dp)) {
                                        FText("Season packs", style = Fluent.type.bodyStrong)
                                    }
                                }
                                items(packRows.size, key = { i -> "packrow-" + (packRows[i].firstOrNull()?.id ?: i) + "-" + i }, contentType = { "pack_row" }) { i ->
                                    Row(Modifier.fillMaxWidth().padding(horizontal = gutter).padding(bottom = 22.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                        packRows[i].forEach { ep -> Box(Modifier.weight(1f)) { EpisodeCard(vm, ep, null, null, pack = true) } }
                                        repeat(columns - packRows[i].size) { Box(Modifier.weight(1f)) }
                                    }
                                }
                            }
                        }
                    }
                }
                DetailsTab.Related -> relatedPosterRows(
                    rows = relatedRows,
                    width = posterWidth,
                    gutter = pageGutter,
                    open = { openRelated(it, route.apiName) },
                    menu = { relatedMenu(it, route.apiName) },
                )
                DetailsTab.More -> {
                    if (anilistRecRows.isNotEmpty()) {
                        anilistRecPosterRows(
                            rows = anilistRecRows,
                            width = posterWidth,
                            gutter = pageGutter,
                            hasMoreRecs = recs.isNotEmpty(),
                            added = { addedAnilist },
                            onAdd = { order ->
                                anilistScope.launch {
                                    val ok = runCatching { AnimeRelations.addToPlanning(order) }.getOrDefault(false)
                                    if (ok) addedAnilist = addedAnilist + order
                                    Toasts.show(if (ok) "Added to your Planning list on AniList" else "Sign in to AniList in Settings first", !ok)
                                }
                            },
                            open = { openRelated(it, route.apiName) },
                            menu = { relatedMenu(it, route.apiName) },
                        )
                    }
                    if (recs.isNotEmpty()) {
                        moreLikeThisRows(d.title, recs, posterWidth, pageWidth, pageGutter, { openRelated(it, route.apiName) }, { relatedMenu(it, route.apiName) })
                    }
                }
                DetailsTab.About -> tmdb?.let { t ->
                    item(key = "about") { TmdbStrip(t, pageWidth) }
                    // the pictures and the reviews: sections of Details (they were tabs of their own)
                    if (t.backdrops.size > 1) item(key = "gallery") {
                        Column {
                            // the same heading as the parts of Details above it ("Directed by", "Streaming in")
                            FText("Pictures", Modifier.padding(horizontal = gutter).padding(bottom = 14.dp), style = Fluent.type.bodyStrong.copy(fontSize = 17.sp))
                            TmdbGallery(t, pageWidth)
                        }
                    }
                    if (t.reviews.isNotEmpty()) item(key = "reviews") {
                        Column {
                            FText("Reviews", Modifier.padding(horizontal = gutter).padding(top = 34.dp, bottom = 14.dp), style = Fluent.type.bodyStrong.copy(fontSize = 17.sp))
                            TmdbReviews(t.reviews, pageWidth)
                        }
                    }
                }
                DetailsTab.Cast -> item(key = "cast") {
                    Column(Modifier.padding(horizontal = gutter)) {
                        // the seasons TMDB has credits for: the numbers the title page lists (Specials is 0), or 1..n of TMDB's own count
                        val castSeasons = remember(tmdb, seasons) {
                            val t = tmdb
                            if (t == null || t.isMovie) emptyList() else ((if (seasons.orEmpty().any { it.second == 0 }) listOf(0) else emptyList()) + (1..(t.seasons ?: 0)).toList())
                        }
                        CastAndCrewTab(tmdb, cast, d.actorsText.str(), d.title, castSeasons)
                    }
                }
                null -> {}
            }
        }
    }
}

internal fun LazyListScope.relatedPosterRows(
    rows: List<List<RelatedTitle>>,
    width: Dp,
    gutter: Dp,
    open: (com.lagradost.cloudstream3.SearchResponse) -> Unit,
    menu: (com.lagradost.cloudstream3.SearchResponse) -> (() -> List<MenuEntry>),
) {
    itemsIndexed(rows, key = { r, row -> "related-row-$r-${row.firstOrNull()?.card?.url.orEmpty()}" }) { r, row ->
        Row(
            Modifier.padding(horizontal = gutter).padding(bottom = if (r < rows.lastIndex) 20.dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            row.forEachIndexed { i, item ->
                Box(Modifier.reveal("related/" + item.card.url, i * 45)) {
                    PosterCard(item.card, { open(item.card) }, width, subtitle = item.detail, menu = menu(item.card))
                }
            }
        }
    }
}

internal fun LazyListScope.anilistRecPosterRows(
    rows: List<List<RelatedTitle>>,
    width: Dp,
    gutter: Dp,
    hasMoreRecs: Boolean,
    added: () -> Set<Int>,
    onAdd: (Int) -> Unit,
    open: (com.lagradost.cloudstream3.SearchResponse) -> Unit,
    menu: (com.lagradost.cloudstream3.SearchResponse) -> (() -> List<MenuEntry>),
) {
    item(key = "anilist-recs-head") {
        Box(Modifier.padding(horizontal = gutter).padding(bottom = 22.dp)) {
            com.lagradost.desktop.ui.fluent.RichSectionHeader("Recommended on AniList")
        }
    }
    itemsIndexed(rows, key = { r, row -> "anilist-rec-row-$r-${row.firstOrNull()?.order ?: r}" }) { r, row ->
        Row(
            Modifier.padding(horizontal = gutter).padding(bottom = if (r < rows.lastIndex) 22.dp else if (hasMoreRecs) 36.dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            val addedSet = added()
            row.forEach { item ->
                Column(Modifier.width(width), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PosterCard(item.card, { open(item.card) }, width, subtitle = item.detail, menu = menu(item.card))
                    val done = item.order in addedSet
                    Button(
                        if (done) "On your Planning list" else "Add to Planning",
                        { if (!done) onAdd(item.order) },
                        kind = ButtonKind.Standard, icon = if (done) Icons.Check else Icons.Add, height = 30.dp, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

private fun dubLabel(list: List<Pair<UiText?, DubStatus>>, status: DubStatus): String =
    list.firstOrNull { it.second == status }?.first.str() ?: status.name

@Composable
internal fun DetailsBackdrop(
    poster: String?,
    backdrop: String?,
    headers: Map<String, String>?,
    scroll: () -> Float = { 0f },
    inexact: Boolean = false,
    onSize: ((Int, Int) -> Unit)? = null,
) {
    var backdropLoaded by remember(backdrop) { mutableStateOf(false) }
    // colour at once (the poster, decoded tiny) until the wide picture has come: on a slow connection the top of the page was black for seconds
    if (!(backdrop != null && backdropLoaded)) {
        com.lagradost.desktop.ui.components.SoftImage(
            poster,
            headers,
            Modifier.fillMaxSize().testTag("details-soft-backdrop"),
            alpha = 0.6f,
        )
    }
    if (backdrop != null) RemoteImage(
        backdrop,
        headers,
        null,
        Modifier.fillMaxSize().graphicsLayer { translationY = scroll().coerceAtMost(size.height) * 0.3f },
        ContentScale.Crop,
        alignment = Alignment.TopCenter,
        onSize = onSize,
        inexact = inexact,
        onSuccess = { backdropLoaded = true },
        onError = { backdropLoaded = false },
    )
}

@Composable
private fun Header(
    entry: Entry,
    vm: ResultViewModel2,
    d: ResultData,
    route: Route.Details,
    wide: Boolean,
    height: androidx.compose.ui.unit.Dp,
    watch: WatchType?,
    favorite: Boolean?,
    subscribed: Boolean?,
    playEpisode: ResultEpisode?,
    resumeText: String?,
    showTrailers: Boolean,
    preferredTrailerLang: String,
    resolvedTrailers: com.lagradost.desktop.tmdb.ResolvedTrailers,
    links: List<Pair<String, String>>,
    tmdb: com.lagradost.desktop.tmdb.TmdbInfo?,
    scroll: () -> Float = { 0f },
    // one episode in all of a finished title (an anime film, an OVA): it plays as a film, "Play", no "Up next E1" card
    filmLike: Boolean = false,
) {
    val c = Fluent.colors
    // a wide picture of the extension's or TMDB's; the tall poster stretched across a wide window was a blurred close-up of a face (Netflix films send
    // no wide picture, or the poster itself as one): a wide window shows the poster sharp at the right instead, a narrow one keeps the poster as the background
    val own = d.backgroundPosterUrl?.takeIf { it != d.posterImage } ?: (d.backgroundPosterUrl ?: d.posterBackgroundImage).takeIf { !wide }
    // a wide picture that must be enlarged a lot to cover the artwork (a 600 px still, an AniList banner of 1900 x 400 under a 1000 px high hero) is soft and blocky: TMDB's, when there is one, replaces it
    var ownSize by remember(own) { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var place by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val tmdbWide = tmdb?.backdrop?.takeIf { it != own }
    val enlarged = if (ownSize.width > 0 && ownSize.height > 0) maxOf(place.width.toFloat() / ownSize.width, place.height.toFloat() / ownSize.height) else 0f
    val backdrop = if ((enlarged > SOFT_BACKDROP_SCALE || ownSize.height > ownSize.width) && tmdbWide != null) tmdbWide else own
    val poster = d.posterImage
    com.lagradost.desktop.ui.shell.AmbientArtwork(backdrop ?: poster, d.posterHeaders)

    // Inline / background trailer preview state
    var selectedAudioKind by remember(route.url, resolvedTrailers.localized != null) {
        mutableStateOf(
            if (resolvedTrailers.localized != null) com.lagradost.desktop.tmdb.TrailerAudioKind.Localized
            else com.lagradost.desktop.tmdb.TrailerAudioKind.Original,
        )
    }
    var multiAudioDetected by remember(route.url) { mutableStateOf(false) }
    val canSwitchAudio = resolvedTrailers.hasBothVersions || multiAudioDetected
    val activeCandidate = resolvedTrailers.forKind(selectedAudioKind)
    val autoPlayAllowed = com.lagradost.desktop.tmdb.HeaderTrailerPolicy.shouldAutoPlay(
        showTrailers = showTrailers,
        autoPlayPref = com.lagradost.desktop.ui.fluent.Appearance.autoPlayTrailers,
        lowEndActive = com.lagradost.desktop.ui.fluent.Appearance.light,
        motion = com.lagradost.desktop.ui.fluent.Appearance.motion,
    )
    val isTopScreen = Navigator.current === entry
    val minimized = com.lagradost.desktop.ui.DesktopUiHost.windowState?.isMinimized == true
    var trailerPlayer by remember(entry.id) { mutableStateOf<HeaderTrailerPlayer?>(null) }
    var cachedTrailerLinks by remember(entry.id) { mutableStateOf<Pair<String, List<com.lagradost.cloudstream3.utils.ExtractorLink>>?>(null) }

    fun stopPreview() {
        trailerPlayer?.close()
        trailerPlayer = null
    }

    DisposableEffect(entry.id) {
        onDispose { stopPreview() }
    }

    LaunchedEffect(isTopScreen, autoPlayAllowed) {
        if (!isTopScreen || !autoPlayAllowed) stopPreview()
    }

    val headerScrolledOut by remember {
        derivedStateOf {
            val h = place.height.toFloat()
            h > 0f && scroll() > h * 0.55f
        }
    }
    LaunchedEffect(trailerPlayer, minimized, headerScrolledOut) {
        trailerPlayer?.updatePaused(minimized || headerScrolledOut)
    }

    var previewFallbackIdx by remember(entry.id, activeCandidate?.url, selectedAudioKind) { mutableStateOf(0) }
    val previewUrls = remember(resolvedTrailers, selectedAudioKind) { resolvedTrailers.urlsForKind(selectedAudioKind) }
    LaunchedEffect(trailerPlayer?.failed, previewUrls.size) {
        if (trailerPlayer?.failed == true && previewFallbackIdx + 1 < minOf(previewUrls.size, 3)) {
            stopPreview()
            previewFallbackIdx++
        }
    }

    LaunchedEffect(entry.id, autoPlayAllowed, isTopScreen, activeCandidate?.url, selectedAudioKind, preferredTrailerLang, previewFallbackIdx) {
        if (!autoPlayAllowed || !isTopScreen || activeCandidate == null || !HeaderTrailerPlayer.isAvailable()) return@LaunchedEffect
        val remainingUrls = previewUrls.drop(previewFallbackIdx)
        if (remainingUrls.isEmpty()) return@LaunchedEffect
        // Respectful settle delay on initial page entry so fast browsing never spawns libmpv
        if (trailerPlayer == null && previewFallbackIdx == 0) kotlinx.coroutines.delay(1100)
        if (Navigator.current !== entry) return@LaunchedEffect
        val preferOriginal = selectedAudioKind == com.lagradost.desktop.tmdb.TrailerAudioKind.Original
        val extracted = extractTrailerStreams(
            urls = remainingUrls,
            preferredAudioLang = preferredTrailerLang,
            preferOriginal = preferOriginal,
        )
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (extracted.hasLocalizedAudio && extracted.hasOriginalAudio) multiAudioDetected = true
        if (extracted.links.isEmpty()) return@LaunchedEffect
        val key = "${activeCandidate.url}|$selectedAudioKind"
        cachedTrailerLinks = key to extracted.links
        if (Navigator.current !== entry) return@LaunchedEffect
        // Prefer <= 720p H.264 for lightweight background header playback while keeping 1080p for Fullscreen handoff
        val previewLink = extracted.links
            .filter { it.quality in 1..720 }
            .sortedWith(compareByDescending<com.lagradost.cloudstream3.utils.ExtractorLink> { it.quality }.thenByDescending { it.name.contains("H264") })
            .firstOrNull() ?: extracted.links.first()
        val player = trailerPlayer?.takeIf { !it.failed } ?: HeaderTrailerPlayer().also { trailerPlayer = it }
        player.load(previewLink, startMuted = player.muted)
    }

    val openTrailerFullscreen = {
        stopPreview()
        val preferOriginal = selectedAudioKind == com.lagradost.desktop.tmdb.TrailerAudioKind.Original
        val cacheKey = activeCandidate?.let { "${it.url}|$selectedAudioKind" }
        val preloaded = cachedTrailerLinks?.takeIf { it.first == cacheKey }?.second
        if (!preloaded.isNullOrEmpty()) {
            Navigator.go(Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(preloaded, emptyList()), 0, null))
        } else {
            playTrailer(
                urls = resolvedTrailers.urlsForKind(selectedAudioKind),
                preferredAudioLang = preferredTrailerLang,
                preferOriginal = preferOriginal,
            )
        }
    }

    Box(Modifier.fillMaxWidth().height(height)) {
        // the artwork is the page: it runs edge to edge and fades out into the page at the bottom
        Box(
            Modifier.fillMaxSize().onSizeChanged { place = it }.fadeIntoPage(),
        ) {
            // the picture trails the page a little (parallax), under the fade at the bottom
            DetailsBackdrop(
                poster = poster,
                backdrop = backdrop,
                headers = d.posterHeaders,
                scroll = scroll,
                inexact = backdrop == own,
                onSize = { w, h -> if (backdrop == own) { ownSize = androidx.compose.ui.unit.IntSize(w, h) } },
            )
            // no backdrop from the extension: the poster stands at the right, sharp, instead of only a blurred tint
            if (backdrop == null && poster != null && wide) {
                // the card takes the picture's own shape: a wide poster (live events, channels) was cut to a tall 2:3 card
                var posterRatio by remember(poster) { mutableStateOf(2f / 3f) }
                val onPosterSize = remember(poster) { { w: Int, h: Int -> if (w > 0 && h > 0) posterRatio = (w.toFloat() / h).coerceIn(0.5f, 2.4f) } }
                Box(Modifier.fillMaxSize().padding(end = 96.dp, top = 84.dp, bottom = 120.dp), contentAlignment = Alignment.CenterEnd) {
                    val shape = if (posterRatio > 1f) Modifier.fillMaxWidth(0.42f).aspectRatio(posterRatio) else Modifier.fillMaxHeight().aspectRatio(posterRatio)
                    RemoteImage(
                        poster, d.posterHeaders, d.title, shape.clip(FluentShapes.cardShape), ContentScale.Crop,
                        onSize = onPosterSize,
                    )
                }
            }
            trailerPlayer?.takeIf { !it.failed }?.let { tp ->
                HeaderTrailerVideoLayer(tp, Modifier.fillMaxSize())
            }
            val artScrim = Fluent.colors.artScrim
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val hScrim = remember(artScrim, rtl) {
                if (rtl) Brush.horizontalGradient(
                    0f to Color.Transparent,
                    0.2f to artScrim.copy(alpha = 0.1f),
                    0.55f to artScrim.copy(alpha = 0.55f),
                    1f to artScrim.copy(alpha = 0.94f),
                ) else Brush.horizontalGradient(
                    0f to artScrim.copy(alpha = 0.94f),
                    0.45f to artScrim.copy(alpha = 0.55f),
                    0.8f to artScrim.copy(alpha = 0.1f),
                    1f to Color.Transparent,
                )
            }
            Box(Modifier.fillMaxSize().background(hScrim))
            Box(Modifier.fillMaxWidth().height(120.dp).background(DetailsTopScrim))
        }

        // which extension this page comes from (it decides the sources), small, at the right
        d.apiName.str()?.takeIf { it.isNotBlank() }?.let { api ->
            // on a dark backing: over bright artwork (blond hair, snow) the white name was hard to read even with its shadow
            Column(Modifier.align(Alignment.TopEnd).padding(top = com.lagradost.desktop.ui.shell.TopBarHeight + 14.dp, end = 30.dp)
                .background(Color(0x8C000000), SourceBadgeShape).padding(horizontal = 12.dp, vertical = 6.dp), horizontalAlignment = Alignment.End) {
                FText("SOURCE", style = Fluent.type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, letterSpacing = 1.4.sp, shadow = SourceBadgeShadow), color = Color(0xB3FFFFFF), maxLines = 1)
                FText(api, style = Fluent.type.bodyStrong.copy(shadow = SourceBadgeShadow), color = Color.White, maxLines = 1, translate = false)
            }
        }

        // a series: the episode the Play button opens, as a card (its still, where you are in it)
        val showUpNext = wide && playEpisode != null && !playEpisode.tvType.isMovieType() && !filmLike
        if (showUpNext && playEpisode != null) {
            UpNextCard(vm, playEpisode, playEpisode.poster ?: backdrop ?: poster, d.posterHeaders, Modifier.align(Alignment.BottomEnd).padding(end = gutter, bottom = 34.dp).graphicsLayer { alpha = (1f - scroll() / (height.toPx() * 0.4f)).coerceIn(0f, 1f) })
        }

        // Header trailer controls: Dubbed/Original switch (when both versions exist) + Mute/Unmute + Fullscreen handoff
        val previewReady = trailerPlayer?.let { it.hasFirstFrame && !it.failed } == true
        if (showTrailers && (previewReady || canSwitchAudio)) {
            val controlsMod = if (wide) {
                Modifier.align(Alignment.BottomEnd)
                    .padding(end = gutter, bottom = if (showUpNext) 136.dp else 34.dp)
                    .graphicsLayer { alpha = (1f - scroll() / (height.toPx() * 0.4f)).coerceIn(0f, 1f) }
            } else {
                Modifier.align(Alignment.TopEnd)
                    .padding(top = com.lagradost.desktop.ui.shell.TopBarHeight + 70.dp, end = 30.dp)
                    .graphicsLayer { alpha = (1f - scroll() / (height.toPx() * 0.4f)).coerceIn(0f, 1f) }
            }
            HeaderTrailerControls(
                previewReady = previewReady,
                muted = trailerPlayer?.muted ?: true,
                onToggleMute = { trailerPlayer?.let { it.updateMuted(!it.muted) } },
                onFullscreen = openTrailerFullscreen,
                canSwitchAudio = canSwitchAudio,
                selectedKind = selectedAudioKind,
                localizedLabel = com.lagradost.desktop.tmdb.TrailerResolver.languageDisplayName(resolvedTrailers.localized?.language ?: preferredTrailerLang) ?: "Dubbed",
                onSelectKind = { selectedAudioKind = it },
                modifier = controlsMod,
            )
        }

        Column(
            Modifier.align(Alignment.BottomStart).padding(start = gutter, end = if (showUpNext) gutter + UpNextWidth + 32.dp else gutter, bottom = 30.dp).widthIn(max = 820.dp)
                .graphicsLayer { val s = scroll().coerceAtMost(height.toPx()); translationY = s * 0.18f; alpha = (1f - s / (height.toPx() * 0.55f)).coerceIn(0f, 1f) },
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val rawTitles = com.lagradost.desktop.ui.fluent.Appearance.showRawTitles
            com.lagradost.desktop.ui.fluent.TitleMark(d.logoUrl, d.posterHeaders, d.title, if (wide) 132.dp else 88.dp, 560.dp) {
                FText(
                    d.title,
                    style = Fluent.type.titleLarge.copy(
                        fontSize = if (!wide) 34.sp else if (rawTitles) 44.sp else 54.sp,
                        lineHeight = if (!wide) 40.sp else if (rawTitles) 50.sp else 60.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Black,
                        shadow = androidx.compose.ui.graphics.Shadow(Color(0x99000000), androidx.compose.ui.geometry.Offset(0f, 2f), 16f),
                    ),
                    color = Color.White,
                    maxLines = 3,
                    translate = false,
                )
            }
            rawSiteTitleSubtitle(route.name, d.title, d.logoUrl, rawTitles)?.let { raw ->
                FText(
                    raw,
                    style = Fluent.type.body.copy(shadow = androidx.compose.ui.graphics.Shadow(Color(0xB3000000), androidx.compose.ui.geometry.Offset(0f, 1f), 8f)),
                    color = Color(0xCCFFFFFF),
                    maxLines = 2,
                    translate = false,
                )
            }
            // line one: when, how long, what it is, the age rating
            val facts = listOfNotNull(d.yearText.str(), d.durationText.str()?.takeIf { it.isNotBlank() } ?: tmdb?.runtime?.let { if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min" }, d.typeText.str())
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (facts.isNotEmpty()) FText(facts.joinToString("  •  "), style = Fluent.type.bodyStrong, color = Color(0xE6FFFFFF), maxLines = 1)
                (d.contentRatingText.str()?.takeIf { it.isNotBlank() } ?: tmdb?.certification)?.let { com.lagradost.desktop.ui.fluent.ArtChip(it) }
                // over the picture: the accent of the dark set (the light set's dark blue could not be read on the banner in Light mode)
                d.onGoingText.str()?.takeIf { it.isNotBlank() }?.let { FText(it, style = Fluent.type.bodyStrong, color = (com.lagradost.desktop.ui.fluent.LocalFluentDarkColors.current ?: c).accentText, maxLines = 1) }
            }
            // line two: the scores (each says whose it is) and the genres
            val genres = d.tags.take(4)
            // the extension's own score only when it adds something: TMDB's is the same number most of the time
            val scoreText = d.ratingText.str()?.takeIf { it.isNotBlank() }?.substringBefore('/')?.removePrefix("★")?.trim()
                ?.takeIf { shown -> val own = shown.replace(',', '.').toFloatOrNull(); tmdb?.rating == null || own == null || kotlin.math.abs(own - tmdb.rating!!.toFloat()) >= 0.3f }
            if (tmdb?.rating != null || scoreText != null || genres.isNotEmpty()) FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                tmdb?.rating?.let { ScoreMark("%.1f".format(it), "TMDB") }
                scoreText?.let { ScoreMark(it, d.apiName.str()) }
                if (genres.isNotEmpty()) FText(genres.joinToString("  •  "), style = Fluent.type.bodyStrong, color = Color(0xCCFFFFFF), maxLines = 1)
            }
            d.nextAiringEpisode.str()?.let { ep -> FText("$ep ${d.nextAiringDate.str().orEmpty()}", color = (com.lagradost.desktop.ui.fluent.LocalFluentDarkColors.current ?: c).accentText, maxLines = 1) }
            var expanded by remember { mutableStateOf(false) }
            // the engine's stand-in for a missing plot ("No Plot Found") is not shown: an empty line says the same more quietly
            val noPlot = remember { listOf(R.string.normal_no_plot, R.string.torrent_no_plot).map { DesktopBootstrap.activity.getString(it) } }
            val rawPlot = d.plotText.str().orEmpty()
            val plot = remember(rawPlot, noPlot) { stripHtml(rawPlot).takeIf { it !in noPlot }.orEmpty() }
            if (plot.isNotBlank()) {
                FText(plot, style = Fluent.type.bodyLarge.copy(lineHeight = 26.sp), color = Color(0xD9FFFFFF), maxLines = if (expanded) 40 else 3, modifier = Modifier.widthIn(max = 620.dp).fluentClickable(rememberInteraction(), true, RoundedCornerShape(4.dp), Role.Button) { expanded = !expanded })
            }
            d.vpnText.str()?.let { FText(it, style = Fluent.type.caption, color = c.caution) }
            Box(Modifier.height(4.dp))
            ActionRow(vm, d, route.apiName, watch, favorite, subscribed, playEpisode, resumeText, showTrailers && resolvedTrailers.hasAny, openTrailerFullscreen, links, filmLike)
        }
    }
}

/** Floating glass pill controls for the Details header trailer preview (Dubbed/Original switcher, Mute/Unmute, Fullscreen). */
@Composable
private fun HeaderTrailerControls(
    previewReady: Boolean,
    muted: Boolean,
    onToggleMute: () -> Unit,
    onFullscreen: () -> Unit,
    canSwitchAudio: Boolean,
    selectedKind: com.lagradost.desktop.tmdb.TrailerAudioKind,
    localizedLabel: String,
    onSelectKind: (com.lagradost.desktop.tmdb.TrailerAudioKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canSwitchAudio) {
            Row(
                Modifier
                    .clip(FluentShapes.pill)
                    .background(Color(0xA6121316), FluentShapes.pill)
                    .border(1.dp, Color(0x33FFFFFF), FluentShapes.pill)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrailerAudioPill(
                    label = "Dubbed",
                    tooltip = localizedLabel.takeIf { !it.equals("Dubbed", ignoreCase = true) },
                    selected = selectedKind == com.lagradost.desktop.tmdb.TrailerAudioKind.Localized,
                    onClick = { onSelectKind(com.lagradost.desktop.tmdb.TrailerAudioKind.Localized) },
                )
                TrailerAudioPill(
                    label = "Original",
                    tooltip = null,
                    selected = selectedKind == com.lagradost.desktop.tmdb.TrailerAudioKind.Original,
                    onClick = { onSelectKind(com.lagradost.desktop.tmdb.TrailerAudioKind.Original) },
                )
            }
        }
        if (previewReady) {
            Row(
                Modifier
                    .clip(FluentShapes.pill)
                    .background(Color(0xA6121316), FluentShapes.pill)
                    .border(1.dp, Color(0x33FFFFFF), FluentShapes.pill)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrailerIconButton(
                    glyph = if (muted) Icons.Mute else Icons.Volume,
                    tooltip = if (muted) "Unmute trailer" else "Mute trailer",
                    onClick = onToggleMute,
                )
                TrailerIconButton(
                    glyph = Icons.Fullscreen,
                    tooltip = "Watch trailer fullscreen",
                    onClick = onFullscreen,
                )
            }
        }
    }
}

@Composable
private fun TrailerAudioPill(label: String, tooltip: String?, selected: Boolean, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val bg = when {
        selected -> Color(0xE6FFFFFF)
        hovered -> Color(0x2EFFFFFF)
        else -> Color.Transparent
    }
    val fg = if (selected) Color(0xFF111111) else Color(0xE6FFFFFF)
    val content = @Composable {
        Box(
            Modifier
                .clip(FluentShapes.pill)
                .background(bg, FluentShapes.pill)
                .fluentClickable(source, true, FluentShapes.pill, Role.RadioButton, onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            FText(
                label,
                style = Fluent.type.caption.copy(fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal),
                color = fg,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    if (tooltip != null) com.lagradost.desktop.ui.fluent.Tooltip(tooltip, translate = false) { content() } else content()
}

@Composable
private fun TrailerIconButton(glyph: String, tooltip: String, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    com.lagradost.desktop.ui.fluent.Tooltip(tooltip) {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(if (hovered) Color(0x33FFFFFF) else Color.Transparent, CircleShape)
                .fluentClickable(source, true, CircleShape, Role.Button, onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(glyph, size = 14.dp, tint = Color.White)
        }
    }
}

private val UpNextWidth = 330.dp
private val UpNextShape = RoundedCornerShape(20.dp)

/** The episode the Play button opens, as a glass card at the right of the header: its still, "Continue" or "Up next", the number and name, and a line for how far you are */
@Composable
private fun UpNextCard(vm: ResultViewModel2, ep: ResultEpisode, image: String?, headers: Map<String, String>?, modifier: Modifier = Modifier) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val started = ep.getRealPosition() > 0
    val scaleState = androidx.compose.animation.core.animateFloatAsState(if (hovered) 1.03f else 1f, androidx.compose.animation.core.spring(dampingRatio = 0.7f, stiffness = 420f), label = "upNext")
    Row(
        modifier
            .graphicsLayer { val s = scaleState.value; scaleX = s; scaleY = s }
            .width(UpNextWidth)
            .clip(UpNextShape)
            .background(if (hovered) Color(0xE62C2C2E) else Color(0xCC1C1C1E), UpNextShape)
            .fluentClickable(source, true, UpNextShape, Role.Button) { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, ep)) }
            .padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(128.dp, 72.dp).clip(RoundedCornerShape(13.dp)).background(Color(0xFF15161A))) {
            RemoteImage(image, headers, null, Modifier.fillMaxSize(), ContentScale.Crop)
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (hovered) 1f else 0f }.background(Color(0x66000000)), contentAlignment = Alignment.Center) {
                Icon(Icons.Play, size = 18.dp, tint = Color.White)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            FText(if (started) "CONTINUE" else "UP NEXT", style = Fluent.type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, letterSpacing = 1.2.sp), color = Color(0x99FFFFFF), maxLines = 1)
            FText((if (ep.season != null) "S${ep.season} · " else "") + "E${ep.episode}", style = Fluent.type.bodyStrong, color = Color.White, maxLines = 1)
            ep.name?.takeIf { it.isNotBlank() }?.let { FText(it, style = Fluent.type.caption, color = Color(0xCCFFFFFF), maxLines = 1) }
            if (started) Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x40FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(ep.getWatchProgress().coerceIn(0f, 1f)).background(Color.White))
            }
        }
    }
}

/** A score with the name of who gave it: a star, the number, then the source in small letters */
@Composable
private fun ScoreMark(value: String, source: String?) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.StarFilled, size = 15.dp, tint = Color(0xFFFFC53D))
        FText(value, style = Fluent.type.bodyStrong, color = Color.White, maxLines = 1)
        if (!source.isNullOrBlank()) FText(source, style = Fluent.type.caption, color = Color(0x99FFFFFF), maxLines = 1)
    }
}

@Composable
private fun ActionRow(
    vm: ResultViewModel2,
    d: ResultData,
    routeApiName: String,
    watch: WatchType?,
    favorite: Boolean?,
    subscribed: Boolean?,
    playEpisode: ResultEpisode?,
    resumeText: String?,
    hasTrailer: Boolean,
    onWatchTrailer: () -> Unit,
    links: List<Pair<String, String>>,
    filmLike: Boolean = false,
) {
    val ctx = DesktopBootstrap.activity
    var bookmarkOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (playEpisode != null) {
            val label = when {
                playEpisode.tvType.isMovieType() || filmLike -> if (playEpisode.getRealPosition() > 0) "Resume" else "Play"
                else -> (if (playEpisode.getRealPosition() > 0) "Resume " else "Play ") + (if (playEpisode.season != null) "S${playEpisode.season} · " else "") + "E${playEpisode.episode}"
            }
            com.lagradost.desktop.ui.fluent.PillButton(label, Icons.Play, primary = true, onArt = true, onClick = { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, playEpisode)) }, height = 50.dp, modifier = Modifier.widthIn(min = 180.dp))
            // a film that was started: from the beginning instead (an episode has this in its ⋯ menu)
            if ((playEpisode.tvType.isMovieType() || filmLike) && playEpisode.getRealPosition() > 0) {
                com.lagradost.desktop.ui.fluent.PillButton("Start over", Icons.Previous, primary = false, onClick = {
                    com.lagradost.desktop.ui.screens.player.StartOver.request(playEpisode.id)
                    vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, playEpisode))
                }, height = 50.dp)
            }
            // only when Play really goes on from there: under 5 % watched it starts from the beginning and says "Play", and "22m remaining" beside it
            // contradicted the button
            resumeText?.takeIf { it.isNotBlank() && playEpisode.getRealPosition() > 0 }?.let { FText(it, color = Color(0xCCFFFFFF), style = Fluent.type.caption, maxLines = 2, modifier = Modifier.widthIn(max = 90.dp)) }
        }
        // the library: one round button, the list it is on is in its tooltip and menu
        Box {
            val saved = watch != null && watch != WatchType.NONE
            com.lagradost.desktop.ui.fluent.GlassCircleButton(if (saved) Icons.BookmarkFilled else Icons.Bookmark, if (saved) "In your library: ${watchLabel(watch)}" else "Add to library", { bookmarkOpen = true }, active = saved, size = 50.dp)
            if (bookmarkOpen) {
                MenuFlyout(
                    WatchType.entries.map { t -> MenuItem(ctx.getString(t.stringRes), checked = t == watch) { vm.updateWatchStatus(t, ctx) } },
                    onDismiss = { bookmarkOpen = false },
                )
            }
        }
        // new-episode notifications: in the ⋯ menu (fewer buttons beside Play; the menu says whether they are on)
        // download: one tap for the film or the episode Play opens (it was only in the ⋯ menu of an episode); its state and progress show on the button
        // (not for a live channel: it never ends, there is nothing to keep)
        playEpisode?.takeIf { it.tvType != TvType.Live }?.let { ep -> HeaderDownloadButton(vm, ep, if (ep.tvType.isMovieType()) "this film" else "E${ep.episode}") }
        Box {
            com.lagradost.desktop.ui.fluent.GlassCircleButton(Icons.More, "More", { moreOpen = true }, size = 50.dp)
            if (moreOpen) {
                val url = d.url
                MenuFlyout(
                    buildList {
                        // the links of what Play opens are fetched again (an episode has this in its right-click / three dots menu too)
                        playEpisode?.let { ep -> add(MenuItem("Reload sources", Icons.Refresh) { vm.handleAction(EpisodeClickEvent(ACTION_RELOAD_EPISODE, ep)) }) }
                        playEpisode?.takeIf { it.tvType != TvType.Live }?.let { ep -> add(MenuItem("Download from a source…", Icons.Download) { vm.handleAction(EpisodeClickEvent(com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_MIRROR, ep)) }) }
                        playEpisode?.let { ep -> add(MenuItem("Find torrents…", Icons.Download) { TorrentPicker.show(d.title, if (ep.tvType.isMovieType()) null else ep.episode, ep.poster, null, season = if (ep.tvType.isMovieType()) null else ep.season) }) }
                        favorite?.let { fav ->
                            add(MenuItem(if (fav) "Remove from favourites" else "Add to favourites", if (fav) Icons.FavoriteFilled else Icons.Favorite, checked = fav) {
                                vm.toggleFavoriteStatus(ctx) { new -> if (new != null) Toasts.show(if (new) "Added to favourites" else "Removed from favourites", false) }
                            })
                        }
                        subscribed?.let { sub ->
                            add(MenuItem("Notify me about new episodes", if (sub) Icons.Notification else Icons.Bell, checked = sub) {
                                vm.toggleSubscriptionStatus(ctx) { new -> if (new != null) Toasts.show(if (new) "You will be told about new episodes" else "Notifications turned off", false) }
                            })
                        }
                        if (url.startsWith("http")) add(MenuItem("Open in browser", Icons.OpenInNewWindow) { DesktopPlatform.openExternalBrowser(url) })
                        val shareApi = d.apiName.str()?.takeIf { it.isNotBlank() } ?: routeApiName.takeIf { it.isNotBlank() }
                        if (shareApi != null && url.isNotBlank()) {
                            add(MenuItem("Copy share link", Icons.Share) {
                                val shareUrl = com.lagradost.desktop.platform.ShareLinks.buildRedirectUrl(shareApi, url)
                                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(shareUrl), null)
                                Toasts.show("Share link copied", false)
                            })
                        }
                        add(MenuItem("Copy link", Icons.Copy) { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(url), null); Toasts.show("Link copied", false) })
                        add(MenuItem("Search for “${d.title}”", Icons.Search) { Navigator.search(d.title) })
                        if (com.lagradost.desktop.tmdb.Tmdb.enabled) add(MenuItem("Wrong details? Choose the right title…", Icons.Edit) {
                            showMatchDialog(d.title, d.yearText.str()?.take(4)?.toIntOrNull(), vm.movie.value != null)
                        })
                        links.forEach { (name, link) -> add(MenuItem("Open on $name", Icons.OpenInNewWindow) { DesktopPlatform.openExternalBrowser(link) }) }
                    },
                    onDismiss = { moreOpen = false },
                )
            }
        }
        // last in the row: TMDB's trailer is often found a few seconds after the page opened, and a button that appears before ⋯ pushed ⋯ (and
        // Download) aside under the pointer, so a click meant for ⋯ opened the Download menu
        if (hasTrailer) com.lagradost.desktop.ui.fluent.GlassCircleButton(Icons.Video, "Watch trailer", onWatchTrailer, size = 50.dp)
    }
}

private data class ExtractedTrailer(
    val links: List<com.lagradost.cloudstream3.utils.ExtractorLink>,
    val hasLocalizedAudio: Boolean = false,
    val hasOriginalAudio: Boolean = false,
)

/** Extracts playable trailer streams off-Main: library extractor (NewPipe) first, YouTubeStreams fallback with multi-audio selection. */
private suspend fun extractTrailerStreams(
    urls: List<String>,
    preferredAudioLang: String?,
    preferOriginal: Boolean,
): ExtractedTrailer = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    for (url in urls.take(4)) {
        val found = java.util.Collections.synchronizedList(ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>())
        kotlinx.coroutines.withTimeoutOrNull(12_000) { runCatching { com.lagradost.cloudstream3.utils.loadExtractor(url, null, {}, { found.add(it) }) } }
        var hasLocalizedAudio = false
        var hasOriginalAudio = false
        if (found.isEmpty() && com.lagradost.desktop.net.YouTubeStreams.isYouTube(url)) {
            val yt = kotlinx.coroutines.withTimeoutOrNull(12_000) {
                com.lagradost.desktop.net.YouTubeStreams.resolve(url, preferredAudioLang, preferOriginal)
            }
            if (yt != null && yt.links.isNotEmpty()) {
                found.addAll(yt.links)
                hasLocalizedAudio = yt.hasLocalizedAudio
                hasOriginalAudio = yt.hasOriginalAudio
            }
        }
        val links = synchronized(found) { found.toList() }
        if (links.isEmpty()) continue
        val fit = links.filter { it.quality in 1..1080 }.ifEmpty { links }
        val best = fit.sortedWith(compareByDescending<com.lagradost.cloudstream3.utils.ExtractorLink> { it.quality }.thenByDescending { it.name.contains("H264") }).take(6)
        return@withContext ExtractedTrailer(best, hasLocalizedAudio, hasOriginalAudio)
    }
    ExtractedTrailer(emptyList())
}

/**
 * The trailer in the app's own player. The localized/selected trailer address comes first, then original/fallbacks;
 * each is tried until one gives a picture. Only when none does, the first page opens in the browser.
 */
/** The trailer being looked for: a second click started a second search, and both opened a player */
@Volatile private var trailerJob: kotlinx.coroutines.Job? = null

private fun playTrailer(
    urls: List<String>,
    preferredAudioLang: String? = null,
    preferOriginal: Boolean = false,
) {
    if (trailerJob?.isActive == true) return
    // the page it was asked on: a search takes up to a minute, and its result took over whatever page the viewer had gone to meanwhile
    val from = Navigator.current
    Toasts.show("Loading the trailer…", false)
    trailerJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        val extracted = extractTrailerStreams(urls, preferredAudioLang, preferOriginal)
        val samePage = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { Navigator.current === from }
        if (!samePage) return@launch
        if (extracted.links.isNotEmpty()) {
            Navigator.go(Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(extracted.links, emptyList()), 0, null))
            return@launch
        }
        urls.firstOrNull()?.let { DesktopPlatform.openExternalBrowser(it) }
    }
}

/**
 * Returns the extension's raw title subtitle when a logo replaces the text title or the card's raw title differs from the cleaned page title.
 * When [showRawTitles] is enabled, the prominent heading already renders [pageTitle] as text, so only a distinct [routeName] is shown beneath it.
 */
internal fun rawSiteTitleSubtitle(
    routeName: String?,
    pageTitle: String?,
    logoUrl: String?,
    showRawTitles: Boolean = false,
): String? {
    val card = routeName?.trim().orEmpty()
    val page = pageTitle?.trim().orEmpty()
    return when {
        card.isNotEmpty() && !card.equals(page, ignoreCase = true) -> card
        !showRawTitles && !logoUrl.isNullOrBlank() && page.isNotEmpty() -> page
        else -> null
    }
}

private fun watchLabel(w: WatchType?): String =
    if (w == null || w == WatchType.NONE) "Add to library" else DesktopBootstrap.activity.getString(w.stringRes)

// -------------------------------------------------------------------------------------------

/** Enlarged more than this to cover the artwork, an extension's wide picture is soft: TMDB's is shown instead when there is one */
private const val SOFT_BACKDROP_SCALE = 1.8f

/**
 * The headers an episode still is fetched with: the show's own (Referer, cookies) when the still comes from the same host as the show's poster.
 * Stills were fetched without any, and a site whose images need its Referer gave a grid of empty cards under a poster that loaded. Another
 * host (TMDB stills) does not get the site's headers.
 */
private fun stillHeaders(still: String?, poster: String?, headers: Map<String, String>?): Map<String, String>? {
    if (headers.isNullOrEmpty() || still == null || poster == null) return null
    fun host(u: String) = runCatching { java.net.URI(u.trim()).host?.lowercase() }.getOrNull()
    val h = host(still) ?: return null
    return headers.takeIf { h == host(poster) }
}

/** One episode: a 16:9 still with its number, progress and a play disc on hover; title, length and synopsis under it */
@Composable
private fun EpisodeCard(vm: ResultViewModel2, ep: ResultEpisode, fallback: String?, fallbackHeaders: Map<String, String>?, spoiler: Boolean = false, pack: Boolean = false) {
    val c = Fluent.colors
    // an episode ahead of the viewer is covered until the eye on it is clicked
    var uncovered by remember(ep.id) { mutableStateOf(false) }
    val covered = spoiler && !uncovered && !pack
    // a season pack (see isSeasonPack): its file name, quality and size instead of a still; a click shows its links, it is no film to play
    val packInfo = remember(pack, ep.name) { if (pack) packParts(ep.name.orEmpty()) else null }
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredWhenStillAsState()
    val liftState = androidx.compose.animation.core.animateFloatAsState(if (hovered && com.lagradost.desktop.ui.fluent.Appearance.hoverZoomOn) 1.03f else 1f, com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(220), label = "epLift")
    val glowState = androidx.compose.animation.core.animateFloatAsState(if (hovered) 1f else 0f, com.lagradost.desktop.ui.fluent.FluentMotion.tweenIn(200), label = "epGlow")
    val showGlow by remember { derivedStateOf { glowState.value > 0.01f } }
    val shape = RoundedCornerShape(FluentShapes.card)
    val progress = if (ep.duration > 0) (ep.position.toFloat() / ep.duration).coerceIn(0f, 1f) else 0f
    val watched = ep.videoWatchState == com.lagradost.cloudstream3.ui.result.VideoWatchState.Watched || progress > 0.95f
    val baseMenu: () -> List<MenuEntry> = if (pack) ({
        listOf(
            MenuItem("Show links…", Icons.Link) { vm.handleAction(EpisodeClickEvent(ACTION_SHOW_OPTIONS, ep)) },
            MenuItem("Reload sources", Icons.Refresh) { vm.handleAction(EpisodeClickEvent(ACTION_RELOAD_EPISODE, ep)) },
            MenuSeparator,
            MenuItem("Download", Icons.Download) { vm.handleAction(EpisodeClickEvent(ACTION_DOWNLOAD_EPISODE, ep)) },
            MenuItem("Download from a source…", Icons.Link) { vm.handleAction(EpisodeClickEvent(com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_MIRROR, ep)) },
        )
    }) else ({
        listOf(
            MenuItem("Play", Icons.Play) { vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, ep)) },
            MenuItem("Start from beginning", Icons.Previous) {
                com.lagradost.desktop.ui.screens.player.StartOver.request(ep.id)
                vm.handleAction(EpisodeClickEvent(ACTION_CLICK_DEFAULT, ep))
            },
            MenuItem("Choose how to play…", Icons.Settings) { vm.handleAction(EpisodeClickEvent(ACTION_SHOW_OPTIONS, ep)) },
            MenuItem("Find torrents…", Icons.Download) { TorrentPicker.show(ep.headerName, ep.episode, ep.poster ?: fallback, fallbackHeaders, season = ep.season) },
            MenuSeparator,
            MenuItem(if (watched) "Mark as unwatched" else "Mark as watched", Icons.Check) { vm.handleAction(EpisodeClickEvent(ACTION_MARK_AS_WATCHED, ep)) },
            MenuItem("Mark all up to here as watched", Icons.Accept) { vm.handleAction(EpisodeClickEvent(ACTION_MARK_WATCHED_UP_TO_THIS_EPISODE, ep)) },
            MenuItem("Reload sources", Icons.Refresh) { vm.handleAction(EpisodeClickEvent(ACTION_RELOAD_EPISODE, ep)) },
            MenuSeparator,
            MenuItem("Download", Icons.Download) { vm.handleAction(EpisodeClickEvent(ACTION_DOWNLOAD_EPISODE, ep)) },
            MenuItem("Download from a source…", Icons.Link) { vm.handleAction(EpisodeClickEvent(com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_MIRROR, ep)) },
        )
    })
    // an episode ahead of the viewer can be shown and hidden again from its menu (right click or the three dots)
    val menu: () -> List<MenuEntry> = {
        val items = baseMenu()
        if (!spoiler) items else buildList {
            addAll(items.take(3))
            add(MenuItem(if (uncovered) "Hide spoiler" else "Show spoiler", if (uncovered) Icons.Hide else Icons.Eye) { uncovered = !uncovered })
            addAll(items.drop(3))
        }
    }
    ContextMenuArea(menu) {
        Column(Modifier.fillMaxWidth().fluentClickable(source, true, shape, Role.Button) { vm.handleAction(EpisodeClickEvent(if (pack) ACTION_SHOW_OPTIONS else ACTION_CLICK_DEFAULT, ep)) }) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                    .graphicsLayer {
                        val s = liftState.value
                        scaleX = s
                        scaleY = s
                    }
                    .clip(shape).background(c.card),
            ) {
                val epStillHeaders = remember(ep.poster, fallback, fallbackHeaders) { stillHeaders(ep.poster, fallback, fallbackHeaders) }
                if (pack) {
                    // an archive, not a picture: the folder, and what it is (quality, size) in big letters
                    Column(Modifier.align(Alignment.Center).padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Folder, size = 36.dp, tint = c.accentText)
                        FText(packInfo?.second.orEmpty().joinToString("  ·  "), style = Fluent.type.bodyStrong, color = c.text, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                } else if (ep.poster.isNullOrBlank()) {
                    // no still: the show's artwork, soft, under a big episode number
                    com.lagradost.desktop.ui.components.SoftImage(fallback, fallbackHeaders, Modifier.matchParentSize().graphicsLayer { scaleX = 1.3f; scaleY = 1.3f }, alpha = 0.9f)
                    Box(Modifier.matchParentSize().background(Color(0x59000000)))
                    FText(ep.episode.toString(), Modifier.align(Alignment.Center), style = Fluent.type.display.copy(fontSize = 56.sp, lineHeight = 60.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Black), color = Color(0xCCFFFFFF), maxLines = 1)
                } else if (covered) {
                    // the still of an episode you have not reached, as a soft smear (decoded tiny and stretched: a real blur filter on every covered card is redrawn on each frame)
                    com.lagradost.desktop.ui.components.SoftImage(ep.poster, epStillHeaders, Modifier.fillMaxSize(), tiny = true)
                } else RemoteImage(ep.poster, epStillHeaders, ep.name, Modifier.fillMaxSize(), ContentScale.Crop)
                if (covered) {
                    Box(Modifier.matchParentSize().background(Color(0x66000000)))
                    Row(
                        Modifier.align(Alignment.Center).clip(RoundedCornerShape(50)).background(Color(0x99000000))
                            .fluentClickable(rememberInteraction(), true, RoundedCornerShape(50), Role.Button) { uncovered = true }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Eye, size = 14.dp, tint = Color.White)
                        FText("Spoiler · show", style = Fluent.type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = Color.White, maxLines = 1, softWrap = false)
                    }
                }
                Box(Modifier.align(Alignment.TopStart).padding(10.dp).background(Color(0xB3000000), RoundedCornerShape(50)).padding(horizontal = 9.dp, vertical = 2.dp)) {
                    val badge = if (pack) (if (ep.season != null) "S${ep.season} · pack" else "Pack") else if (ep.season != null) "S${ep.season} · E${ep.episode}" else "E${ep.episode}"
                    FText(badge, style = Fluent.type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = Color.White, maxLines = 1, softWrap = false)
                }
                if (watched) Box(Modifier.align(Alignment.TopEnd).padding(10.dp).size(24.dp).background(c.success, CircleShape), contentAlignment = Alignment.Center) { Icon(Icons.Check, size = 12.dp, tint = Color.Black) }
                if (showGlow && !covered) Box(Modifier.matchParentSize().graphicsLayer { alpha = glowState.value }.background(Color(0x4D000000)), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(48.dp).background(Color(0x33FFFFFF), CircleShape).hairBorder(Color(0x66FFFFFF), CircleShape), contentAlignment = Alignment.Center) { Icon(if (pack) Icons.Link else Icons.Play, size = 18.dp, tint = Color.White) }
                }
                ep.runTime?.takeIf { it > 0 && !pack }?.let { rt ->
                    Box(Modifier.align(Alignment.BottomEnd).padding(10.dp).background(Color(0xB3000000), RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 1.dp)) {
                        FText("$rt min", style = Fluent.type.caption, color = Color.White, maxLines = 1, softWrap = false)
                    }
                }
                if (progress > 0f) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x40FFFFFF))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(Color.White))
                }
            }
            Box(Modifier.height(10.dp))
            // the whole title (up to three lines, the rest in a tooltip), with the rating and filler mark under it and the menu beside it
            val title = if (packInfo != null) packInfo.first else if (covered && com.lagradost.desktop.ui.fluent.Appearance.hideSpoilerTitles) "Episode ${ep.episode}" else ep.name?.takeIf { it.isNotBlank() } ?: "Episode ${ep.episode}"
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f)) {
                    com.lagradost.desktop.ui.fluent.Tooltip(title) {
                        FText(title, Modifier.fillMaxWidth(), style = Fluent.type.bodyStrong.copy(fontSize = 15.sp, lineHeight = 20.sp), maxLines = 3)
                    }
                    if (ep.isFiller == true || ep.score != null) Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (ep.isFiller == true) Badge("Filler")
                        ep.score.shown()?.let { FText("★ " + it.toString(10, 1, removeTrailingZeros = false), style = Fluent.type.caption, color = c.textTertiary, maxLines = 1) }
                    }
                }
                // the download of this episode, in sight (it was only in the menu beside it)
                EpisodeDownloadButton(vm, ep, if (ep.season != null) "S${ep.season} · E${ep.episode}" else "E${ep.episode}")
                Box {
                    var open by remember { mutableStateOf(false) }
                    com.lagradost.desktop.ui.fluent.IconButton(Icons.More, { open = true }, tooltip = "More", size = 28.dp, iconSize = 14.dp)
                    if (open) MenuFlyout(menu(), onDismiss = { open = false })
                }
            }
            // an episode not reached yet (spoilers hidden) shows no line at all: "Description hidden to avoid spoilers" under every card of the grid was noise
            if (!covered) ep.description?.takeIf { it.isNotBlank() }?.let { rawDesc ->
                val desc = remember(rawDesc) { stripHtml(rawDesc) }
                FText(desc, style = Fluent.type.caption.copy(lineHeight = 18.sp), color = c.textSecondary, maxLines = 2, modifier = Modifier.padding(top = 3.dp))
            }
        }
    }
}

// -------------------------------------------------------------------------------------------

/**
 * The title on the services the user is signed in to (AniList, MyAnimeList, Simkl): list status, score and watched episodes, saved to
 * all of them with "Save". Only there when the title is known to such a service (its page gave the id, or its address maps to one).
 */
@Composable
private fun TrackerCard(sync: SyncViewModel) {
    val c = Fluent.colors
    val ctx = DesktopBootstrap.activity
    // the model changes the status object in place and posts the same object again: a plain observeAsState would see "no change"
    var version by remember(sync) { mutableStateOf(0) }
    // what the services last said (status, score, episodes): the changes made here differ from it until "Save". The model edits its answer in
    // place, so the values are copied when an answer arrives (the first one, and each one after a load or a save)
    var saved by remember(sync) { mutableStateOf<Triple<Any?, Int?, Int?>?>(null) }
    var answerComing by remember(sync) { mutableStateOf(true) }
    DisposableEffect(sync) {
        val answers =androidx.lifecycle.Observer<Any?> { value ->
            when (value) {
                is Resource.Loading -> answerComing = true
                is Resource.Success<*> -> if (answerComing) {
                    answerComing = false
                    (value.value as? com.lagradost.cloudstream3.syncproviders.SyncAPI.AbstractSyncStatus)?.let { saved = Triple(it.status, it.score?.toInt(10), it.watchedEpisodes) }
                }
                else -> {}
            }
        }
        sync.userData.observeForever(answers)
        onDispose { sync.userData.removeObserver(answers) }
    }
    DisposableEffect(sync) {
        val bump = androidx.lifecycle.Observer<Any?> { version++ }
        sync.userData.observeForever(bump)
        sync.synced.observeForever(bump)
        sync.metadata.observeForever(bump)
        onDispose {
            sync.userData.removeObserver(bump)
            sync.synced.removeObserver(bump)
            sync.metadata.removeObserver(bump)
        }
    }
    @Suppress("UNUSED_EXPRESSION") version
    val names = sync.synced.value.orEmpty().filter { it.isSynced && it.hasAccount }.map { it.name }
    if (names.isEmpty()) return
    // a service that says it is down (AniList was switched off for days in October 2026): its words, and no "Save" that would only fail
    val down = names.mapNotNull { n -> com.lagradost.desktop.net.ServiceOutage.notes[n]?.message }
    val user = sync.userData.value
    val status = (user as? Resource.Success)?.value
    val total = status?.maxEpisodes ?: (sync.metadata.value as? Resource.Success)?.value?.totalEpisodes
    // changed here and not sent yet: "Save" is the thing to press; otherwise the services already have what is shown
    val unsaved = status != null && saved != null && saved != Triple(status.status, status.score?.toInt(10), status.watchedEpisodes)

    val controls: @Composable () -> Unit = {
        when {
            user is Resource.Loading -> ProgressRing(size = 22.dp, strokeWidth = 2.dp)
            status != null -> {
                val kinds = com.lagradost.cloudstream3.ui.SyncWatchType.entries
                ComboBox(kinds, status.status, { ctx.getString(it.stringRes) }, { sync.setStatus(it.internalId) }, icon = Icons.Bookmark, minWidth = 150.dp, height = 36.dp)
                ComboBox((0..10).toList(), status.score?.toInt(10) ?: 0, { if (it == 0) "No score" else "$it / 10" }, { sync.setScore(if (it == 0) null else com.lagradost.cloudstream3.Score.from(it, 10)) }, icon = Icons.Star, minWidth = 120.dp, height = 36.dp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(Icons.ChevronLeftSmall, { sync.setEpisodesDelta(-1) }, tooltip = "One episode less", size = 32.dp, iconSize = 12.dp)
                    FText("${status.watchedEpisodes ?: 0}${total?.let { " / $it" } ?: ""} ep", Modifier.padding(horizontal = 6.dp), maxLines = 1, softWrap = false)
                    IconButton(Icons.ChevronRightSmall, { sync.setEpisodesDelta(1) }, tooltip = "One episode more", size = 32.dp, iconSize = 12.dp)
                }
                // the same width either way (the row does not jump): the white button only while there is something to send
                Button(
                    if (unsaved) "Save" else "Saved", { sync.publishUserData() }, Modifier.widthIn(min = 76.dp),
                    kind = if (unsaved) ButtonKind.Accent else ButtonKind.Standard, enabled = unsaved && down.size < names.size, height = 36.dp,
                )
            }
            // a service that is down could not be asked: "not found" would read as "not on your list"
            down.isNotEmpty() -> {}
            else -> FText("Not found on these services", style = Fluent.type.caption, color = c.textTertiary)
        }
    }

    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = gutter).padding(top = 4.dp, bottom = 22.dp)) {
        if (maxWidth >= 760.dp) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    FText("Tracking on ${names.joinToString(" · ")}", style = Fluent.type.bodyStrong, color = c.textSecondary, maxLines = 1)
                    val firstDown = down.firstOrNull()
                    if (firstDown != null) {
                        FText(com.lagradost.desktop.i18n.Tr.t(firstDown) + " " + com.lagradost.desktop.i18n.Tr.t("Changes are not saved until it answers."), style = Fluent.type.caption, color = c.caution, maxLines = 2)
                    } else if (unsaved) {
                        FText("Changed here, not saved yet", style = Fluent.type.caption, color = c.caution, maxLines = 1)
                    }
                }
                controls()
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.fillMaxWidth()) {
                    FText("Tracking on ${names.joinToString(" · ")}", style = Fluent.type.bodyStrong, color = c.textSecondary, maxLines = 1)
                    val firstDown = down.firstOrNull()
                    if (firstDown != null) {
                        FText(com.lagradost.desktop.i18n.Tr.t(firstDown) + " " + com.lagradost.desktop.i18n.Tr.t("Changes are not saved until it answers."), style = Fluent.type.caption, color = c.caution, maxLines = 2)
                    } else if (unsaved) {
                        FText("Changed here, not saved yet", style = Fluent.type.caption, color = c.caution, maxLines = 1)
                    }
                }
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) { controls() }
            }
        }
    }
}
