package com.lagradost.desktop.ui.screens.stats

import com.lagradost.desktop.ui.fluent.cardSurface
import com.lagradost.desktop.ui.fluent.hairBorder

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.stats.WatchLog
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.EmptyState
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.lightShadow
import com.lagradost.desktop.ui.fluent.FluentScrollbar
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.PageHeader
import com.lagradost.desktop.ui.fluent.smoothWheel
import com.lagradost.desktop.ui.shell.TopBarHeight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

private fun duration(ms: Long): String {
    val m = ms / 60_000L
    return when {
        m < 1 -> if (ms > 0) "< 1 min" else "0 min"
        m < 60 -> "$m min"
        m < 100 * 60 -> "${m / 60} h ${m % 60} min"
        else -> "${m / 60} h"
    }
}

private fun langName(tag: String?): String? {
    val t = tag?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return com.lagradost.cloudstream3.utils.SubtitleHelper.getNameNextToFlagEmoji(t) ?: runCatching { Locale.forLanguageTag(t).displayLanguage.takeIf { it.isNotBlank() } }.getOrNull() ?: t
}

private class Totals(
    val allMs: Long, val loggedMs: Long, val todayMs: Long, val weekMs: Long, val monthMs: Long, val activeDays: Int, val streak: Int, val titles: Int,
    val byType: List<Pair<String, Long>>, val genres: List<Pair<String, Long>>, val studios: List<Pair<String, Long>>, val people: List<Pair<String, Long>>,
    val providers: List<Pair<String, Long>>, val audio: List<Pair<String, Long>>, val subs: List<Pair<String, Long>>, val top: List<Pair<WatchLog.Title, Long>>,
    val rewatched: List<WatchLog.Title>, val weekdays: LongArray, val perDay: Map<LocalDate, Long>,
)

private fun compute(): Totals {
    val snap = WatchLog.snapshot()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val perDay = HashMap<LocalDate, Long>()
    val perTitle = HashMap<String, Long>()
    val weekdays = LongArray(7)
    for ((day, map) in snap.days) {
        val d = runCatching { LocalDate.parse(day) }.getOrNull() ?: continue
        val sum = map.values.sum()
        perDay[d] = sum
        weekdays[d.dayOfWeek.value - 1] += sum
        for ((k, ms) in map) perTitle[k] = (perTitle[k] ?: 0L) + ms
    }
    val logged = perDay.values.sum()
    fun inLast(days: Long) = perDay.filterKeys { !it.isAfter(today) && it.isAfter(today.minusDays(days)) }.values.sum()
    // consecutive days with something watched, ending today (or yesterday: the day is not over)
    var streak = 0
    var d = if ((perDay[today] ?: 0L) > 0) today else today.minusDays(1)
    while ((perDay[d] ?: 0L) > 0) { streak++; d = d.minusDays(1) }

    fun weighted(select: (WatchLog.Title) -> List<String>): List<Pair<String, Long>> {
        val m = HashMap<String, Long>()
        for ((k, ms) in perTitle) {
            val t = snap.titles[k] ?: continue
            for (v in select(t)) if (v.isNotBlank()) m[v] = (m[v] ?: 0L) + ms
        }
        return m.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }
    val legacy = runCatching { DataStoreHelper.getAllViewPositions().sumOf { it.position.coerceAtLeast(0L) } }.getOrDefault(0L)
    return Totals(
        allMs = maxOf(logged, legacy), loggedMs = logged, todayMs = perDay[today] ?: 0L, weekMs = inLast(7), monthMs = inLast(30),
        activeDays = perDay.count { it.value > 0 }, streak = streak, titles = perTitle.size,
        byType = weighted { listOf(typeShown(it.type, plural = true)) }, genres = weighted { it.genres }, studios = weighted { it.studios }, people = weighted { it.people },
        providers = weighted { listOf(it.api) },
        audio = weighted { listOfNotNull(langName(it.audioLang)) }, subs = weighted { listOfNotNull(langName(it.subLang)) },
        top = perTitle.entries.sortedByDescending { it.value }.mapNotNull { e -> snap.titles[e.key]?.let { it to e.value } }.take(10),
        rewatched = snap.titles.values.filter { it.rewatches > 0 }.sortedByDescending { it.rewatches }.take(8),
        weekdays = weekdays, perDay = perDay,
    )
}

