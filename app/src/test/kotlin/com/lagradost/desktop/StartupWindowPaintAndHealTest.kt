package com.lagradost.desktop

import org.junit.Test
import java.awt.Color
import java.awt.GraphicsEnvironment
import javax.swing.JFrame
import javax.swing.JPanel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupWindowPaintAndHealTest {
    @Test
    fun sceneSizeMismatchDetectsStale80PercentCanvasAt125PercentScale() {
        // 1920x1032 maximized client area with a stale 1536x826 (80%) canvas
        assertTrue(sceneSizeMismatch(1920, 1032, 1536, 826))
        // Normal frame-inset delta (21x10 px) is not a mismatch
        assertFalse(sceneSizeMismatch(1920, 1032, 1899, 1022))
        // Zero sizes are ignored until laid out
        assertFalse(sceneSizeMismatch(1920, 1032, 0, 0))
        assertFalse(sceneSizeMismatch(0, 0, 1536, 826))
    }

    @Test
    fun startupNonFlickeringHealsTriggerQuicklyWhilePlacementToggleWaits() {
        // First two non-flickering heals (resendFrame + syncChildCanvasBounds + validate) trigger after 2 fast polls (~160 ms)
        assertEquals(80L, sceneSizePollDelayMs(0L))
        assertEquals(80L, sceneSizePollDelayMs(5_000L))
        assertEquals(150L, sceneSizePollDelayMs(15_000L))
        assertEquals(500L, sceneSizePollDelayMs(25_000L))

        assertEquals(2, sceneSizeRequiredBadPolls(starting = true, completedHeals = 0))
        assertEquals(2, sceneSizeRequiredBadPolls(starting = true, completedHeals = 1))
        // Placement toggle fallback waits longer during startup to avoid maximize flicker
        assertEquals(10, sceneSizeRequiredBadPolls(starting = true, completedHeals = 2))
        assertEquals(4, sceneSizeRequiredBadPolls(starting = false, completedHeals = 2))
    }

    @Test
    fun paintBackgroundPaintsEntireSwingHierarchyDownToChildCanvas() {
        if (GraphicsEnvironment.isHeadless()) return
        val frame = JFrame()
        try {
            val layer = JPanel()
            val canvas = JPanel()
            layer.add(canvas)
            frame.contentPane.add(layer)

            val darkArgb = 0xFF141414.toInt()
            val expected = Color(darkArgb)
            paintBackground(frame, darkArgb)

            assertEquals(expected, frame.background)
            assertEquals(expected, frame.rootPane.background)
            assertEquals(expected, frame.layeredPane.background)
            assertEquals(expected, frame.contentPane.background)
            assertEquals(expected, layer.background)
            assertEquals(expected, canvas.background)
        } finally {
            frame.dispose()
        }
    }
}
