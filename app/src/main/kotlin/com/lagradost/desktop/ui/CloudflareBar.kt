package com.lagradost.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.ui.fluent.ButtonBase
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.ProgressRing
import com.lagradost.desktop.ui.fluent.fluentShadow
import com.lagradost.desktop.ui.fluent.hairBorder
import kotlinx.coroutines.delay

/**
 * A small chip in the bottom right corner for Cloudflare verification status:
 * - While a hidden page works on a site's check (after 10 s, and suppressed during WINDOW_OPEN and COMPLETING):
 *   a progress ring, host label, and Stop button.
 * - When verification is blocked (disabled solvers / cooldown) or Edge WebView2 fails:
 *   an actionable recovery pill with Retry now, Open Settings / Settings, and Dismiss controls.
 * Never shows over the player or the setup wizard.
 */
private val SUPPRESSED_CF_PHASES = setOf(CloudflareGate.Phase.WINDOW_OPEN, CloudflareGate.Phase.COMPLETING)

@Composable
fun CloudflareSolveBar() {
    val c = Fluent.colors
    val solves = CloudflareGate.solves
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // One-shot wakeup at the earliest pending solve's 10s show threshold instead of polling every 400 ms forever.
    val solveSnapshot = solves.toList()
    LaunchedEffect(solveSnapshot) {
        while (true) {
            val t = System.currentTimeMillis()
            now = t
            val nextRemaining = solveSnapshot
                .map { (it.startedAt + 10_001L) - t }
                .filter { it > 0L }
                .minOrNull() ?: break
            delay(nextRemaining)
        }
    }
    val quietHere by remember {
        androidx.compose.runtime.derivedStateOf {
            val r = com.lagradost.desktop.core.Navigator.current.route
            r is com.lagradost.desktop.core.Route.Player || r is com.lagradost.desktop.core.Route.Setup
        }
    }
    val suppressed = quietHere || !com.lagradost.desktop.net.CheckWindow.popupsEnabled || CloudflareGate.suppressesProgressChip || com.lagradost.desktop.net.CheckWindow.showing
    val waiting = if (suppressed) emptyList() else solveSnapshot.filter { solve ->
        now - solve.startedAt > 10_000 &&
            CloudflareGate.phaseOf(solve.host) !in SUPPRESSED_CF_PHASES
    }
    val activeNotice = if (suppressed) null else CloudflareGate.activeNotice
    // keep the last text / notice while the chip fades away
    val hosts = remember { arrayOf("") }
    if (waiting.isNotEmpty()) hosts[0] = waiting.map { it.host.removePrefix("www.") }.distinct().joinToString(", ")
    val lastNotice = remember { arrayOf<CloudflareGate.HandoffNotice?>(null) }
    if (activeNotice != null) lastNotice[0] = activeNotice

    val showRecovery = activeNotice != null
    val showProgress = !showRecovery && waiting.isNotEmpty()

    val onRetry = {
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.dismissNotice()
        runCatching { com.lagradost.desktop.core.Navigator.retryCurrent() }
        Unit
    }
    val onOpenSettings = {
        CloudflareGate.dismissNotice()
        com.lagradost.desktop.ui.screens.settings.SettingsNav.page = "security"
        com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Settings("security"))
    }

    Box(Modifier.fillMaxSize().padding(end = 24.dp, bottom = 24.dp), contentAlignment = Alignment.BottomEnd) {
        AnimatedVisibility(
            showProgress,
            enter = fadeIn() + slideInVertically { it / 3 },
            exit = fadeOut() + slideOutVertically { it / 3 },
        ) {
            val shape = RoundedCornerShape(50)
            Row(
                Modifier
                    .widthIn(max = 460.dp)
                    .fluentShadow(12.dp, shape, clip = false)
                    .background(c.flyout, shape)
                    .hairBorder(c.stroke, shape)
                    .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProgressRing(size = 14.dp, strokeWidth = 2.dp)
                Box(Modifier.width(10.dp))
                FText(com.lagradost.desktop.i18n.Tr.f("Passing the Cloudflare check of {0}…", hosts[0]), style = Fluent.type.caption, color = c.textSecondary, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                Box(Modifier.width(6.dp))
                IconButton(Icons.Close, { CloudflareGate.cancelSolves() }, tooltip = "Stop", size = 26.dp, iconSize = 11.dp)
            }
        }

        AnimatedVisibility(
            showRecovery,
            enter = fadeIn() + slideInVertically { it / 3 },
            exit = fadeOut() + slideOutVertically { it / 3 },
        ) {
            val notice = lastNotice[0] ?: return@AnimatedVisibility
            CloudflareRecoveryChip(
                notice = notice,
                onRetry = onRetry,
                onOpenSettings = onOpenSettings,
                onDismiss = { CloudflareGate.dismissNotice() },
            )
        }
    }
}

