package com.lagradost.desktop.ui.screens.common

import com.lagradost.desktop.ui.fluent.smoothWheel
import com.lagradost.desktop.ui.fluent.touchScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import com.lagradost.desktop.ui.fluent.distinctForDisplay
import com.lagradost.desktop.ui.fluent.reveal
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.ui.fluent.FluentScrollbar
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.MenuEntry
import com.lagradost.desktop.ui.fluent.PosterCard
import com.lagradost.desktop.ui.screens.home.openCard
import com.lagradost.desktop.ui.shell.TopBarHeight

// Concatenated strings can collide across extensions and copy long URLs on every update.
internal data class PosterKey(val url: String, val provider: String)
internal fun SearchResponse.posterKey() = PosterKey(url, apiName)

/** Responsive poster grid: columns fill the width, cards keep a 2:3 poster */
@Composable
fun PosterGrid(
    items: List<SearchResponse>,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    showType: Boolean = false,
    onEnd: (() -> Unit)? = null,
    menu: ((SearchResponse) -> List<MenuEntry>)? = null,
    header: (LazyGridScope.() -> Unit)? = null,
    /** What a click on a card does; null opens its title page */
    onOpen: ((SearchResponse) -> Unit)? = null,
    /** After the last card (a "loading more" line) */
    footer: (LazyGridScope.() -> Unit)? = null,
    /** The merged search grid already rejected repeated URLs while interleaving providers. */
    uniqueByUrl: Boolean = false,
    /** The line under a card's title (History: the episode and how much is left) */
    subtitle: ((SearchResponse) -> String?)? = null,
) {
    if (onEnd != null) {
        val requestMore by rememberUpdatedState(onEnd)
        LaunchedEffect(state) {
            // Wait for a measured grid. A new page may still fit in the viewport,
            // so emit again when its item count changes even without scrolling.
            snapshotFlow {
                val layout = state.layoutInfo
                val last = layout.visibleItemsInfo.lastOrNull()?.index
                if (last != null && last >= layout.totalItemsCount - 6) layout.totalItemsCount else null
            }.collect { if (it != null) requestMore() }
        }
    }
    // a repeated key throws while measuring and blanks the window: show each card once
    val unique = if (uniqueByUrl) items else androidx.compose.runtime.remember(items) { distinctForDisplay(items) { it.posterKey() } }
    androidx.compose.foundation.layout.Box(modifier.fillMaxSize()) {
    FluentScrollbar(state, TopBarHeight)
    LazyVerticalGrid(
        columns = GridCells.Adaptive(com.lagradost.desktop.ui.fluent.Appearance.posterSize.width),
        state = state,
        modifier = Modifier.fillMaxSize().touchScroll(state).smoothWheel(state),
        contentPadding = PaddingValues(start = 36.dp, end = 36.dp, top = TopBarHeight + 20.dp, bottom = 40.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        header?.invoke(this)
        itemsIndexed(unique, key = { _, it -> it.posterKey() }, contentType = { _, _ -> "poster" }) { i, card ->
            // the first posters of a page arrive one after the other (once per poster and run of the app)
            Box(Modifier.reveal(card.posterKey(), (i % 8) * 40 + (i / 8).coerceAtMost(3) * 40, rise = 18.dp)) {
                PosterCard(card, { if (onOpen != null) onOpen(card) else openCard(card) }, width = null, subtitle = subtitle?.invoke(card), showType = showType, menu = menu?.let { m -> { m(card) } })
            }
        }
        footer?.invoke(this)
    }
    }
}

/** "See all": one list in a full page grid; when the extension has more pages they are asked for as the end of the list comes into view */
@Composable
fun SectionPage(route: Route.Section) {
    var items by com.lagradost.desktop.core.rememberEntryState("section:items") { androidx.compose.runtime.mutableStateOf(route.items) }
    var hasMore by com.lagradost.desktop.core.rememberEntryState("section:hasMore") { androidx.compose.runtime.mutableStateOf(route.more != null) }
    // transient in-flight flag: always resets to false when re-entering composition so interrupted pagination can resume on Back
    var loading by androidx.compose.runtime.remember(route) { androidx.compose.runtime.mutableStateOf(false) }
    // pages that brought nothing new in a row (an extension that repeats itself, a request that was refused): the list is complete
    var empty by com.lagradost.desktop.core.rememberEntryState("section:empty") { androidx.compose.runtime.mutableStateOf(0) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val loadMore: () -> Unit = {
        val more = route.more
        if (more != null && hasMore && !loading) {
            loading = true
            scope.launch {
                try {
                    val known = items.mapTo(HashSet()) { it.posterKey() }
                    // An unchanged item count will not fire onEnd again. Handle
                    // repeated pages here so the spinner cannot stall forever.
                    while (hasMore) {
                        val (list, next) = more()
                        if (list.any { it.posterKey() !in known }) {
                            items = list
                            empty = 0
                            hasMore = next
                            break
                        }
                        empty++
                        hasMore = next && empty < 3
                        if (hasMore) kotlinx.coroutines.delay(600)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    hasMore = false
                } finally {
                    loading = false
                }
            }
        }
    }
    if (!com.lagradost.desktop.ui.shell.LocalWarmup.current) {
        androidx.compose.runtime.DisposableEffect(route) {
            val unregister = com.lagradost.desktop.core.Navigator.registerRetryHandler(route) {
                if (route.more != null) {
                    hasMore = true
                    empty = 0
                    loadMore()
                }
            }
            onDispose { unregister() }
        }
    }
    PosterGrid(
        items, onEnd = if (route.more != null) loadMore else null,
        header = {
            item(span = { GridItemSpan(maxLineSpan) }) {
                com.lagradost.desktop.ui.fluent.PageHeader(route.title, Modifier.padding(bottom = 8.dp), subtitle = if (items.size == 1 && !hasMore) "1 title" else "${items.size}${if (hasMore) "+" else ""} titles")
            }
        },
        footer = {
            if (hasMore) item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                    com.lagradost.desktop.ui.fluent.ProgressRing(size = 28.dp)
                }
            }
        },
    )
}
