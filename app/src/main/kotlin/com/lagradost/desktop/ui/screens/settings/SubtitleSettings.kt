package com.lagradost.desktop.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.ui.CaptionStyleCompat
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.CustomDecoder
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitleFont
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.applyStyleEvent
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.defaultSubtitleStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.saveStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.subtitleStyleState
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesScreen
import com.lagradost.desktop.player.SubtitleStyler
import com.lagradost.desktop.ui.LegacyContent
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.mihon.presentation.settings.Preference
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The subtitle look (font, size, colours, edge, background, position): a live preview and the engine's own
 * preference list, so keys and defaults stay the ones of upstream. Changes are saved at once and sent to the
 * playing video, which is also where they show up.
 */
@Composable
fun SubtitleStyleEditor(modifier: Modifier = Modifier, initial: SaveCaptionStyle = remember { subtitleStyleState.value }) {
    // [initial] is what it was when this page or dialog opened: "Undo changes" goes back to it
    LegacyContent {
        val context = LocalContext.current
        var style by subtitleStyleState
        // extract bundled fonts off the UI thread ahead of time so picking one does not stall
        LaunchedEffect(Unit) {
            withContext(Dispatchers.IO) { SubtitleStyler.prepareFonts() }
        }
        // saved when it changes, sent to mpv a moment after the last change (a slider drag is many changes)
        LaunchedEffect(style) {
            context.saveStyle(style)
            delay(100)
            withContext(Dispatchers.IO) { applyStyleEvent.invoke(style) }
        }

        // what mpv cannot do is not offered
        val hidden = setOf(
            stringResource(R.string.uppercase_all_subtitles), stringResource(R.string.background_radius),
            stringResource(R.string.subs_window_color), stringResource(R.string.subtitles_remove_bloat),
        )
        val fontTitle = stringResource(R.string.subs_font)
        val layoutTitle = stringResource(R.string.pref_category_player_layout)
        val fontRow = fontChoice(fontTitle, stringResource(R.string.normal), style)
        val universal = Appearance.subtitleUniversal
        val prefs = SubtitlesScreen.getPreferences().mapNotNull { p ->
            when (p) {
                is Preference.PreferenceGroup -> {
                    val items = p.preferenceItems.filter { it.title !in hidden }
                        .map { item -> if (item is Preference.PreferenceItem.ListPreference<*> && item.title == fontTitle) fontRow.copy(icon = item.icon) else item }
                        .let { list ->
                            if (p.title == layoutTitle && !universal) {
                                list + Preference.PreferenceItem.CustomPreference(
                                    title = "ASS/SSA override notice",
                                    content = {
                                        SubtitleAssOverrideNotice(
                                            onSwitchToUniversal = ::enableUniversalSubtitleMode,
                                            modifier = Modifier.padding(top = 6.dp),
                                        )
                                    },
                                )
                            } else list
                        }
                    p.copy(preferenceItems = items.toPersistentList()).takeIf { it.preferenceItems.isNotEmpty() }
                }
                is Preference.PreferenceItem.CustomPreference -> null // the Android preview, replaced by SubtitlePreview
                else -> p
            }
        }

        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SubtitlePreview(style)
            // which look wins: the subtitle file's own styling (default) or the style below for every subtitle
            SettingsCard(
                "Subtitle renderer",
                if (com.lagradost.desktop.ui.fluent.Appearance.subtitleUniversal) "Universal: every subtitle uses the style below; fonts, colours and positions written in a subtitle are ignored"
                else "Subtitle's own: styled subtitles (ASS, coloured SRT) keep their fonts, colours and positions; plain ones use the style below",
            ) {
                com.lagradost.desktop.ui.fluent.ComboBox(
                    listOf(false, true), com.lagradost.desktop.ui.fluent.Appearance.subtitleUniversal, { if (it) "Universal" else "Subtitle's own" },
                    { universal ->
                        com.lagradost.desktop.ui.fluent.Appearance.subtitleUniversal = universal
                        com.lagradost.desktop.ui.fluent.Appearance.save()
                        val now = style
                        com.lagradost.desktop.core.ioTask { applyStyleEvent.invoke(now) }
                    },
                    minWidth = 230.dp,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button("Undo changes", { style = initial }, kind = ButtonKind.Subtle, icon = Icons.Back, enabled = style != initial)
                Button("Reset to default", { style = defaultSubtitleStyle }, kind = ButtonKind.Subtle, icon = Icons.Refresh, enabled = style != defaultSubtitleStyle)
            }
            FluentPreferenceList(prefs)
        }
    }
}

