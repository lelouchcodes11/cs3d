package com.lagradost.desktop.ui.fluent

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

internal data class PageFadeSpec(
    val useSolidOverlay: Boolean,
    val surfaceColor: Color,
)

internal fun resolvePageFadeSpec(
    colors: FluentColors,
    backdrop: Backdrop = Appearance.backdrop,
    wallpaper: String = Appearance.wallpaper,
    navPosition: NavPosition = Appearance.navPosition,
    hasSkin: Boolean = Skins.spec != null,
    lightMode: Boolean = Appearance.light,
    offscreenAllowed: Boolean = com.lagradost.desktop.platform.Graphics.policy.offscreenCompositingAllowed,
): PageFadeSpec {
    val useSolidOverlay = lightMode || !offscreenAllowed || (backdrop != Backdrop.Ambient && wallpaper.isBlank())
    val edge = hasSkin || navPosition == NavPosition.Floating || navPosition == NavPosition.Dock
    val surfaceColor = if (edge) colors.bg else colors.layer
    return PageFadeSpec(useSolidOverlay = useSolidOverlay, surfaceColor = surfaceColor)
}

/**
 * The bottom of a full-bleed header (the banner of Home, the head of a title page) fades into the page. Where the page behind it is one plain
 * colour (no artwork tint, no wallpaper) that is a gradient of the page's exact surface colour drawn over the header: nothing
 * else to do. Over a tinted or wallpapered page the picture itself has to fade out, which draws the whole header into an off-screen layer of its own first and
 * blends a mask into it, on every frame the header is on screen (a lot for a weak graphics chip).
 */
@Composable
fun Modifier.fadeIntoPage(start: Float = 0.6f): Modifier {
    val c = Fluent.colors
    val spec = resolvePageFadeSpec(c)
    return if (spec.useSolidOverlay) {
        val page = spec.surfaceColor
        // clipped to the header: a picture that is shifted for the parallax would show below it, over what comes next
        this.clipToBounds().drawWithCache {
            val brush = Brush.verticalGradient(start to Color.Transparent, 1f to page)
            onDrawWithContent {
                drawContent()
                drawRect(brush)
            }
        }
    } else {
        this.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
            val brush = Brush.verticalGradient(start to Color.Black, 1f to Color.Transparent)
            onDrawWithContent {
                drawContent()
                drawRect(brush, blendMode = BlendMode.DstIn)
            }
        }
    }
}

/**
 * The ends of a row that scrolls sideways (chips, tabs) fade into the page where more of it is hidden, instead of the last chip being cut in half.
 * Put it before the scroll modifier (`.scrollEdgeFade(state).horizontalScroll(state)`). Only over a plain page, where the fade is a gradient of the
 * page colour; elsewhere the row is left as it was.
 */
@Composable
fun Modifier.scrollEdgeFade(state: androidx.compose.foundation.ScrollState, fade: androidx.compose.ui.unit.Dp = 36.dp): Modifier =
    edgeFade(fade, { state.value > 0 }, { state.value < state.maxValue })

/** The same for a lazy row ([androidx.compose.foundation.lazy.LazyRow] with this state) */
@Composable
fun Modifier.scrollEdgeFade(state: androidx.compose.foundation.lazy.LazyListState, fade: androidx.compose.ui.unit.Dp = 36.dp): Modifier =
    edgeFade(fade, { state.canScrollBackward }, { state.canScrollForward })

@Composable
private fun Modifier.edgeFade(fade: androidx.compose.ui.unit.Dp, back: () -> Boolean, forward: () -> Boolean): Modifier {
    // no fade: a row of chips or posters is cut by the edge of the window, as in Apple TV (a fade of the page colour read as a gradient effect)
    return this
}
