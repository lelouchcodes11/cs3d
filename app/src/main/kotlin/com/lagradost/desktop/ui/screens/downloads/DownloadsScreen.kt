package com.lagradost.desktop.ui.screens.downloads

import com.lagradost.desktop.ui.fluent.hairBorder

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.items
import com.lagradost.desktop.ui.fluent.smoothWheel
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.lagradost.desktop.ui.fluent.glass
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_DELETE_FILE
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PAUSE_DOWNLOAD
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_RESUME_DOWNLOAD
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup
import com.lagradost.cloudstream3.ui.download.DownloadClickEvent
import com.lagradost.cloudstream3.ui.download.DownloadViewModel
import com.lagradost.cloudstream3.ui.download.VisualDownloadCached
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.withContext
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.appVm
import com.lagradost.desktop.core.observeAsState
import com.lagradost.desktop.ui.components.RemoteImage
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.ContextMenuArea
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.lightShadow
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.MenuItem
import com.lagradost.desktop.ui.fluent.ProgressBar
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.shell.TopBarHeight

private val DownloadPosterShape = RoundedCornerShape(6.dp)

private fun openDownloadsFolder(ctx: android.content.Context) {
    com.lagradost.desktop.core.ioTask {
        val configured = runCatching {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            val key = ctx.getString(com.lagradost.cloudstream3.R.string.download_path_key)
            com.lagradost.desktop.DesktopPlatform.resolveUriToFile(prefs.getString(key, null))
        }.getOrNull()
        val dir = configured?.takeIf { it.isDirectory || it.mkdirs() }
            ?: com.lagradost.desktop.DesktopPlatform.downloadsDir().apply { mkdirs() }
        com.lagradost.desktop.DesktopPlatform.openFile(dir)
    }
}

private fun revealEpisodeFile(ctx: android.content.Context, episodeId: Int) {
    com.lagradost.desktop.core.ioTask {
        val file = runCatching {
            val info = VideoDownloadManager.getDownloadFileInfo(ctx, episodeId)
            com.lagradost.desktop.DesktopPlatform.resolveUriToFile(info?.path?.toString())
        }.getOrNull()
        val opened = file?.takeIf { it.exists() }?.let { com.lagradost.desktop.DesktopPlatform.revealInFileManager(it) } == true
        if (!opened) {
            java.awt.EventQueue.invokeLater {
                com.lagradost.desktop.ui.Toasts.show("File not found on disk", true)
            }
        }
    }
}

private fun size(bytes: Long): String = when {
    bytes <= 0 -> "0 MB"
    bytes < 1_000_000_000L -> "%.0f MB".format(bytes / 1_000_000.0)
    else -> "%.2f GB".format(bytes / 1_000_000_000.0)
}