/** Enables Universal subtitle mode so ASS/SSA tracks follow the configured position and style, then re-applies to mpv. */
internal fun enableUniversalSubtitleMode() {
    Appearance.subtitleUniversal = true
    Appearance.save()
    val now = subtitleStyleState.value
    com.lagradost.desktop.core.ioTask { applyStyleEvent.invoke(now) }
}

/**
 * Compact inline warning shown near subtitle position controls when [Appearance.subtitleUniversal] is false,
 * explaining that ASS/SSA tracks keep their own positioning in Subtitle's own mode with a quick switch to Universal.
 */
@Composable
internal fun SubtitleAssOverrideNotice(
    onSwitchToUniversal: () -> Unit,
    darkSurface: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val c = Fluent.colors
    val dark = darkSurface || c.dark
    val shape = RoundedCornerShape(10.dp)
    val amber = if (dark) Color(0xFFFFB148) else Color(0xFF9D5D00)
    val bg = amber.copy(alpha = if (dark) 0.12f else 0.10f)
    val borderColor = amber.copy(alpha = if (dark) 0.32f else 0.35f)
    val bodyColor = if (dark) Color(0xFFFFD6A7) else c.text
    val actionColor = if (dark) c.accentText else c.accent
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()

    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg, shape)
            .border(1.dp, borderColor, shape)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(Icons.Info, Modifier.padding(top = 2.dp), size = 14.dp, tint = amber)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FText(
                "ASS and SSA subtitles keep their own position in Subtitle's own mode.",
                style = Fluent.type.caption,
                color = bodyColor,
                maxLines = 4,
            )
            FText(
                "Switch to Universal",
                Modifier.clip(RoundedCornerShape(4.dp))
                    .fluentClickable(source, true, RoundedCornerShape(4.dp), Role.Button, onSwitchToUniversal),
                style = Fluent.type.caption.copy(
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = if (hovered) TextDecoration.Underline else TextDecoration.None,
                ),
                color = actionColor,
                maxLines = 1,
            )
        }
    }
}

private const val MAX_PREVIEW_ELEVATION_DP = 60f

/**
 * Extra (top, bottom) vertical padding for [SubtitlePreview]: top alignments (7..9) push text downward from the top edge,
 * bottom alignments (1..3 or Automatic) push text upward from the bottom edge, and middle alignments (4..6) stay centered.
 */
internal fun subtitlePreviewVerticalPadding(alignment: Int?, elevation: Int): Pair<Dp, Dp> {
    val resolved = alignment ?: CustomDecoder.SSA_ALIGNMENT_BOTTOM_CENTER
    val offset = (elevation.coerceIn(0, 400) / 6f).coerceAtMost(MAX_PREVIEW_ELEVATION_DP).dp
    return when (resolved) {
        in 7..9 -> offset to 0.dp
        in 4..6 -> 0.dp to 0.dp
        else -> 0.dp to offset
    }
}

