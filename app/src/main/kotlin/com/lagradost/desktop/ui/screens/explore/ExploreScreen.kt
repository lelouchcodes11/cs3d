package com.lagradost.desktop.ui.screens.explore

import com.lagradost.desktop.ui.fluent.shown
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.preference.PreferenceManager
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.tmdb.Tmdb
import com.lagradost.desktop.tmdb.TmdbCard
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.ArtChip
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.ChevronButton
import com.lagradost.desktop.ui.fluent.ComboBox
import com.lagradost.desktop.ui.fluent.MotionCurves
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.artScrim
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.PillButton
import com.lagradost.desktop.ui.fluent.PillTabs
import com.lagradost.desktop.ui.fluent.PosterCard
import com.lagradost.desktop.ui.fluent.PosterSkeletonRow
import com.lagradost.desktop.ui.fluent.RankedPoster
import com.lagradost.desktop.ui.fluent.RichSectionHeader
import com.lagradost.desktop.ui.fluent.Shelf
import com.lagradost.desktop.ui.fluent.typeLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val gutter = 36.dp

/** What the viewer chose on the Explore part of the Search page: films, series or anime, a genre, a streaming service */
class ExploreFilters {
    var kind by mutableStateOf(ExploreKind.Movies)
    var genre by mutableStateOf<String?>(null)
    var service by mutableStateOf<String?>(null)

    private val prefs get() = runCatching { PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context) }.getOrNull()

    private var compactChoice by mutableStateOf(
        prefs?.getString("desktop_explore_compact", null)?.toBooleanStrictOrNull(),
    )
    val compact: Boolean get() = compactChoice ?: Appearance.light
    internal var collection by mutableStateOf<String?>(null)
    internal var sort by mutableStateOf(ExploreSort.Default)
    internal var filtersOpen by mutableStateOf(false)

    fun toggleCompact() {
        compactChoice = !compact
        prefs?.edit()?.putString("desktop_explore_compact", compactChoice.toString())?.apply()
    }

    /** What the world watches, or what is made in the viewer's country; remembered between runs */
    var scope by mutableStateOf(
        runCatching { ExploreScope.valueOf(prefs?.getString("desktop_explore_scope", null) ?: "") }.getOrDefault(ExploreScope.Global),
    )
        private set

    /** The language of local titles (null: any), remembered between runs */
    var language by mutableStateOf<String?>(runCatching { prefs?.getString("desktop_explore_language", null)?.takeIf { it.isNotBlank() } }.getOrNull())
        private set

    fun chooseScope(value: ExploreScope) {
        scope = value
        runCatching { prefs?.edit()?.putString("desktop_explore_scope", value.name)?.apply() }
    }

    fun chooseLanguage(code: String?) {
        language = code
        runCatching { prefs?.edit()?.putString("desktop_explore_language", code ?: "")?.apply() }
    }

    val local: Boolean get() = scope == ExploreScope.Local && kind != ExploreKind.Anime

    /** The language the lists use: only one of the viewer's country counts */
    val activeLanguage: String? get() = if (local) language?.takeIf { it in ExploreClient.languages(Tmdb.region) } else null
}

/**
 * Explore lives under the search box: trending, in cinemas, top rated, by genre and by streaming service, with a rotating banner.
 * The lists are items of the page's own LazyColumn; a poster opens a search for it in the installed extensions.
 */