@Composable
fun DownloadsScreen() {
    val c = Fluent.colors
    val ctx = DesktopBootstrap.activity
    val vm = appVm<DownloadViewModel>()
    val headers by vm.headerCards.observeAsState()
    val children by vm.childCards.observeAsState()
    val used by vm.usedBytes.observeAsState()
    val free by vm.availableBytes.observeAsState()
    val downloaded by vm.downloadBytes.observeAsState()
    var folder by com.lagradost.desktop.core.rememberEntryState("downloads:folder") { mutableStateOf<VisualDownloadCached.Header?>(null) }
    var tabIndex by com.lagradost.desktop.core.rememberEntryState("downloads:tab") { mutableStateOf(0) }
    val warming = com.lagradost.desktop.ui.shell.LocalWarmup.current
    val pageActive = com.lagradost.desktop.ui.shell.LocalPageActive.current

    if (!warming && pageActive) {
        DisposableEffect(Unit) {
            val unregister = com.lagradost.desktop.core.Navigator.registerBackInterceptor(
                enabled = { folder != null },
                onBack = {
                    if (folder != null) {
                        folder = null
                        vm.clearChildren()
                        true
                    } else {
                        false
                    }
                },
            )
            onDispose { unregister() }
        }
    }

    val timersActive = com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current.timersActive
    val timersActiveRef = remember { java.util.concurrent.atomic.AtomicBoolean(timersActive) }
    timersActiveRef.set(timersActive)

    LaunchedEffect(Unit) { vm.updateHeaderList(ctx) }
    val changes = remember { mutableStateOf(0) }
    val statusVersion = remember { mutableStateOf(0) }
    val pendingListRefresh = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    DisposableEffect(Unit) {
        // the downloader calls these from its worker threads, several at once: counted on the UI thread (increments were lost)
        val status: (Pair<Int, VideoDownloadManager.DownloadType>) -> Unit = { (_, type) ->
            val isTerminal = type == VideoDownloadManager.DownloadType.IsDone ||
                type == VideoDownloadManager.DownloadType.IsStopped ||
                type == VideoDownloadManager.DownloadType.IsFailed
            if (timersActiveRef.get()) {
                java.awt.EventQueue.invokeLater {
                    statusVersion.value++
                    if (isTerminal) changes.value++
                }
            } else {
                if (isTerminal) pendingListRefresh.set(true)
            }
        }
        val deleted: (Int) -> Unit = {
            if (timersActiveRef.get()) {
                java.awt.EventQueue.invokeLater {
                    statusVersion.value++
                    changes.value++
                }
            } else {
                pendingListRefresh.set(true)
            }
        }
        VideoDownloadManager.downloadStatusEvent += status
        VideoDownloadManager.downloadDeleteEvent += deleted
        onDispose { VideoDownloadManager.downloadStatusEvent -= status; VideoDownloadManager.downloadDeleteEvent -= deleted }
    }
    LaunchedEffect(changes.value) {
        if (changes.value == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(700)
        vm.updateHeaderList(ctx)
        folder?.let { vm.updateChildList(ctx, getFolderName(DOWNLOAD_EPISODE_CACHE, it.data.id.toString())) }
    }
    val states = remember(statusVersion.value) {
        runCatching { VideoDownloadManager.downloadStatus.toMap() }.getOrDefault(emptyMap())
    }
    val hasActiveDownloads = remember(states) {
        states.values.any {
            it == VideoDownloadManager.DownloadType.IsDownloading || it == VideoDownloadManager.DownloadType.IsPending
        }
    }
    // single catch-up refresh when the window becomes active again
    val wasActive = remember { mutableStateOf(timersActive) }
    LaunchedEffect(timersActive) {
        val resumed = timersActive && !wasActive.value
        wasActive.value = timersActive
        if (resumed) {
            pendingListRefresh.set(false)
            statusVersion.value++
            vm.updateHeaderList(ctx)
            folder?.let { vm.updateChildList(ctx, getFolderName(DOWNLOAD_EPISODE_CACHE, it.data.id.toString())) }
        }
    }
    // the sizes of what is downloading grow: the lists are read again every few seconds only while the window is active and a download runs
    LaunchedEffect(timersActive, hasActiveDownloads) {
        if (!timersActive || !hasActiveDownloads) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(4000)
            // downloadStatus is a plain HashMap updated on worker threads; snapshot safely so iteration never throws ConcurrentModificationException
            if (runCatching { VideoDownloadManager.downloadStatus.toMap().values.any { it == VideoDownloadManager.DownloadType.IsDownloading } }.getOrDefault(false)) {
                vm.updateHeaderList(ctx)
                folder?.let { vm.updateChildList(ctx, getFolderName(DOWNLOAD_EPISODE_CACHE, it.data.id.toString())) }
            }
        }
    }
    LaunchedEffect(folder) { folder?.let { vm.updateChildList(ctx, getFolderName(DOWNLOAD_EPISODE_CACHE, it.data.id.toString())) } }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().padding(top = TopBarHeight)) {
        Column(Modifier.padding(start = 36.dp, end = 36.dp, top = 20.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (folder != null) IconButton(Icons.Back, { folder = null; vm.clearChildren() }, tooltip = "All downloads", kind = ButtonKind.Standard, size = 40.dp)
                com.lagradost.desktop.ui.fluent.PageHeader(
                    if (folder != null) folder!!.data.name else if (tabIndex == 1) "On this PC" else "Downloads",
                    Modifier.weight(1f),
                    icon = if (tabIndex == 1 && folder == null) Icons.Folder else Icons.Download,
                    tint = androidx.compose.ui.graphics.Color(0xFF3FBF7F),
                    subtitle = if (folder != null || tabIndex == 1) null else if ((downloaded ?: 0L) <= 0L && (free ?: 0L) > 0L) "${size(free ?: 0L)} free" else null,
                ) {
                    if (folder == null) {
                        com.lagradost.desktop.ui.fluent.PillTabs(listOf("Downloads", "On this PC"), tabIndex, { tabIndex = it })
                    }
                    if (tabIndex == 0 || folder != null) {
                        // every download at once: pause the ones that run, or carry on with the paused ones (event-driven via downloadStatusEvent)
                        val running = states.filterValues { it == VideoDownloadManager.DownloadType.IsDownloading || it == VideoDownloadManager.DownloadType.IsPending }.keys
                        val paused = states.filterValues { it == VideoDownloadManager.DownloadType.IsPaused }.keys
                        if (running.isNotEmpty()) IconButton(Icons.Pause, { running.forEach { VideoDownloadManager.downloadEvent.invoke(it to VideoDownloadManager.DownloadActionType.Pause) }; statusVersion.value++ }, tooltip = "Pause all downloads", kind = ButtonKind.Standard, size = 36.dp)
                        else if (paused.isNotEmpty()) IconButton(Icons.Play, { paused.forEach { VideoDownloadManager.downloadEvent.invoke(it to VideoDownloadManager.DownloadActionType.Resume) }; statusVersion.value++ }, tooltip = "Resume all downloads", kind = ButtonKind.Standard, size = 36.dp)
                        IconButton(Icons.Folder, { openDownloadsFolder(ctx) }, tooltip = "Open downloads folder", kind = ButtonKind.Standard, size = 36.dp)
                        IconButton(Icons.Refresh, { statusVersion.value++; vm.updateHeaderList(ctx) }, tooltip = "Refresh", kind = ButtonKind.Standard, size = 36.dp)
                    } else {
                        Button("Add folder…", { pickLocalVideoFolder() }, icon = Icons.Folder, height = 36.dp)
                        IconButton(Icons.Video, { pickAndPlayLocalVideo() }, tooltip = "Open video file…", kind = ButtonKind.Standard, size = 36.dp)
                    }
                }
            }
            if (tabIndex == 0 || folder != null) {
                val total = (used ?: 0L) + (free ?: 0L)
                // the storage bar only once something is saved: an empty grey bar on an empty page was a box with nothing to say (the free space is in the subtitle then)
                if (total > 0 && (downloaded ?: 0L) > 0L) {
                    Column(Modifier.fillMaxWidth().glass(com.lagradost.desktop.ui.fluent.FluentShapes.card).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // nothing downloaded: an empty track, not a dot that looks like progress
                        ProgressBar(if ((downloaded ?: 0L) <= 0L) 0f else ((downloaded ?: 0L).toFloat() / total).coerceIn(0.01f, 1f), height = 8.dp)
                        FText("${size(downloaded ?: 0L)} downloaded  ·  ${size(free ?: 0L)} free on this drive", style = Fluent.type.caption, color = c.textSecondary)
                    }
                }
            }
        }
        if (folder == null && tabIndex == 1) {
            LocalVideosTab()
            return@Column
        }
        val res = if (folder == null) headers else children
        val headerListState = androidx.compose.foundation.lazy.rememberLazyListState()
        val childListState = androidx.compose.foundation.lazy.rememberLazyListState()
        val listState = if (folder == null) headerListState else childListState
        when (res) {
            null, is Resource.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ProgressRing() }
            is Resource.Failure -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { FText(res.errorString, color = c.textSecondary) }
            is Resource.Success -> {
                val items = res.value
                if (items.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { // where the Library page has its empty message
                    com.lagradost.desktop.ui.fluent.EmptyState(Icons.Download, "No downloads yet", "Use the download action of an episode or movie to keep it offline.") {
                        com.lagradost.desktop.ui.fluent.Button("Browse titles", { com.lagradost.desktop.core.Navigator.goTab(com.lagradost.desktop.core.Tab.Home) }, kind = com.lagradost.desktop.ui.fluent.ButtonKind.Accent, icon = Icons.Home, height = 36.dp)
                    }
                } else LazyColumn(Modifier.fillMaxSize().smoothWheel(listState), state = listState, contentPadding = PaddingValues(start = 36.dp, end = 36.dp, top = 8.dp, bottom = 8.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(items, key = { it.data.id }, contentType = { it::class }) { item -> DownloadRow(item, onOpenFolder = { if (it is VisualDownloadCached.Header) folder = it }) }
                }
            }
        }
    }
    }
}