internal fun formatStatsSummary(
    allMs: Long,
    weekMs: Long,
    streakDays: Int,
    titlesCount: Int,
    topGenre: String?,
    topTitle: String?,
): String = buildString {
    append("CloudStream Watch Stats\n")
    append("All time: ").append(duration(allMs))
    append(" · Last 7 days: ").append(duration(weekMs)).append('\n')
    append("Streak: ").append(streakDays).append(if (streakDays == 1) " day" else " days")
    append(" · Titles: ").append(titlesCount)
    if (!topGenre.isNullOrBlank()) append("\nTop genre: ").append(topGenre)
    if (!topTitle.isNullOrBlank()) append("\nMost watched: ").append(topTitle)
}

@Composable
fun StatsScreen() {
    val scope = rememberCoroutineScope()
    var version by remember { mutableStateOf(0) }
    val t by produceState<Totals?>(null, version) {
        // WatchLog.snapshot() and DataStoreHelper.getAllViewPositions() read disk/DataStore: keep them off the UI thread
        value = try {
            withContext(Dispatchers.IO) { compute() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }
    val state = rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val data = t
        FluentScrollbar(state, TopBarHeight)
        LazyColumn(
            state = state, modifier = Modifier.fillMaxSize().smoothWheel(state),
            contentPadding = PaddingValues(start = 36.dp, end = 36.dp, top = TopBarHeight + 20.dp, bottom = 40.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item(key = "head") {
                PageHeader(
                    "Stats", icon = Icons.Chart, tint = androidx.compose.ui.graphics.Color(0xFFFFA24C),
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (data != null && data.allMs > 0) Button("Copy summary", {
                                val text = formatStatsSummary(
                                    allMs = data.allMs,
                                    weekMs = data.weekMs,
                                    streakDays = data.streak,
                                    titlesCount = data.titles,
                                    topGenre = data.genres.firstOrNull()?.first,
                                    topTitle = data.top.firstOrNull()?.first?.name,
                                )
                                if (com.lagradost.desktop.DesktopPlatform.copyToClipboard(text)) {
                                    com.lagradost.desktop.ui.Toasts.show("Stats summary copied", false)
                                }
                            }, kind = ButtonKind.Standard, icon = Icons.Copy, height = 34.dp)
                            if (data != null && data.loggedMs > 0) Button("Reset", {
                                Overlays.message("Reset the stats?", "The diary of what you watched (this page) is cleared. Your library, history and tracker lists stay.", primary = "Reset", onPrimary = {
                                    scope.launch {
                                        WatchLog.resetAsync()
                                        version++
                                    }
                                })
                            }, kind = ButtonKind.Standard, icon = Icons.Delete, height = 34.dp)
                        }
                    },
                )
            }
            if (data == null) return@LazyColumn
            if (data.allMs <= 0) {
                item(key = "empty") { EmptyState(Icons.Chart, "Nothing to count yet", "Watch something and its time, genres and studios show up here.") }
                return@LazyColumn
            }
            item(key = "tiles") {
                val wide = maxWidth >= 760.dp
                val pageW = maxWidth
                val tiles = listOf(
                    Triple("All time", duration(data.allMs), if (data.loggedMs < data.allMs) "includes what you watched before the diary" else "of video"),
                    Triple("Last 7 days", duration(data.weekMs), "${duration(data.todayMs)} today"),
                    Triple("Last 30 days", duration(data.monthMs), "${data.activeDays} ${if (data.activeDays == 1) "day" else "days"} watched"),
                    Triple("Streak", "${data.streak} ${if (data.streak == 1) "day" else "days"}", "${data.titles} ${if (data.titles == 1) "title" else "titles"} in the diary"),
                )
                // the tiles are as tall as the tallest (a caption on two lines made the first one stick out)
                if (wide) Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(14.dp)) { tiles.forEach { (a, b, c) -> Box(Modifier.weight(1f).fillMaxHeight()) { Tile(a, b, c, (pageW - 72.dp - 42.dp) / 4 - 36.dp) } } }
                else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { tiles.chunked(2).forEach { r -> Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) { r.forEach { (a, b, c) -> Box(Modifier.weight(1f).fillMaxHeight()) { Tile(a, b, c, (pageW - 72.dp - 12.dp) / 2 - 36.dp) } } } } }
            }
            item(key = "heat") { Card("Activity") { Heatmap(data.perDay, data.weekdays) } }
            item(key = "split") {
                val wide = maxWidth >= 900.dp
                val left = @Composable { Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    if (data.byType.isNotEmpty()) Card("By type") { Bars(data.byType) }
                    if (data.genres.isNotEmpty()) Card("Genres") { Bars(data.genres.take(8)) }
                    if (data.providers.isNotEmpty()) Card("Extensions") { Bars(data.providers.take(6)) }
                } }
                val right = @Composable { Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    if (data.top.isNotEmpty()) Card("Most watched") { data.top.forEachIndexed { i, (title, ms) -> TitleRow(i + 1, title, duration(ms)) } }
                    if (data.studios.isNotEmpty()) Card("Studios") { Bars(data.studios.take(8)) }
                    if (data.people.isNotEmpty()) Card("Cast you watch the most") { Bars(data.people.take(8)) }
                    if (data.audio.isNotEmpty() || data.subs.isNotEmpty()) Card("Languages") {
                        if (data.audio.isNotEmpty()) { FText("Audio", style = Fluent.type.caption, color = Fluent.colors.textTertiary); Bars(data.audio.take(5)) }
                        if (data.subs.isNotEmpty()) { FText("Subtitles", style = Fluent.type.caption, color = Fluent.colors.textTertiary, modifier = Modifier.padding(top = 8.dp)); Bars(data.subs.take(5)) }
                    }
                    if (data.rewatched.isNotEmpty()) Card("Watched again") { data.rewatched.forEach { r -> TitleRow(null, r, "${r.rewatches}× again") } }
                } }
                if (wide) Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Box(Modifier.weight(1f)) { left() }
                    Box(Modifier.weight(1f)) { right() }
                } else Column(verticalArrangement = Arrangement.spacedBy(18.dp)) { left(); right() }
            }
        }
    }
}

