package com.lagradost.desktop.ui.screens.player


import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import com.lagradost.desktop.ui.fluent.Motion
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import com.lagradost.desktop.ui.fluent.TouchLazyColumn as LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import com.lagradost.desktop.player.ScreenText
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll as verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.lagradost.desktop.ui.fluent.onSecondaryClick
import com.lagradost.desktop.player.ExternalPlayers
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import com.lagradost.desktop.ui.fluent.scrollIndicator
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.desktop.core.ioTask
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.AudioDecoder
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Slider
import com.lagradost.desktop.ui.fluent.Upscaler
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction

// The player's one menu: a card above the buttons at the bottom right, with pages (YouTube / Netflix style). The root lists every
// setting with its current value; a row opens its page, the header goes back. A click applies at once, the current choice has a
// check mark, a click outside or Esc closes it, and the video keeps playing. The Subtitles and Sources buttons open their page directly.
// Same rows, sizes and colours on every page; the player is always dark, so the colours are fixed (not the app theme's).

enum class MenuPage(val title: String) {
    Root(""), Sources("Source"), Chapters("Chapters"), Quality("Quality"), Audio("Audio"), Tracks("Video & Audio"), Subtitles("Subtitles"), SecondSubtitle("Second subtitle"), SubtitleTiming("Timing, size, and position"),
    Speed("Playback speed"), Picture("Picture size"), Decoder("Audio output"), Compressor("Sound"),
    Upscaling("Upscaling"), Skip("Skip intro & credits"), ScreenText("Translate on-screen text"), Dimmer("Dimmer"), VideoEffects("Video effects"), VideoAdjust("Picture color"), Sleep("Sleep timer"),
    AudioDelay("Audio delay"), VideoDecoder("Hardware decoding"), TranslateSubtitle("Translate subtitles"), More("More settings"),
}

/** The page the header's back arrow goes to: the rarely used settings live under More, the subtitle extras under Subtitles */
private fun MenuPage.parent(): MenuPage = when (this) {
    MenuPage.Dimmer, MenuPage.VideoEffects, MenuPage.VideoAdjust, MenuPage.AudioDelay, MenuPage.Skip, MenuPage.ScreenText, MenuPage.Compressor,
    MenuPage.VideoDecoder, MenuPage.Decoder -> MenuPage.More
    MenuPage.Upscaling -> MenuPage.VideoEffects
    MenuPage.SubtitleTiming, MenuPage.SecondSubtitle, MenuPage.TranslateSubtitle -> MenuPage.Subtitles
    else -> MenuPage.Root
}

private fun MenuPage.depth(): Int = if (this == MenuPage.Root) 0 else 1 + parent().depth()

/** Every panel and bubble over the video (menu, episodes, volume and seek bubbles, subtitle pill): one surface */
internal val PlayerSurface = Color(0xF21A1A1C)
internal val PlayerSurfaceBorder = Color(0x24FFFFFF)

private object MenuColors {
    val card = PlayerSurface
    val border = PlayerSurfaceBorder
    val hover = Color(0x1FFFFFFF)
    val selected = Color(0x0FFFFFFF)
    val divider = Color(0x14FFFFFF)
    val text = Color.White
    val secondary = Color(0xB3FFFFFF)
    val tertiary = Color(0x80FFFFFF)
}

private val MENU_WIDTH = 360.dp
private val ROW_HEIGHT = 40.dp

/** The menu card; [onPage] null closes it. [maxHeight]: the room above the controls */
@Composable
internal fun PlayerMenu(
    s: PlayerSession,
    page: MenuPage,
    onPage: (MenuPage?) -> Unit,
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    width: Dp = MENU_WIDTH,
    fromTop: Boolean = false,
    originX: Float = 1f,
    onSearchOpen: (Boolean) -> Unit = {},
    onDelayEditing: (Boolean) -> Unit = {},
) {
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            onSearchOpen(false)
            onDelayEditing(false)
        }
    }
    LaunchedEffect(page) {
        if (page != MenuPage.Sources) onSearchOpen(false)
        if (page != MenuPage.SubtitleTiming && page != MenuPage.AudioDelay) onDelayEditing(false)
    }
    val shape = RoundedCornerShape(18.dp)
    // it comes up out of the button that opened it: a little scale, a soft slide, a fade
    val appear = remember { Animatable(if (Appearance.motion == Motion.Off) 1f else 0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, glide(300)) }
    Box(
        modifier.width(width)
            .graphicsLayer {
                val k = 0.94f + 0.06f * appear.value
                scaleX = k; scaleY = k; alpha = appear.value
                translationY = (1f - appear.value) * 16.dp.toPx() * (if (fromTop) -1f else 1f)
                transformOrigin = TransformOrigin(originX, if (fromTop) 0f else 1f)
            }
            .clip(shape).background(MenuColors.card, shape)
            // clicks and wheel scrolls on the menu stay on the menu (never close it or adjust volume behind it)
            .consumeOverlayPointer(),
    ) {
        AnimatedContent(
            page,
            transitionSpec = {
                // into a page from the right, back out of it from the left
                val forward = targetState.depth() > initialState.depth()
                (slideInHorizontally(tween(180)) { w -> if (forward) w / 5 else -w / 5 } + fadeIn(tween(180))) togetherWith
                    (slideOutHorizontally(tween(120)) { w -> if (forward) -w / 5 else w / 5 } + fadeOut(tween(100))) using
                    SizeTransform(clip = true) { _, _ -> tween(180) }
            },
        ) { p ->
            Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).padding(vertical = 6.dp)) {
                if (p != MenuPage.Root) PageHeader(p.title, { onPage(p.parent()) }) {
                    if (p == MenuPage.Sources) {
                        // looks for the sources again from scratch (the ones found are thrown away and the video starts again from where it was)
                        HeaderAction("Reload") { onPage(null); s.reloadSources() }
                        HeaderAction("Priority") { onPage(null); s.openSourcePriority() }
                    }
                }
                when (p) {
                    MenuPage.Root -> RootPage(s, onPage)
                    MenuPage.Sources -> SourcesPage(s, onPage) { if (page == MenuPage.Sources) onSearchOpen(it) }
                    MenuPage.Chapters -> ChaptersPage(s, onPage)
                    MenuPage.Quality -> QualityPage(s)
                    MenuPage.Audio -> AudioPage(s)
                    MenuPage.Tracks -> TracksPage(s)
                    MenuPage.Subtitles -> SubtitlesPage(s, onPage)
                    MenuPage.SubtitleTiming -> SubtitleTimingPage(s) { if (page == MenuPage.SubtitleTiming) onDelayEditing(it) }
                    MenuPage.AudioDelay -> AudioDelayPage(s) { if (page == MenuPage.AudioDelay) onDelayEditing(it) }
                    MenuPage.SecondSubtitle -> SecondSubtitlePage(s)
                    MenuPage.Speed -> ChoicePage(speeds.map { speedLabel(it) }, speeds.indexOf(s.speed)) { s.changeSpeed(speeds[it]) }
                    MenuPage.Picture -> ChoicePage(Resize.entries.map { it.label }, Resize.entries.indexOf(s.resize)) { s.changeResize(Resize.entries[it]) }
                    MenuPage.Dimmer -> ChoicePage(dimLevels.map { dimLabel(it) }, dimLevels.indexOfFirst { kotlin.math.abs(it - Appearance.dimmer) < 0.01f }) { Appearance.dimmer = dimLevels[it]; Appearance.save() }
                    MenuPage.VideoEffects -> VideoEffectsPage(onPage)
                    MenuPage.VideoAdjust -> VideoAdjustPage()
                    MenuPage.Sleep -> ChoicePage(sleepMinutes.map { if (it == 0) "Off" else "$it min" }, if (SleepTimer.endsAt == 0L) 0 else -1) { SleepTimer.set(sleepMinutes[it]) }
                    MenuPage.Decoder -> DecoderPage()
                    MenuPage.VideoDecoder -> VideoDecoderPage()
                    MenuPage.Compressor -> CompressorPage()
                    MenuPage.Upscaling -> UpscalingPage()
                    MenuPage.Skip -> SkipPage()
                    MenuPage.ScreenText -> ScreenTextPage(s, onPage)
                    MenuPage.TranslateSubtitle -> TranslateSubtitlePage(s, onPage)
                    MenuPage.More -> MorePage(s, onPage)
                }
            }
        }
    }
}

