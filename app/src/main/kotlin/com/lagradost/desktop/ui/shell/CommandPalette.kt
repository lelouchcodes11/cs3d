package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.core.ioTask
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.player.VideoDiskCache
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.UiHost
import com.lagradost.desktop.ui.DropOpen
import com.lagradost.desktop.ui.Toasts
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentSettings
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.InputMode
import com.lagradost.desktop.ui.fluent.ThemeMode
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.fluentShadow
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.screens.player.Shortcuts
import com.lagradost.desktop.update.UpdateCheck
import java.io.File
import java.util.Locale

/**
 * Keyboard-first Quick Command Palette (`Ctrl+P` / `Ctrl+Shift+P`) for instant navigation and
 * desktop actions without hunting through menus. Allocates nothing while closed.
 */
object CommandPalette {
    var open by mutableStateOf(false)
        private set

    data class CommandEntry(
        val id: String,
        val title: String,
        val category: String,
        val icon: String,
        val keywords: String = "",
        val shortcut: String? = null,
        val run: () -> Unit,
    )

    fun show() {
        open = true
    }

    fun close() {
        open = false
    }

    fun toggle() {
        open = !open
    }

    /** Multi-word ranked filter supporting both English labels/keywords and active UI translations. */
    fun filterCommands(
        commands: List<CommandEntry>,
        query: String,
        translate: (String) -> String = { Tr.t(it) },
    ): List<CommandEntry> {
        val terms = query.trim().lowercase(Locale.ROOT).split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return commands
        val scored = ArrayList<Pair<Int, CommandEntry>>(commands.size)
        for (cmd in commands) {
            val titleEn = cmd.title.lowercase(Locale.ROOT)
            val titleTr = translate(cmd.title).lowercase(Locale.ROOT)
            val catEn = cmd.category.lowercase(Locale.ROOT)
            val catTr = translate(cmd.category).lowercase(Locale.ROOT)
            val kw = cmd.keywords.lowercase(Locale.ROOT)
            val haystack = "$titleEn $titleTr $catEn $catTr $kw"
            if (!terms.all { it in haystack }) continue
            var score = 0
            val full = terms.joinToString(" ")
            if (titleEn.startsWith(full) || titleTr.startsWith(full)) score += 100
            for (t in terms) {
                when {
                    titleEn.startsWith(t) || titleTr.startsWith(t) -> score += 30
                    titleEn.contains(" $t") || titleTr.contains(" $t") -> score += 20
                    t in titleEn || t in titleTr -> score += 12
                    t in catEn || t in catTr -> score += 6
                    else -> score += 3
                }
            }
            scored.add(score to cmd)
        }
        scored.sortByDescending { it.first }
        return scored.map { it.second }
    }