internal fun recoveryChipMessage(notice: CloudflareGate.HandoffNotice): String {
    val site = notice.host.removePrefix("www.")
    return when (notice.reason) {
        CloudflareGate.NoticeReason.SOLVERS_DISABLED ->
            com.lagradost.desktop.i18n.Tr.f("Cloudflare checks are turned off for {0}", site)
        CloudflareGate.NoticeReason.CANCELLED_COOLDOWN,
        CloudflareGate.NoticeReason.FAILED_COOLDOWN ->
            com.lagradost.desktop.i18n.Tr.f("Cloudflare check paused for {0} (cooldown)", site)
        CloudflareGate.NoticeReason.WEBVIEW2_MISSING ->
            com.lagradost.desktop.i18n.Tr.f("Edge WebView2 is unavailable for {0} — install WebView2 Runtime", site)
        CloudflareGate.NoticeReason.WEBVIEW2_INIT_FAILED ->
            com.lagradost.desktop.i18n.Tr.f("Edge WebView2 failed to start for {0}", site)
        CloudflareGate.NoticeReason.JCEF_INIT_FAILED ->
            com.lagradost.desktop.i18n.Tr.f("Embedded browser (Chromium) failed to start for {0}", site)
    }
}

@Composable
internal fun CloudflareRecoveryChip(
    notice: CloudflareGate.HandoffNotice,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Fluent.colors
    val shape = RoundedCornerShape(50)
    val isFailure = notice.reason == CloudflareGate.NoticeReason.WEBVIEW2_MISSING ||
        notice.reason == CloudflareGate.NoticeReason.WEBVIEW2_INIT_FAILED ||
        notice.reason == CloudflareGate.NoticeReason.JCEF_INIT_FAILED
    val iconGlyph = if (isFailure) Icons.Error else Icons.Warning
    val iconTint = if (isFailure) c.critical else c.caution
    val labelStyle = Fluent.type.caption.copy(fontWeight = FontWeight.Medium)

    Row(
        Modifier
            .widthIn(max = 680.dp)
            .fluentShadow(12.dp, shape, clip = false)
            .background(c.flyout, shape)
            .hairBorder(c.stroke, shape)
            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(iconGlyph, size = 16.dp, tint = iconTint)
        FText(
            recoveryChipMessage(notice),
            style = Fluent.type.caption,
            color = c.text,
            maxLines = 1,
            modifier = Modifier.weight(1f, fill = false),
        )
        when (notice.reason) {
            CloudflareGate.NoticeReason.SOLVERS_DISABLED -> {
                ButtonBase(
                    onClick = onOpenSettings,
                    kind = ButtonKind.Accent,
                    height = 26.dp,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { fg ->
                    FText("Open Settings", style = labelStyle, color = fg, maxLines = 1, softWrap = false)
                }
            }
            CloudflareGate.NoticeReason.CANCELLED_COOLDOWN,
            CloudflareGate.NoticeReason.FAILED_COOLDOWN,
            CloudflareGate.NoticeReason.WEBVIEW2_INIT_FAILED,
            CloudflareGate.NoticeReason.JCEF_INIT_FAILED -> {
                ButtonBase(
                    onClick = onRetry,
                    kind = ButtonKind.Accent,
                    height = 26.dp,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { fg ->
                    FText("Retry now", style = labelStyle, color = fg, maxLines = 1, softWrap = false)
                }
                ButtonBase(
                    onClick = onOpenSettings,
                    kind = ButtonKind.Subtle,
                    height = 26.dp,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { fg ->
                    FText("Settings", style = labelStyle, color = c.textSecondary, maxLines = 1, softWrap = false)
                }
            }
            CloudflareGate.NoticeReason.WEBVIEW2_MISSING -> {
                ButtonBase(
                    onClick = onOpenSettings,
                    kind = ButtonKind.Accent,
                    height = 26.dp,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { fg ->
                    FText("Open Settings", style = labelStyle, color = fg, maxLines = 1, softWrap = false)
                }
            }
        }
        IconButton(Icons.Close, onDismiss, tooltip = "Dismiss", size = 26.dp, iconSize = 11.dp)
    }
}