@Composable
private fun DownloadRow(item: VisualDownloadCached, onOpenFolder: (VisualDownloadCached) -> Unit) {
    val c = Fluent.colors
    val ctx = DesktopBootstrap.activity
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.cardShape
    val (title, poster, subtitle) = when (item) {
        is VisualDownloadCached.Header -> Triple(
            item.data.name, item.data.poster,
            if (item.data.type.isEpisodeBased()) "${item.totalDownloads} episode${if (item.totalDownloads == 1) "" else "s"}  ·  ${size(item.currentBytes)}" else size(item.currentBytes),
        )
        is VisualDownloadCached.Child -> Triple(
            item.data.name ?: "Episode ${item.data.episode}", item.data.poster,
            listOfNotNull(item.data.season?.let { "Season $it" }, "Episode ${item.data.episode}", size(item.currentBytes)).joinToString("  ·  "),
        )
    }
    val episode: DownloadObjects.DownloadEpisodeCached? = when (item) {
        is VisualDownloadCached.Child -> item.data
        is VisualDownloadCached.Header -> item.child
    }
    // the episodes this row stands for (a series: all of the title's), and what each is doing right now
    val episodes = rememberEpisodes(item)
    val live = rememberLive(episodes)
    val running = episodes.filter { it.id in live.running }
    fun open() {
        if (item is VisualDownloadCached.Header && item.data.type.isEpisodeBased()) onOpenFolder(item)
        else episode?.let { DownloadButtonSetup.handleDownloadClick(DownloadClickEvent(DOWNLOAD_ACTION_PLAY_FILE, it)) }
    }
    val menu = {
        buildList {
            add(MenuItem(if (item is VisualDownloadCached.Header && item.data.type.isEpisodeBased()) "Open" else "Play", Icons.Play) { open() })
            if (item is VisualDownloadCached.Header) add(MenuItem("Open title page", Icons.Info) { Navigator.go(Route.Details(item.data.url, item.data.apiName, item.data.name, item.data.poster)) })
            if (running.isNotEmpty()) {
                add(if (live.paused) MenuItem("Resume", Icons.Play) { resumeAll(running) } else MenuItem("Pause", Icons.Pause) { pauseAll(running) })
                add(MenuItem("Cancel the download", Icons.Close, destructive = true) { askCancel(title, running) })
            } else if (episode != null) {
                add(MenuItem("Show in folder", Icons.Folder) { revealEpisodeFile(ctx, episode.id) })
                add(MenuItem("Delete", Icons.Delete, destructive = true) { DownloadButtonSetup.handleDownloadClick(DownloadClickEvent(DOWNLOAD_ACTION_DELETE_FILE, episode)) })
            } else if (episodes.isNotEmpty()) {
                // a series row stands for no single episode: it had no Delete at all (failed episodes without a file could not be removed)
                add(MenuItem("Delete all episodes", Icons.Delete, destructive = true) { askDeleteAll(title, episodes) })
            }
        }
    }
    ContextMenuArea(menu) {
        Row(
            Modifier.fillMaxWidth().lightShadow(shape).clip(shape).background(if (hovered) c.cardHover else c.card, shape).hairBorder(c.stroke, shape)
                .fluentClickable(source, true, shape, Role.Button) { open() }.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(56.dp, 84.dp).clip(DownloadPosterShape).background(c.control)) {
                RemoteImage(poster, null, title, Modifier.fillMaxSize(), ContentScale.Crop)
            }
            Column(Modifier.weight(1f).padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FText(title, style = Fluent.type.bodyStrong, maxLines = 2)
                if (running.isEmpty()) FText(subtitle, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
                else {
                    // what is going on: how far, and of how much
                    val f = live.fraction
                    ProgressBar(f ?: 0f, Modifier.width(300.dp), color = if (live.paused) c.textTertiary else c.accent)
                    val bytes = if (live.total > 0) "${size(live.done)} of ${size(live.total)}  ·  " else ""
                    FText(
                        // before the first byte the downloader asks every source and takes the best one, which can take a minute: said so (it read "Starting…" all that time)
                        (if (live.paused) "Paused" else if (f == null) "Finding the best source…" else "Downloading") + (f?.let { "  ·  $bytes${(it * 100).toInt()}%" } ?: "") +
                            (if (!live.paused && f != null && live.speed > 1024f) "  ·  ${size(live.speed.toLong())}/s" + (if (live.total > live.done) "  ·  " + timeLeft(live.total - live.done, live.speed) else "") else "") +
                            (if (running.size > 1) "  ·  ${running.size} episodes" else ""),
                        style = Fluent.type.caption, color = if (live.paused) c.textSecondary else c.accentText, maxLines = 1,
                    )
                }
                if (live.failed > 0 && running.isEmpty()) {
                    // why it failed, in plain words (the downloader's reason; it only said "failed")
                    val why = episodes.firstNotNullOfOrNull { e ->
                        val failed = runCatching { VideoDownloadManager.downloadStatus[e.id] == VideoDownloadManager.DownloadType.IsFailed }.getOrDefault(false)
                        if (failed) VideoDownloadManager.failureReasons[e.id] else null
                    }
                    val head = if (episodes.size > 1) "${live.failed} failed" else "Failed"
                    FText(head + (why?.let { ": $it" } ?: "") + (if (why?.contains("by itself") == true) "" else "  ·  press try again"), style = Fluent.type.caption, color = c.critical, maxLines = 2)
                }
            }
            // the buttons are always there: pause or resume, cancel; try again; delete
            when {
                running.isNotEmpty() -> {
                    IconButton(if (live.paused) Icons.Play else Icons.Pause, { if (live.paused) resumeAll(running) else pauseAll(running) }, tooltip = if (live.paused) "Resume" else "Pause", kind = ButtonKind.Standard, size = 36.dp)
                    IconButton(Icons.Close, { askCancel(title, running) }, tooltip = "Cancel the download", kind = ButtonKind.Standard, size = 36.dp)
                }
                live.failed > 0 -> {
                    IconButton(Icons.Refresh, { retryAll(episodes) }, tooltip = "Try again", kind = ButtonKind.Standard, size = 36.dp)
                    if (episode != null) IconButton(Icons.Delete, { DownloadButtonSetup.handleDownloadClick(DownloadClickEvent(DOWNLOAD_ACTION_DELETE_FILE, episode)) }, tooltip = "Delete", kind = ButtonKind.Standard, size = 36.dp)
                    else if (episodes.isNotEmpty()) IconButton(Icons.Delete, { askDeleteAll(title, episodes) }, tooltip = "Delete all episodes", kind = ButtonKind.Standard, size = 36.dp)
                }
                else -> {
                    if (item is VisualDownloadCached.Child) IconButton(Icons.Delete, { DownloadButtonSetup.handleDownloadClick(DownloadClickEvent(DOWNLOAD_ACTION_DELETE_FILE, item.data)) }, tooltip = "Delete", kind = ButtonKind.Standard, size = 36.dp)
                    Icon(Icons.ChevronRightSmall, size = 12.dp, tint = c.textSecondary)
                }
            }
        }
    }
}

