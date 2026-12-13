package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.net.CachedProvider
import com.lagradost.desktop.net.PluginLoadSnapshot
import com.lagradost.desktop.net.PluginLoadState
import com.lagradost.desktop.stremio.StremioApi
import com.lagradost.desktop.ui.fluent.BelowAnchor
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.FlyoutSurface
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.StremioBadge
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.tvTypeName

internal data class SelectorProvider(
    val name: String,
    val isLoading: Boolean = false,
    val pluginPath: String? = null,
    val lang: String? = null,
    val types: List<TvType> = emptyList(),
    val isStremio: Boolean = false,
)

private val providerSuffixRegex = Regex("""(?i)provider$""")
private val extensionFileSuffixRegex = Regex("""(\.-?\d+)?\.(cs3|jar)$""", RegexOption.IGNORE_CASE)

internal fun pendingPluginDisplayName(internalName: String): String {
    val clean = internalName.replace(extensionFileSuffixRegex, "").replace(providerSuffixRegex, "").trim()
    return clean.ifBlank { internalName }
}

/**
 * Merges currently loaded providers with still-loading installed extensions (from persisted catalog cache or installed plugin files)
 * so the top selector never appears empty during startup extension loading and marks pending extensions with [SelectorProvider.isLoading].
 */
internal fun buildProviderSelectorEntries(
    loaded: List<SelectorProvider>,
    loadState: PluginLoadSnapshot,
    installedOnline: List<PluginData>,
): List<SelectorProvider> {
    val byLowerName = LinkedHashMap<String, SelectorProvider>()
    val coveredPaths = HashSet<String>()
    for (entry in loaded) {
        val key = entry.name.lowercase()
        if (key !in byLowerName) byLowerName[key] = entry
        entry.pluginPath?.let { coveredPaths += PluginLoadState.normalizePath(it) }
    }
    if (loadState.isLoading && loadState.loadingPaths.isNotEmpty()) {
        for (cached in loadState.cachedProviders) {
            if (!cached.hasMainPage) continue
            val normPath = PluginLoadState.normalizePath(cached.pluginPath)
            if (normPath !in loadState.loadingPaths) continue
            coveredPaths += normPath
            val key = cached.name.lowercase()
            if (key in byLowerName) continue
            val parsedTypes = cached.types.mapNotNull { t -> runCatching { TvType.valueOf(t) }.getOrNull() }
            byLowerName[key] = SelectorProvider(
                name = cached.name,
                isLoading = true,
                pluginPath = normPath,
                lang = cached.lang.takeIf { it.isNotBlank() },
                types = parsedTypes,
                isStremio = false,
            )
        }
        // First-launch fallback (before provider_catalog.json exists): show pending installed extensions by internalName
        for (plugin in installedOnline) {
            val normPath = PluginLoadState.normalizePath(plugin.filePath)
            if (normPath !in loadState.loadingPaths || normPath in coveredPaths) continue
            val display = pendingPluginDisplayName(plugin.internalName)
            val key = display.lowercase()
            if (key in byLowerName) continue
            byLowerName[key] = SelectorProvider(
                name = display,
                isLoading = true,
                pluginPath = normPath,
            )
        }
    }
    return byLowerName.values.sortedBy { it.name.lowercase() }
}

/**
 * The extension whose home page is shown. It sits in the top bar of the Home page and also decides where the
 * search box of that page searches: only in this extension (the Search page of the left bar searches all).
 *
 * A button with the icon and name of the extension; it opens a panel with a search box (type to narrow the list, Up / Down / Enter), the
 * extensions with their icon, language and what they offer, and the Stremio add-ons in a group of their own.
 */
