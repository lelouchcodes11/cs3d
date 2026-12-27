package com.lagradost.desktop.ui.screens.explore

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.tmdb.TmdbCard
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class ExploreSort(val label: String) {
    Default("Default"), Rating("Top rated"), Year("Release date");

    fun applyTo(cards: List<TmdbCard>): List<TmdbCard> = when (this) {
        Default -> cards
        Rating -> cards.sortedByDescending { it.score.shown()?.toDouble() }
        Year -> cards.sortedByDescending { it.year }
    }
}

internal class CompactPage(
    val row: ExploreRow,
    val cards: List<TmdbCard>?,
    val columns: Int,
    val retry: () -> Unit,
)

/** Only the selected collection is requested. Sorting and resizing reuse its first page. */
@Composable
internal fun rememberCompactPage(filters: ExploreFilters, rows: List<ExploreRow>, width: Dp): CompactPage {
    val row = rows.firstOrNull { it.title == filters.collection } ?: rows.first()
    return key(row) {
        var attempt by remember { mutableIntStateOf(0) }
        val cached = remember { row.peekCached() }
        val cards by produceState(cached, attempt) {
            if (attempt == 0 && cached != null) return@produceState
            value = null
            value = try {
                withContext(Dispatchers.IO) { row.load() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyList()
            }
        }
        val sorted = remember(cards, filters.sort) { cards?.let(filters.sort::applyTo) }
        CompactPage(row, sorted, ((width - 72.dp) / 348.dp).toInt().coerceIn(1, 4)) { attempt++ }
    }
}

internal fun LazyListScope.compactCollection(filters: ExploreFilters, rows: List<ExploreRow>, page: CompactPage) {
    val cards = page.cards
    item(key = "collection-controls", contentType = "collection-controls") {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 36.dp).padding(bottom = 12.dp)) {
            if (maxWidth >= 500.dp) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.weight(1f)) {
                        ComboBox(rows, page.row, { it.title }, { filters.collection = it.title },
                            Modifier.widthIn(max = 360.dp), minWidth = 194.dp, height = 36.dp)
                    }
                    ComboBox(ExploreSort.entries, filters.sort, { it.label }, { filters.sort = it },
                        icon = Icons.Sort, minWidth = 136.dp, height = 36.dp)
                    if (!cards.isNullOrEmpty()) Button("See all", { openCollection(page.row, cards, filters.sort) }, kind = ButtonKind.Subtle)
                }
            } else {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    ComboBox(rows, page.row, { it.title }, { filters.collection = it.title },
                        minWidth = 194.dp.coerceAtMost(this@BoxWithConstraints.maxWidth), height = 36.dp)
                    ComboBox(ExploreSort.entries, filters.sort, { it.label }, { filters.sort = it },
                        icon = Icons.Sort, minWidth = 136.dp, height = 36.dp)
                    if (!cards.isNullOrEmpty()) Button("See all", { openCollection(page.row, cards, filters.sort) }, kind = ButtonKind.Subtle)
                }
            }
        }
    }
    if (cards != null && cards.isEmpty()) {
        item(key = "collection-empty") {
            com.lagradost.desktop.net.Online.Watch { page.retry() }
            Row(Modifier.padding(horizontal = 36.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                FText("Nothing to show here, or the list could not be loaded.", Modifier.weight(1f), color = Fluent.colors.textSecondary)
                Button("Try again", page.retry, icon = Icons.Refresh)
            }
        }
        return
    }
    val columns = page.columns
    val count = cards?.size ?: (columns * 4)
    items((count + columns - 1) / columns, key = { line -> "compact-$columns-$line" }, contentType = { "compact-titles" }) { line ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 36.dp).padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(columns) { column ->
                val index = line * columns + column
                val card = cards?.getOrNull(index)
                val slot = Modifier.weight(1f)
                if (card == null) {
                    Spacer(if (cards == null) slot.height(96.dp).background(Fluent.colors.card, FluentShapes.rowShape) else slot)
                } else key(card.url, index) {
                    val rank = if (page.row.ranked && filters.sort == ExploreSort.Default) index + 1 else null
                    CompactTitle(card, rank, slot)
                }
            }
        }
    }
}

@Composable
private fun CompactTitle(card: TmdbCard, rank: Int?, modifier: Modifier) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredWhenStillAsState()
    val shape = FluentShapes.rowShape
    Row(modifier.background(if (hovered) c.cardHover else c.card, shape)
        .fluentClickable(source, shape = shape) { Navigator.search(card.name) }
        .padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(54.dp, 80.dp).clip(FluentShapes.smallShape).background(c.control), contentAlignment = Alignment.Center) {
            var failed by remember(card.posterUrl, card.posterHeaders) { mutableStateOf(false) }
            if (card.posterUrl.isNullOrBlank() || failed) Icon(Icons.Video, size = 18.dp, tint = c.textDisabled)
            else RemoteImage(card.posterUrl, card.posterHeaders, modifier = Modifier.fillMaxSize(), onError = { failed = true })
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            FText(card.name, style = Fluent.type.bodyStrong, maxLines = 2, translate = false)
            // One text layout per metadata line, including on a resize or a hover.
            val genre = card.genres.firstOrNull()?.let { com.lagradost.desktop.i18n.Tr.t(it) }
            val metadata = remember(card, genre) {
                val rating = card.score.shown()?.let { "★ " + it.toString(10, 1, removeTrailingZeros = false) }
                listOfNotNull(rating, card.year?.toString(), genre).joinToString("   ·   ")
            }
            if (metadata.isNotEmpty()) FText(metadata, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, translate = false)
        }
        Box(Modifier.width(30.dp), contentAlignment = Alignment.Center) {
            if (hovered) Icon(Icons.Search, size = 16.dp)
            else if (rank != null) FText(rank.toString().padStart(2, '0'), style = Fluent.type.bodyStrong, color = c.textTertiary, translate = false)
        }
    }
}
