package com.lagradost.desktop.ui.screens.details

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.desktop.tmdb.TmdbCard
import com.lagradost.desktop.ui.fluent.MenuEntry
import com.lagradost.desktop.ui.fluent.PosterCard
import com.lagradost.desktop.ui.fluent.RichSectionHeader
import com.lagradost.desktop.ui.fluent.reveal
import com.lagradost.desktop.ui.fluent.typeLabel

/**
 * The "More like this" tab of a title page: a heading that says what the list is, then the titles as lazy keyed poster rows,
 * each with its year and first genre under the name, arriving one after the other in a wave from the top left.
 */
internal fun LazyListScope.moreLikeThisRows(
    title: String,
    cards: List<SearchResponse>,
    minWidth: Dp,
    pageWidth: Dp,
    gutter: Dp,
    open: (SearchResponse) -> Unit,
    menu: (SearchResponse) -> (() -> List<MenuEntry>),
) {
    if (cards.isEmpty()) return
    val room = pageWidth - gutter * 2
    val perRow = ((room + 16.dp) / (minWidth + 16.dp)).toInt().coerceAtLeast(2)
    // the posters share the width of the page: no ragged space at the right of the grid
    val w = ((room - 16.dp * (perRow - 1)) / perRow).coerceAtLeast(minWidth * 0.8f)
    val rows = cards.chunked(perRow)
    item(key = "more-head") {
        Column(Modifier.padding(horizontal = gutter).padding(bottom = 22.dp).reveal("more-head/$title")) {
            RichSectionHeader(if (title.isBlank()) "More like this" else "More like $title")
        }
    }
    itemsIndexed(rows, key = { r, row -> "more-row-$r-${row.firstOrNull()?.url.orEmpty()}" }) { r, row ->
        Row(
            Modifier.padding(horizontal = gutter).padding(bottom = if (r < rows.lastIndex) 22.dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            row.forEachIndexed { i, card ->
                // a wave: the row and the place in the row together decide when a poster comes
                Box(Modifier.reveal("more/" + card.url, (r + i + 1).coerceAtMost(14) * 45)) { PosterCard(card, { open(card) }, w, subtitle = subtitleOf(card), menu = menu(card)) }
            }
        }
    }
}

/** "2014 · Sci-Fi" for a title that TMDB knows, else the kind of title */
private fun subtitleOf(card: SearchResponse): String? =
    if (card is TmdbCard) listOfNotNull(card.year?.toString(), card.genres.firstOrNull()).joinToString(" · ").ifBlank { null } else typeLabel(card.type)
