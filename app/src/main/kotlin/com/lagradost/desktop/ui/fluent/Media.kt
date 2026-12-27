package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.animation.core.animateDecay
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.ui.components.RemoteImage
import kotlinx.coroutines.launch

/** Shimmering placeholder while content loads */
@Composable
fun Modifier.shimmer(): Modifier {
    val dark = Fluent.colors.dark
    val phase = shimmerPhase()
    return drawBehind { drawRect(shimmerColor(dark, phase.value)) }
}

private fun shimmerColor(dark: Boolean, phase: Float): Color {
    val breath = 0.5f + 0.5f * kotlin.math.sin(phase * 2f * Math.PI.toFloat())
    return if (dark) Color.White.copy(alpha = 0.07f + 0.05f * breath)
    else Color(0xFFE6E6EC).copy(alpha = 0.7f + 0.3f * breath)
}

@Composable
private fun shimmerPhase(): State<Float> = rememberPolicyInfiniteFloat(
    initialValue = 0f,
    targetValue = 1f,
    animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing)),
    staticValue = 0f,
    label = "ShimmerPhase",
)

fun qualityLabel(q: SearchQuality?): String? = when (q) {
    null -> null
    SearchQuality.FourK -> "4K"
    SearchQuality.BlueRay -> "BluRay"
    SearchQuality.WebRip -> "WEB"
    SearchQuality.HdCam -> "HD CAM"
    SearchQuality.CamRip -> "CAM"
    else -> q.name.uppercase()
}

fun typeLabel(t: TvType?): String? = when (t) {
    null -> null
    TvType.Movie, TvType.AnimeMovie -> "Movie"
    TvType.TvSeries -> "Series"
    TvType.Anime -> "Anime"
    TvType.OVA -> "OVA"
    TvType.Cartoon -> "Cartoon"
    TvType.AsianDrama -> "Drama"
    TvType.Documentary -> "Documentary"
    TvType.Live -> "Live"
    TvType.Torrent -> "Torrent"
    else -> null
}

/** Fraction watched (0..1) of a continue-watching entry, null for ordinary results */
fun SearchResponse.watchedFraction(): Float? {
    // a library entry of AniList / MyAnimeList: how many episodes of the whole are done (nothing for a title not started or finished)
    (this as? com.lagradost.cloudstream3.syncproviders.SyncAPI.LibraryItem)?.let { li ->
        val total = li.episodesTotal ?: return null
        val done = li.episodesCompleted ?: return null
        return if (total > 0 && done in 1 until total) done.toFloat() / total else null
    }
    val pos = (this as? DataStoreHelper.ResumeWatchingResult)?.watchPos ?: return null
    if (pos.duration <= 0) return null
    return (pos.position.toFloat() / pos.duration.toFloat()).coerceIn(0f, 1f)
}

private val CardInfoScrim = Brush.verticalGradient(0.55f to Color.Transparent, 1f to Color(0xB3000000))
private val OverlayBadgeShape = RoundedCornerShape(8.dp)
private val OverlayBadgeBg = Color(0x99000000)
private val CardEdgeNormal = Color(0x1AFFFFFF)
private val CardEdgeHover = Color(0x47FFFFFF)
private val StaticZeroFloat: State<Float> = androidx.compose.runtime.mutableFloatStateOf(0f)
private val StaticOneFloat: State<Float> = androidx.compose.runtime.mutableFloatStateOf(1f)

// A square cover can fill a portrait movie card. Keep wide artwork and channel logos intact.
internal fun fitPoster(type: TvType?, picture: Float, slot: Float): Boolean {
    if (slot <= 0f || picture <= slot * 1.4f) return false
    if (picture !in 0.95f..1.05f || slot !in 0.62f..0.75f) return true
    return when (type) {
        TvType.Movie, TvType.TvSeries, TvType.AnimeMovie, TvType.Anime, TvType.AsianDrama, TvType.Cartoon -> false
        else -> true
    }
}

@Composable
fun PosterImage(item: SearchResponse, modifier: Modifier = Modifier, scale: ContentScale = ContentScale.Crop) {
    // A reused slot can have two titles with the same missing URL. Never carry a fallback or a
    // failed request into another title, or an authenticated retry with different headers.
    androidx.compose.runtime.key(item.name, item.type, item.posterUrl, item.posterHeaders) {
        PosterArtwork(item, modifier, scale)
    }
}