@Composable
private fun Tile(label: String, value: String, sub: String, room: androidx.compose.ui.unit.Dp) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(FluentShapes.card)
    Column(
        Modifier.fillMaxSize().lightShadow(shape).clip(shape).cardSurface(shape).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FText(label, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
        // a long value ("24 Std. 46 Min.") is set smaller instead of being cut in a narrow card; in a wide card it keeps the size of the others
        // ("37 h 48 min" was the one small number in a row of four at any width). [room] is the text width of the card, worked out by the
        // page: the cards sit in a row of intrinsic height, which a BoxWithConstraints here cannot be measured in (the page came up empty)
        val fits = value.length <= 10 || room >= 16.dp * value.length
        FText(value, style = if (fits) Fluent.type.title else Fluent.type.subtitle, maxLines = 2)
        FText(sub, style = Fluent.type.caption, color = c.textTertiary, maxLines = 2)
    }
}

@Composable
private fun Card(title: String, content: @Composable () -> Unit) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(FluentShapes.card)
    Column(
        Modifier.fillMaxWidth().lightShadow(shape).clip(shape).cardSurface(shape).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FText(title, style = Fluent.type.bodyStrong, maxLines = 1)
        content()
    }
}

/** Horizontal bars: the longest is the full width, the time sits at the right */
@Composable
private fun Bars(entries: List<Pair<String, Long>>) {
    val c = Fluent.colors
    val max = (entries.maxOfOrNull { it.second } ?: 1L).coerceAtLeast(1L)
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        entries.forEach { (name, ms) ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FText(name, Modifier.weight(1f), maxLines = 1)
                    FText(duration(ms), style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, softWrap = false)
                }
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(c.control)) {
                    Box(Modifier.fillMaxWidth((ms.toFloat() / max).coerceIn(0.02f, 1f)).height(6.dp).background(c.accent, RoundedCornerShape(3.dp)))
                }
            }
        }
    }
}