private val speeds = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
private fun speedLabel(v: Float) = if (v == 1f) "Normal" else "${v.toString().removeSuffix(".0")}×"

// ---- pages ---------------------------------------------------------------------------------------

@Composable
private fun RootPage(s: PlayerSession, onPage: (MenuPage?) -> Unit) {
    // what people change while watching; everything else is one step away under More settings (Nuvio-style: few rows, nothing lost)
    Column(Modifier.verticalScrollIfNeeded()) {
        // the three things a viewer changes most, in the order of the buttons under the picture
        NavRow(Icons.Video, "Video & Audio", listOfNotNull(qualityLabel(s), s.currentAudio()?.let { a -> audioLabel(a, s.audioTracks().indexOfFirst { it.id == a.id }.coerceAtLeast(0)).substringBefore(" • ") }).joinToString(" · ").ifBlank { null }) { onPage(MenuPage.Tracks) }
        NavRow(Icons.Subtitles, "Subtitles", s.currentSubtitle()?.originalName?.trim() ?: "Off") { onPage(MenuPage.Subtitles) }
        NavRow(Icons.Link, "Sources", s.sourceName?.lineSequence()?.firstOrNull()) { onPage(MenuPage.Sources) }
        if (s.chapters.size >= 2) {
            val currentChapter = com.lagradost.desktop.player.ChapterSkip.chapterTitleAt(s.chapters, s.positionMs)
            NavRow(Icons.List, "Chapters", currentChapter) { onPage(MenuPage.Chapters) }
        }
        Divider()
        NavRow(Icons.Speed, "Playback speed", speedLabel(s.speed)) { onPage(MenuPage.Speed) }
        NavRow(Icons.Aspect, "Picture size", s.resize.label) { onPage(MenuPage.Picture) }
        NavRow(Icons.Clock, "Sleep timer", SleepTimer.label()) { onPage(MenuPage.Sleep) }
        Divider()
        NavRow(Icons.More, "More settings", null) { onPage(MenuPage.More) }
    }
}

/** The settings that are rarely changed during a video, the keyboard shortcuts and the other players */
@Composable
private fun MorePage(s: PlayerSession, onPage: (MenuPage?) -> Unit) {
    Column {
    // the settings scroll when the window is low; the two lines under them stay where they are, so they are never lost below the fold
    Column(Modifier.weight(1f, fill = false).verticalScrollIfNeeded()) {
        val upscalerStatus = com.lagradost.desktop.ui.fluent.UpscalerStatus.current(activeSessionNative = com.lagradost.desktop.player.MpvPlayer.active?.native)
        NavRow(Icons.Anime, "Video effects", com.lagradost.desktop.player.VideoEffects.summary(upscalerStatus)) { onPage(MenuPage.VideoEffects) }
        NavRow(Icons.Theme, "Dimmer", dimLabel(Appearance.dimmer)) { onPage(MenuPage.Dimmer) }
        NavRow(Icons.Video, "Hardware decoding", if (com.lagradost.desktop.platform.Graphics.hwdecAllowed) Appearance.videoDecoder.label.substringBefore(" (") else "Off (safe graphics)") { onPage(MenuPage.VideoDecoder) }
        NavRow(Icons.Volume, "Audio output", Appearance.audioDecoder.label.substringBefore(" (")) { onPage(MenuPage.Decoder) }
        NavRow(Icons.Clock, "Audio delay", if (s.audioDelayMs != 0L) "${if (s.audioDelayMs > 0) "+" else ""}${s.audioDelayMs} ms" else "Off") { onPage(MenuPage.AudioDelay) }
        ToggleRow(Icons.Volume, "Stable volume", Appearance.stableVolume) {
            Appearance.stableVolume = it
            Appearance.save()
            ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyDynamicRange() }
        }
        NavRow(Icons.Volume, "Sound", listOfNotNull(Appearance.equalizer.takeIf { it.name != "Off" }?.label, Appearance.dynamicRange.takeIf { it.name != "Off" }?.label).joinToString(" · ").ifEmpty { "Off" }) { onPage(MenuPage.Compressor) }
        NavRow(Icons.Skip, "Skip intro & credits", if (Appearance.autoSkipStamps) (if (Appearance.autoSkipDelay5s) "Auto (5s)" else "Auto") else "Manual") { onPage(MenuPage.Skip) }
        NavRow(Icons.Language, "Translate on-screen text", ScreenText.version.let { ScreenText.fromName().substringBefore(" (") + " → " + ScreenText.toName().substringBefore(" (") }) { onPage(MenuPage.ScreenText) }
    }
        Divider()
        ActionRow(Icons.Camera, "Save screenshot") { onPage(null); s.saveScreenshot() }
        ActionRow(Icons.Help, "Keyboard shortcuts") { onPage(null); Shortcuts.show() }
        // the other players are rarely needed: chips in one line (Energy only when installed) instead of three rows (the page is taller than a small window as it is)
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FText("Open in", Modifier.weight(1f), style = Fluent.type.caption, color = MenuColors.tertiary, maxLines = 1, softWrap = false)
            MenuChip("VLC", false) { onPage(null); s.openExternal(com.lagradost.desktop.player.ExternalPlayers.Target.Vlc) }
            MenuChip("mpv", false) { onPage(null); s.openExternal(com.lagradost.desktop.player.ExternalPlayers.Target.Mpv) }
            if (remember { com.lagradost.desktop.player.ExternalPlayers.energyInstalled() }) MenuChip("Energy", false) { onPage(null); s.openExternal(com.lagradost.desktop.player.ExternalPlayers.Target.Energy) }
            MenuChip("Browser", false) { onPage(null); s.openExternal(com.lagradost.desktop.player.ExternalPlayers.Target.Browser) }
        }
    }
}

internal fun qualityLabel(s: PlayerSession): String? {
    val v = s.currentVideo() ?: return s.resolution
    return tier(v.width, v.height) ?: v.label ?: s.resolution
}

/** The usual name of a picture size: a 1920×800 film is "1080p" (its width), not "800p" */
private fun tier(w: Int?, h: Int?): String? {
    if (w == null && h == null) return null
    val width = w ?: 0
    val height = h ?: 0
    return when {
        width >= 3800 || height >= 2100 -> "4K"
        width >= 2500 || height >= 1400 -> "1440p"
        width >= 1900 || height >= 1000 -> "1080p"
        width >= 1260 || height >= 700 -> "720p"
        width >= 840 || height >= 460 -> "480p"
        else -> "${height}p"
    }
}

@Composable
private fun SourcesPage(s: PlayerSession, onPage: (MenuPage?) -> Unit, onSearchOpen: (Boolean) -> Unit) {
    SourcesBrowser(
        s = s,
        showLiveStats = true,
        onCloseAfterPick = { onPage(null) },
        onSearchOpen = onSearchOpen,
    )
}

/** A small choice chip of the player menu (selected = filled) */
@Composable
private fun MenuChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.height(28.dp).clip(shape)
            .background(if (selected) Color(0x33FFFFFF) else if (hovered) Color(0x1FFFFFFF) else Color(0x10FFFFFF), shape)
            .semantics { this.selected = selected }
            .fluentClickable(source, true, shape, Role.RadioButton, onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) { FText(text, style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), color = if (selected) MenuColors.text else MenuColors.secondary, maxLines = 1, softWrap = false) }
}