@Composable
private fun PosterArtwork(item: SearchResponse, modifier: Modifier, scale: ContentScale) {
    val c = Fluent.colors
    // until the picture is there (a slow network, a title with none) the card says what it is, instead of a dark box with a camera in it
    // picRatio and placeRatio are read inside derivedStateOf so onSizeChanged on initial layout never recomposes PosterImage unless `whole` actually flips
    var picRatio by androidx.compose.runtime.remember(item.posterUrl) { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var placeRatio by androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val whole by androidx.compose.runtime.remember(item.posterUrl, scale) {
        androidx.compose.runtime.derivedStateOf { scale == ContentScale.Crop && fitPoster(item.type, picRatio, placeRatio) }
    }
    var loaded by androidx.compose.runtime.remember(item.posterUrl) { androidx.compose.runtime.mutableStateOf(false) }
    val boxMod = if (scale == ContentScale.Crop) {
        modifier.background(c.card).onSizeChanged { if (it.height > 0) placeRatio = it.width.toFloat() / it.height }
    } else {
        modifier.background(c.card)
    }
    Box(boxMod, contentAlignment = Alignment.Center) {
        if (!loaded) Column(Modifier.padding(horizontal = 14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Video, size = 24.dp, tint = c.textDisabled)
            if (item.name.isNotBlank()) FText(item.name, style = Fluent.type.caption, color = c.textTertiary, maxLines = 3, textAlign = androidx.compose.ui.text.style.TextAlign.Center, translate = false)
        }
        // the extension's picture could not be had (a site that refuses pictures asked for without its cookies, as AnimePahe's in History, or a
        // title saved without one): TMDB's poster of the same title instead, when its name matches
        var failed by androidx.compose.runtime.remember(item.posterUrl) { androidx.compose.runtime.mutableStateOf(item.posterUrl.isNullOrBlank()) }
        var stand by androidx.compose.runtime.remember(item.posterUrl, item.name) { androidx.compose.runtime.mutableStateOf<String?>(null) }
        if (failed && item.name.isNotBlank() && com.lagradost.desktop.tmdb.Tmdb.enabled) {
            androidx.compose.runtime.LaunchedEffect(item.name, item.type) {
                val info = try {
                    com.lagradost.desktop.tmdb.Tmdb.info(item.name, null, item.type?.isMovieType() == true, emptyList())
                } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { null }
                stand = info?.takeIf { com.lagradost.desktop.tmdb.Tmdb.sameTitle(item.name, it.title) }?.poster
            }
        }
        val shown = if (failed) stand else item.posterUrl
        val handleSize = remember(item.posterUrl) {
            { w: Int, h: Int -> loaded = true; if (h > 0) picRatio = w.toFloat() / h }
        }
        val handleError = remember(item.posterUrl) {
            { if (!failed) failed = true }
        }
        if (shown != null) RemoteImage(shown, if (failed) null else item.posterHeaders, item.name, Modifier.fillMaxSize(), if (whole) ContentScale.Fit else scale,
            onSize = handleSize, onError = handleError)
    }
}

/** Poster (2:3) or landscape (16:9) card with title below. Hover lifts the card and shows play. */
@Composable
fun PosterCard(
    item: SearchResponse,
    onClick: () -> Unit,
    width: Dp?,
    modifier: Modifier = Modifier,
    landscape: Boolean = false,
    subtitle: String? = null,
    showType: Boolean = false,
    menu: (() -> List<MenuEntry>)? = null,
    /** Play on the card's own button (the interface of a special theme shows one); the title page opens when null */
    onPlay: (() -> Unit)? = null,
) {
    // the interface of a special theme (Netflix) has its own card
    if (Skins.spec != null) {
        SkinPosterCard(item, onClick, width, modifier, landscape, subtitle, showType, onPlay, menu)
        return
    }
    val c = Fluent.colors
    val source = remember { PosterInteractions() }
    val hovered = source.hovered
    val flat = Appearance.motion == Motion.Off
    val motion = rememberPosterMotion(hovered, !flat && source.pressed, skin = false)
    val animating = motion != null
    val liftState = motion?.lift?.asState() ?: StaticOneFloat
    val infoState = motion?.info?.asState() ?: if (flat && hovered) StaticOneFloat else StaticZeroFloat
    val showInfo = motion?.showing ?: (flat && hovered)
    val shape = FluentShapes.cardShape
    val shadowsAllowed = !Appearance.light && fluentShadowsAllowed()
    val hasLightShadow = !c.dark && shadowsAllowed
    // a flat hairline gives the poster an edge on the black page (brighter under the pointer)
    val edge = if (hovered) CardEdgeHover else CardEdgeNormal
    val watched = item.watchedFraction()
    // the list a title is on is read only while the pointer is on it (a database read per card otherwise)
    // only a title of an extension can be put on the library here (an AniList entry is already on a list, a TMDB title belongs to no extension)
    val owned = (hovered || showInfo) && remember(item.apiName, item.url, item is com.lagradost.desktop.tmdb.TmdbCard) {
        item.apiName.isNotBlank() && item.url.isNotBlank() && item !is com.lagradost.desktop.tmdb.TmdbCard && com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(item.apiName) != null
    }
    var savedInLibrary by androidx.compose.runtime.remember(item.url) { androidx.compose.runtime.mutableStateOf(false) }
    if (hovered && owned) {
        androidx.compose.runtime.LaunchedEffect(item.url) {
            savedInLibrary = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { CardLibrary.status(item) != com.lagradost.cloudstream3.ui.WatchType.NONE }.getOrDefault(false)
            }
        }
    }
    // the mark follows a click at once (the library answers a moment later)
    var flipped by androidx.compose.runtime.remember(item.url, hovered) { androidx.compose.runtime.mutableStateOf<Boolean?>(null) }
    val saved = flipped ?: savedInLibrary
    val needsLayer = animating || hasLightShadow
    val body = @Composable {
        Column(
            modifier
                .let { if (width != null) it.width(width) else it.fillMaxWidth() }
                // the card under the pointer is drawn above its neighbours: it grows over them
                .let { if (hovered) it.zIndex(2f) else it }
                // fluentClickable adds the hover tracking and the focus ring itself (they were added a second time here: two more nodes and a second focus collector per card)
                .fluentClickable(source, true, shape, Role.Button, onClick),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(if (landscape) 16f / 9f else 2f / 3f)
                    .let { base ->
                        if (!needsLayer) base else base.graphicsLayer {
                            val s = liftState.value
                            scaleX = s
                            scaleY = s
                            val i = infoState.value
                            if (!shadowsAllowed) {
                                shadowElevation = 0f
                            } else if (i > 0.05f) {
                                shadowElevation = (12f * i).dp.toPx()
                                this.shape = shape
                                clip = false
                                ambientShadowColor = Color.Black
                                spotShadowColor = Color.Black
                            } else if (hasLightShadow) {
                                shadowElevation = 4.dp.toPx()
                                this.shape = shape
                                clip = false
                                ambientShadowColor = Color(0x12000000)
                                spotShadowColor = Color(0x26000000)
                            } else {
                                shadowElevation = 0f
                            }
                        }
                    }
                    .clip(shape)
                    .hairBorder(edge, shape),
            ) {
                PosterImage(item, Modifier.fillMaxSize())
                val quality = qualityLabel(item.quality)
                val audio = dubLabel(item)
                val score = item.score.shown()
                if (quality != null || audio != null || score != null) {
                    PosterBadges(quality, audio, score?.let { "★ " + it.toString(10, 1, removeTrailingZeros = false) })
                }
                episodeCount(item)?.let { n ->
                    // it fades as the play / add buttons come up in the same corner (half of "6 eps" showed beside the play button)
                    if (!flat || !hovered) Box(Modifier.align(Alignment.BottomStart).padding(start = 6.dp, bottom = if (watched != null) 10.dp else 6.dp)
                        .then(if (animating) Modifier.graphicsLayer { alpha = 1f - infoState.value } else Modifier)) {
                        Overlay(if (n == 1) "1 ep" else "$n eps", translate = true)
                    }
                }
                if (showInfo) {
                    Box(Modifier.fillMaxSize().then(if (animating) Modifier.graphicsLayer { alpha = infoState.value } else Modifier)) {
                        Box(Modifier.fillMaxSize().background(CardInfoScrim))
                        CardInfoPanel(item, width, subtitle, owned, saved, onPlay ?: onClick, onClick) {
                            val target = !saved
                            flipped = target
                            CardLibrary.setStatus(item, if (target) com.lagradost.cloudstream3.ui.WatchType.PLANTOWATCH else com.lagradost.cloudstream3.ui.WatchType.NONE) { changed ->
                                if (changed) savedInLibrary = target
                                if (flipped == target) flipped = null
                            }
                        }
                    }
                }
                watched?.let { f ->
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth()) {
                        ProgressBar(f, height = 3.dp, color = c.text)
                    }
                }
            }
            Box(Modifier.height(8.dp))
            // the title stays under the card; under the pointer it is a little brighter
            val rawTitles = Appearance.showRawTitles
            if (item.name.isNotBlank()) {
                val titleLabel = @Composable {
                    FText(
                        item.name,
                        style = Fluent.type.body,
                        color = if (hovered) c.text else c.textSecondary,
                        maxLines = if (rawTitles) 2 else 1,
                        modifier = Modifier.padding(horizontal = 2.dp),
                        translate = false,
                    )
                }
                if (rawTitles) Tooltip(item.name, translate = false) { titleLabel() } else titleLabel()
            }
            val sub = subtitle ?: if (showType) typeLabel(item.type) else null
            if (sub != null) FText(sub, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, modifier = Modifier.padding(horizontal = 2.dp))
        }
    }
    // a title of an extension gets the library menu unless the page that shows it brings its own; a TMDB title belongs to no extension (no library entry)
    if (menu != null) ContextMenuArea(menu) { body() }
    else if (item !is com.lagradost.desktop.tmdb.TmdbCard && item.url.isNotBlank() && item.apiName.isNotBlank()) CatalogCardMenu(item) { body() }
    else body()
}

