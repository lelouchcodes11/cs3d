package com.lagradost.desktop.ui.screens.extensions

import com.lagradost.desktop.ui.fluent.cardSurface
import com.lagradost.desktop.ui.fluent.selectedEdge

import com.lagradost.desktop.ui.fluent.hoverEdge

import com.lagradost.desktop.ui.fluent.smoothWheel
import androidx.compose.foundation.background
import kotlinx.coroutines.launch
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll as verticalScroll
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.hoverable
import com.lagradost.desktop.ui.fluent.glass
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.ExtensionsViewModel
import com.lagradost.cloudstream3.ui.settings.extensions.PluginLoadState
import com.lagradost.cloudstream3.ui.settings.extensions.PluginViewData
import com.lagradost.cloudstream3.ui.settings.extensions.PluginsViewModel
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.desktop.core.ioTask
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.core.rememberEntryState
import com.lagradost.desktop.ui.Toasts
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Badge
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonBase
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.Chip
import com.lagradost.desktop.ui.fluent.ContextMenuArea
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.lightShadow
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.FluentScrollbar
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.StremioLogo
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.shell.TopBarHeight
import androidx.compose.ui.focus.FocusRequester

internal const val ALL_REPOS = "__all_repos__"
private const val INSTALLED = "__installed__"
private const val STREMIO = "__stremio__"
private val extensionsActionScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