@Composable
private fun QualityPage(s: PlayerSession) {
    LaunchedEffect(s.sourcesVersion) { s.refreshSourcePings(forceRefresh = false) }
    val video = remember(s.listsVersion) { s.videoTracks().sortedByDescending { it.height ?: 0 } }
    // keyed on what plays: a quality changed by the player (one step down while buffering) moves the check mark, and the old row can be picked again
    var pick by remember(s.currentVideo()?.id, video.size) { mutableStateOf(video.indexOfFirst { it.id == s.currentVideo()?.id }) }
    val smartTiers = rememberSmartQualityOptions(s)
    val currentTier = remember(s.sourcesVersion) {
        s.sources().firstOrNull { it.current }?.let { SourceMetadata.parse(it, s.titleResponse?.apiName).resolution }
    }
    Column(Modifier.verticalScrollIfNeeded()) {
        if (video.isNotEmpty()) {
            SectionLabel("Current stream")
            video.forEachIndexed { i, t ->
                CheckRow(
                    tier(t.width, t.height) ?: t.label ?: "${i + 1}",
                    i == pick,
                    detail = if (t.width != null && t.height != null) "${t.width}×${t.height}" else null,
                ) { if (i != pick) { pick = i; s.selectVideo(t) } }
            }
        }
        if (smartTiers.size > 1 || (video.isEmpty() && smartTiers.isNotEmpty())) {
            SectionLabel("Switch server quality")
            smartTiers.forEach { opt ->
                val detail = buildSmartTierDetail(opt)
                CheckRow(opt.tier.label, opt.tier == currentTier, detail = detail) {
                    s.switchToBestQuality(opt.tier)
                }
            }
            Note("Picks the fastest matching server in your preferred language.")
        } else if (video.isEmpty()) {
            Note(s.resolution?.let { "$it, the only quality of this source" } ?: "The only quality of this source")
        }
    }
}

@Composable
private fun rememberSmartQualityOptions(s: PlayerSession): List<QualityTierOption> {
    val pings = s.sourcePings
    val sources = remember(s.sourcesVersion) { s.sources() }
    val defaultExt = s.titleResponse?.apiName
    val parsed = remember(sources, defaultExt) { sources.map { SourceMetadata.parse(it, defaultExt) } }
    val preferredLang = s.preferredStreamLanguage()
    val preferredWords = remember {
        com.lagradost.desktop.net.LastSource.preferredWords
            .split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }
    val smooth = Appearance.smoothSources
    return remember(parsed, pings, preferredLang, preferredWords, smooth) {
        SourceSelector.qualityOptions(parsed, pings, preferredLang, preferredWords, smooth)
    }
}

private fun buildSmartTierDetail(opt: QualityTierOption): String = listOfNotNull(
    "${opt.count} ${if (opt.count == 1) "source" else "sources"}",
    opt.bestPingMs?.let { "$it ms" },
    if (opt.matchesPreferredLanguage) "Preferred language" else null,
).joinToString(" · ")

@Composable
private fun AudioPage(s: PlayerSession) {
    val audio = remember(s.listsVersion) { s.audioTracks() }
    var pick by remember(s.currentAudio()?.id, audio.size) { mutableStateOf(audio.indexOfFirst { it.id == s.currentAudio()?.id }) }
    if (audio.isEmpty()) { Note("No audio track"); return }
    ChoicePage(audio.mapIndexed { i, t -> audioLabel(t, i, audio) }, pick) { if (it != pick) { pick = it; s.selectAudio(audio[it]) } }
}

/** The audio tracks and the picture qualities of the video in one page: what a viewer means by "tracks" */
@Composable
private fun TracksPage(s: PlayerSession) {
    LaunchedEffect(s.sourcesVersion) { s.refreshSourcePings(forceRefresh = false) }
    val audio = remember(s.listsVersion) { s.audioTracks() }
    var audioPick by remember(s.currentAudio()?.id, audio.size) { mutableStateOf(audio.indexOfFirst { it.id == s.currentAudio()?.id }) }
    val video = remember(s.listsVersion) { s.videoTracks().sortedByDescending { it.height ?: 0 } }
    var videoPick by remember(s.currentVideo()?.id, video.size) { mutableStateOf(video.indexOfFirst { it.id == s.currentVideo()?.id }) }
    val smartTiers = rememberSmartQualityOptions(s)
    val currentTier = remember(s.sourcesVersion) {
        s.sources().firstOrNull { it.current }?.let { SourceMetadata.parse(it, s.titleResponse?.apiName).resolution }
    }
    Column(Modifier.verticalScrollIfNeeded()) {
        SectionLabel("Video")
        if (video.isEmpty() && smartTiers.isEmpty()) Note(s.resolution?.let { "$it, the only quality of this source" } ?: "The only quality of this source")
        video.forEachIndexed { i, t ->
            CheckRow(tier(t.width, t.height) ?: t.label ?: "${i + 1}", i == videoPick, detail = if (t.width != null && t.height != null) "${t.width}×${t.height}" else null) { if (i != videoPick) { videoPick = i; s.selectVideo(t) } }
        }
        if (smartTiers.size > 1 || (video.isEmpty() && smartTiers.isNotEmpty())) {
            SectionLabel("Switch server quality")
            smartTiers.forEach { opt ->
                CheckRow(opt.tier.label, opt.tier == currentTier, detail = buildSmartTierDetail(opt)) {
                    s.switchToBestQuality(opt.tier)
                }
            }
        }
        SectionLabel("Audio")
        if (audio.isEmpty()) Note("No audio track")
        audio.forEachIndexed { i, t -> CheckRow(audioLabel(t, i, audio), i == audioPick) { if (i != audioPick) { audioPick = i; s.selectAudio(t) } } }
    }
}

@Composable
private fun SectionLabel(text: String) {
    FText(com.lagradost.desktop.i18n.Tr.upper(text), Modifier.padding(start = 16.dp, top = 10.dp, bottom = 2.dp), style = Fluent.type.caption.copy(letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold), color = MenuColors.tertiary, maxLines = 1)
}

@Composable
private fun DecoderPage() {
    var pick by remember { mutableStateOf(Appearance.audioDecoder) }
    Column {
        AudioDecoder.entries.forEach { d ->
            CheckRow(d.label, d == pick, detail = d.detail) {
                if (d != pick) {
                    pick = d
                    Appearance.audioDecoder = d
                    Appearance.save()
                    ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyAudioDecoder() }
                }
            }
        }
    }
}

/** The compressor (CloudStream's new "Dynamic Range Compressor"): loud scenes down, speech up. A click applies at once to the playing video */
@Composable
private fun CompressorPage() {
    var pick by remember { mutableStateOf(Appearance.dynamicRange) }
    var eq by remember { mutableStateOf(Appearance.equalizer) }
    Column(Modifier.verticalScrollIfNeeded()) {
        SectionLabel("Equalizer")
        com.lagradost.desktop.ui.fluent.Equalizer.entries.forEach { e ->
            CheckRow(e.label, e == eq, detail = e.detail) {
                if (e != eq) {
                    eq = e
                    Appearance.equalizer = e
                    Appearance.save()
                    ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyDynamicRange() }
                }
            }
        }
        SectionLabel("Dynamic range")
        com.lagradost.desktop.ui.fluent.DynamicRange.entries.forEach { d ->
            CheckRow(d.label, d == pick, detail = if (d == com.lagradost.desktop.ui.fluent.DynamicRange.Off) d.detail else d.detail + "  ${d.thresholdDb} dB, +${d.makeupDb} dB") {
                if (d != pick) {
                    pick = d
                    Appearance.dynamicRange = d
                    Appearance.save()
                    ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyDynamicRange() }
                }
            }
        }
        Note("Helps when action scenes are loud and the voices are quiet. Does not apply to the Hardware audio output (the sound is passed on as it is).")
    }
}

/** Soft-amber caution banner inside the dark player menu */
@Composable
private fun MenuCautionBanner(text: String) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .background(Fluent.colors.caution.copy(alpha = 0.14f), shape)
            .border(1.dp, Fluent.colors.caution.copy(alpha = 0.30f), shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(Icons.Warning, Modifier.padding(top = 1.dp), size = 14.dp, tint = Fluent.colors.caution)
        FText(text, style = Fluent.type.caption, color = Fluent.colors.caution)
    }
}

/** Full-width secondary action button inside the dark player menu */
@Composable
private fun MenuActionButton(text: String, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .height(34.dp)
            .clip(shape)
            .background(if (hovered) Color(0x30FFFFFF) else Color(0x1CFFFFFF), shape)
            .border(1.dp, MenuColors.border, shape)
            .fluentClickable(source, true, shape, Role.Button, onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        FText(text, style = Fluent.type.bodyStrong, color = MenuColors.text, maxLines = 1, softWrap = false)
    }
}