// ---- what the downloads are doing, live -----------------------------------------------------------------------------------------------

/** What a row's episodes are doing: [running] are the ids that download or wait (paused or not), [failed] how many failed */
internal class Live(val running: List<Int>, val paused: Boolean, val fraction: Float?, val done: Long, val total: Long, val failed: Int, val speed: Float = 0f)

/** "12 min left", "1 h 5 min left": how long [bytes] take at [speed] bytes a second */
private fun timeLeft(bytes: Long, speed: Float): String {
    val s = (bytes / speed).toLong()
    return when {
        s < 60 -> "under a minute left"
        s < 3600 -> "${(s + 30) / 60} min left"
        else -> "${s / 3600} h ${s % 3600 / 60} min left"
    }
}

private val NoLive = Live(emptyList(), false, null, 0L, 0L, 0)

/** One episode as the downloader's events last described it */
private data class Ev(val id: Int, val running: Boolean, val paused: Boolean, val failed: Boolean, val fraction: Float?, val done: Long, val total: Long)

private fun evOf(id: Int, type: VideoDownloadManager.DownloadType? = VideoDownloadManager.downloadStatus[id], prev: Ev? = null) = Ev(
    id,
    running = type == VideoDownloadManager.DownloadType.IsDownloading || type == VideoDownloadManager.DownloadType.IsPending || type == VideoDownloadManager.DownloadType.IsPaused,
    paused = type == VideoDownloadManager.DownloadType.IsPaused,
    failed = type == VideoDownloadManager.DownloadType.IsFailed,
    fraction = prev?.fraction, done = prev?.done ?: 0L, total = prev?.total ?: 0L,
)

