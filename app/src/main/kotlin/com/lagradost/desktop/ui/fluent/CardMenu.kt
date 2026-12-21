package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.ui.Toasts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the right-click menu of a title in a catalog does to the library without opening the title page: the same calls the title page's
 * bookmark button makes (so a title added here is the one the page shows as added, and the library lists it), and the favourites.
 */
object CardLibrary {
    private val viewModel by lazy { ResultViewModel2() }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal fun yearOf(card: SearchResponse): Int? = when (card) {
        is MovieSearchResponse -> card.year
        is TvSeriesSearchResponse -> card.year
        is AnimeSearchResponse -> card.year
        is DataStoreHelper.LibrarySearchResponse -> card.year
        else -> null
    }

    /** The title as the page would load it (same id as the page computes, so the bookmark is the page's bookmark) */
    fun response(card: SearchResponse) = ResultViewModel2.LoadResponseFromSearch(
        name = card.name, url = card.url, apiName = card.apiName, type = card.type ?: TvType.Others, posterUrl = card.posterUrl,
        year = yearOf(card), score = card.score, posterHeaders = card.posterHeaders, id = card.id,
    )

    fun status(card: SearchResponse): WatchType = DataStoreHelper.getResultWatchState(response(card).getId())

    fun isFavourite(card: SearchResponse): Boolean = DataStoreHelper.getFavoritesData(response(card).getId()) != null

    /** The same for a title whose page data is loaded already (the banner of Home): the list it is on, and putting it on one or taking it off */
    fun statusOf(load: com.lagradost.cloudstream3.LoadResponse): WatchType = DataStoreHelper.getResultWatchState(load.getId())

    fun setStatus(load: com.lagradost.cloudstream3.LoadResponse, status: WatchType, onResult: ((Boolean) -> Unit)? = null) {
        val ctx = runCatching { DesktopBootstrap.activity }.getOrNull()
        val name = load.name
        viewModel.updateWatchStatus(status, ctx, load) { changed ->
            if (changed && ctx != null) Toasts.show(if (status == WatchType.NONE) "Removed “$name” from your library" else "“$name” is now in ${ctx.getString(status.stringRes)}", false)
            onResult?.invoke(changed)
        }
    }

    /** [WatchType.NONE] takes the title off the library */
    fun setStatus(card: SearchResponse, status: WatchType, onResult: ((Boolean) -> Unit)? = null) {
        val ctx = runCatching { DesktopBootstrap.activity }.getOrNull()
        val name = card.name
        viewModel.updateWatchStatus(status, ctx, response(card)) { changed ->
            if (changed && ctx != null) Toasts.show(if (status == WatchType.NONE) "Removed “$name” from your library" else "“$name” is now in ${ctx.getString(status.stringRes)}", false)
            onResult?.invoke(changed)
        }
    }

    fun toggleFavourite(card: SearchResponse, onResult: ((Boolean) -> Unit)? = null) {
        ioScope.launch {
            val result = runCatching {
                val r = response(card)
                val id = r.getId()
                val added = if (DataStoreHelper.getFavoritesData(id) != null) {
                    DataStoreHelper.removeFavoritesData(id)
                    false
                } else {
                    val now = System.currentTimeMillis()
                    DataStoreHelper.setFavoritesData(id, DataStoreHelper.FavoritesData(now, id, now, r.name, r.url, r.apiName, r.type, r.posterUrl, r.year, r.syncData, plot = r.plot, score = r.score, tags = r.tags))
                    true
                }
                MainActivity.reloadLibraryEvent(true)
                added
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { added ->
                    Toasts.show(if (added) "Added “${card.name}” to your favourites" else "Removed “${card.name}” from your favourites", false)
                    onResult?.invoke(true)
                }.onFailure {
                    onResult?.invoke(false)
                }
            }
        }
    }
}

/**
 * Right click on a catalog title: a small menu at the pointer, like any desktop app's. Play and the title page first, then "Add to library ›" (its
 * lists open beside it) and the favourites.
 */
@Composable
fun CatalogCardMenu(card: SearchResponse, content: @Composable () -> Unit) {
    var point by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    var libraryState by remember(card.url) { mutableStateOf<Pair<WatchType, Boolean>?>(null) }
    if (point != null) {
        LaunchedEffect(point, card.url) {
            libraryState = withContext(Dispatchers.IO) {
                runCatching { CardLibrary.status(card) to CardLibrary.isFavourite(card) }.getOrNull()
            }
        }
    }
    Box(Modifier.onSecondaryClick { libraryState = null; point = it }) {
        content()
        point?.let { p ->
            MenuFlyout(cardEntries(card, libraryState), { point = null; libraryState = null }, AtPoint(p))
        }
    }
}

/** Built for the open context menu; Play and Open title page are immediately available while library status loads off the EDT */
private fun cardEntries(card: SearchResponse, libraryState: Pair<WatchType, Boolean>?): List<MenuEntry> {
    val ctx = DesktopBootstrap.activity
    return buildList {
        add(MenuItem("Play", Icons.Play) { Navigator.openDetails(card, START_ACTION_RESUME_LATEST, null) })
        add(MenuItem("Open title page", Icons.Info) { Navigator.openDetails(card) })
        add(MenuItem("Details", Icons.Info) {
            Overlays.message(card.apiName, listOf(card.name, card.url).joinToString("\n\n"))
        })
        if (libraryState != null) {
            val (status, favourite) = libraryState
            add(MenuSeparator)
            // the library: one row, its lists open beside it (the one the title is on is ticked; clicking it again takes the title off)
            val lists = WatchType.entries.filter { it != WatchType.NONE }
            add(MenuSub(if (status != WatchType.NONE) "In ${ctx.getString(status.stringRes)}" else "Add to library", Icons.Library, buildList {
                for (t in lists) add(MenuItem(ctx.getString(t.stringRes), Icons.Library, checked = t == status) { CardLibrary.setStatus(card, if (t == status) WatchType.NONE else t) })
                if (status != WatchType.NONE) { add(MenuSeparator); add(MenuItem("Remove from library", Icons.Delete, destructive = true) { CardLibrary.setStatus(card, WatchType.NONE) }) }
            }))
            add(
                MenuItem(
                    if (favourite) "Remove from favourites" else "Add to favourites",
                    if (favourite) Icons.FavoriteFilled else Icons.Favorite,
                ) { CardLibrary.toggleFavourite(card) },
            )
        }
    }
}