/** Reserve room for the rating first. The language badge wraps on smaller posters. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun PosterBadges(quality: String?, audio: String?, rating: String?) {
    if (quality == null && audio == null && rating != null) {
        Box(Modifier.fillMaxWidth().padding(6.dp), contentAlignment = Alignment.TopEnd) { Overlay(rating) }
        return
    }
    Row(Modifier.fillMaxWidth().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (quality != null) Overlay(quality)
            if (audio != null) Overlay(audio)
        }
        if (rating != null) Overlay(rating)
    }
}

@Composable
private fun Overlay(text: String, translate: Boolean = false) {
    Box(Modifier.background(OverlayBadgeBg, OverlayBadgeShape).padding(horizontal = 7.dp, vertical = 2.dp)) {
        FText(text, style = Fluent.type.caption, color = Color.White, maxLines = 1, softWrap = false, translate = translate)
    }
}

/** "DUB", "SUB" or "SUB · DUB" for an anime card whose extension says which it has */
private fun dubLabel(item: SearchResponse): String? {
    val ds = (item as? com.lagradost.cloudstream3.AnimeSearchResponse)?.dubStatus ?: return null
    val dub = com.lagradost.cloudstream3.DubStatus.Dubbed in ds
    val sub = com.lagradost.cloudstream3.DubStatus.Subbed in ds
    return when { dub && sub -> "SUB · DUB"; dub -> "DUB"; sub -> "SUB"; else -> null }
}