/** The episodes of a row: the one of an episode row, those of the title (read from the saved episode list) for a title row */
@Composable
private fun rememberEpisodes(item: VisualDownloadCached): List<DownloadObjects.DownloadEpisodeCached> {
    val ctx = DesktopBootstrap.activity
    val start = when (item) {
        is VisualDownloadCached.Child -> listOf(item.data)
        is VisualDownloadCached.Header -> listOfNotNull(item.child)
    }
    val totalDownloads = (item as? VisualDownloadCached.Header)?.totalDownloads ?: -1
    val list = produceState(start, item.data.id, totalDownloads) {
        if (item is VisualDownloadCached.Header && item.data.type.isEpisodeBased()) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.getKeys(getFolderName(DOWNLOAD_EPISODE_CACHE, item.data.id.toString())).mapNotNull { k -> ctx.getKey<DownloadObjects.DownloadEpisodeCached>(k) }.distinctBy { it.id }
                }.getOrDefault(start)
            }
        }
    }
    return list.value
}

/** The downloader's events for [episodes], as one state: the row follows them at once (pause, resume, progress, the end) */
@Composable
internal fun rememberLive(episodes: List<DownloadObjects.DownloadEpisodeCached>): Live {
    val ids = episodes.map { it.id }
    val idSet = remember(ids) { ids.toSet() }
    val timersActive = com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy.current.timersActive
    val timersActiveRef = remember { java.util.concurrent.atomic.AtomicBoolean(timersActive) }
    timersActiveRef.set(timersActive)
    val states = remember(ids) { mutableStateMapOf<Int, Ev>().also { m -> for (id in ids) m[id] = evOf(id) } }
    // how fast each one comes in: measured over a second or more of the downloader's own progress reports, smoothed
    val rates = remember(ids) { mutableStateMapOf<Int, Float>() }
    val samples = remember(ids) { java.util.concurrent.ConcurrentHashMap<Int, Pair<Long, Long>>() }
    val pendingStatus = remember(ids) { java.util.concurrent.ConcurrentHashMap<Int, VideoDownloadManager.DownloadType>() }
    val pendingProgress = remember(ids) { java.util.concurrent.ConcurrentHashMap<Int, Pair<Long, Long>>() }
    val progressFlushScheduled = remember(ids) { java.util.concurrent.atomic.AtomicBoolean(false) }

    fun applyStatus(id: Int, type: VideoDownloadManager.DownloadType) {
        if (type != VideoDownloadManager.DownloadType.IsDownloading) {
            pendingProgress.remove(id)
        }
        states[id] = evOf(id, type, states[id])
        // paused, ended or failed: the speed it had says nothing any more
        if (type != VideoDownloadManager.DownloadType.IsDownloading) {
            rates.remove(id)
            samples.remove(id)
        }
    }

    fun applyProgress(id: Int, done: Long, total: Long) {
        val current = states[id] ?: return
        if (!current.running || current.paused) return
        if (total > 0) states[id] = current.copy(fraction = (done.toFloat() / total).coerceIn(0f, 1f), done = done, total = total)
        val now = System.nanoTime()
        val last = samples[id]
        if (last == null || done < last.second) samples[id] = now to done
        else if (now - last.first >= 1_000_000_000L) {
            val bps = (done - last.second) * 1e9f / (now - last.first)
            rates[id] = rates[id]?.let { it * 0.6f + bps * 0.4f } ?: bps
            samples[id] = now to done
        }
    }

    fun flushPendingProgress() {
        if (pendingProgress.isEmpty()) return
        for ((id, pair) in pendingProgress.entries.toList()) {
            if (pendingProgress.remove(id, pair)) applyProgress(id, pair.first, pair.second)
        }
    }

    LaunchedEffect(ids, timersActive) {
        if (!timersActive) return@LaunchedEffect
        // Flush any buffered status transitions first, then the latest buffered progress once when the window regains visibility
        if (pendingStatus.isNotEmpty()) {
            for ((id, type) in pendingStatus.entries.toList()) {
                if (pendingStatus.remove(id, type)) applyStatus(id, type)
            }
        }
        flushPendingProgress()
    }

    DisposableEffect(ids) {
        // the downloader calls these from its worker threads (one per download, at once): the read-modify-writes of the row's state are done on the
        // UI thread, one after the other (a state or a speed could be lost between two of them). Progress bursts are coalesced through
        // pendingProgress so worker threads never flood EventQueue.invokeLater, while status transitions stay immediate when active.
        val status: (Pair<Int, VideoDownloadManager.DownloadType>) -> Unit = { (id, type) ->
            if (id in idSet) {
                if (type != VideoDownloadManager.DownloadType.IsDownloading) {
                    pendingProgress.remove(id)
                }
                if (timersActiveRef.get()) {
                    java.awt.EventQueue.invokeLater { applyStatus(id, type) }
                } else {
                    pendingStatus[id] = type
                }
            }
        }
        val progress: (Triple<Int, Long, Long>) -> Unit = { (id, done, total) ->
            if (id in idSet) {
                pendingProgress[id] = done to total
                if (timersActiveRef.get() && progressFlushScheduled.compareAndSet(false, true)) {
                    java.awt.EventQueue.invokeLater {
                        progressFlushScheduled.set(false)
                        if (timersActiveRef.get()) flushPendingProgress()
                    }
                }
            }
        }
        VideoDownloadManager.downloadStatusEvent += status
        VideoDownloadManager.downloadProgressEvent += progress
        onDispose {
            VideoDownloadManager.downloadStatusEvent -= status
            VideoDownloadManager.downloadProgressEvent -= progress
        }
    }
    if (ids.isEmpty()) return NoLive
    val all = ids.mapNotNull { states[it] }
    val running = all.filter { it.running }
    val fractions = running.mapNotNull { it.fraction }
    return Live(
        running.map { it.id }, running.isNotEmpty() && running.all { it.paused },
        if (fractions.isEmpty()) null else fractions.average().toFloat(),
        running.sumOf { it.done }, running.sumOf { it.total }, all.count { it.failed },
        running.filter { !it.paused }.sumOf { (rates[it.id] ?: 0f).toDouble() }.toFloat(),
    )
}