internal fun LazyListScope.exploreSections(f: ExploreFilters, rows: List<ExploreRow>, cardWidth: Dp, compactPage: CompactPage?) {
    item(key = "explore-title", contentType = "explore-title") {
        Column(Modifier.padding(horizontal = gutter).padding(bottom = 16.dp)) {
            if (!Tmdb.enabled) {
                FText("TMDB is switched off (Settings > Appearance > Title information): most film and series lists are empty",
                    Modifier.padding(bottom = 8.dp), style = Fluent.type.caption, color = Fluent.colors.textSecondary)
            }
            val kindLabels = remember { ExploreKind.entries.map { it.label } }
            val filtered = f.local || f.genre != null || f.service != null
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                PillTabs(kindLabels, f.kind.ordinal, { f.kind = ExploreKind.entries[it]; f.genre = null; f.service = null })
                Button("Filter", { f.filtersOpen = !f.filtersOpen }, icon = if (f.filtersOpen) Icons.ChevronUp else Icons.Filter,
                    kind = if (f.filtersOpen || filtered) ButtonKind.Standard else ButtonKind.Subtle, height = 36.dp)
                Button(if (f.compact) "Gallery" else "Compact", f::toggleCompact, kind = ButtonKind.Subtle,
                    icon = if (f.compact) Icons.Grid else Icons.List, height = 36.dp)
            }
            if (f.filtersOpen) FlowRow(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (f.kind != ExploreKind.Anime) {
                    val scopeLabels = remember(Tmdb.region) { listOf("Global", "Local · " + ExploreClient.countryName(Tmdb.region)) }
                    PillTabs(scopeLabels, f.scope.ordinal, { f.chooseScope(ExploreScope.entries[it]) })
                }
                val genres = remember(f.kind) { ExploreClient.genres(f.kind) }
                FilterBox("Genre", "All genres", genres, f.genre, { f.genre = it }, Icons.Filter)
                if (ExploreClient.hasServices(f.kind)) FilterBox("Streaming on", "Any service", remember { Tmdb.services.keys.toList() }, f.service, { f.service = it }, Icons.Tv)
                val languages = remember(f.local, Tmdb.region) { if (f.local) ExploreClient.languages(Tmdb.region) else emptyMap() }
                val languageLabels = remember(languages) { languages.values.toList() }
                if (languages.isNotEmpty()) FilterBox("Language", "Any language", languageLabels, f.activeLanguage?.let { languages[it] }, { name -> f.chooseLanguage(languages.entries.firstOrNull { it.value == name }?.key) }, Icons.Language)
                if (f.genre != null || f.service != null) {
                    Button("Clear filters", { f.genre = null; f.service = null }, kind = ButtonKind.Subtle, icon = Icons.Close, height = 32.dp)
                }
            } else if (filtered) {
                val region = if (f.local) ExploreClient.countryName(Tmdb.region) else null
                val language = f.activeLanguage?.let { ExploreClient.languages(Tmdb.region)[it] }
                val summary = listOfNotNull(region, language, f.genre, f.service).joinToString("  ·  ") { com.lagradost.desktop.i18n.Tr.t(it) }
                FText(summary, Modifier.padding(start = 4.dp, top = 8.dp), color = Fluent.colors.textSecondary, maxLines = 2, translate = false)
            }
        }
    }
    if (compactPage != null) {
        compactCollection(f, rows, compactPage)
    } else {
        if (f.kind != ExploreKind.Anime && f.genre == null && f.service == null) item(key = "hero-${f.kind}/${f.local}/${f.activeLanguage}", contentType = "hero") { ExploreHero(rows.first()) }
        rows.forEach { row ->
            item(key = "${f.kind.name}/${f.local}/${f.activeLanguage}/${f.genre}/${f.service}/${row.title}", contentType = if (row.ranked) "ranked-shelf" else "shelf") { ExploreShelf(row, cardWidth) }
        }
    }
    item(key = "credit", contentType = "credit") {
        FText(
            "Catalogs from TMDB, AniList and Cinemeta. This product uses the TMDB API but is not endorsed or certified by TMDB.",
            color = Fluent.colors.textSecondary, style = Fluent.type.caption, modifier = Modifier.padding(horizontal = gutter, vertical = 8.dp),
        )
    }
}

/**
 * What Home shows under its notice when the extension it uses cannot be reached or has nothing: what is trending (TMDB's films and series, AniList's
 * anime), each title opening a search for it in the installed extensions. Home is never an empty page with an error on it.
 */
// made once: new row objects at every rebuild of the list sent every shelf back to grey cards and loaded it again (the rows are the keys of their loads)
private val discoverRows by lazy { Triple(ExploreClient.rows(ExploreKind.Movies, null, null), ExploreClient.rows(ExploreKind.Series, null, null), ExploreClient.rows(ExploreKind.Anime, null, null)) }

fun LazyListScope.discoverSections(cardWidth: Dp, showHero: Boolean) {
    val (movies, series, anime) = discoverRows
    if (showHero) item(key = "discover-hero", contentType = "hero") { ExploreHero(movies.first()) }
    item(key = "discover-movies", contentType = "shelf") { ExploreShelf(movies.first(), cardWidth) }
    item(key = "discover-anime", contentType = "shelf") { ExploreShelf(anime.first(), cardWidth) }
    item(key = "discover-series", contentType = "shelf") { ExploreShelf(series.first(), cardWidth) }
    item(key = "discover-popular", contentType = "shelf") { ExploreShelf(movies[1], cardWidth) }
}

internal var EXPLORE_HERO_MS = 8_000L
internal const val EXPLORE_HERO_IDLE_POLL_MS = 1_000L
internal var exploreHeroShownSince = System.currentTimeMillis()

