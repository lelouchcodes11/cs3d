package com.lagradost.desktop.ui.screens.details

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.ui.result.SelectPopup
import com.lagradost.cloudstream3.ui.result.callback
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.desktop.net.LastSource
import com.lagradost.desktop.net.SourceSeekability
import com.lagradost.desktop.net.SourceWeight
import com.lagradost.desktop.torrent.TorrentEngine
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Chip
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.TextBox
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.rememberInteraction
import com.lagradost.desktop.ui.fluent.smoothWheel

/** Small feature tags parsed from a source's name: dynamic range, video codec, REMUX, audio, channels, and resolution fallback */
internal object SourceTags {
    const val DOLBY_VISION = "DV"

    // strip URLs and path-like tokens first so segments such as /hdr/ or /dv/ do not turn into tags
    private val urlOrPath = Regex(
        """https?://\S+|(?:^|(?<=\s))/\S+|(?<![A-Za-z0-9])[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:com|net|org|io|tv|me|co|cc|to|ru|uk|de|fr|info|xyz|app|dev|site|stream|watch|invalid|local)/\S*""",
        RegexOption.IGNORE_CASE,
    )

    private val res4k = Regex("""(?<![A-Za-z0-9])(?:2160p|4k)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val res1440 = Regex("""(?<![A-Za-z0-9])1440p(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val res1080 = Regex("""(?<![A-Za-z0-9])1080p(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val res720 = Regex("""(?<![A-Za-z0-9])720p(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val res480 = Regex("""(?<![A-Za-z0-9])480p(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)

    private val dv = Regex("""(?<![A-Za-z0-9])(?:dolby[\s._-]?vision|dovi|dv)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val hdr10Plus = Regex("""(?<![A-Za-z0-9])hdr\s*10(?:\+|[\s._-]?plus)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val hdr10 = Regex("""(?<![A-Za-z0-9])hdr\s*10(?![A-Za-z0-9+])""", RegexOption.IGNORE_CASE)
    private val hdr = Regex("""(?<![A-Za-z0-9])hdr(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)

    private val hevc = Regex("""(?<![A-Za-z0-9])(?:hevc|h[.-]?265|x265)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val av1 = Regex("""(?<![A-Za-z0-9])av1(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val h264 = Regex("""(?<![A-Za-z0-9])(?:avc|h[.-]?264|x264)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)

    private val remux = Regex("""(?<![A-Za-z0-9])remux(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)

    private val atmos = Regex("""(?<![A-Za-z0-9])atmos(?=(?:[^A-Za-z0-9]|$|[57]\.1(?![0-9])))""", RegexOption.IGNORE_CASE)
    private val trueHd = Regex("""(?<![A-Za-z0-9])true[\s._-]?hd(?=(?:[^A-Za-z0-9]|$|[57]\.1(?![0-9])))""", RegexOption.IGNORE_CASE)
    private val dtsHd = Regex("""(?<![A-Za-z0-9])dts[\s._-]?hd(?:[\s._-]?ma|[\s._-]?hra?)?(?=(?:[^A-Za-z0-9]|$|[57]\.1(?![0-9])))""", RegexOption.IGNORE_CASE)
    private val dts = Regex("""(?<![A-Za-z0-9])dts(?=(?:[^A-Za-z0-9]|$|[57]\.1(?![0-9])))""", RegexOption.IGNORE_CASE)

    // allow a codec prefix like DDP5.1, while rejecting file sizes ("5.1 GB") and dotted versions ("5.1.2")
    private val ch71 = Regex("""(?<!\d)7\.1(?:ch)?(?![A-Za-z0-9])(?!\.\d)(?!\s*[KMGT]i?B(?![A-Za-z0-9]))""", RegexOption.IGNORE_CASE)
    private val ch51 = Regex("""(?<!\d)5\.1(?:ch)?(?![A-Za-z0-9])(?!\.\d)(?!\s*[KMGT]i?B(?![A-Za-z0-9]))""", RegexOption.IGNORE_CASE)

    private fun clean(text: String): String = urlOrPath.replace(text, " ")

    /** Resolution read from the source name when the link itself has no known quality */
    fun resolution(name: String): String? = resolutionOfClean(clean(name))

    private fun resolutionOfClean(text: String): String? = when {
        res4k.containsMatchIn(text) -> "4K"
        res1440.containsMatchIn(text) -> "1440p"
        res1080.containsMatchIn(text) -> "1080p"
        res720.containsMatchIn(text) -> "720p"
        res480.containsMatchIn(text) -> "480p"
        else -> null
    }

    /** Quality label to show: link.quality when known, otherwise the resolution parsed from the name */
    fun qualityLabel(quality: Int, name: String): String {
        val known = if (quality == Qualities.Unknown.value || quality == 0) "" else Qualities.getStringByInt(quality)
        return known.ifBlank { resolution(name).orEmpty() }
    }

    /** Tags parsed from a source name in stable order: resolution (when included), range, codec, REMUX, audio, channels */
    fun of(name: String, includeResolution: Boolean = true): List<String> {
        if (name.isBlank()) return emptyList()
        val text = clean(name)
        val out = ArrayList<String>(6)

        if (includeResolution) resolutionOfClean(text)?.let(out::add)

        if (dv.containsMatchIn(text)) out.add(DOLBY_VISION)
        when {
            hdr10Plus.containsMatchIn(text) -> out.add("HDR10+")
            hdr10.containsMatchIn(text) -> out.add("HDR10")
            hdr.containsMatchIn(text) -> out.add("HDR")
        }

        when {
            hevc.containsMatchIn(text) -> out.add("HEVC")
            av1.containsMatchIn(text) -> out.add("AV1")
            h264.containsMatchIn(text) -> out.add("H.264")
        }

        if (remux.containsMatchIn(text)) out.add("REMUX")

        if (atmos.containsMatchIn(text)) out.add("Atmos")
        if (trueHd.containsMatchIn(text)) out.add("TrueHD")
        when {
            dtsHd.containsMatchIn(text) -> out.add("DTS-HD")
            dts.containsMatchIn(text) -> out.add("DTS")
        }

        when {
            ch71.containsMatchIn(text) -> out.add("7.1")
            ch51.containsMatchIn(text) -> out.add("5.1")
        }

        return out
    }
}

/** One source of the list: what the extension called it and everything that can be read from the link, ready to show */
@androidx.compose.runtime.Immutable
private class LinkRow(val index: Int, val link: ExtractorLink) {
    private val tagText: String = link.name + " " + link.source
    val quality: String = SourceTags.qualityLabel(link.quality, tagText)
    val tags: List<String> = SourceTags.of(tagText, includeResolution = false)
    val type: String = when (link.type) {
        ExtractorLinkType.M3U8 -> "HLS stream"
        ExtractorLinkType.DASH -> "DASH stream"
        ExtractorLinkType.VIDEO -> "Direct file"
        ExtractorLinkType.TORRENT, ExtractorLinkType.MAGNET -> "Torrent"
    }
    val sizeGb: Double? = SourceWeight.sizeGb(link)
    val seeders: Int? = TorrentEngine.seeders(link)
    val heavy: Boolean = SourceWeight.heavy(link)
    val nonSeekable: Boolean = SourceSeekability.isNonSeekable(link)
    val host: String? = runCatching { java.net.URI(link.url).host?.removePrefix("www.") }.getOrNull()?.takeIf { it.isNotBlank() && link.type != ExtractorLinkType.MAGNET }
    val sizeText: String? = sizeGb?.let { if (it >= 1.0) "%.1f GB".format(it) else "%d MB".format((it * 1024).toInt()) }

    /** The text the search looks in */
    val haystack: String = (tagText + " " + quality + " " + tags.joinToString(" ") + " " + type + " " + (host ?: "") + (if (nonSeekable) " not seekable non-seekable" else "")).lowercase()

    /** Under the name: the site it comes from (when the name does not say it), the kind of file, the size, the seeders, the host */
    val detail: String = listOfNotNull(
        link.source.takeIf { it.isNotBlank() && !link.name.contains(it, ignoreCase = true) },
        type,
        sizeText?.takeIf { !link.name.contains(it, ignoreCase = true) },
        seeders?.let { "$it seeders" },
        host,
    ).joinToString("  ·  ")
}

/**
 * The list of sources that "Play in mpv", "Play in VLC", "Copy link" ... ask for. The old one was a 420 dp wide list of one line per source cut
 * to the width ("StreamPlay [Hub…"): this one is wide, shows the whole name (two lines), the site, the picture size, kind of file, size and
 * seeders of each source, can be searched and sorted like the player's own list.
 */
internal fun showLinkPicker(p: SelectPopup.SelectLinks, title: String) {
    var done = false
    Overlays.show(
        Overlays.Dialog(
            title = title, close = "Cancel", width = 780.dp, bodyMax = 680.dp, dismissOnOutside = true,
            onClose = { if (!done) { done = true; p.callback(null) } },
        ) { dismiss ->
            SourcePickerBody(p.links) { index -> if (!done) { done = true; dismiss(); p.callback(index) } }
        },
    )
}

private val SOURCE_PICKER_SPACE_REGEX = Regex("""\s+""")

@Composable
private fun SourcePickerBody(links: List<ExtractorLink>, onPick: (Int) -> Unit) {
    val c = Fluent.colors
    val rows = remember(links) { links.mapIndexed { i, l -> LinkRow(i, l) } }
    var sort by remember { mutableStateOf(LastSource.sort) }
    var query by remember { mutableStateOf("") }
    val hasSizes = remember(rows) { rows.any { it.sizeGb != null } }
    val hasSeeders = remember(rows) { rows.any { it.seeders != null } }
    val smoothSources = Appearance.smoothSources
    val ordered = remember(rows, sort, smoothSources) {
        when (sort) {
            // the order the player tries them in: direct sources before torrents, torrents by how well shared they are (in steps), then the picture
            // size, the huge files (remux, 4K) after the others when "prefer smooth sources" is on, then the most seeders
            LastSource.Sort.Best -> rows.sortedWith(compareBy<LinkRow>(
                { if (TorrentEngine.isTorrent(it.link)) 1 else 0 }, { -TorrentEngine.seedTier(it.link) },
                { if (smoothSources && it.heavy) 1 else 0 }, { -it.link.quality }, { -(it.seeders ?: 0) },
            ))
            LastSource.Sort.Ping -> rows.sortedBy {
                when (val p = com.lagradost.desktop.net.StreamPing.cached(it.link.url)) {
                    is com.lagradost.desktop.net.StreamPing.Result.Ok -> p.ms
                    null -> Int.MAX_VALUE - 1
                    com.lagradost.desktop.net.StreamPing.Result.Unreachable -> Int.MAX_VALUE
                }
            }
            LastSource.Sort.Quality -> rows.sortedByDescending { it.link.quality }
            LastSource.Sort.Size -> rows.sortedByDescending { it.sizeGb ?: -1.0 }
            LastSource.Sort.Seeders -> rows.sortedByDescending { it.seeders ?: -1 }
        }
    }
    val words = remember(query) { query.trim().lowercase().split(SOURCE_PICKER_SPACE_REGEX).filter { it.isNotEmpty() } }
    val shown = remember(ordered, words) { if (words.isEmpty()) ordered else ordered.filter { r -> words.all { it in r.haystack } } }
    val state = rememberLazyListState()
    Column {
        if (rows.size > 5) TextBox(
            query, { query = it }, Modifier.fillMaxWidth().padding(bottom = 10.dp),
            placeholder = "Search ${rows.size} sources", leadingIcon = Icons.Search, height = 36.dp,
        )
        FlowRow(
            Modifier.fillMaxWidth().padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            LastSource.Sort.entries.forEach { m ->
                if (m == LastSource.Sort.Ping) return@forEach
                if (m == LastSource.Sort.Size && !hasSizes) return@forEach
                if (m == LastSource.Sort.Seeders && !hasSeeders) return@forEach
                Chip(m.label, sort == m, { sort = m; LastSource.sort = m })
            }
            Box(Modifier.weight(1f))
            FText("${shown.size} source${if (shown.size == 1) "" else "s"}", style = Fluent.type.caption, color = c.textTertiary, maxLines = 1)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).smoothWheel(state), state = state, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(shown, key = { it.index }) { row -> SourceRow(row) { onPick(row.index) } }
            if (shown.isEmpty()) item {
                FText(if (words.isNotEmpty()) "No source matches \"${query.trim()}\"" else "No sources", Modifier.padding(12.dp), color = c.textSecondary)
            }
        }
    }
}

private const val DV_TOOLTIP = "Dolby Vision: colours may look off on non-DV displays"

@Composable
private fun TagPill(text: String, emphasized: Boolean = false, caution: Boolean = false, tooltip: String? = null) {
    val c = Fluent.colors
    val bg = if (caution) c.caution.copy(alpha = 0.14f) else c.control
    val fg = when {
        caution -> c.caution
        emphasized -> c.text
        else -> c.textSecondary
    }
    val pill = @Composable {
        Box(
            Modifier.background(bg, RoundedCornerShape(50))
                .padding(horizontal = if (emphasized) 10.dp else 8.dp, vertical = if (emphasized) 3.dp else 2.dp),
        ) {
            FText(text, style = Fluent.type.caption, color = fg, maxLines = 1, softWrap = false)
        }
    }
    if (tooltip != null) Tooltip(tooltip) { pill() } else pill()
}

@Composable
private fun SourceRow(row: LinkRow, onClick: () -> Unit) {
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(com.lagradost.desktop.ui.fluent.FluentShapes.row)
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (hovered) c.subtleHover else Color.Transparent, shape)
            .fluentClickable(source, true, shape, Role.Button, onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            FText(row.link.name.ifBlank { row.link.source }, style = Fluent.type.bodyStrong, maxLines = 2)
            if (row.detail.isNotBlank()) FText(row.detail, style = Fluent.type.caption, color = c.textSecondary, maxLines = 2)
            if (row.tags.isNotEmpty() || row.nonSeekable) {
                FlowRow(
                    Modifier.padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (row.nonSeekable) {
                        TagPill(SourceSeekability.LABEL, caution = true, tooltip = SourceSeekability.TOOLTIP)
                    }
                    row.tags.forEach { tag ->
                        // Dolby Vision often plays with wrong colours on PC monitors that do not support it
                        TagPill(tag, tooltip = if (tag == SourceTags.DOLBY_VISION) DV_TOOLTIP else null)
                    }
                }
            }
        }
        if (row.quality.isNotBlank()) TagPill(row.quality, emphasized = true)
        val url = row.link.url.trim()
        if (url.isNotEmpty()) {
            com.lagradost.desktop.ui.fluent.IconButton(
                Icons.Copy,
                onClick = {
                    runCatching {
                        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                            java.awt.datatransfer.StringSelection(url),
                            null,
                        )
                        com.lagradost.desktop.ui.Toasts.show("Stream link copied", false)
                    }
                },
                tooltip = "Copy direct link",
                size = 30.dp,
                iconSize = 14.dp,
            )
        }
    }
}