private fun pauseAll(episodes: List<DownloadObjects.DownloadEpisodeCached>) {
    for (e in episodes) VideoDownloadManager.downloadEvent.invoke(e.id to VideoDownloadManager.DownloadActionType.Pause)
}

/** A paused one carries on where it was; one that waits, or was left by an earlier run, starts again from its saved place */
private fun resumeAll(episodes: List<DownloadObjects.DownloadEpisodeCached>) {
    for (e in episodes) DownloadButtonSetup.handleDownloadClick(DownloadClickEvent(DOWNLOAD_ACTION_RESUME_DOWNLOAD, e))
}

private fun retryAll(episodes: List<DownloadObjects.DownloadEpisodeCached>) {
    for (e in episodes) if (VideoDownloadManager.downloadStatus[e.id] == VideoDownloadManager.DownloadType.IsFailed) DownloadButtonSetup.handleDownloadClick(DownloadClickEvent(DOWNLOAD_ACTION_RESUME_DOWNLOAD, e))
}

/** A series row: every episode of it, after a confirmation */
private fun askDeleteAll(title: String, episodes: List<DownloadObjects.DownloadEpisodeCached>) {
    val ctx = DesktopBootstrap.activity
    val ids = episodes.map { it.id }
    Overlays.show(
        Overlays.Dialog(
            title = "Delete all episodes?", primary = "Delete", close = "Keep them", width = 420.dp,
            onPrimary = { VideoDownloadManager.deleteFilesAndUpdateSettings(ctx, ids.toSet(), MainScope()) },
        ) { FText("“$title”: the ${ids.size} downloaded episode${if (ids.size == 1) "" else "s"} and their files are deleted.", color = Fluent.colors.textSecondary) },
    )
}