/** Cached rows render immediately without launching a coroutine. A new row gets its own loading state. */
@Composable
internal fun rememberExploreCards(row: ExploreRow, attempt: Int = 0): List<TmdbCard>? {
    val cached = remember(row, attempt) { if (attempt == 0) row.peekCached() else null }
    if (cached != null) return cached
    return androidx.compose.runtime.key(row, attempt) {
        produceState<List<TmdbCard>?>(null) {
            value = try {
                withContext(Dispatchers.IO) { row.load() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }.value
    }
}

/** The first five of the first list, large, rotating: backdrop, title, score and a button to look for it */
@Composable
internal fun ExploreHero(first: ExploreRow) {
    val cards = rememberExploreCards(first) ?: return
    val items = remember(cards) { cards.asSequence().filter { it.backdrop != null }.take(5).toList() }
    if (items.isEmpty()) return
    var index by remember(items) { mutableStateOf(0) }
    val source = rememberInteraction()
    val hovering by source.collectIsHoveredAsState()
    val policy = com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current
    val autoRotate = policy.heroAutoRotateActive
    val snapHero = policy.imageCrossfadeMs == 0
    // it turns by itself, and waits while the pointer is on it, the window is inactive, reduced-motion/low-end/software-renderer is active, or the user is idle
    LaunchedEffect(items, hovering, autoRotate) {
        if (items.size <= 1 || hovering || !autoRotate) return@LaunchedEffect
        while (true) {
            delay(EXPLORE_HERO_MS)
            while (policy.isUserIdle(exploreHeroShownSince)) {
                delay(EXPLORE_HERO_IDLE_POLL_MS)
            }
            index = (index + 1) % items.size
        }
    }
    val shape = com.lagradost.desktop.ui.fluent.FluentShapes.cardShape
    val artScrim = Fluent.colors.artScrim
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val hScrim = remember(artScrim, rtl) {
        if (rtl) Brush.horizontalGradient(0f to artScrim.copy(alpha = 0.1f), 0.5f to artScrim.copy(alpha = 0.6f), 1f to artScrim.copy(alpha = 0.95f))
        else Brush.horizontalGradient(0f to artScrim.copy(alpha = 0.95f), 0.5f to artScrim.copy(alpha = 0.6f), 1f to artScrim.copy(alpha = 0.1f))
    }
    val vScrim = remember(artScrim) { Brush.verticalGradient(0.6f to Color.Transparent, 1f to artScrim.copy(alpha = 0.6f)) }
    Box(Modifier.fillMaxWidth().padding(horizontal = gutter).padding(bottom = 30.dp).height(340.dp).clip(shape).hoverable(source)) {
        Crossfade(
            items[index],
            animationSpec = if (snapHero) androidx.compose.animation.core.snap() else androidx.compose.animation.core.tween(FluentMotion.ms(800), easing = MotionCurves.easing),
            label = "exploreHero",
        ) { item ->
            Box(Modifier.fillMaxSize()) {
                RemoteImage(item.backdrop, null, null, Modifier.fillMaxSize(), ContentScale.Crop)
                Box(Modifier.fillMaxSize().background(hScrim))
                Box(Modifier.fillMaxSize().background(vScrim))
                Column(Modifier.align(Alignment.BottomStart).padding(28.dp).widthIn(max = 620.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        typeLabel(item.type)?.let { ArtChip(it, accent = true) }
                        item.year?.let { ArtChip(it.toString()) }
                        item.score.shown()?.let { ArtChip("★ " + it.toString(10, 1, removeTrailingZeros = false)) }
                    }
                    FText(item.name, style = Fluent.type.titleLarge.copy(fontSize = 38.sp, lineHeight = 44.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Black), color = Color.White, maxLines = 2)
                    item.overview?.let { FText(it, color = Color(0xD9FFFFFF), maxLines = 2) }
                    Box(Modifier.height(2.dp))
                    PillButton("Find to watch", Icons.Search, primary = true, onArt = true, onClick = { Navigator.search(item.name) }, height = 44.dp)
                }
            }
        }
        if (hovering && items.size > 1) {
            // a pair in the top corner: at the middle of the sides the left one sat on the first letter of the title
            Row(Modifier.align(Alignment.TopEnd).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChevronButton(Icons.ChevronLeft, Modifier) { index = (index - 1 + items.size) % items.size }
                ChevronButton(Icons.ChevronRight, Modifier) { index = (index + 1) % items.size }
            }
        }
        ExploreHeroDots(items.size, index, Modifier.align(Alignment.BottomEnd).padding(24.dp)) { index = it }
    }
}

private val ExploreHeroDotShape = RoundedCornerShape(2.dp)

@Composable
private fun ExploreHeroDots(count: Int, index: Int, modifier: Modifier, onSelect: (Int) -> Unit) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (i in 0 until count) {
            val active = i == index
            val dotWidthState = androidx.compose.animation.core.animateDpAsState(if (active) 22.dp else 8.dp, androidx.compose.animation.core.spring(0.8f, 420f), label = "heroDot")
            Box(
                Modifier
                    .layout { measurable, constraints ->
                        val w = dotWidthState.value.roundToPx()
                        val h = 4.dp.roundToPx()
                        val placeable = measurable.measure(constraints.copy(minWidth = w, maxWidth = w, minHeight = h, maxHeight = h))
                        layout(w, h) { placeable.place(0, 0) }
                    }
                    .clip(ExploreHeroDotShape)
                    .background(if (active) Color.White else Color(0x55FFFFFF))
                    .clickable(remember { MutableInteractionSource() }, null) { onSelect(i) },
            )
        }
    }
}