/** How the picture is enlarged: mpv's own filters, FSR, or Anime4K's neural filters (modes A, B, C). A click applies at once on the native GPU player */
@Composable
internal fun UpscalingPage(activeSessionNative: Boolean? = com.lagradost.desktop.player.MpvPlayer.active?.native) {
    val pick = Appearance.upscaler
    val status = com.lagradost.desktop.ui.fluent.UpscalerStatus.current(activeSessionNative = activeSessionNative)
    val lowEnd = Appearance.light
    Column(Modifier.verticalScrollIfNeeded()) {
        when (status.state) {
            com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.UnsupportedPlatform -> {
                MenuCautionBanner("GPU upscaling is only available on Windows.")
                Divider()
            }
            com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.BlockedBySafeGraphics -> {
                MenuCautionBanner("Safe graphics mode is active: GPU upscaling is disabled for this run. Your choice will apply after you switch back to a hardware renderer (Settings > General > Performance) and restart.")
                Divider()
            }
            com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.BlockedByNativeFailure -> {
                MenuCautionBanner("Native GPU player failed for this run, so GPU upscaling is paused until restart. Your choice is saved for future runs.")
                Divider()
            }
            com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.InactiveNativePlayerOff -> {
                MenuCautionBanner("Native GPU player is off. ${status.shortModeLabel} is saved, but will not run until you enable it.")
                MenuActionButton("Enable Native GPU player") {
                    if (com.lagradost.desktop.DesktopPlatform.isWindows &&
                        com.lagradost.desktop.platform.Graphics.gpuVideoAllowed &&
                        !NativeVideo.broken
                    ) {
                        Appearance.nativePlayer = true
                        Appearance.save()
                    }
                }
                Divider()
            }
            com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.PendingNextVideo -> {
                Note("This video is using the standard player. ${status.shortModeLabel} is saved and will start on the next video.")
            }
            com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.Off -> {
                if (activeSessionNative == false) {
                    val offNote = if (status.nativePlayerPref) {
                        "This video is using the standard player. Picking a mode will start upscaling on the next video."
                    } else {
                        "This video is using the standard player and the native GPU player is off. Pick a mode to save it, then enable the native GPU player."
                    }
                    Note(offNote)
                }
            }
            com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.Active -> Unit
        }
        Upscaler.entries.forEach { mode ->
            val heavy = mode.isHeavyOnLowEnd(lowEnd)
            CheckRow(
                mode.label,
                mode == pick,
                detail = mode.detail,
                badge = if (heavy) "Heavy" else null,
                badgeTooltip = if (heavy) "Heavy GPU load while Low-end PC mode is active; may drop frames." else null,
            ) {
                if (mode != pick) {
                    Appearance.upscaler = mode
                    Appearance.save()
                    if (status.canApplyLive) ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyUpscaler() }
                }
            }
        }
        Note("Needs the native GPU player (Settings > Player > Advanced player settings). Anime4K by bloc97, FSR and CAS by AMD, ported by agyild (MIT).")
    }
}

@Composable
private fun ScreenTextPage(s: PlayerSession, onPage: (MenuPage?) -> Unit) {
    ScreenText.version // a new choice: draw again
    val listState = rememberLazyListState()
    LazyColumn(Modifier.fillMaxWidth().scrollIndicator(listState), state = listState) {
        item { ActionRow(Icons.Language, if (ScreenText.state is ScreenText.State.Idle) "Translate this picture now" else "Put the translation away") { onPage(null); s.toggleScreenText() } }
        item { Note("Translates writing in the picture (signs, titles, game text) and shows it over the video. Press T. Playing or seeking hides it.") }
        item { SectionLabel("The writing is in") }
        items(ScreenText.sources, key = { (_, tag) -> "src:$tag" }) { (name, tag) -> CheckRow(name, ScreenText.from() == tag) { ScreenText.setFrom(tag) } }
        item { SectionLabel("Translate it into") }
        items(ScreenText.targets, key = { (_, code) -> "dst:$code" }) { (name, code) -> CheckRow(name, ScreenText.to() == code) { ScreenText.setTo(code) } }
    }
}

/** The subtitle that shows now, into the language picked here (the last one picked comes first) */
@Composable
private fun TranslateSubtitlePage(s: PlayerSession, onPage: (MenuPage?) -> Unit) {
    val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)
    val last = prefs.getString("subtitle_translate_to", null)
    val langs = remember(last) { ScreenText.targets.sortedBy { if (it.second == last) 0 else 1 } }
    val listState = rememberLazyListState()
    LazyColumn(Modifier.fillMaxWidth().scrollIndicator(listState), state = listState) {
        item { Note(s.currentSubtitle()?.let { "Translates \"${it.originalName.trim().lineSequence().first()}\" and shows it instead. Every line keeps its timing." } ?: "Choose a subtitle first, then translate it.") }
        items(langs, key = { (_, code) -> "tr:$code" }) { (name, code) ->
            CheckRow(name, code == last) {
                prefs.edit().putString("subtitle_translate_to", code).apply()
                onPage(null)
                s.translateSubtitle(code, name)
            }
        }
    }
}

@Composable
private fun SkipPage() {
    var autoSkip by remember { mutableStateOf(Appearance.autoSkipStamps) }
    var delay5s by remember { mutableStateOf(Appearance.autoSkipDelay5s) }
    Column {
        CheckRow("Auto-skip", autoSkip, detail = "Automatically skip openings, recaps and credits") {
            autoSkip = !autoSkip
            Appearance.autoSkipStamps = autoSkip
            Appearance.save()
        }
        CheckRow("5-second toggle to skip", delay5s, detail = "Show a 5s countdown timer before auto-skipping") {
            delay5s = !delay5s
            Appearance.autoSkipDelay5s = delay5s
            Appearance.save()
        }
    }
}

private fun originLabel(sub: SubtitleData): String = when (sub.origin) {
    SubtitleOrigin.URL -> if (com.lagradost.desktop.torrent.TorrentEngine.isOwnAddress(sub.url)) "In the torrent" else runCatching { java.net.URI(sub.url.trim()).host?.removePrefix("www.") }.getOrNull()?.let { "Online · $it" } ?: "Online"
    SubtitleOrigin.DOWNLOADED_FILE -> "Downloaded"
    SubtitleOrigin.EMBEDDED_IN_VIDEO -> "In the video"
}