@Composable
fun ExtensionsScreen() {
    val c = Fluent.colors
    val ctx = DesktopBootstrap.activity
    val ext = appVm<ExtensionsViewModel>()
    val plugins = appVm<PluginsViewModel>()
    val repos by ext.repositories.observeAsState()
    val stats by ext.pluginStats.observeAsState()
    val list by plugins.filteredPlugins.observeAsState()
    val loadState by plugins.loadState.observeAsState()
    // the page opens on what is installed (it opened on the first repository when the list of repositories was already there, and showed that repository's one extension)
    var selected by rememberEntryState("extensions:selected") { mutableStateOf<String?>(INSTALLED) }
    var query by rememberEntryState("extensions:query") { mutableStateOf("") }
    var retryNonce by remember(selected) { mutableStateOf(0) }
    var trustRevision by remember { mutableIntStateOf(0) }
    val iconVersion = com.lagradost.desktop.net.ExtensionIcons.version.intValue
    var snapshot by remember { mutableStateOf(ExtensionsScreenSnapshot()) }
    val trustScope = rememberCoroutineScope()
    val actionScope = extensionsActionScope
    val trustController = remember { TrustActionController() }
    val actionController = rememberEntryState("extensions:actionController") {
        ExtensionsActionController(
            updateAllPlugins = {
                PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_manuallyReloadAndUpdatePlugins(ctx)
            },
            downloadAllForRepo = { repo ->
                PluginsViewModel.downloadAll(ctx, repo, plugins)
            },
            runPluginAction = { repos, wrapper, local ->
                plugins.handlePluginAction(ctx, repos, wrapper, local)
            },
            loadStats = { ext.loadStats() },
        )
    }
    val listStates = rememberEntryState("extensions:listStates") { mutableMapOf<String, LazyListState>() }

    val selectTab: (String) -> Unit = { next ->
        if (selected != next) {
            selected = next
            query = ""
            plugins.resetQuery()
        }
    }

    // Build installed count and per-card presentation models off the Compose UI thread;
    // LaunchedEffect automatically cancels superseded jobs when selection, filter, stats, or trust state changes.
    LaunchedEffect(list, stats, selected, trustRevision, iconVersion) {
        val sel = selected
        val sourceItems = if (sel == STREMIO) emptyList() else list?.second.orEmpty()
        snapshot = buildExtensionsSnapshot(
            items = sourceItems,
            selected = sel,
            local = sel == INSTALLED,
        )
    }
    val installedCount = snapshot.installedCount

    LaunchedEffect(ext) {
        com.lagradost.desktop.net.RepositoryIndex.revision.collect { ext.loadRepositories() }
    }
    LaunchedEffect(Unit) {
        ext.loadStats()
        // the icons of the installed plugins (the Installed page has none of its own)
        com.lagradost.desktop.net.ExtensionIcons.start()
    }
    val repoList = repos.orEmpty()
    LaunchedEffect(selected, repoList.size, retryNonce) {
        val sel = selected ?: return@LaunchedEffect
        if (sel == INSTALLED) {
            plugins.search(query.ifBlank { null })
            plugins.updatePluginListLocal()
        } else if (sel == ALL_REPOS) {
            plugins.search(query.ifBlank { null })
            plugins.updatePluginList(ctx, repoList.toList(), forceRefresh = retryNonce > 0)
        } else if (sel == STREMIO) {
            plugins.cancelLoad()
            /* Stremio page manages its own data */
        } else {
            val repo = repoList.firstOrNull { it.url == sel }
            if (repo != null) {
                plugins.search(query.ifBlank { null })
                plugins.updatePluginList(ctx, listOf(repo), forceRefresh = retryNonce > 0)
            }
            // the shown repository was removed: the page goes back to what is installed
            else if (repos != null) {
                plugins.cancelLoad()
                query = ""
                plugins.resetQuery()
                selected = INSTALLED
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 1000.dp
        Column(Modifier.fillMaxSize().padding(top = TopBarHeight + 20.dp)) {
            // ---- header with numbers
            // in a half-screen window the two buttons left the title ~160 dp ("Расш…" in Russian): they go under it
            val stacked = this@BoxWithConstraints.maxWidth < 820.dp
            val updatingAll = actionController.isUpdatingAll
            val actions: @Composable () -> Unit = {
                // the same as Settings > Updates & backup > Update Plugins: looks at every repository and installs newer versions of what is installed
                com.lagradost.desktop.ui.fluent.PillButton(
                    text = if (updatingAll) "Updating…" else "Update all",
                    glyph = Icons.Refresh,
                    primary = false,
                    onImage = false,
                    enabled = !updatingAll,
                    busy = updatingAll,
                    onClick = {
                        actionController.updateAll(actionScope) {
                            // the Installed list kept showing the old versions after the update until the page was opened again
                            if (selected == INSTALLED) plugins.updatePluginListLocal()
                        }
                    },
                    height = 42.dp,
                )
                com.lagradost.desktop.ui.fluent.PillButton("Add repository", Icons.Add, primary = true, onClick = { addRepositoryDialog(ext) }, height = 42.dp)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 36.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                com.lagradost.desktop.ui.fluent.PageHeader("Extensions", Modifier.weight(1f), icon = Icons.Extensions, tint = androidx.compose.ui.graphics.Color(0xFFB07CFF))
                stats?.let { s ->
                    if (!compact) {
                        StatTile(Icons.Download, (installedCount ?: s.downloaded).toString(), "installed")
                        StatTile(Icons.Extensions, s.notDownloaded.toString(), "available")
                        if (s.disabled > 0) StatTile(Icons.Warning, s.disabled.toString(), "disabled")
                    }
                }
                if (!stacked) actions()
            }
            if (stacked) Row(Modifier.fillMaxWidth().padding(horizontal = 36.dp).padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) { actions() }
            Box(Modifier.height(22.dp))
            Row(Modifier.fillMaxSize()) {
                // ---- repositories
                Column(Modifier.width(if (compact) 250.dp else 320.dp).fillMaxHeight().padding(start = 36.dp, end = 8.dp)) {
                    FText("REPOSITORIES", style = Fluent.type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, letterSpacing = 1.2.sp), color = c.textTertiary)
                    Box(Modifier.height(10.dp))
                    val repoState = androidx.compose.foundation.lazy.rememberLazyListState()
                    LazyColumn(Modifier.weight(1f).smoothWheel(repoState), state = repoState, verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current)) {
                        item(key = INSTALLED) {
                            RepoRow("Installed", "Everything downloaded or loaded locally", null, selected == INSTALLED, Icons.Download, { selectTab(INSTALLED) }, null)
                        }
                        item(key = ALL_REPOS) {
                            RepoRow("All repositories", "Search across added repositories", null, selected == ALL_REPOS, Icons.Search, { selectTab(ALL_REPOS) }, null)
                        }
                        item(key = STREMIO) {
                            RepoRow("Stremio add-ons", "Add-ons, streams and torrents", null, selected == STREMIO, Icons.Link, { selectTab(STREMIO) }, null, customIcon = { StremioLogo(size = 24.dp) })
                        }
                        items(repoList.toList(), key = { it.url }) { repo ->
                            val isStremio = repo.name.contains("stremio", ignoreCase = true) || repo.url.contains("stremio", ignoreCase = true)
                            val customIcon: (@Composable () -> Unit)? = if (isStremio && repo.iconUrl == null) {
                                { StremioLogo(size = 24.dp) }
                            } else null
                            RepoRow(repo.name, repo.url, repo.iconUrl, selected == repo.url, Icons.Extensions, { selectTab(repo.url) }, repo, customIcon = customIcon)
                        }
                        if (repoList.isEmpty()) item(key = "no-repos") {
                            FText("No repositories yet. Add one with its URL (or a short code), then install the providers you want.", color = c.textSecondary, style = Fluent.type.caption, modifier = Modifier.padding(8.dp))
                        }
                    }
                }
                // ---- plugins or stremio add-ons of the selected category
                Column(Modifier.weight(1f).fillMaxHeight().padding(start = 16.dp, end = 28.dp)) {
                    val sel = selected
                    if (sel == STREMIO) {
                        Row(Modifier.fillMaxWidth().glass(FluentShapes.overlay).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                FText("Stremio add-ons", style = Fluent.type.subtitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), maxLines = 1)
                                FText("Add-ons, their sources and subtitles, torrent streaming", style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
                            }
                        }
                        Box(Modifier.height(16.dp))
                        val scroll = rememberScrollState()
                        Box(Modifier.fillMaxSize()) {
                            FluentScrollbar(scroll)
                            Column(Modifier.fillMaxSize().smoothWheel(scroll).verticalScroll(scroll).padding(end = 12.dp, bottom = 32.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current)) {
                                com.lagradost.desktop.ui.screens.settings.StremioPage()
                            }
                        }
                    } else {
                        val repo = repoList.firstOrNull { it.url == sel }
                        // the name and address, then the filter and "Install all": side by side when there is room, one under the other when not (the name had vanished)
                        val heading = @Composable { m: Modifier ->
                            Column(m) {
                                FText(if (sel == INSTALLED) "Installed extensions" else if (sel == ALL_REPOS) "All repositories" else repo?.name ?: "Extensions", style = Fluent.type.subtitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), maxLines = 1)
                                if (repo != null || (list?.second?.size ?: 0) > 0 || (installedCount ?: 0) > 0) FText(repo?.url ?: (list?.second?.size ?: 0).let { n -> val all = installedCount ?: n; if (sel == INSTALLED && query.isBlank() && all > n) "$n of $all shown: your language or type filter hides the others" else com.lagradost.desktop.i18n.Tr.f("{0} extensions", n).let { if (n == 1 && it == "1 extensions") "1 extension" else it } }, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
                            }
                        }
                        val filterBox = @Composable { m: Modifier ->
                            TextBox(query, { query = it; plugins.search(it.ifBlank { null }) }, m, placeholder = "Filter extensions", leadingIcon = Icons.Search)
                        }
                        val installAll = @Composable {
                            if (repo != null) {
                                val installingRepo = actionController.isInstallingRepo(repo.url)
                                if (installingRepo) {
                                    ButtonBase(
                                        onClick = {},
                                        kind = ButtonKind.Standard,
                                        enabled = false,
                                        height = 34.dp,
                                    ) { color ->
                                        ProgressRing(size = 14.dp, strokeWidth = 2.dp, color = c.accent)
                                        Box(Modifier.width(8.dp))
                                        FText("Installing…", style = Fluent.type.body, color = color, maxLines = 1, softWrap = false)
                                    }
                                } else {
                                    Button("Install all", { actionController.installAll(repo, actionScope) }, icon = Icons.Download, height = 34.dp)
                                }
                            }
                        }
                        if (compact) {
                            Column(Modifier.fillMaxWidth().glass(FluentShapes.overlay).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                heading(Modifier.fillMaxWidth())
                                if (this@BoxWithConstraints.maxWidth < 760.dp) {
                                    // half a screen: the filter had ~130 dp beside the button ("Фильтр рас…"), so the button goes under it
                                    filterBox(Modifier.fillMaxWidth())
                                    installAll()
                                } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    filterBox(Modifier.weight(1f))
                                    installAll()
                                }
                            }
                        } else {
                            Row(Modifier.fillMaxWidth().glass(FluentShapes.overlay).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                heading(Modifier.weight(1f))
                                filterBox(Modifier.width(280.dp))
                                installAll()
                            }
                        }
                        Box(Modifier.height(16.dp))
                        val items = list?.second.orEmpty()
                        when (val state = loadState) {
                            null, PluginLoadState.Loading -> {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ProgressRing() }
                            }
                            is PluginLoadState.Error -> {
                                RepositoryLoadError(state.problem) { retryNonce++ }
                            }
                            PluginLoadState.Ready -> {
                                if (sel == null) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ProgressRing() }
                                } else if (items.isEmpty()) {
                                    EmptyPlugins(sel == INSTALLED, query.isNotBlank())
                                } else if (snapshot.selected != sel || snapshot.cards.isEmpty()) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ProgressRing() }
                                } else {
                                    val cards = snapshot.cards
                                    val columns = ((this@BoxWithConstraints.maxWidth - (if (compact) 250.dp else 320.dp) - 44.dp) / 410.dp).toInt().coerceIn(1, 3)
                                    val rows = remember(cards, columns) { cards.chunked(columns) }
                                    val rowKeys = remember(rows) { rows.map { r -> r.joinToString("|") { it.key } } }
                                    val selectedRepoList = if (sel == ALL_REPOS) repoList.toList() else repo?.let(::listOf).orEmpty()
                                    key(sel) {
                                        val listState = remember(sel) { listStates.getOrPut(sel) { LazyListState() } }
                                        Box(Modifier.fillMaxSize()) {
                                            FluentScrollbar(listState)
                                            LazyColumn(Modifier.fillMaxSize().smoothWheel(listState), state = listState, verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 32.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current, end = 12.dp)) {
                                                items(rows.size, key = { i -> rowKeys[i] }, contentType = { "plugin-row" }) { i ->
                                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                        rows[i].forEach { card ->
                                                            Box(Modifier.weight(1f)) {
                                                                PluginCard(
                                                                    card = card,
                                                                    repos = selectedRepoList,
                                                                    local = sel == INSTALLED,
                                                                    actionController = actionController,
                                                                    actionScope = actionScope,
                                                                    trustController = trustController,
                                                                    trustScope = trustScope,
                                                                    onTrustUpdated = { trustRevision++ },
                                                                )
                                                            }
                                                        }
                                                        repeat(columns - rows[i].size) { Box(Modifier.weight(1f)) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatTile(glyph: String, value: String, label: String) {
    val c = Fluent.colors
    Row(Modifier.glass(FluentShapes.card).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(30.dp).background(c.control, CircleShape), contentAlignment = Alignment.Center) { Icon(glyph, size = 14.dp, tint = c.textSecondary) }
        Box(Modifier.width(10.dp))
        Column {
            FText(value, style = Fluent.type.bodyStrong.copy(fontSize = 17.sp), maxLines = 1)
            FText(label, style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        }
    }
}

@Composable
private fun RepositoryLoadError(problem: String?, onRetry: () -> Unit) {
    val (title, detail) = when (problem) {
        "gone" -> "Repository not found" to "The repository address returned not found. It may have moved or been removed."
        "broken" -> "Repository could not be read" to "The address did not return a valid repository list."
        else -> "Repository did not answer" to "Could not reach this repository. Check your connection and try again."
    }
    com.lagradost.desktop.ui.fluent.EmptyState(Icons.Warning, title, detail) {
        Button("Try again", onRetry, kind = ButtonKind.Accent, icon = Icons.Refresh, height = 36.dp)
    }
}

@Composable
private fun EmptyPlugins(installed: Boolean, filtered: Boolean) {
    com.lagradost.desktop.ui.fluent.EmptyState(
        if (filtered) Icons.Search else Icons.Extensions,
        when {
            filtered -> "No matching extensions"
            installed -> "No extensions installed"
            else -> "No extensions in this repository"
        },
        when {
            filtered -> "Try a different filter or clear the search box."
            installed -> "Pick a repository on the left and install providers."
            else -> "This repository does not list any extensions."
        },
    )
}

@Composable
private fun RepoRow(
    name: String,
    url: String,
    iconUrl: String?,
    selected: Boolean,
    fallbackIcon: String,
    onClick: () -> Unit,
    repo: RepositoryData?,
    customIcon: (@Composable () -> Unit)? = null,
) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.cardShape
    val menu = {
        if (repo == null) emptyList() else listOf(
            MenuItem("Copy link", Icons.Copy) { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection("${repo.name} : ${repo.url}"), null); Toasts.show("Repository copied", false) },
            MenuItem("Remove repository", Icons.Delete, destructive = true) { confirmRemove(repo) },
        )
    }
    val bg = if (selected) c.controlHover else if (hovered) c.cardHover else c.card
    ContextMenuArea(menu) {
        Row(
            Modifier.fillMaxWidth()
                .lightShadow(shape).clip(shape)
                .let { if (selected) it.background(bg, shape) else it.cardSurface(shape, hovered) }
                .fluentClickable(source, true, shape, Role.Tab, onClick)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(FluentShapes.small)).background(if (selected) c.controlHover else c.control), contentAlignment = Alignment.Center) {
                if (customIcon != null) {
                    customIcon()
                } else {
                    Icon(fallbackIcon, size = 18.dp, tint = if (selected) c.text else c.textSecondary)
                    if (iconUrl != null) RemoteImage(iconUrl, null, null, Modifier.size(42.dp).then(if (c.dark) Modifier else Modifier.background(androidx.compose.ui.graphics.Color(0xFF2C2C2E))), ContentScale.Crop)
                }
            }
            Column(Modifier.weight(1f)) {
                FText(name, style = Fluent.type.bodyStrong, maxLines = 2)
                // an address stays on one line; a sentence ("Everything downloaded or loaded locally") may take three in the narrow list
                // a repository whose address is dead says so instead of its address (its extensions keep working until they are removed)
                val problem = repo?.let { com.lagradost.cloudstream3.plugins.RepositoryManager.problems[it.url] }
                if (problem != null) FText(
                    when (problem) { "gone" -> "Not found"; "broken" -> "Not a repository"; else -> "Not answering" },
                    style = Fluent.type.caption, color = c.caution, maxLines = 1,
                )
                else FText(if (url.startsWith("http")) shortRepoAddress(url) else url, style = Fluent.type.caption, color = c.textTertiary, maxLines = if (url.startsWith("http")) 1 else 3)
            }
            if (repo != null && hovered) IconButton(Icons.Delete, { confirmRemove(repo) }, tooltip = "Remove repository", size = 28.dp, iconSize = 14.dp)
        }
    }
}

@Composable
private fun PluginCardSurface(
    shape: RoundedCornerShape,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    Row(
        modifier
            .fillMaxWidth()
            .hoverable(source)
            .lightShadow(shape)
            .clip(shape)
            .cardSurface(shape, hovered)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun PluginCard(
    card: PluginCardUiModel,
    repos: List<RepositoryData>,
    local: Boolean,
    actionController: ExtensionsActionController,
    actionScope: CoroutineScope,
    trustController: TrustActionController,
    trustScope: CoroutineScope,
    onTrustUpdated: () -> Unit,
) {
    val c = Fluent.colors
    val ctx = DesktopBootstrap.activity
    val item = card.item
    val p = item.pluginWrapper.plugin
    val shape = FluentShapes.cardShape
    val repoList = remember(repos, item.pluginWrapper.repositoryData) {
        if (repos.isEmpty()) listOf(item.pluginWrapper.repositoryData) else repos
    }
    val cardBusy by remember(card.key, actionController) {
        androidx.compose.runtime.derivedStateOf { actionController.isCardBusy(card.key) }
    }
    val syncData = card.syncData
    val runs = when {
        !item.isDownloaded -> ""
        card.sandboxPlacement == com.lagradost.desktop.isolate.Isolation.Where.Sandbox -> com.lagradost.desktop.i18n.Tr.t("Runs in the Windows sandbox")
        else -> card.reasonInApp?.let { com.lagradost.desktop.i18n.Tr.f("Not in the sandbox: {0}", it) } ?: ""
    }
    val counts = when {
        card.sourceCount == 1 -> com.lagradost.desktop.i18n.Tr.t("1 source")
        card.sourceCount > 1 -> com.lagradost.desktop.i18n.Tr.f("{0} sources", card.sourceCount)
        else -> ""
    }
    // one compact row: the icon, title + version inline, subtitle, and buttons at the right
    PluginCardSurface(shape = shape) {
        Box(Modifier.size(42.dp).clip(RoundedCornerShape(FluentShapes.small)).background(c.control), contentAlignment = Alignment.Center) {
            Icon(Icons.Extensions, size = 20.dp, tint = c.textTertiary)
            // logos are made for the phone app's dark page: a white one with a see-through ground (AniVortex) vanished on the light tile of Light mode,
            // so it lies on a dark tile there (an opaque logo covers the tile, so it looks the same either way)
            card.iconUrl?.let { RemoteImage(it, null, null, Modifier.size(42.dp).then(if (c.dark) Modifier else Modifier.background(androidx.compose.ui.graphics.Color(0xFF2C2C2E))), ContentScale.Crop) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // a local extension is named after its file (Multi.cs3): the name without the file ending; version sits inline beside it
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FText(card.displayName, Modifier.weight(1f, fill = false), style = Fluent.type.bodyStrong.copy(fontSize = 15.sp), maxLines = 1)
                FText("v${p.version}", style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
            }
            val author = p.authors.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { "by $it" }
            val line = listOfNotNull(item.pluginWrapper.repositoryData.name.takeIf { repos.size > 1 }, author, card.about.ifBlank { counts }.takeIf { it.isNotBlank() }, runs.takeIf { it.isNotBlank() }).joinToString(" · ")
            if (line.isNotBlank()) FText(line, style = Fluent.type.caption.copy(lineHeight = 17.sp), color = c.textSecondary, maxLines = 2)
            if (syncData != null) {
                FText(
                    com.lagradost.desktop.i18n.Tr.t("Runs in the sandbox by default. Trust this extension to let it sync your library and app data."),
                    style = Fluent.type.caption.copy(lineHeight = 17.sp),
                    color = c.caution,
                    maxLines = 2,
                )
            }
            val language = p.language?.takeIf { it.isNotBlank() }
            val type = p.tvTypes?.firstOrNull()
            if (language != null || type != null || p.status == PROVIDER_STATUS_DOWN || card.duplicateCount >= 2) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                    language?.let { Badge(fromTagToLanguageName(it) ?: it) }
                    if (p.status == PROVIDER_STATUS_DOWN) Badge("Down")
                    if (card.duplicateCount >= 2) {
                        Tooltip(com.lagradost.desktop.i18n.Tr.f("Installed from {0} repositories", card.duplicateCount)) {
                            Badge("Duplicate")
                        }
                    }
                    type?.let { Badge(it) }
                }
            }
        }
        if (syncData != null) {
            Button(com.lagradost.desktop.i18n.Tr.t("Trust"), {
                trustController.requestTrust(
                    cardKey = card.key,
                    syncData = syncData,
                    installedFile = card.installedFile,
                    scope = trustScope,
                    onShowConfirmation = { sourceLabel ->
                        Overlays.message(
                            com.lagradost.desktop.i18n.Tr.f("Trust {0}?", syncData.internalName),
                            com.lagradost.desktop.i18n.Tr.f(
                                "Trusted extensions run in the app outside the Windows sandbox so they can access app data for sync.\n\nSource: {0}\n\nOnly trust an extension from a repository you recognize. Takes effect after restarting the app.",
                                sourceLabel,
                            ),
                            primary = com.lagradost.desktop.i18n.Tr.t("Trust"),
                            onPrimary = {
                                trustController.confirmTrust(
                                    cardKey = card.key,
                                    syncData = syncData,
                                    installedFile = card.installedFile,
                                    scope = trustScope,
                                    onTrusted = {
                                        onTrustUpdated()
                                        Toasts.show(com.lagradost.desktop.i18n.Tr.f("{0} is trusted now. Restart the app for it to run with app data access.", syncData.internalName), false)
                                    },
                                    onVerificationFailed = {
                                        Toasts.show(com.lagradost.desktop.i18n.Tr.t("Could not verify this extension's identity."), true)
                                    },
                                )
                            },
                        )
                    },
                )
            }, kind = ButtonKind.Standard, height = 34.dp)
        }
        var openingSettings by remember(card.key) { mutableStateOf(false) }
        if (openingSettings) ProgressRing(size = 20.dp, strokeWidth = 2.dp)
        else if (card.hasSettings) IconButton(Icons.Settings, {
            val instance = (PluginManager.urlPlugins[p.url] ?: PluginManager.plugins[p.url]) as? Plugin
            if (instance?.openSettings != null) {
                try { instance.openSettings?.invoke(ctx) } catch (t: Throwable) { logError(t); Toasts.show("Could not open settings: ${t.message}", true) }
            } else if (card.sandboxedPath != null) {
                openingSettings = true
                actionScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                    try {
                        if (!com.lagradost.desktop.isolate.Isolation.openSettings(ctx, card.sandboxedPath)) Toasts.show("Could not open the settings of ${p.name}", true)
                    } finally {
                        openingSettings = false
                    }
                }
            }
        }, tooltip = "Extension settings", kind = ButtonKind.Standard, size = 34.dp)
        if (item.isDownloaded) {
            // a round button like the settings one beside it: two different shapes side by side looked unfinished
            if (cardBusy) {
                Tooltip("Uninstalling…") {
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.width(34.dp),
                        kind = ButtonKind.Standard,
                        enabled = false,
                        height = 34.dp,
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        ProgressRing(size = 16.dp, strokeWidth = 2.dp, color = c.accent)
                    }
                }
            } else {
                IconButton(
                    Icons.Delete,
                    { actionController.runCardAction(card.key, repoList, item.pluginWrapper, local, actionScope) },
                    tooltip = "Uninstall",
                    kind = ButtonKind.Standard,
                    size = 34.dp,
                )
            }
        } else {
            com.lagradost.desktop.ui.fluent.PillButton(
                text = if (cardBusy) "Installing…" else "Install",
                glyph = Icons.Download,
                primary = true,
                enabled = !cardBusy,
                busy = cardBusy,
                onClick = { actionController.runCardAction(card.key, repoList, item.pluginWrapper, false, actionScope) },
                height = 34.dp,
            )
        }
    }
}

// ------------------------------------------------------------------------------------------

private fun confirmRemove(repo: RepositoryData) {
    Overlays.message("Remove repository?", "“${repo.name}” and the extensions installed from it will be removed.", primary = "Remove", onPrimary = {
        ioTask {
            RepositoryManager.removeRepository(DesktopBootstrap.activity, repo)
            // desktop: the list of repositories and the numbers were not read again: the removed repository stayed on the page (its extensions with
            // "Install" buttons) until the page was opened again
            com.lagradost.desktop.core.AppVms.get<ExtensionsViewModel>().let { it.loadRepositories(); it.loadStats() }
            com.lagradost.cloudstream3.MainActivity.afterPluginsLoadedEvent.invoke(true)
        }
    })
}

/**
 * Is a copied text worth putting in the "Add repository" box: the address of a repository file (or of GitHub's raw files, or one that says "repo" or
 * "cloudstream"), or a short code (letters, digits, no spaces). The box used to take any link and any short text: a page link or a word copied for another
 * purpose appeared in it.
 */
internal fun looksLikeRepository(text: String): Boolean {
    if (text.isEmpty() || text.any { it.isWhitespace() }) return false
    if (text.startsWith("http://") || text.startsWith("https://") || text.startsWith("cloudstreamrepo://")) {
        val t = text.lowercase()
        return t.endsWith(".json") || "raw.githubusercontent.com" in t || "repo" in t || "cloudstream" in t
    }
    return text.length in 3..39 && text.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }
}

