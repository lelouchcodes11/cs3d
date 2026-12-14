package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** One source per poster. Record events as the controls emit them, without three idle collectors per card. */
@Stable
internal class PosterInteractions(
    private val source: MutableInteractionSource = MutableInteractionSource(),
) : MutableInteractionSource by source {
    private var active: MutableList<Interaction>? = null
    private var pointerOn by mutableStateOf(false)
    val hovered by derivedStateOf { pointerOn && !ScrollActivity.active }
    var pressed by mutableStateOf(false)
        private set
    val focused = mutableStateOf(false)

    override suspend fun emit(interaction: Interaction) {
        source.emit(interaction)
        record(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        if (!source.tryEmit(interaction)) return false
        record(interaction)
        return true
    }

    // Hoverable and clickable can each send an Enter. Match the closing event to its own token.
    private fun record(event: Interaction) {
        when (event) {
            is HoverInteraction.Enter, is PressInteraction.Press, is FocusInteraction.Focus ->
                (active ?: ArrayList<Interaction>(3).also { active = it }).add(event)
            is HoverInteraction.Exit -> active?.remove(event.enter)
            is PressInteraction.Release -> active?.remove(event.press)
            is PressInteraction.Cancel -> active?.remove(event.press)
            is FocusInteraction.Unfocus -> active?.remove(event.focus)
            else -> return
        }
        val remaining = active ?: return
        pointerOn = remaining.any { it is HoverInteraction.Enter }
        pressed = remaining.any { it is PressInteraction.Press }
        focused.value = remaining.any { it is FocusInteraction.Focus }
        if (remaining.isEmpty()) active = null
    }
}

internal class PosterMotion {
    val lift = Animatable(1f)
    val info = Animatable(0f)
    val showing by derivedStateOf { info.value > 0.01f }
}

/** Keep the card's animation state and extra layer only through the exit animation. */
@Composable
internal fun rememberPosterMotion(hovered: Boolean, pressed: Boolean, skin: Boolean): PosterMotion? {
    if (Appearance.light || Appearance.motion == Motion.Off) return null
    var current by remember { mutableStateOf<PosterMotion?>(null) }
    if (!hovered && !pressed && current == null) return null
    val zoom = hovered && Appearance.hoverZoomOn && Appearance.motion == Motion.Full
    LaunchedEffect(hovered, pressed, zoom, Appearance.motion) {
        val motion = current ?: PosterMotion().also { current = it }
        val target = when {
            pressed -> if (skin) 0.98f else 0.985f
            zoom -> if (skin) 1.06f else 1.035f
            else -> 1f
        }
        coroutineScope {
            if (motion.lift.value != target) launch {
                motion.lift.animateTo(target, if (pressed) FluentMotion.tweenIn(95) else FluentMotion.tweenIn(215))
            }
            val alpha = if (hovered) 1f else 0f
            if (motion.info.value != alpha) motion.info.animateTo(alpha, FluentMotion.tweenIn(if (skin) 200 else FluentMotion.BASE))
        }
        if (!hovered && !pressed) current = null
    }
    return current
}