/** Subtitles grouped by name like Android (a name with several files opens to list them), then what can be done with them */
@Composable
private fun SubtitlesPage(s: PlayerSession, onPage: (MenuPage?) -> Unit) {
    var pickState by remember { mutableStateOf(s.currentSubtitle()) }
    LaunchedEffect(Unit) { s.subtitleMenuOpened() }
    var groupOpen by remember { mutableStateOf(pickState?.originalName) }
    var showOtherLanguages by remember { mutableStateOf(false) }
    val groups = remember(s.listsVersion) {
        s.subtitles().groupBy { it.originalName }.entries.map { (name, list) ->
            val sorted = list.sortedBy { it.nameSuffix.toIntOrNull() ?: 0 }
            name to com.lagradost.desktop.ui.fluent.withUniqueKeys(sorted) { sub -> "o:$name:${sub.getId()}" }
        }
    }
    val uiLang = java.util.Locale.getDefault().language.ifBlank { "en" }
    val preferredTags = remember(uiLang) {
        listOfNotNull(
            com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.getAutoSelectLanguageTagIETF(),
            uiLang,
            "en",
        ).distinct()
    }
    val partitioned = remember(groups, pickState?.originalName, preferredTags) {
        com.lagradost.desktop.player.SubtitleGrouping.partition(
            groups = groups,
            selectedGroupName = pickState?.originalName,
            preferredLangTags = preferredTags,
        )
    }
    // what the check of each online file found ("Fits this video", "Maybe another cut" ...), next to where it comes from
    val fit = remember(s.listsVersion) { s.subtitleFitNotes() }
    fun detailOf(sub: SubtitleData) = listOfNotNull(originLabel(sub), fit[sub.getId()]).joinToString(" · ")
    fun pick(sub: SubtitleData?) { pickState = sub; s.selectSubtitle(sub) }
    fun LazyListScope.emitGroups(items: List<Pair<String, List<Pair<String, SubtitleData>>>>) {
        for ((name, list) in items) {
            val inGroup = pickState?.originalName == name
            item(key = "g:$name") {
                CheckRow(name.trim(), inGroup, detail = if (list.size > 1) "${list.size} files" + list.count { fit[it.second.getId()] == "Fits this video" }.let { ok -> if (ok == 0) "" else " · $ok fit${if (ok == 1) "s" else ""} this video" } else detailOf(list.first().second), trailing = if (list.size > 1) (if (groupOpen == name) Icons.ChevronUp else Icons.ChevronDown) else null) {
                    groupOpen = if (groupOpen == name && inGroup) null else name
                    if (!inGroup) pick(list.first().second)
                }
            }
            if (list.size > 1 && groupOpen == name) {
                itemsIndexed(list, key = { _, (k, _) -> k }) { i, (_, sub) ->
                    CheckRow(sub.nameSuffix.trim().ifBlank { "File ${i + 1}" }, pickState == sub, detail = detailOf(sub), indent = 24.dp) { if (pickState != sub) pick(sub) }
                }
            }
        }
    }
    // the options come first: with a long list of files they were far below it and had to be scrolled to
    val state = rememberLazyListState()
    LazyColumn(Modifier.fillMaxWidth().scrollIndicator(state), state = state) {
        item { NavRow(Icons.Clock, "Timing, size, and position", if (s.subtitleDelayMs != 0L) "${s.subtitleDelayMs} ms" else null) { onPage(MenuPage.SubtitleTiming) } }
        item { NavRow(Icons.Subtitles, "Second subtitle", s.secondarySubtitle()?.originalName?.trim() ?: "Off") { onPage(MenuPage.SecondSubtitle) } }
        item { ActionRow(Icons.Font, "Style…") { onPage(null); openSubtitleStyleDialog(s) } }
        item { NavRow(Icons.Code, "Encoding",com.lagradost.desktop.player.SubtitleEncoding.label()) { onPage(null); com.lagradost.desktop.ui.showSubtitleEncodingDialog() } }
        item { ActionRow(Icons.Folder, "Add a subtitle file…") { onPage(null); s.pickSubtitleFile() } }
        item { ActionRow(Icons.Search, "Search online…") { onPage(null); openSubtitleSearch(s) } }
        item { ActionRow(Icons.Download, "Add the first online result") { onPage(null); s.addFirstOnlineSubtitle() } }
        item { NavRow(Icons.Language, "Translate…", null) { onPage(MenuPage.TranslateSubtitle) } }
        item { Divider() }
        // the player's own choice counts too: a subtitle picked by itself (the online ones found when this page opened) or with S while the page
        // was open left the row's memory at Off, and a click on Off did nothing
        item { CheckRow("Off", pickState == null) { if (pickState != null || s.currentSubtitle() != null) { groupOpen = null; pick(null) } } }
        emitGroups(partitioned.primary)
        if (partitioned.other.isNotEmpty()) {
            item(key = "other-langs-toggle") {
                CheckRow(
                    "Other languages (${partitioned.other.size})",
                    selected = false,
                    trailing = if (showOtherLanguages) Icons.ChevronUp else Icons.ChevronDown,
                ) { showOtherLanguages = !showOtherLanguages }
            }
            if (showOtherLanguages) {
                emitGroups(partitioned.other)
            }
        }
    }
}

private val subtitleAlignmentRows: List<List<Pair<Int, String>>> = listOf(
    listOf(
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_TOP_LEFT to "Top left",
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_TOP_CENTER to "Top center",
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_TOP_RIGHT to "Top right",
    ),
    listOf(
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_MIDDLE_LEFT to "Middle left",
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_MIDDLE_CENTER to "Middle center",
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_MIDDLE_RIGHT to "Middle right",
    ),
    listOf(
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_BOTTOM_LEFT to "Bottom left",
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_BOTTOM_CENTER to "Bottom center",
        com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_BOTTOM_RIGHT to "Bottom right",
    ),
)

internal fun subtitleAlignmentLabel(alignment: Int?): String = when (alignment) {
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_BOTTOM_LEFT -> "Bottom left"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_BOTTOM_CENTER -> "Bottom center"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_BOTTOM_RIGHT -> "Bottom right"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_MIDDLE_LEFT -> "Middle left"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_MIDDLE_CENTER -> "Middle center"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_MIDDLE_RIGHT -> "Middle right"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_TOP_LEFT -> "Top left"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_TOP_CENTER -> "Top center"
    com.lagradost.cloudstream3.ui.player.CustomDecoder.SSA_ALIGNMENT_TOP_RIGHT -> "Top right"
    else -> "Automatic"
}

/** Delay (steps of 100 ms), automatic sync, saved size, alignment and elevation, applied live while they change */
@Composable
internal fun SubtitleTimingPage(s: PlayerSession, onDelayEditing: (Boolean) -> Unit) {
    val style = com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.subtitleStyleState.value
    val size = style.fixedTextSize ?: com.lagradost.cloudstream3.ui.subtitles.DEFAULT_SUBTITLE_SIZE
    val alignment = style.alignment
    val elevation = style.elevation
    Column(Modifier.verticalScrollIfNeeded().padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column {
            FText("Delay", color = MenuColors.text)
            FText("Later: the text comes after the voice", style = Fluent.type.caption, color = MenuColors.tertiary)
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                StepButton("−") { s.setSubtitleDelay(s.subtitleDelayMs - 100) }
                DelayValue(s, s.subtitleDelayMs, Modifier.weight(1f), onDelayEditing) { s.setSubtitleDelay(it) }
                StepButton("+") { s.setSubtitleDelay(s.subtitleDelayMs + 100) }
            }
        }
        // automatic timing: matches the subtitle file to the voices, read ahead in the background (SubtitleSync)
        Column {
            FText("Automatic sync (experimental)", color = MenuColors.text)
            FText("Matches the lines to the voices. Reads a little of the video ahead.", style = Fluent.type.caption, color = MenuColors.tertiary)
            val sync = SubtitleSync.state
            Box(Modifier.padding(top = 8.dp)) {
                if (sync is SubtitleSync.State.Reading) StepButton("Stop syncing", wide = true) { SubtitleSync.cancel() }
                else StepButton("Sync now", wide = true) { SubtitleSync.start(s) }
            }
            SubtitleSync.label()?.let { FText(it, Modifier.padding(top = 4.dp), style = Fluent.type.caption, color = MenuColors.secondary) }
            // the same switch as Settings > Player > Subtitles > Auto subtitle sync
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                FText("Sync every video", Modifier.weight(1f), color = MenuColors.text)
                com.lagradost.desktop.ui.fluent.ToggleSwitch(SubtitleSync.automatic, { SubtitleSync.automatic = it })
            }
        }
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FText("Size", Modifier.weight(1f), color = MenuColors.text)
                FText("${Math.round(size)}", style = Fluent.type.bodyStrong.copy(fontFeatureSettings = "tnum"), color = MenuColors.secondary)
            }
            Slider(value = size, onValueChange = { s.changeSubtitleSize(it) }, valueRange = 5f..60f, modifier = Modifier.fillMaxWidth())
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FText("Position", color = MenuColors.text)
                AlignmentAutoPill(selected = alignment == null) { s.changeSubtitleAlignment(null) }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    FText(subtitleAlignmentLabel(alignment), style = Fluent.type.caption, color = MenuColors.secondary, maxLines = 1)
                }
            }
            val gridCardShape = RoundedCornerShape(10.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(gridCardShape)
                    .background(Color(0x0FFFFFFF), gridCardShape)
                    .border(1.dp, MenuColors.border, gridCardShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                FText("Alignment", style = Fluent.type.caption, color = MenuColors.secondary)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (row in subtitleAlignmentRows) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for ((code, label) in row) {
                                AlignmentGridCell(label = label, selected = alignment == code) {
                                    s.changeSubtitleAlignment(code)
                                }
                            }
                        }
                    }
                }
            }
        }
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FText("Elevation", Modifier.weight(1f), color = MenuColors.text)
                FText("$elevation", style = Fluent.type.bodyStrong.copy(fontFeatureSettings = "tnum"), color = MenuColors.secondary)
            }
            Slider(
                value = elevation.toFloat(),
                onValueChange = { s.changeSubtitleElevation(Math.round(it)) },
                valueRange = 0f..400f,
                steps = 10f,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                FText("Hide sound descriptions (SDH)", color = MenuColors.text, maxLines = 2)
                FText("Hides brackets like [music] and (laughs)", style = Fluent.type.caption, color = MenuColors.tertiary, maxLines = 2)
            }
            com.lagradost.desktop.ui.fluent.ToggleSwitch(style.removeCaptions, { s.setSubtitleRemoveCaptions(it) })
        }
        if (!Appearance.subtitleUniversal) {
            com.lagradost.desktop.ui.screens.settings.SubtitleAssOverrideNotice(
                onSwitchToUniversal = { com.lagradost.desktop.ui.screens.settings.enableUniversalSubtitleMode() },
                darkSurface = true,
            )
        }
        FText("Saved for all videos", style = Fluent.type.caption, color = MenuColors.tertiary)
        val changed = s.subtitleDelayMs != 0L ||
            size != com.lagradost.cloudstream3.ui.subtitles.DEFAULT_SUBTITLE_SIZE ||
            alignment != null ||
            elevation != com.lagradost.cloudstream3.ui.subtitles.DEF_SUBS_ELEVATION ||
            style.removeCaptions
        if (changed) Box(Modifier.padding(top = 2.dp)) {
            StepButton("Reset", wide = true, fillWidth = true) {
                s.setSubtitleDelay(0)
                s.changeSubtitleSize(com.lagradost.cloudstream3.ui.subtitles.DEFAULT_SUBTITLE_SIZE)
                s.changeSubtitleAlignment(null)
                s.changeSubtitleElevation(com.lagradost.cloudstream3.ui.subtitles.DEF_SUBS_ELEVATION)
                if (style.removeCaptions) s.setSubtitleRemoveCaptions(false)
            }
        }
    }
}

