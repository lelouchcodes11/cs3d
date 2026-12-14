package com.lagradost.desktop.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.platform.AppRestart
import com.lagradost.desktop.platform.Graphics
import com.lagradost.desktop.platform.LowEnd
import com.lagradost.desktop.platform.PerformanceMode
import com.lagradost.desktop.platform.RenderChoice
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Button
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.ComboBox
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentShapes
import com.lagradost.desktop.ui.fluent.Icon
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.LowEndOverridePolicy
import com.lagradost.desktop.ui.fluent.UpscalerStatus
import com.lagradost.desktop.ui.fluent.hairBorder

@Composable
internal fun CautionBadge(text: String) {
    val c = Fluent.colors
    val shape = FluentShapes.pill
    Box(
        Modifier
            .background(c.caution.copy(alpha = 0.14f), shape)
            .hairBorder(c.caution.copy(alpha = 0.35f), shape)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        FText(text, style = Fluent.type.caption, color = c.caution, maxLines = 1, softWrap = false)
    }
}

@Composable
internal fun CautionNote(text: String) {
    val c = Fluent.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Warning, size = 14.dp, tint = c.caution)
        FText(text, style = Fluent.type.caption, color = c.caution, maxLines = 3)
    }
}

internal fun setPerformanceMode(mode: PerformanceMode) {
    val wasLight = Appearance.light
    val wasHigh = Appearance.highPerformance
    Appearance.performance = mode
    Appearance.save()
    if (wasLight != Appearance.light || wasHigh != Appearance.highPerformance) {
        com.lagradost.desktop.platform.HighPerformance.applyMode(Appearance.light, Appearance.highPerformance)
        com.lagradost.cloudstream3.utils.ImageLoader.applyPerformanceMode(Appearance.light, Appearance.highPerformance)
    }
    if (wasLight != Appearance.light) {
        com.lagradost.desktop.isolate.IsolatedHost.onPerformanceModeChanged(Appearance.light)
        com.lagradost.desktop.player.HlsProxy.syncResourceBudget()
        com.lagradost.desktop.player.DashProxy.syncResourceBudget()
        com.lagradost.desktop.core.ioTask { com.lagradost.desktop.player.MpvPlayer.active?.applyUpscaler() }
    }
}

/** Settings > General > Performance: the low-end PC mode and the renderer that draws the window. The lines of a description are translated one by one. */
@Composable
fun GroupBuilder.performanceItems() {
    val policy = Graphics.policy
    val overridePolicy = LowEndOverridePolicy.current()
    val state = when {
        overridePolicy.forcedBySafeGraphics -> "The light look is forced while safe graphics is active."
        Appearance.light -> "The light look is in use now."
        else -> "The full look is in use now."
    }
    card(
        "Low-end PC mode",
        "For an old or small PC: shorter animations, no hover zoom or moving profile pictures, no seek preview, no frame blending in the video, smaller picture and texture caches.\n" +
            "High performance does the opposite for a strong PC: more memory and processor for the smoothest window. Its bigger caches apply after a restart.\n${LowEnd.describe()}\n$state",
        "slow lag laggy old weak low end potato ram memory cpu animations reduce light performance high performance super smooth smoothness fast speed high end gaming fps stutter",
        below = if (overridePolicy.forcedBySafeGraphics || Appearance.light) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (overridePolicy.forcedBySafeGraphics) {
                        CautionNote(
                            "Safe graphics is active: Light mode is forced and drop shadows and offscreen effects are disabled while your saved performance setting stays unchanged.",
                        )
                    }
                    if (Appearance.light) {
                        CautionNote("Heavy Anime4K upscalers warn while Low-end PC mode is active.")
                    }
                }
            }
        } else null,
    ) {
        ComboBox(PerformanceMode.entries.toList(), Appearance.performance, { it.label }, {
            setPerformanceMode(it)
        }, minWidth = 230.dp)
    }
    val fellBack = Graphics.fellBack
    card(
        "Graphics renderer",
        "Which renderer draws the window. If it flickers, flashes or shows black or white patches, try OpenGL, or Software if that does not help. A change applies after a restart.\nIn use now: ${Graphics.api}" + (if (fellBack) "\nThe app chose it itself because it did not start properly with the faster ones." else ""),
        "flicker flickering flash black white blank patches glitch gpu driver direct3d d3d opengl software graphics card rendering retry fallback safe",
        titleBadge = if (policy.restricted) {
            { CautionBadge(if (fellBack) "Safe graphics fallback" else "Safe graphics") }
        } else null,
        below = if (policy.restricted) {
            {
                CautionNote(
                    "Safe graphics disables GPU video, hardware decoding, drop shadows, offscreen fades, and seek previews to keep the window responsive.",
                )
            }
        } else null,
    ) {
        var chosen by remember { mutableStateOf(Graphics.choice()) }
        val restart = Graphics.restartRequired
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (fellBack) {
                Button(
                    "Retry Direct3D",
                    {
                        Graphics.retryDirect3D()
                        chosen = RenderChoice.Auto
                    },
                    kind = ButtonKind.Standard,
                )
            }
            if (restart) {
                Button("Restart now", { AppRestart.request() }, kind = ButtonKind.Accent)
            }
            ComboBox(
                RenderChoice.entries.toList(),
                chosen,
                { it.label },
                {
                    chosen = it
                    Graphics.setChoice(it)
                    Graphics.restartRequired = true
                },
                minWidth = if (fellBack || restart) 170.dp else 230.dp,
            )
        }
    }
    val upscalerStatus = UpscalerStatus.current(activeSessionNative = null)
    link(
        "Video & upscaling status",
        upscalerStatus.performanceLinkSummary(),
        "upscaling anime4k fsr gpu player native safe graphics video decoder",
    ) {
        SettingsNav.page = "playeradvanced"
    }
}