/** How many episodes the extension says a series has (the most of the sub and dub counts for an anime) */
private fun episodeCount(item: SearchResponse): Int? = when (item) {
    is com.lagradost.cloudstream3.AnimeSearchResponse -> item.episodes.values.maxOrNull()
    is com.lagradost.cloudstream3.TvSeriesSearchResponse -> item.episodes
    else -> null
}?.takeIf { it > 0 }

/**
 * What comes up on a poster under the pointer: the round buttons (play, add to the library, more), the title and the facts. The same
 * calls as the card's right-click menu ([CardLibrary]), so a title added here is the one the library and the title page show.
 */
@Composable
private fun CardInfoPanel(item: SearchResponse, width: Dp?, subtitle: String?, owned: Boolean, saved: Boolean, onPlay: () -> Unit, onOpen: () -> Unit, onToggle: () -> Unit) {
    val narrow = width != null && width < 150.dp
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (narrow) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { SkinCircleButton(Icons.Play, "Play", onPlay, size = 32.dp, filled = true) }
            else Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                SkinCircleButton(Icons.Play, "Play", onPlay, size = 32.dp, filled = true)
                if (owned) SkinCircleButton(if (saved) Icons.Check else Icons.Add, if (saved) "Remove from your library" else "Add to your library", onToggle, size = 32.dp)
                Box(Modifier.weight(1f))
                SkinCircleButton(Icons.ChevronDown, "More info", onOpen, size = 32.dp)
            }
        }
    }
}

