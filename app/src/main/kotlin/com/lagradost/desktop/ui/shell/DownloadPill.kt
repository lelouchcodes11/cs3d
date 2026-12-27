package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Tab
import com.lagradost.desktop.i18n.Tr
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Tooltip
import com.lagradost.desktop.ui.fluent.fluentClickable
import com.lagradost.desktop.ui.fluent.hairBorder
import com.lagradost.desktop.ui.fluent.rememberInteraction
import java.awt.EventQueue

/**
 * Aggregated snapshot of active and paused downloads for the top-bar live download pill.
 * Remains invisible (`visible == false`) whenever no downloads are active or paused.
 */
internal data class DownloadPillState(
    val activeCount: Int = 0,
    val pausedCount: Int = 0,
    val fraction: Float? = null,
    val doneBytes: Long = 0L,
    val totalBytes: Long = 0L,
) {
    val visible: Boolean get() = activeCount > 0 || pausedCount > 0
    val totalCount: Int get() = activeCount + pausedCount
    val percent: Int? get() = fraction?.let { (it * 100f).toInt().coerceIn(0, 100) }

    fun compactLabel(): String = when {
        activeCount > 0 && percent != null -> "$activeCount · $percent%"
        activeCount > 0 -> "$activeCount"
        pausedCount > 0 -> "$pausedCount"
        else -> ""
    }

    fun hasVisualChangeFrom(other: DownloadPillState): Boolean =
        visible != other.visible ||
            activeCount != other.activeCount ||
            pausedCount != other.pausedCount ||
            percent != other.percent
}

/**
 * Pure state reducer tracking live download status and byte progress across concurrent episodes.
 * Callers serialize mutations on the EDT.
 */
internal class DownloadPillTracker {
    private val statuses = HashMap<Int, VideoDownloadManager.DownloadType>()
    private val progress = HashMap<Int, Pair<Long, Long>>()

    fun seed(initial: Map<Int, VideoDownloadManager.DownloadType>): DownloadPillState {
        statuses.clear()
        progress.clear()
        for ((id, type) in initial) {
            if (isTracked(type)) statuses[id] = type
        }
        return snapshot()
    }

    fun onStatus(id: Int, type: VideoDownloadManager.DownloadType): DownloadPillState {
        if (isTracked(type)) {
            statuses[id] = type
        } else {
            statuses.remove(id)
            progress.remove(id)
        }
        return snapshot()
    }

    fun onProgress(id: Int, done: Long, total: Long): DownloadPillState {
        if (total <= 0L) return snapshot()
        if (id !in statuses) statuses[id] = VideoDownloadManager.DownloadType.IsDownloading
        progress[id] = done.coerceIn(0L, total) to total
        return snapshot()
    }

    fun onDelete(id: Int): DownloadPillState {
        statuses.remove(id)
        progress.remove(id)
        return snapshot()
    }

    fun snapshot(): DownloadPillState {
        if (statuses.isEmpty()) return DownloadPillState()
        var active = 0
        var paused = 0
        for (type in statuses.values) {
            when (type) {
                VideoDownloadManager.DownloadType.IsDownloading,
                VideoDownloadManager.DownloadType.IsPending,
                -> active++
                VideoDownloadManager.DownloadType.IsPaused -> paused++
                else -> {}
            }
        }
        if (active == 0 && paused == 0) return DownloadPillState()

        val preferActive = active > 0
        var doneSum = 0L
        var totalSum = 0L
        for ((id, type) in statuses) {
            val include = if (preferActive) {
                type == VideoDownloadManager.DownloadType.IsDownloading || type == VideoDownloadManager.DownloadType.IsPending
            } else {
                type == VideoDownloadManager.DownloadType.IsPaused
            }
            if (!include) continue
            val pair = progress[id] ?: continue
            if (pair.second > 0L) {
                doneSum += pair.first
                totalSum += pair.second
            }
        }
        val fraction = if (totalSum > 0L) (doneSum.toDouble() / totalSum.toDouble()).toFloat().coerceIn(0f, 1f) else null
        return DownloadPillState(
            activeCount = active,
            pausedCount = paused,
            fraction = fraction,
            doneBytes = doneSum,
            totalBytes = totalSum,
        )
    }