/** A sample line over a dark picture, drawn the way the style will look in the player */
@Composable
fun SubtitlePreview(style: SaveCaptionStyle, modifier: Modifier = Modifier) {
    val alignment = style.alignment ?: CustomDecoder.SSA_ALIGNMENT_BOTTOM_CENTER
    val vertical = when (alignment) { in 7..9 -> Alignment.Top; in 4..6 -> Alignment.CenterVertically; else -> Alignment.Bottom }
    val horizontal = when (alignment) { 1, 4, 7 -> Alignment.Start; 3, 6, 9 -> Alignment.End; else -> Alignment.CenterHorizontally }
    val (topElevation, bottomElevation) = subtitlePreviewVerticalPadding(style.alignment, style.elevation)
    Box(
        modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(8.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF2B3A55), Color(0xFF6B5B73), Color(0xFFC08A60)))),
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp).padding(top = topElevation, bottom = bottomElevation),
            verticalArrangement = when (vertical) { Alignment.Top -> Arrangement.Top; Alignment.Bottom -> Arrangement.Bottom; else -> Arrangement.Center },
            horizontalAlignment = horizontal,
        ) {
            val text = "Subtitles look like this.\nSecond line of text."
            // resolve and load the font off the UI thread (first use extracts bundled fonts and parses font tables); draw with the default font until ready
            val family by produceState<FontFamily?>(null, style.font, style.typefaceFilePath) {
                value = null
                if (style.font != null) value = withContext(Dispatchers.IO) { previewFont(style) }
            }
            val size = ((style.fixedTextSize ?: com.lagradost.cloudstream3.ui.subtitles.DEFAULT_SUBTITLE_SIZE) * 0.62f).sp
            val align = when (horizontal) { Alignment.Start -> TextAlign.Start; Alignment.End -> TextAlign.End; else -> TextAlign.Center }
            val base = TextStyle(
                fontSize = size, fontFamily = family, fontWeight = if (style.bold) FontWeight.Bold else FontWeight.Normal,
                fontStyle = if (style.italic) FontStyle.Italic else FontStyle.Normal,
            )
            val edge = Color(style.edgeColor)
            val boxed = (style.backgroundColor ushr 24) != 0
            Box(if (boxed) Modifier.background(Color(style.backgroundColor), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp) else Modifier) {
                when (style.edgeType) {
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE -> {
                        val width = (1.5f + (style.edgeSize ?: 0f) / 10f) * 2f
                        FText(text, textAlign = align, style = base.copy(color = edge, drawStyle = Stroke(width = width, join = androidx.compose.ui.graphics.StrokeJoin.Round)), color = edge)
                        FText(text, textAlign = align, style = base.copy(color = Color(style.foregroundColor)), color = Color(style.foregroundColor))
                    }
                    CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, CaptionStyleCompat.EDGE_TYPE_RAISED, CaptionStyleCompat.EDGE_TYPE_DEPRESSED ->
                        FText(text, textAlign = align, style = base.copy(color = Color(style.foregroundColor), shadow = Shadow(edge, Offset(2f, 2f), 2f)), color = Color(style.foregroundColor))
                    else -> FText(text, textAlign = align, style = base.copy(color = Color(style.foregroundColor)), color = Color(style.foregroundColor))
                }
            }
        }
    }
}


private data class ScannedFonts(
    val windows: Map<String, String> = emptyMap(),
    val own: Map<String, String> = emptyMap(),
)

/**
 * The font row of the subtitle look: the default, the packaged fonts, fonts of Windows (no file to look for) and a font file of one's own,
 * all in one list. Like every other row it changes the saved style, so a font chosen while a video plays stays for every video.
 * Keys: "" default, "b:<SubtitleFont>" packaged, "w:<path>" a Windows font, "f:<path>" the user's file, "pick" asks for a file.
 */
@Composable
private fun fontChoice(title: String, normal: String, style: SaveCaptionStyle): Preference.PreferenceItem.ListPreference<String> {
    val packaged = remember { SubtitleFont.entries.filter { it != SubtitleFont.Custom }.associate { "b:${it.name}" to it.label } }
    var fontScanVersion by remember { mutableStateOf(0) }
    // scan Windows and saved user fonts off the UI thread, and refresh only when a font is added or removed (not on every slider drag)
    val scanned by produceState<ScannedFonts?>(null, fontScanVersion) {
        value = withContext(Dispatchers.IO) {
            val windows = SubtitleStyler.windowsFonts.associate { (label, file) -> "w:${file.absolutePath}" to "$label (Windows)" }
            val own = savedFonts().associate { "f:${it.absolutePath}" to "${fontLabel(it)} (your font)" }
            ScannedFonts(windows, own)
        }
    }
    val windows = scanned?.windows.orEmpty()
    val savedOwn = scanned?.own.orEmpty()
    val customPath = style.typefaceFilePath?.takeIf { style.font == SubtitleFont.Custom }
    // every font file added once stays in the list (kept in the data folder), and so does the one in use if it lives elsewhere
    val extraOwn by produceState<Pair<String, String>?>(null, customPath, scanned) {
        value = if (scanned != null && customPath != null && "w:$customPath" !in windows && "f:$customPath" !in savedOwn) {
            withContext(Dispatchers.IO) {
                val file = java.io.File(customPath)
                val key = "f:${file.absolutePath}"
                if (key in savedOwn || "w:${file.absolutePath}" in windows) null
                else key to "${fontLabel(file)} (your font)"
            }
        } else null
    }
    val entries = remember(normal, packaged, windows, savedOwn, extraOwn) {
        linkedMapOf("" to normal) + packaged + windows + savedOwn + listOfNotNull(extraOwn).toMap() + ("pick" to "Font file…")
    }
    val store = remember { com.mihon.common.preference.StatePreferenceStore(subtitleStyleState) }
    fun keyOf(s: SaveCaptionStyle): String = when {
        s.font == null -> ""
        s.font == SubtitleFont.Custom -> s.typefaceFilePath?.let { if ("w:$it" in windows) "w:$it" else "f:$it" } ?: ""
        else -> "b:${s.font.name}"
    }
    val preference = remember(windows) {
        store.field(
            get = { keyOf(this) },
            set = { key ->
                when {
                    key.isEmpty() -> copy(font = null, typefaceFilePath = null)
                    key.startsWith("b:") -> copy(font = SubtitleFont.valueOf(key.removePrefix("b:")), typefaceFilePath = null)
                    key.startsWith("w:") || key.startsWith("f:") -> copy(font = SubtitleFont.Custom, typefaceFilePath = key.substring(2))
                    else -> this
                }
            },
        )
    }
    return Preference.PreferenceItem.ListPreference(
        preference = preference,
        entries = entries,
        title = title,
        onValueChanged = { key ->
            if (key == "pick") {
                pickFontFile()?.let { path ->
                    subtitleStyleState.value = subtitleStyleState.value.copy(font = SubtitleFont.Custom, typefaceFilePath = path)
                    fontScanVersion++
                }
                false
            } else true
        },
    )
}