    internal fun defaultCommands(): List<CommandEntry> = listOf(
        CommandEntry("nav-home", "Home", "Navigate", Icons.Home, "start browse feed", "Ctrl+1") { Navigator.goTab(Tab.Home) },
        CommandEntry("nav-search", "Search & Explore", "Navigate", Icons.Search, "find discover movies series anime", "Ctrl+2") { Navigator.goTab(Tab.Search) },
        CommandEntry("nav-library", "Library", "Navigate", Icons.Library, "bookmarks watchlist saved", "Ctrl+3") { Navigator.goTab(Tab.Library) },
        CommandEntry("nav-schedule", "Schedule", "Navigate", Icons.Calendar, "airing calendar episodes", "Ctrl+4") { Navigator.goTab(Tab.Schedule) },
        CommandEntry("nav-downloads", "Downloads & Local videos", "Navigate", Icons.Download, "offline pc files local", "Ctrl+5") { Navigator.goTab(Tab.Downloads) },
        CommandEntry("nav-extensions", "Extensions", "Navigate", Icons.Extensions, "plugins repositories addons", null) { Navigator.goTab(Tab.Extensions) },
        CommandEntry("nav-stats", "Watch stats", "Navigate", Icons.Star, "analytics hours streak genres", null) { Navigator.go(Route.Stats) },
        CommandEntry("nav-history", "Watch history", "Navigate", Icons.History, "recently watched resume", null) { Navigator.go(Route.History) },
        CommandEntry("nav-settings", "Settings", "Settings", Icons.Settings, "preferences options", "Ctrl+,") { Navigator.goTab(Tab.Settings) },
        CommandEntry("nav-settings-appearance", "Appearance settings", "Settings", Icons.Personalize, "theme layout dock poster backdrop", null) { Navigator.go(Route.Settings("appearance")) },
        CommandEntry("nav-settings-colors", "Color palette & accent", "Settings", Icons.Theme, "colors accent buttons tint", null) { Navigator.go(Route.Settings("colors")) },
        CommandEntry("nav-settings-player", "Player settings", "Settings", Icons.Play, "playback subtitles sources discord", null) { Navigator.go(Route.Settings("player")) },
        CommandEntry("nav-settings-player-adv", "Advanced player & cache", "Settings", Icons.Video, "upscaling anime4k decoder disk cache", null) { Navigator.go(Route.Settings("playeradvanced")) },
        CommandEntry("nav-settings-sources", "Extensions & Stremio settings", "Settings", Icons.Extensions, "stremio iptv torrents providers", null) { Navigator.go(Route.Settings("sources")) },
        CommandEntry("nav-settings-accounts", "Accounts & sync", "Settings", Icons.Account, "anilist mal simkl kitsu backup", null) { Navigator.go(Route.Settings("account")) },
        CommandEntry("nav-settings-about", "About & updates", "Settings", Icons.Info, "version diagnostics changelog", null) { Navigator.go(Route.Settings("about")) },
        CommandEntry("act-theme", "Switch Dark / Light mode", "Actions", Icons.Theme, "dark light appearance mode toggle", null) {
            val next = if (FluentSettings.themeMode == ThemeMode.Light) ThemeMode.Dark else ThemeMode.Light
            FluentSettings.chooseMode(next)
        },
        CommandEntry("act-updates", "Check for updates", "Actions", Icons.Update, "update version patch release", null) {
            UpdateCheck.checkNow(quiet = false)
        },
        CommandEntry("act-open-video", "Open video file…", "Actions", Icons.Video, "play local mkv mp4 file pc", null) {
            AndroidRuntime.host.chooseFile(UiHost.FileChooser.OPEN, null, arrayOf("video/*")) { chosen ->
                if (chosen != null && chosen.isFile) DropOpen.playLocalFile(chosen)
            }
        },
        CommandEntry("act-downloads-folder", "Open downloads folder", "Actions", Icons.Folder, "explorer files directory", null) {
            ioTask {
                val ctx = DesktopBootstrap.activityOrNull()
                val configured = ctx?.let {
                    runCatching {
                        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(it)
                        val key = it.getString(com.lagradost.cloudstream3.R.string.download_path_key)
                        DesktopPlatform.resolveUriToFile(prefs.getString(key, null))
                    }.getOrNull()
                }
                val dir = configured?.takeIf { it.isDirectory || it.mkdirs() }
                    ?: DesktopPlatform.downloadsDir().apply { mkdirs() }
                DesktopPlatform.openFile(dir)
            }
        },
        CommandEntry("act-screenshots-folder", "Open screenshots folder", "Actions", Icons.Camera, "pictures captures png", null) {
            ioTask {
                val dir = File(File(System.getProperty("user.home", "."), "Pictures"), "CloudStream").apply { mkdirs() }
                DesktopPlatform.openFile(dir)
            }
        },
        CommandEntry("act-clear-cache", "Clear video & image cache", "Actions", Icons.Delete, "free space storage temp disk", null) {
            ioTask {
                val root = VideoDiskCache.defaultCacheRoot()
                val before = root?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
                VideoDiskCache.clear(root)
                root?.listFiles()?.forEach { f ->
                    if (f.name != VideoDiskCache.SUBDIR_NAME) runCatching { f.deleteRecursively() }
                }
                val freedText = VideoDiskCache.formatBytes(before)
                java.awt.EventQueue.invokeLater {
                    Toasts.show("Cache cleared ($freedText)", false)
                }
            }
        },
        CommandEntry("act-shortcuts", "Keyboard shortcuts", "Actions", Icons.Help, "hotkeys keymap controls", null) {
            Shortcuts.show()
        },
    )