/** One draw node and one animation per loading shelf, including both text lines on every card. */
@Composable
internal fun PosterSkeletonRow(cardWidth: Dp, modifier: Modifier = Modifier, count: Int = 8) {
    val dark = Fluent.colors.dark
    val phase = shimmerPhase()
    val card = FluentShapes.card
    val control = FluentShapes.control
    Box(modifier.fillMaxWidth().height(cardWidth * 1.5f + 36.dp).drawBehind {
        val color = shimmerColor(dark, phase.value)
        val width = cardWidth.toPx()
        val stride = width + 14.dp.toPx()
        val rtl = layoutDirection == LayoutDirection.Rtl
        val poster = Size(width, width * 1.5f)
        val title = Size(width * 0.8f, 14.dp.toPx())
        val detail = Size(width * 0.4f, 10.dp.toPx())
        val cardRadius = CornerRadius(card.toPx())
        val lineRadius = CornerRadius(control.toPx())
        clipRect {
            for (index in 0 until count) {
                val start = index * stride
                if (start >= size.width) break
                val x = if (rtl) size.width - start else start
                drawRoundRect(color, Offset(if (rtl) x - width else x, 0f), poster, cardRadius)
                drawRoundRect(color, Offset(if (rtl) x - title.width else x, poster.height + 8.dp.toPx()), title, lineRadius)
                drawRoundRect(color, Offset(if (rtl) x - detail.width else x, poster.height + 26.dp.toPx()), detail, lineRadius)
            }
        }
    })
}

/** Section header with optional "See all" */
@Composable
fun SectionHeader(title: String, modifier: Modifier = Modifier, onSeeAll: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FText(title, Modifier.weight(1f), style = Fluent.type.subtitle, maxLines = 1)
        trailing?.invoke()
        if (onSeeAll != null) Button("See all", onSeeAll, kind = ButtonKind.Subtle, icon = null)
    }
}

/** Horizontal scroller with hover chevrons (and wheel + Shift/horizontal scroll through LazyRow) */
@Composable
fun <T> Shelf(
    items: List<T>,
    itemWidth: Dp,
    modifier: Modifier = Modifier,
    gutter: Dp = 24.dp,
    spacing: Dp = 12.dp,
    key: ((T) -> Any)? = null,
    state: LazyListState = rememberLazyListState(),
    content: @Composable (T) -> Unit,
) {
    val source = rememberInteraction()
    val scope = rememberCoroutineScope()
    // a repeated key (two cards with the same address from one source) throws while measuring and blanks the window
    val shown = androidx.compose.runtime.remember(items, key) {
        if (key == null) items else distinctForDisplay(items, key)
    }
    val keyedFallback = androidx.compose.runtime.remember(shown, key) {
        if (key != null) emptyList() else withUniqueKeys(shown) { it?.toString() ?: "" }
    }
    // a list keeps the item it is showing in place: a title that comes in at the front (the film you have just watched in Continue watching) would
    // wait out of sight at the left of a row that was scrolled. When the first item changes the row goes back to its start.
    val firstKey = shown.firstOrNull()?.let { if (key != null) key(it) else it }
    val lastFirst = androidx.compose.runtime.remember { arrayOf(firstKey) }
    androidx.compose.runtime.LaunchedEffect(firstKey) {
        if (lastFirst[0] == firstKey) return@LaunchedEffect
        lastFirst[0] = firstKey
        if (state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0) state.animateScrollToItem(0)
    }
    // plain ref (not Compose state): only read inside chevron click handlers, so initial measurement never forces a second composition of the shelf
    val widthPx = androidx.compose.runtime.remember { IntArray(1) }
    // the row can be held and dragged with the mouse (a touch screen does that by itself, a mouse only had the wheel and the arrows); a short
    // movement is still a click on the card, and the row carries on a little after the button is let go
    val dragState = androidx.compose.foundation.gestures.rememberDraggableState { delta -> state.dispatchRawDelta(-delta) }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == LayoutDirection.Rtl
    val drag = Modifier.draggable(
        dragState, androidx.compose.foundation.gestures.Orientation.Horizontal,
        reverseDirection = rtl,
        onDragStarted = { state.stopScroll() },
        onDragStopped = { velocity ->
            // Register inertia with the list so another grab can stop the previous fling.
            if (velocity != 0f && Appearance.motion != Motion.Off) state.scroll {
                var last = 0f
                androidx.compose.animation.core.AnimationState(0f, -velocity).animateDecay(androidx.compose.animation.core.exponentialDecay(frictionMultiplier = 1.4f)) {
                    val step = value - last
                    last = value
                    if ((step > 0f && !state.canScrollForward) || (step < 0f && !state.canScrollBackward)) cancelAnimation() else scrollBy(step)
                }
            }
        },
    )
    Box(modifier.fillMaxWidth().hoverable(source).onSizeChanged { widthPx[0] = it.width }) {
        LazyRow(
            // a row with no gutter (chips) is cut at its own edge: the cut end fades into the page instead of showing half a chip
            modifier = (if (gutter == 0.dp) Modifier.scrollEdgeFade(state) else Modifier).touchScroll(state, androidx.compose.foundation.gestures.Orientation.Horizontal).then(drag),
            state = state,
            contentPadding = PaddingValues(horizontal = gutter),
            horizontalArrangement = Arrangement.spacedBy(spacing),
        ) {
            // the first cards of a shelf arrive one after the other (fade and rise, once per card and run of the app); rows without a gutter are chips and stay still
            if (key != null) itemsIndexed(shown, key = { _, item -> key(item) }, contentType = { _, _ -> "shelf_item" }) { i, item -> ShelfCard(gutter != 0.dp, key(item), i) { content(item) } }
            else itemsIndexed(keyedFallback, key = { _, (k, _) -> k }, contentType = { _, _ -> "shelf_item" }) { i, (k, item) -> ShelfCard(gutter != 0.dp, k, i) { content(item) } }
        }
        ShelfArrows(source, state, gutter != 0.dp, { widthPx[0] }, scope)
    }
}