/** The folder of the user's font files: every file added stays there and in the font list */
private val fontsFolder get() = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.context.filesDir, "subtitle-fonts")

private fun isFontFile(name: String) = name.lowercase().let { it.endsWith(".ttf") || it.endsWith(".otf") || it.endsWith(".ttc") }

/** The font files added so far, by name */
private fun savedFonts(): List<java.io.File> =
    fontsFolder.listFiles { f -> f.isFile && isFontFile(f.name) }?.sortedBy { it.name.lowercase() } ?: emptyList()

/** A font file's family name (read once per file), else its file name */
private val fontLabels = java.util.concurrent.ConcurrentHashMap<String, String>()
private fun fontLabel(file: java.io.File): String = fontLabels.getOrPut("${file.absolutePath}|${file.lastModified()}") {
    SubtitleStyler.familyOf(file)?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
}

/**
 * A font file chosen in the Windows file dialog, copied into [fontsFolder] (the original may move) and added to the list for good;
 * null when cancelled. The same file again is not copied twice; another file of the same name gets a name of its own.
 */
private suspend fun pickFontFile(): String? {
    val dialog = java.awt.FileDialog(com.lagradost.desktop.ui.DesktopUiHost.window, "Choose a font file", java.awt.FileDialog.LOAD)
    dialog.setFilenameFilter { _, n -> isFontFile(n) }
    dialog.isVisible = true
    val file = dialog.file?.let { java.io.File(dialog.directory, it) }?.takeIf { it.isFile } ?: return null
    return withContext(Dispatchers.IO) { copyPickedFont(file) }
}

private fun copyPickedFont(file: java.io.File): String = runCatching {
    val dir = fontsFolder.also { it.mkdirs() }
    if (file.absoluteFile.parentFile == dir.absoluteFile) return@runCatching file.absolutePath
    val base = file.nameWithoutExtension
    val ext = file.extension.lowercase().ifBlank { "ttf" }
    val size = file.length()
    // the same font already there, or the first free name (a file the player holds open is never overwritten); stream so multi-MB CJK fonts do not buffer whole in memory
    val copy = generateSequence(1) { it + 1 }.map { n -> java.io.File(dir, if (n == 1) "$base.$ext" else "$base-$n.$ext") }
        .first { !it.exists() || (it.length() == size && java.nio.file.Files.mismatch(it.toPath(), file.toPath()) == -1L) }
    if (!copy.exists()) {
        val tmp = java.io.File(dir, "${copy.name}.${System.nanoTime()}.tmp")
        try {
            file.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.renameTo(copy)) {
                tmp.copyTo(copy, overwrite = false)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }
    copy.absolutePath
}.getOrElse { file.absolutePath }
private fun previewFont(style: SaveCaptionStyle): FontFamily? = runCatching {
    val file = SubtitleStyler.fontFileOf(style) ?: return@runCatching null
    FontFamily(androidx.compose.ui.text.platform.Font(file))
}.getOrNull()