@Composable
private fun TitleRow(rank: Int?, t: WatchLog.Title, detail: String) {
    val c = Fluent.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (rank != null) FText("$rank", Modifier.width(18.dp), style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        Box(Modifier.height(54.dp).width(37.dp).clip(RoundedCornerShape(FluentShapes.small)).background(c.control)) {
            RemoteImage(t.poster, null, null, Modifier.fillMaxSize(), ContentScale.Crop)
        }
        Column(Modifier.weight(1f)) {
            FText(t.name, maxLines = 1)
            FText(listOfNotNull(typeShown(t.type, plural = false).takeIf { it.isNotBlank() }, t.api.takeIf { it.isNotBlank() }).joinToString("  ·  "), style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        }
        FText(detail, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, softWrap = false)
    }
}

/** 26 weeks, one column per week (Monday on top), darker accent = more time that day; below: which weekday has the most */
@Composable
private fun Heatmap(perDay: Map<LocalDate, Long>, weekdays: LongArray) {
    val c = Fluent.colors
    val today = LocalDate.now(ZoneId.systemDefault())
    val max = (perDay.values.maxOrNull() ?: 1L).coerceAtLeast(1L)
    val accent = c.accent
    // a day without watching: a faint tint of the text colour (the control colour is white on the white card of Light mode: the empty grid vanished)
    val empty = c.text.copy(alpha = 0.08f)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    // as many weeks as fit (a year at most)
    val weeks = ((maxWidth + 3.dp) / (15.dp + 3.dp)).toInt().coerceIn(12, 53)
    // Precompute cell alpha intensities once outside Canvas draw so scrolling never allocates 371 LocalDate objects per frame.
    val alphas = remember(perDay, weeks, today, max) {
        val start = today.minusDays((today.dayOfWeek.value - 1).toLong()).minusWeeks((weeks - 1).toLong())
        FloatArray(weeks * 7) { idx ->
            val w = idx / 7
            val d = idx % 7
            val day = start.plusWeeks(w.toLong()).plusDays(d.toLong())
            if (day.isAfter(today)) -1f
            else {
                val ms = perDay[day] ?: 0L
                if (ms <= 0L) 0f else 0.25f + 0.75f * (ms.toFloat() / max).coerceIn(0f, 1f)
            }
        }
    }
    // a wide window holds more than a year: the cells grow to fill the card (up to 22 dp) instead of stopping short of its right edge
    val cellDp = ((maxWidth + 3.dp) / weeks - 3.dp).coerceIn(15.dp, 22.dp)
    Canvas(Modifier.fillMaxWidth().height((cellDp + 3.dp) * 7)) {
        val gap = 3.dp.toPx()
        val cell = cellDp.toPx()
        val corner = CornerRadius(gap)
        val stride = cell + gap
        for (w in 0 until weeks) {
            val base = w * 7
            val x = w * stride
            for (d in 0 until 7) {
                val k = alphas[base + d]
                if (k < 0f) continue
                val color = if (k == 0f) empty else accent.copy(alpha = k)
                drawRoundRect(color, Offset(x, d * stride), Size(cell, cell), corner)
            }
        }
    }
    }
    val best = weekdays.indices.maxByOrNull { weekdays[it] }?.takeIf { weekdays[it] > 0 }
    if (best != null) {
        FText("You watch the most on ${DayOfWeek.of(best + 1).getDisplayName(TextStyle.FULL, Locale.getDefault())}s", style = Fluent.type.caption, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
    }
}

/** The diary keeps the type as the engine names it ("TvSeries", "AnimeMovie"): shown as the app names it elsewhere ("TV series", "Anime movie") */
private fun typeShown(raw: String, plural: Boolean): String {
    val t = runCatching { com.lagradost.cloudstream3.TvType.valueOf(raw) }.getOrNull() ?: return raw
    return (if (plural) com.lagradost.desktop.ui.fluent.tvTypeName(t) else com.lagradost.desktop.ui.fluent.typeLabel(t)) ?: raw
}