@Composable
fun ProviderSelector(modifier: Modifier = Modifier) {
    val vm = appVm<HomeViewModel>()
    val page by vm.page.observeAsState()
    val apiName by vm.apiName.observeAsState()
    val loadState by PluginLoadState.state.collectAsState()
    LaunchedEffect(Unit) { PluginLoadState.initCacheAsync() }
    val random = APIRepository.randomApi.name
    val entries = remember(page, apiName, loadState.revision, loadState.isLoading, loadState.loadingPaths) {
        val ctx = DesktopBootstrap.activityOrNull()
        val loaded = runCatching {
            ctx?.filterProviderByPreferredMedia().orEmpty().map { api ->
                SelectorProvider(
                    name = api.name,
                    isLoading = false,
                    pluginPath = api.sourcePlugin,
                    lang = api.lang,
                    types = api.supportedTypes.toList(),
                    isStremio = api is StremioApi,
                )
            }
        }.getOrDefault(emptyList())
        val installed = if (loadState.isLoading) runCatching { PluginManager.getPluginsOnline().toList() }.getOrDefault(emptyList()) else emptyList()
        buildProviderSelectorEntries(loaded, loadState, installed)
    }
    val entryByName = remember(entries) { entries.associateBy { it.name } }
    val names = remember(entries) { entries.map { it.name } }
    // while the extensions are still loading the name of the last one is shown (its saved page is on screen), not "Choose a source"
    val selected = apiName?.takeIf { it == random || it in entryByName }
        ?: DataStoreHelper.currentHomePage?.takeIf { it == random || it in entryByName }
        ?: (apiName ?: DataStoreHelper.currentHomePage)?.takeIf {
            it != random && it != APIRepository.noneApi.name && !it.equals("NONE", true) && (!PluginManager.loadedOnlinePlugins || loadState.isLoading)
        }
    val selectedEntry = selected?.let { entryByName[it] }
    var open by remember { mutableStateOf(false) }
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.pill
    val loadingStatus = if (loadState.totalCount > 0) "Loading extensions · ${loadState.loadedCount}/${loadState.totalCount}" else "Loading extensions"
    Box(modifier) {
        Row(
            Modifier.height(34.dp).widthIn(min = 150.dp).background(if (hovered) c.controlHover else c.control, shape)
                .hairBorder(if (hovered || open) c.text.copy(alpha = if (open) 0.55f else 0.32f) else c.stroke, shape)
                .fluentClickable(source, true, shape, Role.DropdownList) { open = !open }
                .padding(start = 8.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected != null && selected != random) ExtensionIcon(selected, 22, selectedEntry?.pluginPath)
            else Icon(Icons.Globe, size = 16.dp, tint = c.textSecondary, modifier = Modifier.padding(horizontal = 3.dp))
            Box(Modifier.width(8.dp))
            FText(selected ?: "Choose a source", Modifier.weight(1f, fill = false), color = if (selected == null) c.textTertiary else c.text, maxLines = 1)
            if (selectedEntry?.isStremio == true || (selected != null && APIHolder.getApiFromNameNull(selected) is StremioApi)) {
                Box(Modifier.width(6.dp))
                StremioBadge()
            }
            if (loadState.isLoading) {
                Box(Modifier.width(8.dp))
                Tooltip(loadingStatus) {
                    ProgressRing(size = 13.dp, strokeWidth = 1.8.dp, color = c.accent)
                }
            }
            Box(Modifier.width(8.dp))
            Icon(Icons.ChevronDownSmall, size = 12.dp, tint = c.textSecondary)
        }
        if (open) {
            Popup(popupPositionProvider = BelowAnchor(6, alignEnd = true), onDismissRequest = { open = false }, properties = PopupProperties(focusable = true)) {
                ExtensionPanel(entries, random, selected, loadState, loadingStatus) { picked ->
                    open = false
                    vm.loadAndCancel(picked, forceReload = true, fromUI = true)
                }
            }
        }
    }
}

private sealed interface Row2 {
    val key: String
    class Header(val text: String, override val key: String) : Row2
    class Item(val name: String, val entry: SelectorProvider?, override val key: String) : Row2
}