@Composable
private fun AlignmentAutoPill(selected: Boolean, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = CircleShape
    val bg = when {
        selected -> Fluent.colors.accent
        hovered -> Color(0x33FFFFFF)
        else -> Color(0x1AFFFFFF)
    }
    val fg = if (selected) Fluent.colors.onAccent else MenuColors.secondary
    Box(
        Modifier
            .clip(shape)
            .background(bg, shape)
            .border(1.dp, if (selected) Fluent.colors.accent else MenuColors.border, shape)
            .semantics { this.selected = selected; contentDescription = "Automatic alignment" }
            .fluentClickable(source, true, shape, Role.RadioButton, onClick)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        FText("Auto", style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), color = fg, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun AlignmentGridCell(label: String, selected: Boolean, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(4.dp)
    val bg = when {
        selected -> Fluent.colors.accent
        hovered -> Color(0x33FFFFFF)
        else -> Color(0x1FFFFFFF)
    }
    val borderColor = if (selected) Fluent.colors.accent else MenuColors.border
    Box(
        Modifier
            .size(width = 26.dp, height = 20.dp)
            .clip(shape)
            .background(bg, shape)
            .border(1.dp, borderColor, shape)
            .semantics { this.selected = selected; contentDescription = label }
            .fluentClickable(source, true, shape, Role.RadioButton, onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(Fluent.colors.onAccent, CircleShape))
        }
    }
}

/** A single-choice list that opens at the current item */
@Composable
private fun ChoicePage(labels: List<String>, selected: Int, details: List<String?>? = null, onPick: (Int) -> Unit) {
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (selected - 2).coerceAtLeast(0))
    LazyColumn(Modifier.fillMaxWidth().scrollIndicator(state), state = state) {
        itemsIndexed(labels, key = { i, label -> "$i:$label" }) { i, label -> CheckRow(label, i == selected, detail = details?.getOrNull(i)) { onPick(i) } }
    }
}

// ---- rows ----------------------------------------------------------------------------------------

@Composable
private fun rowModifier(onClick: () -> Unit, role: Role = Role.Button, selected: Boolean = false): Modifier {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(10.dp)
    // the chosen row has a soft fill of its own, so the choice reads at a glance (the check mark alone was easy to miss in a long list)
    return Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 0.5.dp).clip(shape)
        .background(if (hovered) MenuColors.hover else if (selected) MenuColors.selected else Color.Transparent, shape)
        .semantics { if (role == Role.RadioButton) this.selected = selected }
        .fluentClickable(source, true, shape, role, onClick)
}

/** A setting of the root page: icon, name, current value and an arrow to its page */
@Composable
private fun NavRow(glyph: String, label: String, value: String?, onClick: () -> Unit) {
    Row(rowModifier(onClick).heightIn(min = ROW_HEIGHT).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(glyph, size = 16.dp, tint = MenuColors.secondary)
        FText(label, Modifier.padding(start = 14.dp, end = 12.dp), color = MenuColors.text, maxLines = 1, softWrap = false)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            // the label has the room it needs; a value that does not fit the rest ("Japanese → English" beside a long translation of "Translate on-screen text") goes on a second line
            if (value != null) FText(value, color = MenuColors.secondary, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.End)
        }
        Icon(Icons.ChevronRightSmall, Modifier.padding(start = 8.dp), size = 10.dp, tint = MenuColors.tertiary)
    }
}

/** A setting of the root page that is on or off: icon, name and a switch (the whole row is the click target) */
@Composable
private fun ToggleRow(glyph: String, label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(rowModifier({ onChange(!on) }, Role.Switch).semantics { toggleableState = ToggleableState(on) }.heightIn(min = ROW_HEIGHT).padding(start = 10.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(glyph, size = 16.dp, tint = MenuColors.secondary)
        FText(label, Modifier.padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 6.dp).weight(1f), color = MenuColors.text, maxLines = 2)
        com.lagradost.desktop.ui.fluent.ToggleSwitch(on, { onChange(!on) })
    }
}

/** A row of a choice list: a check mark on the chosen one */
@Composable
private fun CheckRow(
    text: String,
    selected: Boolean,
    detail: String? = null,
    indent: Dp = 0.dp,
    trailing: String? = null,
    badge: String? = null,
    badgeTooltip: String? = null,
    translate: Boolean = true,
    more: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(rowModifier(onClick, Role.RadioButton, selected).heightIn(min = ROW_HEIGHT).padding(start = 10.dp + indent, end = 10.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(30.dp)) { if (selected) Icon(Icons.Check, size = 14.dp, tint = Fluent.colors.accent) }
        Column(Modifier.weight(1f)) {
            FText(text, style = if (selected) Fluent.type.bodyStrong else Fluent.type.body, color = if (selected) MenuColors.text else MenuColors.secondary, maxLines = 2, translate = translate)
            // three lines: the translated descriptions of the upscaling modes are longer than the English ones and ended in the middle of a sentence
            if (detail != null) FText(detail, style = Fluent.type.caption, color = MenuColors.tertiary, maxLines = 3, translate = translate)
        }
        if (badge != null) {
            val pill = @Composable {
                Box(
                    Modifier.padding(start = 8.dp)
                        .background(Fluent.colors.caution.copy(alpha = 0.14f), RoundedCornerShape(50))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    FText(badge, style = Fluent.type.caption, color = Fluent.colors.caution, maxLines = 1, softWrap = false)
                }
            }
            if (badgeTooltip != null) com.lagradost.desktop.ui.fluent.Tooltip(badgeTooltip) { pill() } else pill()
        }
        more?.invoke()
        if (trailing != null) Icon(trailing, Modifier.padding(start = 8.dp), size = 10.dp, tint = MenuColors.tertiary)
    }
}

/** Something to do (not a setting): icon and name */
@Composable
private fun ActionRow(glyph: String, text: String, onClick: () -> Unit) {
    Row(rowModifier(onClick).height(ROW_HEIGHT).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(glyph, size = 16.dp, tint = MenuColors.secondary)
        FText(text, Modifier.padding(start = 14.dp), color = MenuColors.secondary, maxLines = 1, softWrap = false)
    }
}

/** Back arrow and the page's name; [trailing] at the right */
@Composable
private fun PageHeader(title: String, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(rowModifier(onBack).weight(1f).height(ROW_HEIGHT).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.ChevronLeftSmall, size = 10.dp, tint = MenuColors.secondary)
            FText(title, Modifier.padding(start = 14.dp), style = Fluent.type.bodyStrong, color = MenuColors.text, maxLines = 1, softWrap = false)
        }
        trailing()
    }
    Divider()
}