/** Cancel asks first: the part that is downloaded is deleted with it */
private fun askCancel(title: String, episodes: List<DownloadObjects.DownloadEpisodeCached>) {
    val ctx = DesktopBootstrap.activity
    val ids = episodes.map { it.id }
    Overlays.show(
        Overlays.Dialog(
            title = "Cancel this download?", primary = "Cancel the download", close = "Keep it", width = 420.dp,
            onPrimary = {
                for (id in ids) DownloadQueueManager.cancelDownload(id)
                VideoDownloadManager.deleteFilesAndUpdateSettings(ctx, ids.toSet(), MainScope())
            },
        ) { FText("“$title”: what has been downloaded of it is deleted.", color = Fluent.colors.textSecondary) },
    )
}

private fun pickLocalVideoFolder() {
    com.lagradost.desktop.runtime.AndroidRuntime.host.chooseFile(
        com.lagradost.desktop.runtime.UiHost.FileChooser.DIRECTORY,
        null,
        null,
    ) { chosen ->
        if (chosen != null && chosen.isDirectory) {
            com.lagradost.desktop.platform.LocalVideos.addFolder(chosen)
        }
    }
}

private fun pickAndPlayLocalVideo() {
    com.lagradost.desktop.runtime.AndroidRuntime.host.chooseFile(
        com.lagradost.desktop.runtime.UiHost.FileChooser.OPEN,
        null,
        arrayOf("video/*"),
    ) { chosen ->
        if (chosen != null && chosen.isFile) {
            com.lagradost.desktop.ui.DropOpen.playLocalFile(chosen)
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun LocalVideosTab() {
    val c = Fluent.colors
    val version = com.lagradost.desktop.platform.LocalVideos.version
    val scanState by produceState<Pair<List<java.io.File>, List<com.lagradost.desktop.platform.LocalVideos.LocalVideoItem>>?>(null, version) {
        value = withContext(Dispatchers.IO) {
            val dirs = com.lagradost.desktop.platform.LocalVideos.folders()
            dirs to com.lagradost.desktop.platform.LocalVideos.scanFolders(dirs)
        }
    }
    val data = scanState
    if (data == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ProgressRing() }
        return
    }
    val (folders, videos) = data
    if (folders.isEmpty()) {
        val defaultVideos = remember { com.lagradost.desktop.platform.LocalVideos.defaultVideosDir() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            com.lagradost.desktop.ui.fluent.EmptyState(
                Icons.Video,
                "Play videos from your PC",
                "Add a folder to browse and play your local movies and episodes with full player features and saved progress. Stays on this PC only.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (defaultVideos != null) {
                        Button("Add Videos folder", { com.lagradost.desktop.platform.LocalVideos.addFolder(defaultVideos) }, kind = ButtonKind.Accent, icon = Icons.Folder, height = 36.dp)
                    }
                    Button("Choose folder…", { pickLocalVideoFolder() }, kind = if (defaultVideos == null) ButtonKind.Accent else ButtonKind.Standard, icon = Icons.Folder, height = 36.dp)
                    Button("Open video file…", { pickAndPlayLocalVideo() }, kind = ButtonKind.Subtle, icon = Icons.Play, height = 36.dp)
                }
            }
        }
        return
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 36.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (dir in folders) {
                val shape = FluentShapes.pill
                Row(
                    Modifier.height(32.dp).clip(shape).background(c.card, shape).hairBorder(c.stroke, shape).padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Folder, size = 13.dp, tint = c.textSecondary)
                    FText(dir.name.ifBlank { dir.absolutePath }, style = Fluent.type.caption, color = c.text, maxLines = 1, translate = false)
                    IconButton(Icons.Close, { com.lagradost.desktop.platform.LocalVideos.removeFolder(dir) }, tooltip = "Remove folder", size = 24.dp, iconSize = 9.dp)
                }
            }
        }
        if (videos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                com.lagradost.desktop.ui.fluent.EmptyState(Icons.Video, "No videos found", "No supported video files were found in the selected folders.")
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize().smoothWheel(listState),
                state = listState,
                contentPadding = PaddingValues(start = 36.dp, end = 36.dp, top = 8.dp, bottom = 16.dp + com.lagradost.desktop.ui.shell.LocalDockInset.current),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(videos, key = { it.file.absolutePath }) { item ->
                    LocalVideoRow(item)
                }
            }
        }
    }
}