@Composable
private fun ExtensionPanel(
    entries: List<SelectorProvider>,
    random: String,
    selected: String?,
    loadState: PluginLoadSnapshot,
    loadingStatus: String,
    onPick: (String) -> Unit,
) {
    val c = Fluent.colors
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    val q = query.trim().lowercase()
    val rows = remember(entries, q, com.lagradost.desktop.net.ExtensionPriority.names) {
        val matching = entries.filter { q.isEmpty() || it.name.lowercase().contains(q) }
        // the extensions pinned in Settings > General > Extension priority sit at the top, in their order
        val pinned = matching.filter { com.lagradost.desktop.net.ExtensionPriority.isPinned(it.name) }.sortedBy { com.lagradost.desktop.net.ExtensionPriority.rank(it.name) }
        val pinnedNames = pinned.mapTo(HashSet()) { it.name }
        val unpinned = matching.filterNot { it.name in pinnedNames }
        val stremio = unpinned.filter { it.isStremio }
        val stremioNames = stremio.mapTo(HashSet()) { it.name }
        val others = unpinned.filterNot { it.name in stremioNames }
        buildList<Row2> {
            val seen = HashMap<String, Int>()
            fun addItem(name: String, entry: SelectorProvider?) {
                val base = "i:$name"
                val n = seen[base] ?: 0
                seen[base] = n + 1
                add(Row2.Item(name, entry, if (n == 0) base else "$base#$n"))
            }
            if (q.isEmpty() || random.lowercase().contains(q)) addItem(random, null)
            if (pinned.isNotEmpty()) { add(Row2.Header("Pinned · ${pinned.size}", "h:pinned")); pinned.forEach { addItem(it.name, it) } }
            if (others.isNotEmpty()) { add(Row2.Header("Extensions · ${others.size}", "h:extensions")); others.forEach { addItem(it.name, it) } }
            if (stremio.isNotEmpty()) { add(Row2.Header("Stremio add-ons · ${stremio.size}", "h:stremio")); stremio.forEach { addItem(it.name, it) } }
        }
    }
    val items = remember(rows) { rows.filterIsInstance<Row2.Item>() }
    // it opens on the extension in use (it was Random at the top: the current one was out of sight and Enter switched Home to Random)
    val selectedIndex = remember(items, selected) { items.indexOfFirst { it.name == selected }.coerceAtLeast(0) }
    var index by remember { mutableStateOf(selectedIndex) }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (rows.indexOfFirst { it is Row2.Item && it.name == selected } - 3).coerceAtLeast(0))
    // the highlighted row follows the keys and stays on screen
    LaunchedEffect(index, rows) {
        val target = items.getOrNull(index) ?: return@LaunchedEffect
        val at = rows.indexOfFirst { it is Row2.Item && it.name == target.name }
        if (at >= 0) runCatching { state.animateScrollToItem((at - 3).coerceAtLeast(0)) }
    }
    LaunchedEffect(q) { index = if (q.isEmpty()) selectedIndex else 0 }

    FlyoutSurface(Modifier.width(380.dp)) {
        Column(Modifier.padding(8.dp)) {
            TextBox(
                query, { query = it }, Modifier.fillMaxWidth(), placeholder = "Search extensions", leadingIcon = Icons.Search, focusRequester = focus, height = 36.dp,
                onSubmit = { items.getOrNull(index)?.let { onPick(it.name) } },
                onKey = { e ->
                    if (e.type != KeyEventType.KeyDown) false
                    else when (e.key) {
                        Key.DirectionDown -> { index = (index + 1).coerceAtMost((items.size - 1).coerceAtLeast(0)); true }
                        Key.DirectionUp -> { index = (index - 1).coerceAtLeast(0); true }
                        else -> false
                    }
                },
            )
            if (loadState.isLoading) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ProgressRing(size = 13.dp, strokeWidth = 1.8.dp, color = c.accent)
                    FText(loadingStatus, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
                }
            }
            Box(Modifier.height(6.dp))
            LazyColumn(Modifier.heightIn(max = 440.dp), state = state) {
                itemsIndexed(rows, key = { _, row -> row.key }) { _, row ->
                    when (row) {
                        is Row2.Header -> FText(
                            row.text, style = Fluent.type.caption, color = c.textTertiary, maxLines = 1,
                            modifier = Modifier.padding(start = 10.dp, top = 10.dp, bottom = 4.dp),
                        )
                        is Row2.Item -> ExtensionRow(row.name, row.entry, row.name == random, row.name == selected, items.getOrNull(index)?.name == row.name) { onPick(row.name) }
                    }
                }
                if (items.isEmpty()) item { FText("No extension matches “$query”", color = c.textSecondary, modifier = Modifier.padding(12.dp)) }
            }
        }
    }
}