    private fun isTracked(type: VideoDownloadManager.DownloadType): Boolean = when (type) {
        VideoDownloadManager.DownloadType.IsDownloading,
        VideoDownloadManager.DownloadType.IsPending,
        VideoDownloadManager.DownloadType.IsPaused,
        -> true
        else -> false
    }
}

/** Subscribes to live download events on the EDT and returns the current compact pill state. */
@Composable
internal fun rememberDownloadPillState(): DownloadPillState {
    val tracker = remember {
        DownloadPillTracker().apply {
            val initial = runCatching { VideoDownloadManager.downloadStatus.toMap() }.getOrDefault(emptyMap())
            seed(initial)
        }
    }
    var state by remember { mutableStateOf(tracker.snapshot()) }

    DisposableEffect(tracker) {
        var disposed = false
        val onStatus: (Pair<Int, VideoDownloadManager.DownloadType>) -> Unit = { (id, type) ->
            EventQueue.invokeLater {
                if (disposed) return@invokeLater
                val next = tracker.onStatus(id, type)
                if (next.hasVisualChangeFrom(state)) state = next
            }
        }
        val onProgress: (Triple<Int, Long, Long>) -> Unit = { (id, done, total) ->
            if (total > 0L) {
                EventQueue.invokeLater {
                    if (disposed) return@invokeLater
                    val next = tracker.onProgress(id, done, total)
                    if (next.hasVisualChangeFrom(state)) state = next
                }
            }
        }
        val onDelete: (Int) -> Unit = { id ->
            EventQueue.invokeLater {
                if (disposed) return@invokeLater
                val next = tracker.onDelete(id)
                if (next.hasVisualChangeFrom(state)) state = next
            }
        }
        VideoDownloadManager.downloadStatusEvent += onStatus
        VideoDownloadManager.downloadProgressEvent += onProgress
        VideoDownloadManager.downloadDeleteEvent += onDelete
        onDispose {
            disposed = true
            VideoDownloadManager.downloadStatusEvent -= onStatus
            VideoDownloadManager.downloadProgressEvent -= onProgress
            VideoDownloadManager.downloadDeleteEvent -= onDelete
        }
    }
    return state
}

/**
 * Compact top-bar indicator shown only while downloads are running or paused.
 * Clicking navigates directly to the Downloads tab.
 */
@Composable
internal fun DownloadPill(
    state: DownloadPillState,
    modifier: Modifier = Modifier,
) {
    if (!state.visible) return
    val c = Fluent.colors
    val source = rememberInteraction()
    val hovered by source.collectIsHoveredAsState()
    val shape = FluentShapes.pill
    val active = state.activeCount > 0
    val label = state.compactLabel()
    val tip = if (active) {
        val pct = state.percent?.let { " · $it%" } ?: ""
        "${Tr.t("Downloading")} (${state.activeCount})$pct — ${Tr.t("Open Downloads")}"
    } else {
        "${Tr.t("Paused")} (${state.pausedCount}) — ${Tr.t("Open Downloads")}"
    }

    Tooltip(tip, translate = false) {
        Row(
            modifier = modifier
                .height(30.dp)
                .clip(shape)
                .drawBehind {
                    drawRect(if (hovered) c.subtleHover else c.control.copy(alpha = 0.78f))
                }
                .hairBorder(c.stroke, shape)
                .fluentClickable(source, true, shape, Role.Button) { Navigator.goTab(Tab.Downloads) }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (active && state.fraction != null) {
                val trackColor = c.textTertiary.copy(alpha = 0.35f)
                val arcColor = c.accent
                val sweep = (state.fraction * 360f).coerceIn(12f, 360f)
                Canvas(Modifier.size(14.dp)) {
                    val strokePx = 2.dp.toPx()
                    val inset = strokePx / 2f
                    val arcSize = Size(size.width - strokePx, size.height - strokePx)
                    drawArc(
                        color = trackColor,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = strokePx),
                    )
                    drawArc(
                        color = arcColor,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round),
                    )
                }
            } else if (active) {
                Icon(Icons.Download, size = 13.dp, tint = c.accentText)
            } else {
                Icon(Icons.Pause, size = 13.dp, tint = c.caution)
            }
            if (label.isNotEmpty()) {
                FText(
                    label,
                    style = Fluent.type.caption,
                    color = c.text,
                    maxLines = 1,
                    softWrap = false,
                    translate = false,
                )
            }
        }
    }
}