/** Hover arrows isolated in their own scope so vertical/horizontal scroll never recomposes the parent [Shelf] or its [LazyRow] */
@Composable
private fun BoxScope.ShelfArrows(
    source: androidx.compose.foundation.interaction.InteractionSource,
    state: LazyListState,
    hasGutter: Boolean,
    widthPx: () -> Int,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    val hovered by source.collectIsHoveredWhenStillAsState()
    if (!hovered) return
    val strips = Skins.spec != null && hasGutter
    if (state.canScrollBackward) {
        if (strips) SkinShelfArrow(Icons.ChevronLeft, Modifier.align(Alignment.CenterStart)) { scope.launch { state.animateScrollBy(-widthPx() * 0.8f) } }
        else ChevronButton(Icons.ChevronLeft, Modifier.align(Alignment.CenterStart).padding(start = 4.dp)) { scope.launch { state.animateScrollBy(-widthPx() * 0.8f) } }
    }
    if (state.canScrollForward) {
        if (strips) SkinShelfArrow(Icons.ChevronRight, Modifier.align(Alignment.CenterEnd)) { scope.launch { state.animateScrollBy(widthPx() * 0.8f) } }
        else ChevronButton(Icons.ChevronRight, Modifier.align(Alignment.CenterEnd).padding(end = 4.dp)) { scope.launch { state.animateScrollBy(widthPx() * 0.8f) } }
    }
}

@Composable
private fun ShelfCard(reveals: Boolean, key: Any, index: Int, content: @Composable () -> Unit) {
    if (!reveals || index > 12 || Appearance.light || Appearance.motion == Motion.Off) content()
    else Box(Modifier.reveal("shelf/" + key, index * 14, rise = 7.dp)) { content() }
}

@Composable
fun ChevronButton(glyph: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    Box(
        modifier
            .size(36.dp)
            .background(if (hovered) c.flyout else c.flyout.copy(alpha = 0.9f), CircleShape)
            .hairBorder(c.strokeStrong.copy(alpha = 0.5f), CircleShape)
            .fluentClickable(source, true, CircleShape, Role.Button, onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(glyph, size = 14.dp, tint = c.text) }
}

/** Plural display name of a content type (filters, settings, setup) */
fun tvTypeName(t: TvType): String = when (t) {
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
    TvType.CustomMedia -> "Custom media"
    TvType.Audio -> "Audio"
    TvType.Podcast -> "Podcasts"
    TvType.Video -> "Videos"
}

/** A score worth showing: none for 0 (sites and TMDB give 0 for a title nobody has rated yet; "★ 0" read as a terrible film) */
fun com.lagradost.cloudstream3.Score?.shown(): com.lagradost.cloudstream3.Score? = this?.takeIf { it.toInt(10000) > 0 }

/** Reuse the input for the common case of unique shelf/grid keys. */
internal inline fun <T> distinctForDisplay(items: List<T>, key: (T) -> Any): List<T> {
    if (items.size < 2) return items
    val seen = HashSet<Any>(items.size)
    var result: ArrayList<T>? = null
    for ((index, item) in items.withIndex()) {
        if (seen.add(key(item))) {
            result?.add(item)
        } else if (result == null) {
            result = ArrayList<T>(items.size - 1).apply { addAll(items.subList(0, index)) }
        }
    }
    return result ?: items
}