@Composable
private fun HeaderAction(text: String, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier.height(30.dp).clip(shape).background(if (hovered) MenuColors.hover else Color.Transparent, shape)
            .fluentClickable(source, true, shape, Role.Button, onClick).padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) { FText(text, style = Fluent.type.caption.copy(fontWeight = FontWeight.SemiBold), color = MenuColors.secondary, maxLines = 1, softWrap = false) }
}

/** Audio delay (steps of 50 ms, or typed): for a sound that is ahead of or behind the picture (Bluetooth headphones, a badly made file) */
@Composable
private fun AudioDelayPage(s: PlayerSession, onDelayEditing: (Boolean) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column {
            FText("Delay", color = MenuColors.text)
            FText("Later: the sound comes after the picture", style = Fluent.type.caption, color = MenuColors.tertiary)
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                StepButton("−") { s.setAudioDelay(s.audioDelayMs - 50) }
                DelayValue(s, s.audioDelayMs, Modifier.weight(1f), onDelayEditing) { s.setAudioDelay(it) }
                StepButton("+") { s.setAudioDelay(s.audioDelayMs + 50) }
            }
            FText("Click the number to type it", Modifier.padding(top = 4.dp), style = Fluent.type.caption, color = MenuColors.tertiary)
        }
        if (s.audioDelayMs != 0L) Box { StepButton("Reset", wide = true) { s.setAudioDelay(0) } }
    }
}

@Composable
private fun ChaptersPage(s: PlayerSession, onPage: (MenuPage?) -> Unit) {
    val list = s.chapters
    val activeIdx = com.lagradost.desktop.player.ChapterSkip.chapterIndexAt(list, s.positionMs)
    if (list.isEmpty()) {
        Note("This video has no embedded chapters.")
        return
    }
    Column(Modifier.verticalScrollIfNeeded()) {
        list.forEachIndexed { idx, ch ->
            CheckRow(
                com.lagradost.desktop.player.ChapterSkip.displayTitle(idx, ch),
                idx == activeIdx,
                detail = fmt(ch.startMs),
                translate = false,
            ) {
                s.jumpToChapter(idx)
                onPage(null)
            }
        }
    }
}

@Composable
private fun VideoEffectsPage(onPage: (MenuPage?) -> Unit) {
    var compareOriginal by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            if (compareOriginal) {
                com.lagradost.desktop.player.MpvPlayer.active?.setVideoEffectsCompareOriginal(false)
            }
        }
    }
    val upscalerStatus = com.lagradost.desktop.ui.fluent.UpscalerStatus.current(
        activeSessionNative = com.lagradost.desktop.player.MpvPlayer.active?.native,
    )
    val activePreset = com.lagradost.desktop.player.VideoEffects.matchingPreset()
    val hasEffects = Appearance.hasVideoAdjust ||
        (upscalerStatus.state == com.lagradost.desktop.ui.fluent.UpscalerEffectiveState.Active &&
            upscalerStatus.effectiveMode != Upscaler.Off)
    fun applyLive() {
        if (compareOriginal) {
            compareOriginal = false
            com.lagradost.desktop.player.MpvPlayer.active?.setVideoEffectsCompareOriginal(false)
        } else {
            com.lagradost.desktop.player.MpvPlayer.active?.applyVideoAdjust()
        }
    }
    fun persist() {
        Appearance.save()
        applyLive()
    }
    Column(Modifier.verticalScrollIfNeeded()) {
        NavRow(Icons.Anime, "Upscaling", upscalerStatus.playerMenuSummary()) { onPage(MenuPage.Upscaling) }
        if (hasEffects) {
            ToggleRow(Icons.Personalize, "Compare original", compareOriginal) {
                compareOriginal = it
                com.lagradost.desktop.player.MpvPlayer.active?.setVideoEffectsCompareOriginal(it)
            }
        }
        Divider()
        SectionLabel("Look presets")
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            com.lagradost.desktop.player.VideoLookPreset.entries.forEach { preset ->
                MenuChip(preset.label, preset == activePreset) {
                    if (compareOriginal) {
                        compareOriginal = false
                        com.lagradost.desktop.player.MpvPlayer.active?.setVideoEffectsCompareOriginal(false)
                    }
                    com.lagradost.desktop.player.VideoEffects.applyPreset(preset)
                }
            }
        }
        SectionLabel("Picture dials")
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            VideoAdjustSlider("Brightness", Appearance.videoBrightness, { Appearance.videoBrightness = it; applyLive() }, ::persist)
            VideoAdjustSlider("Contrast", Appearance.videoContrast, { Appearance.videoContrast = it; applyLive() }, ::persist)
            VideoAdjustSlider("Saturation", Appearance.videoSaturation, { Appearance.videoSaturation = it; applyLive() }, ::persist)
            VideoAdjustSlider("Gamma", Appearance.videoGamma, { Appearance.videoGamma = it; applyLive() }, ::persist)
            if (Appearance.hasVideoAdjust) {
                StepButton("Reset", wide = true, fillWidth = true) {
                    compareOriginal = false
                    com.lagradost.desktop.player.VideoEffects.applyPreset(com.lagradost.desktop.player.VideoLookPreset.Default)
                }
            }
        }
    }
}

@Composable
private fun VideoAdjustPage() {
    fun applyLive() {
        com.lagradost.desktop.player.MpvPlayer.active?.applyVideoAdjust()
    }
    fun persist() {
        Appearance.save()
        applyLive()
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        VideoAdjustSlider("Brightness", Appearance.videoBrightness, { Appearance.videoBrightness = it; applyLive() }, ::persist)
        VideoAdjustSlider("Contrast", Appearance.videoContrast, { Appearance.videoContrast = it; applyLive() }, ::persist)
        VideoAdjustSlider("Saturation", Appearance.videoSaturation, { Appearance.videoSaturation = it; applyLive() }, ::persist)
        VideoAdjustSlider("Gamma", Appearance.videoGamma, { Appearance.videoGamma = it; applyLive() }, ::persist)
        if (Appearance.hasVideoAdjust) {
            StepButton("Reset", wide = true) {
                Appearance.videoBrightness = 0
                Appearance.videoContrast = 0
                Appearance.videoSaturation = 0
                Appearance.videoGamma = 0
                persist()
            }
        }
    }
}

@Composable
private fun VideoAdjustSlider(label: String, value: Int, onChange: (Int) -> Unit, onFinished: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            FText(label, color = MenuColors.text)
            FText(
                if (value > 0) "+$value" else value.toString(),
                style = Fluent.type.caption.copy(fontFeatureSettings = "tnum"),
                color = MenuColors.secondary,
                translate = false,
            )
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(kotlin.math.round(it).toInt().coerceIn(-50, 50)) },
            valueRange = -50f..50f,
            steps = 1f,
            onValueChangeFinished = onFinished,
        )
    }
}

/** "1500", "-250 ms", "1.5 s", "-0,4s" -> milliseconds (limited to 10 minutes either way); null when it is not a number */
internal fun parseDelay(text: String): Long? {
    val t = text.trim().lowercase().replace(',', '.').replace(" ", "")
    val seconds = t.endsWith("s") && !t.endsWith("ms")
    val number = t.removeSuffix("ms").removeSuffix("s").removePrefix("+").toDoubleOrNull() ?: return null
    return Math.round(if (seconds) number * 1000 else number).coerceIn(-600_000L, 600_000L)
}