private const val ALL = "__all__"

/** A drop-down filter of the Explore bar: the first entry clears it */
@Composable
private fun FilterBox(title: String, all: String, items: List<String>, selected: String?, onSelect: (String?) -> Unit, icon: String) {
    val options = remember(items) { listOf(ALL) + items }
    com.lagradost.desktop.ui.fluent.Tooltip(title) {
        // Let long translations size the control before the row wraps.
        ComboBox(options, selected ?: ALL, { if (it == ALL) all else it }, { onSelect(it.takeIf { v -> v != ALL }) }, Modifier.width(androidx.compose.foundation.layout.IntrinsicSize.Max), icon = icon, minWidth = 150.dp, height = 36.dp)
    }
}

@Composable
internal fun ExploreShelf(row: ExploreRow, cardWidth: Dp) {
    var attempt by remember(row) { mutableStateOf(0) }
    val cards = rememberExploreCards(row, attempt)
    // "See all": the whole list in a grid, its next pages asked for as it is scrolled to the end (a shelf shows the first 20, a top 10 only ten)
    val seeAll: (() -> Unit)? = cards?.takeIf { it.isNotEmpty() }?.let { first -> { openCollection(row, first) } }
    Column(Modifier.padding(bottom = Appearance.space(30.dp))) {
        RichSectionHeader(row.title, Modifier.padding(horizontal = gutter), onSeeAll = seeAll)
        Box(Modifier.height(12.dp))
        val list = cards
        when {
            list == null -> PosterSkeletonRow(cardWidth, Modifier.padding(horizontal = gutter))
            list.isEmpty() -> Row(Modifier.fillMaxWidth().padding(horizontal = gutter), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // with no internet every row said "Nothing to show here, or the list could not be loaded": it says what it is, and the row
                // loads again by itself when the connection is back (the check is shared and reused for a few seconds, not one per row)
                com.lagradost.desktop.net.Online.Watch { attempt++ }
                FText(
                    if (com.lagradost.desktop.net.Online.offline) com.lagradost.desktop.net.Online.TITLE + ": the list loads when the connection is back."
                    else "Nothing to show here, or the list could not be loaded.",
                    Modifier.weight(1f, fill = false),
                    color = Fluent.colors.textSecondary,
                )
                Button("Try again", { attempt++ }, kind = ButtonKind.Standard, icon = Icons.Refresh, height = 32.dp)
            }
            row.ranked && !Appearance.light -> {
                val shown = remember(list) { list.take(10).withIndex().toList() }
                Shelf(shown, cardWidth, gutter = gutter, spacing = 6.dp, key = { it.value.url }) { (rankIdx, card) ->
                    RankedPoster(rankIdx + 1, cardWidth) { PosterCard(card, { Navigator.search(card.name) }, null) }
                }
            }
            else -> Shelf(list, cardWidth, gutter = gutter, spacing = 14.dp, key = { it.url }) { card ->
                PosterCard(
                    card, { Navigator.search(card.name) }, cardWidth,
                    subtitle = listOfNotNull(card.year?.toString(), card.genres.firstOrNull()).joinToString(" · ").ifBlank { null },
                    menu = { listOf(MenuItem("Search extensions", Icons.Search) { Navigator.search(card.name) }) },
                )
            }
        }
    }
}

internal fun openCollection(row: ExploreRow, first: List<TmdbCard>, sort: ExploreSort = ExploreSort.Default) {
    var page = 1
    val all = first.toMutableList()
    val seen = first.mapTo(HashSet()) { it.url }
    Navigator.go(com.lagradost.desktop.core.Route.Section(row.title, first) {
        val next = withContext(Dispatchers.IO) { row.loadPage(page + 1) }
        if (next.isNotEmpty()) {
            page++
            all += next.filter { seen.add(it.url) }
        }
        sort.applyTo(all.toList()) to (next.isNotEmpty() && page < 25)
    })
}