@Composable
private fun LocalVideoRow(item: com.lagradost.desktop.platform.LocalVideos.LocalVideoItem) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.cardShape
    val progress = item.progress
    val menu = {
        buildList {
            add(MenuItem(if (progress?.canResume == true) "Resume" else "Play", Icons.Play) {
                com.lagradost.desktop.ui.DropOpen.playLocalFile(item.file, startFromBeginning = false)
            })
            if (progress?.canResume == true) {
                add(MenuItem("Play from start", Icons.Refresh) {
                    com.lagradost.desktop.ui.DropOpen.playLocalFile(item.file, startFromBeginning = true)
                })
            }
            add(MenuItem("Show in folder", Icons.Folder) {
                com.lagradost.desktop.core.ioTask {
                    if (!com.lagradost.desktop.DesktopPlatform.revealInFileManager(item.file)) {
                        java.awt.EventQueue.invokeLater { com.lagradost.desktop.ui.Toasts.show("File not found on disk", true) }
                    }
                }
            })
            if (progress != null) {
                add(MenuItem("Clear progress", Icons.Close) {
                    com.lagradost.desktop.platform.LocalVideos.clearProgress(item.file)
                })
            }
        }
    }
    val subLine = buildList {
        add(item.folderName)
        add(size(item.sizeBytes))
        if (item.subtitleCount > 0) add(if (item.subtitleCount == 1) "1 subtitle" else "${item.subtitleCount} subtitles")
        if (progress != null) {
            when {
                progress.isFinished -> add("Watched")
                progress.canResume -> add("Resume at ${com.lagradost.desktop.platform.LocalVideos.formatTimestamp(progress.positionMs)}")
            }
        }
    }.joinToString("  ·  ")

    ContextMenuArea(menu) {
        Row(
            Modifier.fillMaxWidth().lightShadow(shape).clip(shape).background(if (hovered) c.cardHover else c.card, shape).hairBorder(c.stroke, shape)
                .fluentClickable(source, true, shape, Role.Button) {
                    com.lagradost.desktop.ui.DropOpen.playLocalFile(item.file, startFromBeginning = false)
                }.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(48.dp, 40.dp).clip(DownloadPosterShape).background(c.control),
                contentAlignment = Alignment.Center,
            ) {
                FText(item.extensionUpper, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, translate = false)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FText(item.displayTitle, style = Fluent.type.bodyStrong, maxLines = 1, translate = false)
                FText(subLine, style = Fluent.type.caption, color = c.textSecondary, maxLines = 1)
                if (progress != null && progress.canResume) {
                    ProgressBar(progress.fraction, Modifier.width(240.dp), height = 4.dp, color = c.accent)
                }
            }
            IconButton(
                Icons.Play,
                { com.lagradost.desktop.ui.DropOpen.playLocalFile(item.file, startFromBeginning = false) },
                tooltip = if (progress?.canResume == true) "Resume" else "Play",
                size = 34.dp,
                iconSize = 14.dp,
            )
        }
    }
}