/** The delay as text; a click turns it into a box to type a value in (Enter keeps it, Esc leaves it) */
@Composable
private fun DelayValue(s: PlayerSession, ms: Long, modifier: Modifier, onEditingChange: (Boolean) -> Unit, onSet: (Long) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    val shown = "${if (ms > 0) "+" else ""}$ms ms"
    if (!editing) {
        val source = rememberInteraction()
        val hovered by source.collectIsHoveredAsState()
        val shape = RoundedCornerShape(8.dp)
        Box(
            modifier.padding(horizontal = 8.dp).height(34.dp).clip(shape).background(if (hovered) Color(0x1FFFFFFF) else Color.Transparent, shape)
                .fluentClickable(source, true, shape, Role.Button) {
                    // tell the player before TextBox composes and requests focus so the native overlay window is already focusable
                    onEditingChange(true)
                    editing = true
                },
            contentAlignment = Alignment.Center,
        ) { FText(shown, style = Fluent.type.bodyStrong.copy(fontFeatureSettings = "tnum"), color = MenuColors.text, maxLines = 1) }
        return
    }
    var text by remember { mutableStateOf(ms.toString()) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    var hadFocus by remember { mutableStateOf(false) }
    var closed by remember { mutableStateOf(false) }
    fun close(keep: Boolean) {
        if (closed) return
        closed = true
        if (keep) parseDelay(text)?.let(onSet)
        editing = false
        s.typing = false
        onEditingChange(false)
    }
    LaunchedEffect(Unit) {
        // in the native GPU player, wait until the overlay window becomes focusable and active before focusing the field
        val w = NativeVideo.overlayWindow
        if (w != null) {
            var tries = 0
            while (!w.focusableWindowState && tries++ < 5) androidx.compose.runtime.withFrameNanos {}
            if (w.focusableWindowState && !w.isFocused) {
                runCatching { w.requestFocus() }
                kotlinx.coroutines.delay(20)
            }
        }
        runCatching { focus.requestFocus() }
    }
    // the controls window takes the keyboard while the box has it (otherwise the keys belong to the player)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            s.typing = false
            if (editing) onEditingChange(false)
        }
    }
    Box(modifier.padding(horizontal = 8.dp)) {
        com.lagradost.desktop.ui.fluent.TextBox(
            text, { v -> text = v.filter { it.isDigit() || it in "-+.,msMS " }.take(12) }, Modifier.fillMaxWidth(),
            placeholder = "ms", focusRequester = focus, height = 34.dp,
            onSubmit = { close(true) },
            onKey = { e ->
                if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && e.key == androidx.compose.ui.input.key.Key.Escape) { close(false); true } else false
            },
            onFocusChange = { f ->
                s.typing = f
                if (f) hadFocus = true else if (hadFocus && editing && !closed) close(true)
            },
        )
    }
}

@Composable
private fun StepButton(text: String, wide: Boolean = false, fillWidth: Boolean = false, onClick: () -> Unit) {
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.height(34.dp).let {
            when {
                fillWidth -> it.fillMaxWidth()
                wide -> it.widthIn(min = 88.dp)
                else -> it.width(48.dp)
            }
        }.clip(shape)
            .background(if (hovered) Color(0x33FFFFFF) else Color(0x1FFFFFFF), shape)
            .fluentClickable(source, true, shape, Role.Button, onClick).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) { FText(text, style = Fluent.type.bodyStrong, color = MenuColors.text, maxLines = 1, softWrap = false) }
}

@Composable
private fun Note(text: String) {
    FText(text, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = Fluent.type.caption, color = MenuColors.tertiary)
}

@Composable
private fun Divider() {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(MenuColors.divider))
}

/** The root page scrolls when the window is too low for it */
@Composable
private fun Modifier.verticalScrollIfNeeded(): Modifier {
    val state = androidx.compose.foundation.rememberScrollState()
    return this.scrollIndicator(state).verticalScroll(state)
}



// ---- labels --------------------------------------------------------------------------------------

internal fun audioLabel(t: com.lagradost.cloudstream3.ui.player.AudioTrack, index: Int, all: List<com.lagradost.cloudstream3.ui.player.AudioTrack> = emptyList()): String {
    fun languageOf(x: com.lagradost.cloudstream3.ui.player.AudioTrack, i: Int) = (x.language?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
        SubtitleHelper.fromTagToLanguageName(raw) ?: SubtitleHelper.fromTagToLanguageName(raw.replace('_', '-').substringBefore('-').lowercase()) ?: raw
    } ?: x.label?.takeIf { it.isNotBlank() } ?: "Audio ${i + 1}").replaceFirstChar { it.uppercaseChar() }
    val base = languageOf(t, index)
    // two tracks of one language (Spanish of Spain and of Latin America): the stream's own name tells them apart, without its "4. " numbering
    val twin = all.withIndex().count { (i, x) -> languageOf(x, i) == base } > 1
    val own = t.label?.replace(Regex("""^\s*\d+[.)]\s*"""), "")?.trim()?.takeIf { it.isNotBlank() && !it.equals(base, true) }
    val language = if (twin && own != null) (if (own.contains(base, ignoreCase = true)) own else "$base ($own)") else base
    val channels = when (val n = t.channelCount) {
        null -> ""
        in Int.MIN_VALUE..0 -> ""
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "${n}ch"
    }
    val codec = t.sampleMimeType?.takeIf { it.isNotBlank() }?.uppercase().orEmpty()
    return listOf(language, channels, codec).filter { it.isNotBlank() }.joinToString(" • ")
}

/** Another subtitle at the same time (a second language), shown at the top of the picture */
@Composable
private fun SecondSubtitlePage(s: PlayerSession) {
    remember(s.listsVersion) { 0 }
    val current = s.secondarySubtitle()
    val main = s.currentSubtitle()
    val list = s.subtitles().filter { it != main }
    val listState = rememberLazyListState()
    LazyColumn(Modifier.fillMaxWidth().scrollIndicator(listState), state = listState) {
        item { CheckRow("Off", current == null) { if (current != null) s.selectSecondarySubtitle(null) } }
        itemsIndexed(list, key = { i, _ -> "s:$i" }) { _, sub ->
            val name = sub.originalName.trim() + (sub.nameSuffix.trim().takeIf { it.isNotBlank() && it != "0" }?.let { " $it" } ?: "")
            CheckRow(name, current == sub, detail = originLabel(sub)) { if (current != sub) s.selectSecondarySubtitle(sub) }
        }
        if (list.isEmpty()) item { Note("Add another subtitle first (Subtitles > Search online: tick two results).") }
        if (current != null) {
            item { SectionLabel("Where it is shown") }
            item {
                val inPlace = s.secondaryKeepsPlaces()
                Column {
                    CheckRow("Plain text at the top", !inPlace, detail = "A second language of the dialogue") { if (inPlace) s.setSecondaryInPlace(false) }
                    CheckRow("In its own places", inPlace, detail = "Signs & songs: the writing of the picture, translated, stays where it is, with its own look") { if (!inPlace) s.setSecondaryInPlace(true) }
                }
            }
        }
    }
}

/** The screen dimmer's steps in the player menu (Settings > Look has the same as a slider) */
private val dimLevels = listOf(0f, 0.2f, 0.4f, 0.6f, 0.7f, 0.8f)

private fun dimLabel(level: Float): String = if (level <= 0f) "Off" else "${Math.round(level * 100)} % darker"

private val sleepMinutes = listOf(0, 15, 30, 45, 60, 90, 120)

/** Pauses the video after a while (falling asleep with the dimmer on). One timer for the app; a new video keeps it running. */
object SleepTimer {
    var endsAt by androidx.compose.runtime.mutableLongStateOf(0L)
        private set
    private var timer: java.util.Timer? = null

    fun set(minutes: Int) {
        timer?.cancel(); timer = null
        if (minutes <= 0) { endsAt = 0L; return }
        endsAt = System.currentTimeMillis() + minutes * 60_000L
        timer = java.util.Timer("sleep-timer", true).apply {
            schedule(object : java.util.TimerTask() {
                override fun run() {
                    java.awt.EventQueue.invokeLater { endsAt = 0L; runCatching { PlayerSession.active?.pause() } }
                }
            }, minutes * 60_000L)
        }
    }

    fun label(): String {
        val end = endsAt
        if (end == 0L) return "Off"
        val left = ((end - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0L) + 1
        return "$left min left"
    }
}

/** Who decodes the picture (green or flickering pictures on some Intel / AMD drivers): a click switches the playing video's decoder in place */
@Composable
private fun VideoDecoderPage() {
    var pick by remember { mutableStateOf(Appearance.videoDecoder) }
    val hwdecAllowed = com.lagradost.desktop.platform.Graphics.hwdecAllowed
    Column {
        if (!hwdecAllowed) {
            Note("Safe graphics mode is active: hardware video decoding is forced off for this run. Your choice will apply after you switch back to a hardware renderer (Settings > General > Performance) and restart.")
        }
        com.lagradost.desktop.ui.fluent.VideoDecoder.entries.forEach { d ->
            CheckRow(d.label, d == pick, detail = d.detail) {
                if (d != pick) {
                    pick = d
                    Appearance.videoDecoder = d
                    Appearance.save()
                    if (hwdecAllowed) ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyVideoDecoder() }
                }
            }
        }
    }
}
