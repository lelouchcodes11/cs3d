package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.net.LastSource
import com.lagradost.desktop.net.StreamPing
import com.lagradost.desktop.player.ExternalPlayers
import com.lagradost.desktop.ui.Toasts
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.LocalFluentColors
import com.lagradost.desktop.ui.fluent.LocalFluentDarkColors
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.onSecondaryClick
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.scrollIndicator
import com.lagradost.desktop.ui.fluent.smoothWheel
import com.lagradost.desktop.ui.fluent.withUniqueKeys
import kotlinx.coroutines.delay

/**
 * Shared structured Sources browser used by both the in-player Sources menu
 * and the split-screen Loading / Failure Sources panel.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourcesBrowser(
    s: PlayerSession,
    showLiveStats: Boolean,
    onCloseAfterPick: () -> Unit,
    onSearchOpen: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val all = remember(s.sourcesVersion) { s.sources() }
    val usable = remember(all) { all.filter { it.usable || it.current } }
    val hidden = all.size - usable.size
    val defaultExt = s.titleResponse?.apiName
    val pings = s.sourcePings
    val durationMinutes = s.effectiveDurationMs() / 60_000L

    LaunchedEffect(s.sourcesVersion) {
        s.refreshSourcePings(forceRefresh = false)
    }

    var sort by remember { mutableStateOf(LastSource.sort) }
    var lastFirst by remember { mutableStateOf(LastSource.enabled) }
    var launchTarget by remember { mutableStateOf(SourceLaunchTarget.BuiltIn) }

    var selectedExt by remember { mutableStateOf<String?>(null) }
    var selectedRes by remember { mutableStateOf<ResolutionTier?>(null) }
    var selectedRel by remember { mutableStateOf<ReleaseType?>(null) }
    var query by remember { mutableStateOf("") }

    // Parse source metadata ONCE per source list/runtime-minute change (never re-run regexes when pings or sort change)
    val parsedBase = remember(usable, defaultExt, durationMinutes) {
        val durMs = durationMinutes * 60_000L
        usable.map { SourceMetadata.parse(it, defaultExt, durMs) }
    }

    val hasSizes = remember(usable) { usable.any { it.sizeGb != null } }
    val hasSeeders = remember(usable) { usable.any { it.seeders != null } }
    val hasPings = remember(parsedBase, pings) { parsedBase.any { it.hostKey?.let(pings::get) != null } }

    // Only re-sort on ping updates when sorting by Ping
    val pingSortKey = if (sort == LastSource.Sort.Ping) pings else null
    val parsedAll = remember(parsedBase, sort, lastFirst, pingSortKey) {
        val base = when (sort) {
            LastSource.Sort.Best -> parsedBase
            LastSource.Sort.Ping -> parsedBase.sortedBy { src ->
                when (val p = src.hostKey?.let(pings::get)) {
                    is StreamPing.Result.Ok -> p.ms
                    null -> Int.MAX_VALUE - 1
                    StreamPing.Result.Unreachable -> Int.MAX_VALUE
                }
            }
            LastSource.Sort.Quality -> parsedBase.sortedByDescending { SourceMetadata.effectiveQuality(it) }
            LastSource.Sort.Size -> parsedBase.sortedByDescending { it.item.sizeGb ?: -1.0 }
            LastSource.Sort.Seeders -> parsedBase.sortedByDescending { it.item.seeders ?: -1 }
        }
        if (lastFirst) base.sortedBy { if (it.item.lastUsed) 0 else 1 } else base
    }

    // Available filter chips derived from what was actually found (never show empty noise)
    val availableExts = remember(parsedAll) {
        parsedAll.mapNotNull { it.extension }.distinct()
    }
    val availableResolutions = remember(parsedAll) {
        parsedAll.mapNotNull { it.resolution }.distinct().sortedByDescending { it.rank }
    }
    val availableReleases = remember(parsedAll) {
        parsedAll.mapNotNull { it.release }.distinct()
    }

    // Clear stale filters if reloading dropped that option
    LaunchedEffect(availableExts) { if (selectedExt != null && availableExts.none { it.equals(selectedExt, true) }) selectedExt = null }
    LaunchedEffect(availableResolutions) { if (selectedRes != null && selectedRes !in availableResolutions) selectedRes = null }
    LaunchedEffect(availableReleases) { if (selectedRel != null && selectedRel !in availableReleases) selectedRel = null }

    val filtered = remember(parsedAll, query, selectedExt, selectedRes, selectedRel) {
        SourceMetadata.filter(parsedAll, query, selectedExt, selectedRes, selectedRel)
            .sortedBy { it.item.otherProvider == null }
    }

    val keyedSources = remember(filtered) {
        withUniqueKeys(filtered) { src ->
            "${src.item.link.first?.url ?: src.item.link.second?.uri ?: ""}|${src.item.link.first?.source ?: ""}|${src.item.name}|${src.item.quality}"
        }
    }

    // Live active-stream technical readout (only polls while the in-player Sources panel is open)
    var liveStats by remember { mutableStateOf<LiveMediaStats?>(null) }
    LaunchedEffect(showLiveStats, s.sourceName, s.resolution, s.loadingText) {
        if (!showLiveStats || s.loadingText != null || s.failure != null) {
            liveStats = null
            return@LaunchedEffect
        }
        while (true) {
            liveStats = runCatching { s.readLiveMediaStats() }.getOrNull()
            delay(2000)
        }
    }

    val canFind = s.titleResponse != null && !s.live
    var findOpen by remember(s.titleResponse) { mutableStateOf(false) }
    var titleQuery by remember(s.defaultSubtitleQuery) { mutableStateOf(s.defaultSubtitleQuery) }
    val showSearch = all.size > 3
    var boxFocused by remember { mutableStateOf(false) }
    LaunchedEffect(showSearch, findOpen) { onSearchOpen(showSearch || findOpen) }
    DisposableEffect(Unit) { onDispose { if (boxFocused) s.typing = false } }

    val listState = rememberLazyListState()

    // The player surface is always dark even when the app uses Light mode: provide the matching dark Fluent palette
    // and RTL layout direction so Arabic/RTL sources lists read naturally and Light-mode controls stay legible.
    val darkColors = LocalFluentDarkColors.current ?: Fluent.colors
    val rtlDir = if (com.lagradost.desktop.i18n.Tr.rtl) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
    CompositionLocalProvider(
        LocalFluentColors provides darkColors,
        androidx.compose.ui.platform.LocalLayoutDirection provides rtlDir,
    ) {
    val showExtFilter = availableExts.size > 1
    val showResFilter = availableResolutions.size > 1
    val showRelFilter = availableReleases.isNotEmpty()
    val searchProgressLabel = if (s.otherSearchTotal > 0) {
        "Searching (${s.otherSearchDone}/${s.otherSearchTotal})…"
    } else {
        "Searching…"
    }
    Column(modifier.fillMaxWidth()) {
        // Single compact pinned top bar: inline source filter + All extensions action
        if (showSearch || canFind) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showSearch) {
                    TextBox(
                        query,
                        { query = it },
                        Modifier.weight(1f),
                        placeholder = "Filter ${usable.size} sources",
                        leadingIcon = Icons.Search,
                        onFocusChange = { boxFocused = it; s.typing = it },
                        height = 30.dp,
                        pill = true,
                    )
                } else {
                    Box(Modifier.weight(1f))
                }
                if (canFind && !findOpen) {
                    SourcePillChip(
                        text = if (s.searchingOthers) searchProgressLabel else "All extensions",
                        selected = s.searchingOthers,
                        icon = if (s.searchingOthers) null else Icons.Search,
                    ) {
                        findOpen = true
                        if (!s.searchingOthers && titleQuery.isNotBlank()) {
                            s.searchOtherSources(titleQuery)
                        }
                    }
                    if (s.searchingOthers) {
                        ProgressRing(size = 14.dp, color = Color.White)
                        SourcePillChip("Stop", false) { s.cancelOtherSources() }
                    }
                }
            }
        }
        if (canFind && findOpen) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextBox(
                        titleQuery,
                        { titleQuery = it },
                        Modifier.weight(1f),
                        placeholder = "Title to search across all extensions",
                        onFocusChange = { boxFocused = it; s.typing = it },
                        height = 30.dp,
                        pill = true,
                        onSubmit = { s.searchOtherSources(titleQuery) },
                    )
                    if (s.searchingOthers) {
                        ProgressRing(size = 16.dp, color = Color.White)
                        SourcePillChip("Stop", false) { s.cancelOtherSources() }
                    } else {
                        SourcePillChip("Search", false) { s.searchOtherSources(titleQuery) }
                    }
                    IconButton(Icons.Close, { findOpen = false }, tooltip = "Close", size = 26.dp, iconSize = 11.dp, tint = Color(0x99FFFFFF))
                }
                if (s.searchingOthers) {
                    FText(
                        if (s.otherSearchTotal > 0) "Searching extensions (${s.otherSearchDone}/${s.otherSearchTotal})…" else "Searching all extensions…",
                        style = Fluent.type.caption,
                        color = Color(0x99FFFFFF),
                        maxLines = 1,
                    )
                }
            }
        }

        // Scrollable area: active stream stats, player target, filters & sort scroll naturally with the source cards
        // so the full height of the popup is usable for browsing long source lists.
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).scrollIndicator(listState).smoothWheel(listState).padding(top = 2.dp, bottom = 6.dp),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            // 1. Compact collapsible live active-stream stats banner (in-player only)
            liveStats?.let { stats ->
                item(key = "hdr_live_stats") {
                    LiveMediaStatsCard(stats, Modifier.padding(horizontal = 10.dp, vertical = 1.dp))
                }
            }

            // 2. Player target switcher + quick filters + sort controls (scroll away when browsing)
            item(key = "hdr_controls") {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PlayerTargetBar(
                        selected = launchTarget,
                        onSelect = { launchTarget = it },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 1.dp),
                    )
                    if (showExtFilter || showResFilter || showRelFilter) {
                        Row(
                            Modifier.fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 1.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val anyActive = selectedExt != null || selectedRes != null || selectedRel != null
                            SourcePillChip("All", !anyActive) {
                                selectedExt = null
                                selectedRes = null
                                selectedRel = null
                            }
                            if (showExtFilter) {
                                availableExts.forEach { ext ->
                                    SourcePillChip(ext, selectedExt.equals(ext, true)) {
                                        selectedExt = if (selectedExt.equals(ext, true)) null else ext
                                    }
                                }
                            }
                            if (showResFilter) {
                                availableResolutions.forEach { tier ->
                                    SourcePillChip(tier.label, selectedRes == tier) {
                                        selectedRes = if (selectedRes == tier) null else tier
                                    }
                                }
                            }
                            selectedRes?.let { tier ->
                                SourcePillChip("Play best ${tier.label}", false, icon = Icons.Play) {
                                    if (s.switchToBestQuality(tier)) onCloseAfterPick()
                                }
                            }
                            if (showRelFilter) {
                                availableReleases.forEach { rel ->
                                    SourcePillChip(rel.label, selectedRel == rel) {
                                        selectedRel = if (selectedRel == rel) null else rel
                                    }
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 1.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LastSource.Sort.entries.forEach { m ->
                            if (m == LastSource.Sort.Ping && !hasPings && !s.pingingSources) return@forEach
                            if (m == LastSource.Sort.Size && !hasSizes) return@forEach
                            if (m == LastSource.Sort.Seeders && !hasSeeders) return@forEach
                            SourcePillChip(m.label, sort == m) { sort = m; LastSource.sort = m }
                        }
                        SourcePillChip("Last used first", lastFirst) { lastFirst = !lastFirst; LastSource.enabled = lastFirst }
                        SourcePillChip(
                            text = if (s.pingingSources) "Pinging…" else "Test ping",
                            selected = s.pingingSources,
                        ) {
                            s.refreshSourcePings(forceRefresh = true)
                        }
                    }
                }
            }
            if (s.searchedOthers && !s.searchingOthers && all.none { it.otherProvider != null }) {
                item(key = "hdr_no_others") { SourceListNote("No matching sources in other extensions") }
            }
            itemsIndexed(keyedSources, key = { _, (k, _) -> k }) { index, (_, parsed) ->
                if (index == 0 && parsed.item.otherProvider != null) {
                    SourceSectionLabel("Other extensions")
                } else if (index > 0 && parsed.item.otherProvider == null && keyedSources[index - 1].second.item.otherProvider != null) {
                    SourceSectionLabel("Original sources")
                }
                StreamSourceCard(
                    parsed = parsed,
                    ping = parsed.hostKey?.let(pings::get),
                    launchTarget = launchTarget,
                    startingSource = s.startingSource,
                    canDownload = s.canDownloadSource(parsed.item),
                    onPlay = { target ->
                        if (target == SourceLaunchTarget.BuiltIn && parsed.item.current && !s.startingSource && s.loadingText == null && s.failure == null) return@StreamSourceCard
                        onCloseAfterPick()
                        s.launchSource(parsed.item, target)
                    },
                    onCopy = { url ->
                        val value = java.awt.datatransfer.StringSelection(url)
                        val copied = runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(value, null) }.isSuccess
                        Toasts.show(if (copied) "Link copied" else "Could not copy link", false)
                    },
                    onDownload = { s.downloadSource(parsed.item) },
                )
            }
            if (filtered.isEmpty() && !s.loadingMore) {
                item(key = "empty_note") {
                    SourceListNote(
                        if (query.isNotBlank() || selectedExt != null || selectedRes != null || selectedRel != null)
                            "No sources match the current filters"
                        else "No sources",
                    )
                }
            }
            if (s.loadingMore) item(key = "loading_more") { SourceListNote("More sources are being collected…") }
            if (hidden > 0) item(key = "hidden_note") { SourceListNote("$hidden hidden by the quality profile") }
        }
    }
    }
}

@Composable
private fun LiveMediaStatsCard(stats: LiveMediaStats, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val interaction = rememberInteraction()
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(10.dp)
    val accent = Fluent.colors.accent
    val videoLine = listOfNotNull(stats.resolution, stats.videoCodec, stats.fps, stats.bitrate).joinToString(" · ")
    val audioLine = listOfNotNull(stats.audioCodec, stats.channels, stats.sampleRate).joinToString(" · ")
    val compactSummary = listOfNotNull(stats.resolution, stats.videoCodec, stats.bitrate, stats.audioCodec).joinToString(" · ")
    Column(
        modifier.fillMaxWidth()
            .clip(shape)
            .background(if (hovered) Color(0x1CFFFFFF) else Color(0x14FFFFFF), shape)
            .border(1.dp, Color(0x1CFFFFFF), shape)
            .fluentClickable(interaction, true, shape, Role.Button) { expanded = !expanded }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(accent))
            FText(
                if (expanded) (stats.source ?: "Active stream") else compactSummary.ifBlank { stats.source ?: "Active stream" },
                Modifier.weight(1f),
                style = Fluent.type.caption.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                color = Color(0xE6FFFFFF),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                translate = false,
            )
            stats.pingMs?.let { ms ->
                SourceMetadata.pingBadge(StreamPing.Result.Ok(ms))?.let { SpecBadgePill(it) }
            }
            stats.hwdec?.let { hw ->
                SpecBadgePill(SpecBadge(hw.uppercase(), SpecBadgeKind.Codec))
            }
            Icon(
                if (expanded) Icons.ChevronUp else Icons.ChevronDown,
                size = 10.dp,
                tint = Color(0x80FFFFFF),
            )
        }
        if (expanded) {
            if (videoLine.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FText("Video", style = Fluent.type.caption, color = Color(0x80FFFFFF), maxLines = 1, softWrap = false)
                    FText(
                        videoLine,
                        style = Fluent.type.caption.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                        color = Color(0xE6FFFFFF),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        translate = false,
                    )
                }
            }
            if (audioLine.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FText("Audio", style = Fluent.type.caption, color = Color(0x80FFFFFF), maxLines = 1, softWrap = false)
                    FText(
                        audioLine,
                        style = Fluent.type.caption.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                        color = Color(0xCCFFFFFF),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        translate = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerTargetBar(
    selected: SourceLaunchTarget,
    onSelect: (SourceLaunchTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    val targets = remember {
        buildList {
            add(SourceLaunchTarget.BuiltIn)
            add(SourceLaunchTarget.Mpv)
            add(SourceLaunchTarget.Vlc)
            if (DesktopPlatform.isWindows) add(SourceLaunchTarget.PotPlayer)
        }
    }
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FText("Play in", style = Fluent.type.caption, color = Color(0x80FFFFFF), maxLines = 1, softWrap = false)
        targets.forEach { target ->
            SourcePillChip(target.label, selected == target) { onSelect(target) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StreamSourceCard(
    parsed: ParsedSource,
    ping: StreamPing.Result?,
    launchTarget: SourceLaunchTarget,
    startingSource: Boolean,
    canDownload: Boolean,
    onPlay: (SourceLaunchTarget) -> Unit,
    onCopy: (String) -> Unit,
    onDownload: () -> Unit,
) {
    val src = parsed.item
    val link = src.link.first
    val interaction = rememberInteraction()
    val hovered by interaction.collectIsHoveredAsState()
    var expanded by remember { mutableStateOf(false) }

    val cardShape = RoundedCornerShape(12.dp)
    val accent = Fluent.colors.accent
    val bg = when {
        src.current -> Color(0x20FFFFFF)
        hovered -> Color(0x16FFFFFF)
        else -> Color(0x0DFFFFFF)
    }
    val borderColor = when {
        src.current -> accent.copy(alpha = 0.65f)
        hovered -> Color(0x2AFFFFFF)
        else -> Color(0x14FFFFFF)
    }
    val targetSupported = when (launchTarget) {
        SourceLaunchTarget.BuiltIn -> true
        SourceLaunchTarget.Mpv -> link != null && ExternalPlayers.mpvCanPlay(link)
        SourceLaunchTarget.Vlc, SourceLaunchTarget.PotPlayer -> link != null && ExternalPlayers.vlcCanPlay(link)
    }
    val effectiveTarget = if (targetSupported) launchTarget else SourceLaunchTarget.BuiltIn

    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 10.dp)
            .clip(cardShape)
            .background(bg, cardShape)
            .border(1.dp, borderColor, cardShape)
            .onSecondaryClick { expanded = !expanded }
            .fluentClickable(interaction, true, cardShape, Role.Button) { onPlay(effectiveTarget) }
            .padding(horizontal = 11.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (src.current) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(accent))
                    }
                    FText(
                        parsed.title,
                        style = if (src.current) Fluent.type.bodyStrong else Fluent.type.body.copy(fontWeight = FontWeight.Medium),
                        color = Color.White,
                        maxLines = if (expanded) 6 else 2,
                        overflow = TextOverflow.Ellipsis,
                        translate = false,
                    )
                }
                val subline = listOfNotNull(
                    parsed.host,
                    if (src.lastUsed) "Last used" else null,
                    if (src.current) (if (startingSource) "Starting…" else "Playing") else null,
                ).joinToString("  ·  ")
                if (subline.isNotBlank()) {
                    FText(
                        subline,
                        style = Fluent.type.caption,
                        color = if (src.current) Fluent.colors.accentText else Color(0x99FFFFFF),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Direct per-row action buttons: Copy, Download, Play/Open
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (link != null && link.url.isNotBlank()) {
                    CardIconAction(
                        glyph = Icons.Copy,
                        tooltip = "Copy link",
                        onClick = { onCopy(link.url) },
                    )
                }
                if (canDownload) {
                    CardIconAction(
                        glyph = Icons.Download,
                        tooltip = "Download this source",
                        onClick = onDownload,
                    )
                }
                val isExternal = effectiveTarget != SourceLaunchTarget.BuiltIn
                CardIconAction(
                    glyph = when {
                        isExternal -> Icons.OpenInNewWindow
                        src.current -> Icons.Check
                        else -> Icons.Play
                    },
                    tooltip = when {
                        isExternal -> "Open in ${effectiveTarget.label}"
                        src.current -> "Currently playing"
                        else -> "Play"
                    },
                    tint = if (src.current && !isExternal) accent else Color.White,
                    onClick = { onPlay(effectiveTarget) },
                )
            }
        }

        // Metadata spec badges + safe TCP ping badge
        val pingBadge = SourceMetadata.pingBadge(ping)
        if (parsed.badges.isNotEmpty() || pingBadge != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                pingBadge?.let { SpecBadgePill(it) }
                parsed.badges.forEach { badge ->
                    SpecBadgePill(badge)
                }
            }
        }

        // Expanded details (right-click): full multi-line raw name + quick external player chips
        if (expanded) {
            Column(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (src.name != parsed.title) {
                    FText(src.name, style = Fluent.type.caption, color = Color(0xCCFFFFFF), translate = false)
                }
                link?.takeIf(ExternalPlayers::mpvCanPlay)?.let { extLink ->
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SourcePillChip("mpv", false) { onPlay(SourceLaunchTarget.Mpv) }
                        if (ExternalPlayers.vlcCanPlay(extLink)) {
                            SourcePillChip("VLC", false) { onPlay(SourceLaunchTarget.Vlc) }
                            if (DesktopPlatform.isWindows) {
                                SourcePillChip("PotPlayer", false) { onPlay(SourceLaunchTarget.PotPlayer) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CardIconAction(
    glyph: String,
    tooltip: String,
    tint: Color = Color(0xCCFFFFFF),
    onClick: () -> Unit,
) {
    IconButton(
        glyph = glyph,
        onClick = onClick,
        tooltip = tooltip,
        size = 28.dp,
        iconSize = 13.dp,
        tint = tint,
    )
}

@Composable
private fun SpecBadgePill(badge: SpecBadge) {
    val (bg, fg) = when (badge.kind) {
        SpecBadgeKind.Resolution -> if (badge.label == "4K") Color(0x28F59E0B) to Color(0xFFFCD34D) else Color(0x2860A5FA) to Color(0xFF93C5FD)
        SpecBadgeKind.Hdr -> Color(0x28C084FC) to Color(0xFFE9D5FF)
        SpecBadgeKind.Release -> Color(0x2434D399) to Color(0xFFA7F3D0)
        SpecBadgeKind.Language -> Color(0x242DD4BF) to Color(0xFF99F6E4)
        SpecBadgeKind.Extension -> Color(0x28818CF8) to Color(0xFFC7D2FE)
        SpecBadgeKind.Caution -> Color(0x28F59E0B) to Color(0xFFFCD34D)
        SpecBadgeKind.Codec, SpecBadgeKind.Audio, SpecBadgeKind.Transport -> Color(0x1AFFFFFF) to Color(0xFFE5E7EB)
        SpecBadgeKind.Size, SpecBadgeKind.Seeders -> Color(0x14FFFFFF) to Color(0xFFD1D5DB)
        SpecBadgeKind.Speed -> Color(0x2438BDF8) to Color(0xFFBAE6FD)
        SpecBadgeKind.PingGood -> Color(0x2822C55E) to Color(0xFF86EFAC)
        SpecBadgeKind.PingFair -> Color(0x28F59E0B) to Color(0xFFFCD34D)
        SpecBadgeKind.PingSlow -> Color(0x28EF4444) to Color(0xFFFCA5A5)
    }
    val shape = RoundedCornerShape(6.dp)
    val content: @Composable () -> Unit = {
        Box(
            Modifier.clip(shape).background(bg, shape).padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            FText(
                badge.label,
                style = Fluent.type.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = fg,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    if (badge.tooltip != null) Tooltip(badge.tooltip) { content() } else content()
}

@Composable
private fun SourcePillChip(
    text: String,
    selected: Boolean,
    icon: String? = null,
    onClick: () -> Unit,
) {
    val interaction = rememberInteraction()
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(50)
    val bg = when {
        selected -> Color(0x33FFFFFF)
        hovered -> Color(0x1FFFFFFF)
        else -> Color(0x10FFFFFF)
    }
    Row(
        Modifier.height(25.dp)
            .clip(shape)
            .background(bg, shape)
            .semantics { this.selected = selected }
            .fluentClickable(interaction, true, shape, Role.RadioButton, onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) Icon(icon, size = 11.dp, tint = if (selected) Color.White else Color(0xB3FFFFFF))
        FText(
            text,
            style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = if (selected) Color.White else Color(0xB3FFFFFF),
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun SourceSectionLabel(text: String) {
    FText(
        text,
        Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold),
        color = Color(0x80FFFFFF),
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun SourceListNote(text: String) {
    FText(
        text,
        Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        style = Fluent.type.caption,
        color = Color(0x99FFFFFF),
        maxLines = 2,
    )
}