    @Composable
    fun Overlay() {
        if (!open) return
        val dir = if (Tr.rtl) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides dir) {
            OverlayContent()
        }
    }

    @Composable
    private fun OverlayContent() {
        val c = Fluent.colors
        val all = remember { defaultCommands() }
        var query by remember { mutableStateOf("") }
        val matches = remember(query, all) { filterCommands(all, query) }
        var selectedIndex by remember(query) { mutableIntStateOf(0) }
        val focus = remember { FocusRequester() }
        val focusToken = remember { Any() }
        val listState = rememberLazyListState()
        val shape = RoundedCornerShape(16.dp)

        DisposableEffect(Unit) {
            onDispose { InputMode.setTextInputFocused(focusToken, false) }
        }
        LaunchedEffect(Unit) {
            runCatching { focus.requestFocus() }
        }
        LaunchedEffect(selectedIndex, matches.size) {
            if (selectedIndex in matches.indices) {
                runCatching { listState.animateScrollToItem(selectedIndex) }
            }
        }

        fun runSelected() {
            val pick = matches.getOrNull(selectedIndex) ?: return
            close()
            pick.run()
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x88000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { close() },
                )
                .padding(top = 72.dp, start = 20.dp, end = 20.dp, bottom = 32.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .fluentShadow(24.dp, shape, clip = false)
                    .clip(shape)
                    .background(c.flyout, shape)
                    .hairBorder(c.strokeStrong.copy(alpha = 0.45f), shape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(vertical = 8.dp),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Search, size = 16.dp, tint = c.textSecondary)
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            FText("Jump to page or action…", style = Fluent.type.bodyLarge, color = c.textTertiary, maxLines = 1)
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focus)
                                .onFocusChanged { InputMode.setTextInputFocused(focusToken, it.isFocused) }
                                .onPreviewKeyEvent { e ->
                                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (e.key) {
                                        Key.Escape -> { close(); true }
                                        Key.DirectionDown -> {
                                            if (matches.isNotEmpty()) selectedIndex = (selectedIndex + 1) % matches.size
                                            true
                                        }
                                        Key.DirectionUp -> {
                                            if (matches.isNotEmpty()) selectedIndex = (selectedIndex - 1 + matches.size) % matches.size
                                            true
                                        }
                                        Key.Enter, Key.NumPadEnter -> { runSelected(); true }
                                        else -> false
                                    }
                                }
                                .padding(vertical = 6.dp),
                            singleLine = true,
                            textStyle = Fluent.type.bodyLarge.copy(color = c.text),
                            cursorBrush = SolidColor(c.text),
                        )
                    }
                    Box(
                        Modifier
                            .clip(FluentShapes.pill)
                            .background(c.control, FluentShapes.pill)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        FText("Esc", style = Fluent.type.caption, color = c.textTertiary, translate = false)
                    }
                }
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(c.stroke))
                if (matches.isEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        FText("No matching commands", color = c.textSecondary)
                    }
                } else {
                    LazyColumn(
                        Modifier.fillMaxWidth().heightIn(max = 380.dp),
                        state = listState,
                    ) {
                        itemsIndexed(matches, key = { _, cmd -> cmd.id }) { idx, cmd ->
                            PaletteRow(cmd, selected = idx == selectedIndex) {
                                close()
                                cmd.run()
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PaletteRow(cmd: CommandEntry, selected: Boolean, onClick: () -> Unit) {
        val c = Fluent.colors
        val source = rememberInteraction()
        val hovered by source.collectIsHoveredAsState()
        val shape = FluentShapes.rowShape
        val bg = when {
            selected -> c.controlHover
            hovered -> c.cardHover
            else -> Color.Transparent
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 1.dp)
                .clip(shape)
                .background(bg, shape)
                .fluentClickable(source, true, shape, Role.Button, onClick)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(cmd.icon, size = 16.dp, tint = if (selected) c.text else c.textSecondary)
            FText(cmd.title, Modifier.weight(1f), style = if (selected) Fluent.type.bodyStrong else Fluent.type.body, color = c.text, maxLines = 1)
            FText(cmd.category, style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
            cmd.shortcut?.let { sc ->
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(c.control, RoundedCornerShape(6.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    FText(sc, style = Fluent.type.caption, color = c.textSecondary, translate = false)
                }
            }
        }
    }
}
