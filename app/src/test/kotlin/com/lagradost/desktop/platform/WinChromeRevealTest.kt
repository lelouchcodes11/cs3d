package com.lagradost.desktop.platform

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import kotlin.test.AfterTest
import kotlin.test.assertFailsWith
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WinChromeRevealTest {

    @Test
    fun fullscreenUsesNonTopmostZOrderWhilePipRemainsTopmost() {
        assertEquals(WinChrome.HWND_NOTOPMOST, WinChrome.fullscreenInsertAfter())
        assertEquals(WinChrome.HWND_TOPMOST, WinChrome.pipInsertAfter())
    }

    @Test
    fun recreatedCanvasCanReuseHandleAndMessagesUseTheReplacedProcedure() {
        val handle = 0xFEDCBA98L
        val hwnd = WinDef.HWND(Pointer(handle))
        val installed = mutableListOf<WinChrome.WndProc>()
        fun install(fail: Boolean = false) {
            WinChrome.installProcedure(handle, 10L, { proc ->
                if (fail) return@installProcedure null
                installed.add(proc)
                assertEquals(10L, proc.callback(hwnd, 0, 0, 0))
                Pointer(20L)
            }) { previous, _, _, _, _ -> Pointer.nativeValue(previous) }
        }
        try {
            assertFailsWith<IllegalStateException> { install(fail = true) }
            install()
            install()
            assertEquals(1, installed.size)
            assertEquals(20L, installed.single().callback(hwnd, 0x0082, 0, 0))
            install()
            assertEquals(2, installed.size)
        } finally {
            installed.lastOrNull()?.callback(hwnd, 0x0082, 0, 0)
        }
    }

    @BeforeTest
    fun setUp() {
        WinChrome.resetRevealForTest()
    }

    @AfterTest
    fun tearDown() {
        WinChrome.resetRevealForTest()
    }

    @Test
    fun hotTopEdgeRequiresRevealDwellAndHidesWhenLeavingBar() {
        val t0 = 10_000L
        val first = WinChrome.evaluateRevealAt(
            nowMs = t0,
            inside = true,
            cursorX = 500,
            cursorY = 1,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertFalse(first.desiredRevealed)
        assertTrue(first.nearTop)
        assertFalse(first.debugActive)
        assertTrue(WinChrome.captionHidden)

        val beforeDwell = WinChrome.evaluateRevealAt(
            nowMs = t0 + WinChrome.REVEAL_DWELL_MS - 1,
            inside = true,
            cursorX = 500,
            cursorY = 1,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertFalse(beforeDwell.desiredRevealed)
        assertTrue(WinChrome.captionHidden)

        val atDwell = WinChrome.evaluateRevealAt(
            nowMs = t0 + WinChrome.REVEAL_DWELL_MS,
            inside = true,
            cursorX = 500,
            cursorY = 1,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertTrue(atDwell.desiredRevealed)
        assertTrue(atDwell.nearTop)
        assertFalse(WinChrome.captionHidden)

        // Moving inside the bar height keeps it revealed
        val inBar = WinChrome.evaluateRevealAt(
            nowMs = t0 + 300,
            inside = true,
            cursorX = 500,
            cursorY = 30,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = true,
            fake = null,
            moveArmedNow = false,
        )
        assertTrue(inBar.desiredRevealed)
        assertTrue(inBar.nearTop)
        assertFalse(WinChrome.captionHidden)

        // Leaving the bar hides immediately
        val belowBar = WinChrome.evaluateRevealAt(
            nowMs = t0 + 320,
            inside = true,
            cursorX = 500,
            cursorY = 100,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = true,
            fake = null,
            moveArmedNow = false,
        )
        assertFalse(belowBar.desiredRevealed)
        assertFalse(belowBar.nearTop)
        assertTrue(WinChrome.captionHidden)
    }

    @Test
    fun nearEdgeRequiresLongerDwellAndResetsWhenMovingAway() {
        val t0 = 20_000L
        val start = WinChrome.evaluateRevealAt(
            nowMs = t0,
            inside = true,
            cursorX = 400,
            cursorY = 6,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertFalse(start.desiredRevealed)
        assertTrue(start.nearTop)

        val mid = WinChrome.evaluateRevealAt(
            nowMs = t0 + WinChrome.NEAR_DWELL_MS - 1,
            inside = true,
            cursorX = 400,
            cursorY = 6,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertFalse(mid.desiredRevealed)

        // Flick away resets dwell timer
        WinChrome.evaluateRevealAt(
            nowMs = t0 + WinChrome.NEAR_DWELL_MS,
            inside = true,
            cursorX = 400,
            cursorY = 80,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )

        // Re-entering starts fresh
        val restart = WinChrome.evaluateRevealAt(
            nowMs = t0 + 1_000,
            inside = true,
            cursorX = 400,
            cursorY = 6,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertFalse(restart.desiredRevealed)

        val revealed = WinChrome.evaluateRevealAt(
            nowMs = t0 + 1_000 + WinChrome.NEAR_DWELL_MS,
            inside = true,
            cursorX = 400,
            cursorY = 6,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertTrue(revealed.desiredRevealed)
        assertFalse(WinChrome.captionHidden)
    }

    @Test
    fun screenTopEdgeRevealsWhenWindowOriginIsOffset() {
        val t0 = 30_000L
        // Window origin is shifted down by 6 px so y = -5 (< -2), but cursorY = 1 <= monitorTop + hot
        WinChrome.evaluateRevealAt(
            nowMs = t0,
            inside = true,
            cursorX = 600,
            cursorY = 1,
            originX = 0,
            originY = 6,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        val revealed = WinChrome.evaluateRevealAt(
            nowMs = t0 + WinChrome.REVEAL_DWELL_MS,
            inside = true,
            cursorX = 600,
            cursorY = 1,
            originX = 0,
            originY = 6,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
        )
        assertTrue(revealed.desiredRevealed)
        assertTrue(revealed.nearTop)

        val stillInBar = WinChrome.evaluateRevealAt(
            nowMs = t0 + 300,
            inside = true,
            cursorX = 600,
            cursorY = 30,
            originX = 0,
            originY = 6,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = true,
            fake = null,
            moveArmedNow = false,
        )
        assertTrue(stillInBar.desiredRevealed)
    }

    @Test
    fun moveArmedGuardKeepsRevealedBarVisibleWhileDragging() {
        val eval = WinChrome.evaluateRevealAt(
            nowMs = 40_000L,
            inside = true,
            cursorX = 500,
            cursorY = 400,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = true,
            fake = null,
            moveArmedNow = true,
        )
        assertTrue(eval.desiredRevealed)
        assertTrue(eval.nearTop)
        assertFalse(WinChrome.captionHidden)
    }

    @Test
    fun debugPointerOverridesCursorAndMarksDebugActive() {
        val t0 = 50_000L
        val fakeHot = intArrayOf(900, 1)
        val first = WinChrome.evaluateRevealAt(
            nowMs = t0,
            inside = false,
            cursorX = 500,
            cursorY = 500,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = fakeHot,
            moveArmedNow = false,
        )
        assertFalse(first.desiredRevealed)
        assertTrue(first.nearTop)
        assertTrue(first.debugActive)

        val revealed = WinChrome.evaluateRevealAt(
            nowMs = t0 + WinChrome.REVEAL_DWELL_MS,
            inside = false,
            cursorX = 500,
            cursorY = 500,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = fakeHot,
            moveArmedNow = false,
        )
        assertTrue(revealed.desiredRevealed)
        assertTrue(revealed.debugActive)
        assertFalse(WinChrome.captionHidden)

        val hidden = WinChrome.evaluateRevealAt(
            nowMs = t0 + 300,
            inside = false,
            cursorX = 500,
            cursorY = 500,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = true,
            fake = intArrayOf(900, 120),
            moveArmedNow = false,
        )
        assertFalse(hidden.desiredRevealed)
        assertFalse(hidden.nearTop)
        assertTrue(hidden.debugActive)
        assertTrue(WinChrome.captionHidden)
    }

    @Test
    fun anomalyLogIsRateLimitedWhenNearTopWithoutReveal() {
        val logs = ArrayList<String>()
        val t0 = 100_000L
        // y = 10 is outside hot (2) and near (8), but inside -12..12
        WinChrome.evaluateRevealAt(
            nowMs = t0,
            inside = true,
            cursorX = 500,
            cursorY = 10,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
            onAnomalyLog = { logs += it },
        )
        assertEquals(0, logs.size)

        WinChrome.evaluateRevealAt(
            nowMs = t0 + 1_600,
            inside = true,
            cursorX = 500,
            cursorY = 10,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
            onAnomalyLog = { logs += it },
        )
        assertEquals(1, logs.size)

        // Within 60s window: suppressed
        WinChrome.evaluateRevealAt(
            nowMs = t0 + 30_000,
            inside = true,
            cursorX = 500,
            cursorY = 10,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
            onAnomalyLog = { logs += it },
        )
        assertEquals(1, logs.size)

        // Past 60s window: logged again
        WinChrome.evaluateRevealAt(
            nowMs = t0 + 62_000,
            inside = true,
            cursorX = 500,
            cursorY = 10,
            originX = 0,
            originY = 0,
            clientWidth = 1920,
            dpi = 96,
            monitorTop = 0,
            currentRevealed = false,
            fake = null,
            moveArmedNow = false,
            onAnomalyLog = { logs += it },
        )
        assertEquals(2, logs.size)
    }

    @Test
    fun geometryCacheSkipsReadsUntilInvalidatedOrZeroClientWidth() {
        var reads = 0
        var widthToReturn = 1920
        val source = object : WinChrome.RevealGeometrySource {
            override fun readOrigin(out: IntArray): Boolean {
                reads++
                out[0] = 10
                out[1] = 20
                return true
            }

            override fun readClientRect(out: IntArray): Boolean {
                out[0] = 0
                out[1] = 0
                out[2] = widthToReturn
                out[3] = 1080
                return true
            }

            override fun readDpi(): Int = 144
            override fun readMonitorTop(): Int = 0
        }

        // First call populates cache
        WinChrome.ensureGeometryCached(source)
        assertEquals(1, reads)

        // Clean cache with non-zero width skips Win32 reads
        WinChrome.ensureGeometryCached(source)
        assertEquals(1, reads)

        // Explicit invalidation forces refresh
        WinChrome.invalidateGeometry()
        WinChrome.ensureGeometryCached(source)
        assertEquals(2, reads)

        // Zero client width forces refresh on next call even without explicit invalidation
        widthToReturn = 0
        WinChrome.invalidateGeometry()
        WinChrome.ensureGeometryCached(source)
        assertEquals(3, reads)

        widthToReturn = 1280
        WinChrome.ensureGeometryCached(source)
        assertEquals(4, reads)

        // Now clean and non-zero again -> cached
        WinChrome.ensureGeometryCached(source)
        assertEquals(4, reads)

        // resetReveal invalidates cache
        WinChrome.resetReveal()
        WinChrome.ensureGeometryCached(source)
        assertEquals(5, reads)
    }

    @Test
    fun geometryInvalidatingMessagesCoverAllWindowAndDisplayChanges() {
        assertTrue(WinChrome.isGeometryInvalidatingMessage(WinChrome.WM_SIZE))
        assertTrue(WinChrome.isGeometryInvalidatingMessage(WinChrome.WM_MOVE))
        assertTrue(WinChrome.isGeometryInvalidatingMessage(WinChrome.WM_WINDOWPOSCHANGED))
        assertTrue(WinChrome.isGeometryInvalidatingMessage(WinChrome.WM_DPICHANGED))
        assertTrue(WinChrome.isGeometryInvalidatingMessage(WinChrome.WM_DISPLAYCHANGE))
        assertFalse(WinChrome.isGeometryInvalidatingMessage(0x0084)) // WM_NCHITTEST
    }

    @Test
    fun revealPollDelayMatchesAdaptiveCadence() {
        assertEquals(20L, WinChrome.revealPollDelayMs(revealed = true, nearTop = false, debugActive = false, windowActive = false))
        assertEquals(20L, WinChrome.revealPollDelayMs(revealed = false, nearTop = true, debugActive = false, windowActive = false))
        assertEquals(20L, WinChrome.revealPollDelayMs(revealed = false, nearTop = false, debugActive = true, windowActive = false))
        assertEquals(60L, WinChrome.revealPollDelayMs(revealed = false, nearTop = false, debugActive = false, windowActive = true))
        assertEquals(120L, WinChrome.revealPollDelayMs(revealed = false, nearTop = false, debugActive = false, windowActive = false))
    }
}
