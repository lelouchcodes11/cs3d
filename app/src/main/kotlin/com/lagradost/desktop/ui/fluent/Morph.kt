package com.lagradost.desktop.ui.fluent

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Play and pause as one shape that morphs: the triangle splits into the two bars (and back) on a spring, instead of one glyph
 * swapping for the other. Two quads, point by point from the triangle to the bars (the right half of the triangle is a quad
 * that has two points on its tip).
 */
private val MORPH_LEFT_PLAY_X = floatArrayOf(0.30f, 0.56f, 0.56f, 0.30f)
private val MORPH_LEFT_PLAY_Y = floatArrayOf(0.14f, 0.32f, 0.68f, 0.86f)
private val MORPH_LEFT_PAUSE_X = floatArrayOf(0.26f, 0.42f, 0.42f, 0.26f)
private val MORPH_LEFT_PAUSE_Y = floatArrayOf(0.16f, 0.16f, 0.84f, 0.84f)
private val MORPH_RIGHT_PLAY_X = floatArrayOf(0.56f, 0.82f, 0.82f, 0.56f)
private val MORPH_RIGHT_PLAY_Y = floatArrayOf(0.32f, 0.50f, 0.50f, 0.68f)
private val MORPH_RIGHT_PAUSE_X = floatArrayOf(0.58f, 0.74f, 0.74f, 0.58f)
private val MORPH_RIGHT_PAUSE_Y = floatArrayOf(0.16f, 0.16f, 0.84f, 0.84f)

@Composable
fun PlayPauseMorph(playing: Boolean, size: Dp, tint: Color, modifier: Modifier = Modifier) {
    val kState = animateFloatAsState(
        if (playing) 1f else 0f,
        FluentMotion.springSoft(),
        label = "playPauseMorph",
    )
    val shape = androidx.compose.runtime.remember { Path() }
    Canvas(modifier.size(size)) {
        val k = kState.value
        val w = this.size.width
        val h = this.size.height
        // both quads are contours of ONE path: two paths side by side leave a faint line along their shared edge (the antialiased edges of each
        // cover only part of the pixel), which showed as a dark strip through the play triangle
        shape.reset()
        fun quad(playX: FloatArray, playY: FloatArray, pauseX: FloatArray, pauseY: FloatArray) {
            for (i in 0 until 4) {
                val x = (playX[i] + (pauseX[i] - playX[i]) * k) * w
                val y = (playY[i] + (pauseY[i] - playY[i]) * k) * h
                if (i == 0) shape.moveTo(x, y) else shape.lineTo(x, y)
            }
            shape.close()
        }
        // play: the triangle (0.30,0.14) (0.30,0.86) (0.82,0.50), cut at x = 0.56 into a left quad and a right triangle
        quad(MORPH_LEFT_PLAY_X, MORPH_LEFT_PLAY_Y, MORPH_LEFT_PAUSE_X, MORPH_LEFT_PAUSE_Y)
        quad(MORPH_RIGHT_PLAY_X, MORPH_RIGHT_PLAY_Y, MORPH_RIGHT_PAUSE_X, MORPH_RIGHT_PAUSE_Y)
        drawPath(shape, tint)
    }
}
