package com.lagradost.desktop.player

import androidx.compose.ui.input.key.Key
import com.lagradost.desktop.NativeKeys
import com.lagradost.desktop.core.Tab
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AbLoopAndGlobalShortcutsTest {
    @Test
    fun abLoopCyclesThroughPointAPointBAndClear() {
        val s0 = AbLoopState()
        assertFalse(s0.hasA)
        assertFalse(s0.active)
        assertEquals("no" to "no", s0.mpvValues())

        val s1 = s0.cycle(12_500L)
        assertTrue(s1.hasA)
        assertFalse(s1.active)
        assertEquals(12_500L, s1.aMs)
        assertEquals("no" to "no", s1.mpvValues())

        val s2 = s1.cycle(25_250L)
        assertTrue(s2.active)
        assertEquals(12_500L, s2.aMs)
        assertEquals(25_250L, s2.bMs)
        assertEquals("12.500" to "25.250", s2.mpvValues())

        val s3 = s2.cycle(18_000L)
        assertFalse(s3.hasA)
        assertFalse(s3.active)
        assertEquals("no" to "no", s3.mpvValues())
    }

    @Test
    fun abLoopSwapsReversedPointsAndCancelsTooShortSpan() {
        val reversed = AbLoopState().cycle(40_000L).cycle(10_000L)
        assertTrue(reversed.active)
        assertEquals(10_000L, reversed.aMs)
        assertEquals(40_000L, reversed.bMs)

        val tooShort = AbLoopState().cycle(10_000L).cycle(10_200L)
        assertFalse(tooShort.hasA)
        assertFalse(tooShort.active)
    }

    @Test
    fun globalTabShortcutsMapCtrlDigitsAndCommaOnlyWithoutExtraModifiers() {
        assertEquals(Tab.Home, NativeKeys.resolveGlobalTabShortcut(Key.One, ctrl = true, shift = false, alt = false))
        assertEquals(Tab.Search, NativeKeys.resolveGlobalTabShortcut(Key.Two, ctrl = true, shift = false, alt = false))
        assertEquals(Tab.Library, NativeKeys.resolveGlobalTabShortcut(Key.Three, ctrl = true, shift = false, alt = false))
        assertEquals(Tab.Schedule, NativeKeys.resolveGlobalTabShortcut(Key.Four, ctrl = true, shift = false, alt = false))
        assertEquals(Tab.Downloads, NativeKeys.resolveGlobalTabShortcut(Key.Five, ctrl = true, shift = false, alt = false))
        assertEquals(Tab.Settings, NativeKeys.resolveGlobalTabShortcut(Key.Six, ctrl = true, shift = false, alt = false))
        assertEquals(Tab.Settings, NativeKeys.resolveGlobalTabShortcut(Key.Comma, ctrl = true, shift = false, alt = false))

        assertNull(NativeKeys.resolveGlobalTabShortcut(Key.One, ctrl = false, shift = false, alt = false))
        assertNull(NativeKeys.resolveGlobalTabShortcut(Key.One, ctrl = true, shift = true, alt = false))
        assertNull(NativeKeys.resolveGlobalTabShortcut(Key.One, ctrl = true, shift = false, alt = true))
        assertNull(NativeKeys.resolveGlobalTabShortcut(Key.Nine, ctrl = true, shift = false, alt = false))
    }
}