internal data class AddRepositoryResult(
    val success: Boolean,
    val error: String? = null,
    val toastMessage: String? = null,
)

private fun readClipboardString(): String? = runCatching {
    java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
}.getOrNull()

internal fun addRepositoryDialog(
    ext: ExtensionsViewModel,
    initialClip: String? = readClipboardString(),
    submitRepo: suspend (input: String, customName: String) -> AddRepositoryResult = { input, customName ->
        val parsed = RepositoryManager.parseRepoUrl(input)
        if (parsed.isNullOrBlank()) {
            AddRepositoryResult(false, error = "That does not look like a repository address")
        } else {
            val repository = RepositoryManager.parseRepository(parsed)
            if (repository == null) {
                AddRepositoryResult(false, error = "No repository was found at that address")
            } else {
                val data = RepositoryData(repository.iconUrl, customName.trim().ifBlank { repository.name }, parsed)
                RepositoryManager.addRepository(data)
                ext.loadStats()
                ext.loadRepositories()
                val found = RepositoryManager.getRepoPlugins(data)
                val toast = if (found.isNullOrEmpty()) {
                    "Repository added, but it lists no extensions"
                } else {
                    "Added “${data.name}” with ${com.lagradost.desktop.ui.counted(found.size, "extension")}"
                }
                AddRepositoryResult(true, toastMessage = toast)
            }
        }
    },
    onToast: (String, Boolean) -> Unit = { msg, isError -> Toasts.show(msg, isError) },
    launchWork: (suspend () -> Unit) -> Unit = { block -> ioTask { block() } },
) {
    var name by mutableStateOf("")
    var url by mutableStateOf("")
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    if (!initialClip.isNullOrBlank() && initialClip.length < 400) {
        val sep = " : "
        if (initialClip.contains(sep)) {
            name = initialClip.substringBefore(sep).trim()
            url = initialClip.substringAfter(sep).trim()
        } else if (looksLikeRepository(initialClip.trim())) url = initialClip.trim()
    }
    lateinit var dialog: Overlays.Dialog

    fun submit() {
        if (busy) return
        val input = url.trim()
        if (input.isEmpty()) {
            error = "Enter a repository address or short code"
            return
        }
        val customName = name
        busy = true
        error = null
        launchWork {
            try {
                val result = submitRepo(input, customName)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    if (result.success) {
                        result.toastMessage?.let { onToast(it, false) }
                        Overlays.dismiss(dialog)
                    } else {
                        error = result.error ?: "Could not add repository. Check the address and try again."
                    }
                    busy = false
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate + kotlinx.coroutines.NonCancellable) {
                    busy = false
                }
                throw ce
            } catch (t: Throwable) {
                logError(t)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    error = t.message?.takeIf { it.isNotBlank() } ?: "Could not add repository. Check the address and try again."
                    busy = false
                }
            }
        }
    }

    dialog = Overlays.Dialog(title = "Add repository", primary = null, close = null, width = 520.dp) { dismiss ->
        val c = Fluent.colors
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FText("Paste the address of a CloudStream repository (repo.json or its short code).", color = c.textSecondary)
            val urlFocus = remember { FocusRequester() }
            TextBox(
                url,
                { url = it; error = null },
                Modifier.fillMaxWidth(),
                placeholder = "https://…/repo.json or short code",
                leadingIcon = Icons.Link,
                enabled = !busy,
                onSubmit = ::submit,
                focusRequester = urlFocus,
            )
            // the address box has the keyboard when the window opens: paste and Enter
            LaunchedEffect(Unit) { kotlinx.coroutines.delay(50); runCatching { urlFocus.requestFocus() } }
            TextBox(
                name,
                { name = it },
                Modifier.fillMaxWidth(),
                placeholder = "Name (optional)",
                enabled = !busy,
                onSubmit = ::submit,
            )
            error?.let { FText(it, color = c.critical, style = Fluent.type.caption, maxLines = 6) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    if (busy) "Adding…" else "Add",
                    ::submit,
                    Modifier.weight(1f),
                    ButtonKind.Accent,
                    enabled = !busy && url.isNotBlank(),
                )
                Button("Cancel", { dismiss() }, Modifier.weight(1f), enabled = !busy)
                if (busy) Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) { ProgressRing(size = 20.dp, strokeWidth = 2.dp) }
            }
        }
    }
    Overlays.show(dialog)
}

/**
 * A repository's address as the list shows it: whose repository it is ("GitHub · phisher98/cloudstream-extensions-phisher"). The whole address
 * ("https://raw.githubusercontent.com/...") was cut off before the part that tells repositories apart, so every row read the same.
 * The full address is in the repository's own header and in "Copy link".
 */
internal fun shortRepoAddress(url: String): String {
    val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return url
    val host = uri.host?.lowercase()?.removePrefix("www.") ?: return url
    val parts = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
    val site = when (host) {
        "raw.githubusercontent.com", "github.com", "gist.githubusercontent.com" -> "GitHub"
        "gitlab.com" -> "GitLab"
        "codeberg.org" -> "Codeberg"
        else -> null
    }
    return when {
        site != null && parts.size >= 2 -> "$site · ${parts[0]}/${parts[1]}"
        site != null && parts.isNotEmpty() -> "$site · ${parts[0]}"
        host.endsWith(".github.io") -> "GitHub · ${host.substringBefore('.')}" + (parts.firstOrNull()?.let { "/$it" } ?: "")
        else -> host
    }
}