@Composable
private fun ExtensionRow(
    name: String,
    entry: SelectorProvider?,
    isRandom: Boolean,
    selected: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(FluentShapes.row)
    val isLoading = entry?.isLoading == true
    val detail = if (isRandom) "A different extension each time"
    else listOfNotNull(
        entry?.lang?.takeIf { it.isNotBlank() && it != "un" }?.let { SubtitleHelper.fromTagToLanguageName(it) ?: it },
        entry?.types?.take(3)?.takeIf { it.isNotEmpty() }?.joinToString(", ") { tvTypeName(it) },
        if (isLoading) "Loading" else null,
    ).joinToString("  ·  ").ifBlank { null }
    Row(
        Modifier.fillMaxWidth().height(48.dp).padding(vertical = 1.dp)
            .background(if (highlighted || hovered) c.subtleHover else if (selected) c.subtlePressed else androidx.compose.ui.graphics.Color.Transparent, shape)
            .hoverable(source)
            .fluentClickable(source, true, shape, Role.DropdownList, onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isRandom) Box(Modifier.size(30.dp).clip(RoundedCornerShape(7.dp)).background(c.control), contentAlignment = Alignment.Center) { Icon(Icons.Shuffle, size = 15.dp, tint = c.textSecondary) }
        else ExtensionIcon(name, 30, entry?.pluginPath)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            FText(name, style = if (selected) Fluent.type.bodyStrong else Fluent.type.body, color = if (isLoading && !selected) c.textSecondary else c.text, maxLines = 1)
            if (detail != null) FText(detail, style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        }
        if (entry?.isStremio == true) { StremioBadge(showText = false); Box(Modifier.width(8.dp)) }
        if (isLoading) {
            ProgressRing(size = 14.dp, strokeWidth = 1.8.dp, color = c.accent)
            if (selected) Box(Modifier.width(8.dp))
        }
        if (selected) Icon(Icons.Check, size = 14.dp, tint = c.text)
    }
}

/** The extension the Home page shows (null for "Random", which has no single extension to search in) */
@Composable
fun selectedHomeProvider(): String? {
    val vm = appVm<HomeViewModel>()
    val apiName by vm.apiName.observeAsState()
    val name = apiName ?: DataStoreHelper.currentHomePage
    // "None" (no extension chosen yet) is no extension: a search limited to it found nothing, and the box said "Search in None…"
    return name?.takeIf { it != APIRepository.randomApi.name && it != APIRepository.noneApi.name && !it.equals("NONE", true) && it.isNotBlank() }
}

/** The icon of the extension of a provider (a letter tile while it has none) */
@Composable
private fun ExtensionIcon(name: String, sizeDp: Int, pluginPath: String? = null) {
    com.lagradost.desktop.net.ExtensionIcons.start()
    val c = Fluent.colors
    val url = com.lagradost.desktop.net.ExtensionIcons.iconFor(name)
        ?: pluginPath?.let { com.lagradost.desktop.net.ExtensionIcons.iconForFile(it) }
    Box(
        Modifier.size(sizeDp.dp).clip(RoundedCornerShape((sizeDp / 4).dp)).background(c.control),
        contentAlignment = Alignment.Center,
    ) {
        if (url != null) com.lagradost.desktop.ui.components.RemoteImage(url, null, null, Modifier.size(sizeDp.dp), ContentScale.Crop)
        else FText(name.firstOrNull()?.uppercase().orEmpty(), style = Fluent.type.bodyStrong, color = c.textSecondary, maxLines = 1)
    }
}
