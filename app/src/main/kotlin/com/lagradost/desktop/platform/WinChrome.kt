package com.lagradost.desktop.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sun.jna.Callback
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.win32.StdCallLibrary
import java.awt.Window
import java.util.concurrent.ConcurrentHashMap

/**
 * Integrated Windows 11 title bar: the app's content extends into the caption area while the window keeps
 * its native frame behaviour (drag, double-click maximize, Aero Snap, Snap Layouts on the maximize button,
 * resize borders, system menu). Done like FlatLaf's native window border: the AWT window procedure is
 * subclassed, WM_NCCALCSIZE removes the caption, WM_NCHITTEST decides what the pointer is over.
 *
 * Compose draws into a child window (SunAwtCanvas) that covers the whole client area, and Windows asks the
 * deepest child first. So that child answers "transparent" over the caption buttons, the drag band and the top
 * resize edge, which hands the decision (and the clicks) to the frame window.
 *
 * Compose draws the caption buttons (see `WindowCaptionButtons`); the system acts on clicks because the hit
 * test reports them as HTMINBUTTON / HTMAXBUTTON / HTCLOSE. If anything fails the native title bar stays.
 *
 * Full screen is done here too: a borderless window over the whole monitor (what video players do), not AWT's
 * exclusive full screen mode.
 */
object WinChrome {
    /**
     * Linux (and macOS): no window procedure to hook, so the main window is made without the system's frame (see NativeApp) and the app's own
     * title bar does the frame's work: the bar drags the window ([Caption.kt]), its buttons minimize, maximize and close ([portableCommand]), and
     * thin edges resize it (PortableChrome.kt). The system frame looked nothing like the app (WSLg's is a grey X11 bar); `-Dcloudstream.titlebar=native` keeps it.
     */
    val portable: Boolean = !System.getProperty("os.name").orEmpty().lowercase().contains("win") && System.getProperty("cloudstream.titlebar") != "native"

    private val portableFullscreen: Boolean get() = portable && com.lagradost.desktop.ui.DesktopUiHost.windowState?.placement == androidx.compose.ui.window.WindowPlacement.Fullscreen

    /** The main window, when [portable] */
    var portableFrame: java.awt.Frame? = null
        private set

    private fun installPortable(window: Window): Boolean {
        val frame = window as? java.awt.Frame ?: return false
        portableFrame = frame
        fun read(state: Int) { maximized = (state and java.awt.Frame.MAXIMIZED_BOTH) == java.awt.Frame.MAXIMIZED_BOTH }
        read(frame.extendedState)
        frame.addWindowStateListener { read(it.newState) }
        enabled = true
        return true
    }

    private fun portableCommand(frame: java.awt.Frame, id: Int) {
        when (id) {
            1 -> frame.extendedState = frame.extendedState or java.awt.Frame.ICONIFIED
            2 -> when {
                fullscreen -> com.lagradost.desktop.runtime.AndroidRuntime.host.setFullscreen(false)
                maximized -> frame.extendedState = java.awt.Frame.NORMAL
                else -> frame.extendedState = java.awt.Frame.MAXIMIZED_BOTH
            }
            else -> frame.dispatchEvent(java.awt.event.WindowEvent(frame, java.awt.event.WindowEvent.WINDOW_CLOSING))
        }
    }
    /** The subclass is installed: pages must leave room for the caption buttons */
    var enabled by mutableStateOf(false)
        private set

    /** 0 none, 1 minimize, 2 maximize, 3 close: the caption button under the pointer */
    var hover by mutableStateOf(0)

    /** Caption button being pressed (same numbering as [hover]) */
    var pressed by mutableStateOf(0)
        private set

    var maximized by mutableStateOf(false)
        private set

    /** Dev: the window behaves as if maximized without being so (to test the bar that hides itself while the owner works in front of the test window) */
    fun devPretendMaximized(on: Boolean) { maximized = on }

    /** Full screen (borderless over the monitor): no caption buttons, no frame */
    var fullscreen by mutableStateOf(false)
        private set

    /** Picture in picture: a small borderless window above all others, only the strip at its top drags it */
    var pip by mutableStateOf(false)
        private set

    /**
     * Gives the main window the keyboard. The controls window over a native video does not activate (it must not take the keys), so a
     * click on the picture left the keys with the program that had them before, a browser next to the player for one, and Space and the
     * arrows paused ITS video. This process just received the click, so Windows allows it to take the foreground.
     */
    fun activateMainWindow() {
        val hwnd = topHwnd ?: return
        runCatching {
            val u = com.sun.jna.platform.win32.User32.INSTANCE
            val front = u.GetForegroundWindow()
            if (front != null && front.pointer == hwnd.pointer) return
            u.SetForegroundWindow(hwnd)
        }
    }

    internal const val REVEAL_DWELL_MS = 140L
    internal const val NEAR_DWELL_MS = 450L
    private const val REVEAL_POLL_FAST_MS = 20L
    private const val REVEAL_POLL_ACTIVE_MS = 60L
    private const val REVEAL_POLL_INACTIVE_MS = 120L

    private val revealLock = Any()
    private var hotSince = 0L
    private var nearTopSince = 0L
    private var lastRevealLog = 0L

    @Volatile
    private var geometryDirty = true
    private var cachedOriginX = 0
    private var cachedOriginY = 0
    private var cachedClientWidth = 0
    private var cachedDpi = 96
    private var cachedMonitorTop: Int? = null

    private val revealCursorBuf = IntArray(2)
    private val revealOriginBuf = IntArray(2)
    private val revealClientBuf = IntArray(4)
    private val revealMonitorInfoBuf: Memory by lazy { Memory(40).apply { setInt(0, 40) } }

    @JvmInline
    internal value class RevealEvaluation(val bits: Int) {
        val desiredRevealed: Boolean get() = (bits and 1) != 0
        val nearTop: Boolean get() = (bits and 2) != 0
        val debugActive: Boolean get() = (bits and 4) != 0

        companion object {
            fun of(desiredRevealed: Boolean, nearTop: Boolean, debugActive: Boolean = false): RevealEvaluation =
                RevealEvaluation(
                    (if (desiredRevealed) 1 else 0) or
                        (if (nearTop) 2 else 0) or
                        (if (debugActive) 4 else 0),
                )
        }
    }

    internal interface RevealGeometrySource {
        fun readOrigin(out: IntArray): Boolean
        fun readClientRect(out: IntArray): Boolean
        fun readDpi(): Int
        fun readMonitorTop(): Int?
    }

    /** The caption buttons are hidden (maximized window, pointer away from the top): the hit test then reports the band as a drag area only */
    @Volatile
    var captionHidden = false
        private set

    private val revealedState = mutableStateOf(false)
    @Volatile
    private var revealedShadow = false
    @Volatile
    private var autoHideActive = false

    /** Compose: the hidden caption bar is shown now (the pointer is at the top edge of the maximized window) */
    var revealed: Boolean
        get() = revealedState.value
        private set(value) {
            revealedShadow = value
            revealedState.value = value
        }

    internal fun revealedSnapshot(): Boolean = revealedShadow

    internal fun applyRevealed(value: Boolean) {
        if (value && !autoHides) return
        if (revealed != value) revealed = value
    }

    internal fun beginAutoHideReveal() {
        synchronized(revealLock) {
            autoHideActive = true
            geometryDirty = true
        }
    }

    internal fun resetReveal() {
        if (revealed) revealed = false
        synchronized(revealLock) {
            autoHideActive = false
            captionHidden = false
            hotSince = 0L
            nearTopSince = 0L
            geometryDirty = true
        }
    }

    internal fun invalidateGeometry() {
        geometryDirty = true
    }

    internal fun isGeometryInvalidatingMessage(msg: Int): Boolean = when (msg) {
        WM_SIZE, WM_MOVE, WM_WINDOWPOSCHANGED, WM_DPICHANGED, WM_DISPLAYCHANGE -> true
        else -> false
    }

    internal fun revealPollDelayMs(
        revealed: Boolean,
        nearTop: Boolean,
        debugActive: Boolean,
        windowActive: Boolean,
    ): Long = when {
        revealed || nearTop || debugActive -> REVEAL_POLL_FAST_MS
        windowActive -> REVEAL_POLL_ACTIVE_MS
        else -> REVEAL_POLL_INACTIVE_MS
    }

    /**
     * The video page keeps the title bar as a row of its own whatever the window state: a bar that slides over the app when the pointer
     * touches the top edge can not be seen over the video (its window is above the app's) and the app could only be closed by leaving the video.
     */
    var keepBar by mutableStateOf(false)

    /** The caption bar hides itself in full screen and, unless Settings > Look says otherwise, while the window is maximized (not in pip) */
    // (Linux: the bar is never hidden in a maximized window: there is no pointer watch at the top edge to bring it back)
    val autoHides: Boolean get() = enabled && !portable && (fullscreen || (maximized && com.lagradost.desktop.ui.fluent.Appearance.hideTitleBar && !com.lagradost.desktop.ui.fluent.InputMode.touchUi)) && !pip && !keepBar

    /** The title bar is a row of its own above the app (a window that is not full screen; a maximized one only when it is set to keep it) */
    val windowedBar: Boolean get() = enabled && !fullscreen && !pip && !portableFullscreen && (portable || !maximized || keepBar || !com.lagradost.desktop.ui.fluent.Appearance.hideTitleBar || com.lagradost.desktop.ui.fluent.InputMode.touchUi)

    /** Dev: a pretend pointer position (window px) used instead of the real pointer by [pollReveal] */
    @Volatile
    var debugPointer: IntArray? = null

    internal fun ensureGeometryCached(source: RevealGeometrySource) {
        synchronized(revealLock) {
            if (!geometryDirty && cachedClientWidth > 0) return
            geometryDirty = false
            revealOriginBuf[0] = 0
            revealOriginBuf[1] = 0
            source.readOrigin(revealOriginBuf)
            revealClientBuf[0] = 0
            revealClientBuf[1] = 0
            revealClientBuf[2] = 0
            revealClientBuf[3] = 0
            source.readClientRect(revealClientBuf)
            cachedOriginX = revealOriginBuf[0]
            cachedOriginY = revealOriginBuf[1]
            cachedClientWidth = (revealClientBuf[2] - revealClientBuf[0]).coerceAtLeast(0)
            cachedDpi = source.readDpi().takeIf { it > 0 } ?: 96
            cachedMonitorTop = source.readMonitorTop()
        }
    }

    private fun refreshGeometryLocked(api: User32Ex, hwnd: WinDef.HWND) {
        if (!geometryDirty && cachedClientWidth > 0) return
        revealOriginBuf[0] = 0
        revealOriginBuf[1] = 0
        val gotOrigin = api.ClientToScreen(hwnd, revealOriginBuf)
        revealClientBuf[0] = 0
        revealClientBuf[1] = 0
        revealClientBuf[2] = 0
        revealClientBuf[3] = 0
        val gotClient = api.GetClientRect(hwnd, revealClientBuf)
        cachedOriginX = revealOriginBuf[0]
        cachedOriginY = revealOriginBuf[1]
        cachedClientWidth = (revealClientBuf[2] - revealClientBuf[0]).coerceAtLeast(0)
        geometryDirty = !(gotOrigin && gotClient && cachedClientWidth > 0)
        val dpi = try { api.GetDpiForWindow(hwnd) } catch (_: Throwable) { 96 }
        cachedDpi = if (dpi > 0) dpi else 96
        cachedMonitorTop = try {
            val mon = api.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST)
            if (mon != null) {
                val info = revealMonitorInfoBuf
                info.setInt(0, 40)
                if (api.GetMonitorInfoW(mon, info)) info.getInt(8) else null
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    internal fun evaluateRevealAt(
        nowMs: Long,
        inside: Boolean,
        cursorX: Int,
        cursorY: Int,
        originX: Int,
        originY: Int,
        clientWidth: Int,
        dpi: Int,
        monitorTop: Int?,
        currentRevealed: Boolean,
        fake: IntArray? = debugPointer,
        moveArmedNow: Boolean = moveArmed,
        onAnomalyLog: ((String) -> Unit)? = null,
    ): RevealEvaluation = synchronized(revealLock) {
        val debugActive = fake != null
        // the bar stays while it is being dragged (the window moves under the pointer)
        if (moveArmedNow && currentRevealed) {
            captionHidden = false
            return RevealEvaluation.of(desiredRevealed = true, nearTop = true, debugActive = debugActive)
        }
        val scale = (if (dpi > 0) dpi else 96) / 96.0
        val x = if (fake != null) fake[0] else (cursorX - originX)
        val y = if (fake != null) fake[1] else (cursorY - originY)
        val over = if (fake != null) true else inside && x >= 0 && x < clientWidth && y >= -2
        // a thin strip at the very edge, and the pointer has to stay there a moment (a flick past the edge does not show the bar)
        val hot = (2 * scale).toInt().coerceAtLeast(2)
        val keep = (BUTTON_HEIGHT_DP * scale).toInt() + 2
        // also the top edge of the SCREEN the window fills: the owner saw the bar stay hidden after making a profile with a PIN (2026-11-09), which points at
        // the window's measured top being a few pixels off the screen's; the pointer at the very top of the monitor always counts
        val atScreenTop = fake == null && inside && monitorTop != null && cursorY <= monitorTop + hot && x >= 0 && x < clientWidth
        // shown at the top edge; hidden at once when the pointer is off the bar (or off the window)
        // a little lower than the edge, the pointer has to rest a bit longer: the owner's log (2026-11-20) had it 10 px under the edge of the maximised
        // window, next to where the window buttons are, for seconds, and the 3 px strip never showed the bar (passing over the dock does not show it)
        val near = (8 * scale).toInt()
        val dwell = when {
            (over && y <= hot) || atScreenTop -> REVEAL_DWELL_MS
            over && y <= near -> NEAR_DWELL_MS
            else -> -1L
        }
        var desiredRevealed = currentRevealed
        if (dwell >= 0) {
            if (hotSince == 0L) hotSince = nowMs
            if (nowMs - hotSince >= dwell) desiredRevealed = true
        } else {
            hotSince = 0L
        }
        val inBarOnScreen = fake == null && inside && monitorTop != null && cursorY <= monitorTop + keep && x >= 0 && x < clientWidth
        if (desiredRevealed && !(over && y <= keep) && !inBarOnScreen) desiredRevealed = false
        captionHidden = !desiredRevealed
        val nearTop = (over && y <= keep) || atScreenTop || inBarOnScreen
        // the owner (2026-11-09) saw the bar not come at the top edge of the maximized window and it could not be reproduced: when the pointer is near the
        // top of the window and the bar stays hidden for a while, what was measured is written to the log (once a minute at most)
        if (!desiredRevealed && fake == null && inside && y in -12..12 && x in 0 until clientWidth) {
            if (nearTopSince == 0L) nearTopSince = nowMs
            if (nowMs - nearTopSince > 1_500 && nowMs - lastRevealLog > 60_000) {
                lastRevealLog = nowMs
                val msg = "pointer at the top edge but no title bar: inside=$inside pointer=$cursorX,$cursorY origin=$originX,$originY clientWidth=$clientWidth dpi=$dpi hot=$hot y=$y hotSince=$hotSince"
                if (onAnomalyLog != null) onAnomalyLog(msg) else android.util.Log.w("WinChrome", msg)
            }
        } else {
            nearTopSince = 0L
        }
        RevealEvaluation.of(desiredRevealed = desiredRevealed, nearTop = nearTop, debugActive = debugActive)
    }

    /**
     * Background-safe reveal evaluation: refreshes cached window geometry only when invalidated,
     * reads the cursor into a reusable buffer, updates [captionHidden], and returns whether the
     * bar should be revealed plus whether the pointer is near the top edge.
     */
    internal fun evaluateReveal(): RevealEvaluation {
        val api = user ?: return RevealEvaluation.of(desiredRevealed = false, nearTop = false, debugActive = debugPointer != null)
        val hwnd = topHwnd ?: return RevealEvaluation.of(desiredRevealed = false, nearTop = false, debugActive = debugPointer != null)
        synchronized(revealLock) {
            if (!autoHideActive) {
                captionHidden = false
                return RevealEvaluation.of(desiredRevealed = false, nearTop = false, debugActive = debugPointer != null)
            }
            val currentRevealed = revealedShadow
            val fake = debugPointer
            if (moveArmed && currentRevealed) {
                captionHidden = false
                return RevealEvaluation.of(desiredRevealed = true, nearTop = true, debugActive = fake != null)
            }
            refreshGeometryLocked(api, hwnd)
            val inside = if (fake != null) {
                false
            } else {
                try { api.GetCursorPos(revealCursorBuf) } catch (_: Throwable) { false }
            }
            return evaluateRevealAt(
                nowMs = System.currentTimeMillis(),
                inside = inside,
                cursorX = revealCursorBuf[0],
                cursorY = revealCursorBuf[1],
                originX = cachedOriginX,
                originY = cachedOriginY,
                clientWidth = cachedClientWidth,
                dpi = cachedDpi,
                monitorTop = cachedMonitorTop,
                currentRevealed = currentRevealed,
                fake = fake,
                moveArmedNow = moveArmed,
            )
        }
    }

    internal fun resetRevealForTest() {
        synchronized(revealLock) {
            hotSince = 0L
            nearTopSince = 0L
            lastRevealLog = 0L
            autoHideActive = false
            captionHidden = false
            geometryDirty = true
            cachedOriginX = 0
            cachedOriginY = 0
            cachedClientWidth = 0
            cachedDpi = 96
            cachedMonitorTop = null
            debugPointer = null
            moveArmed = false
        }
        revealed = false
    }

    /**
     * Called on the UI thread when synchronous polling is desired; normal polling runs [evaluateReveal]
     * on a background dispatcher and only hops to the UI thread when [revealed] changes.
     */
    fun pollReveal() {
        if (!autoHides) {
            resetReveal()
            return
        }
        val eval = evaluateReveal()
        if (eval.desiredRevealed != revealed) revealed = eval.desiredRevealed
    }

    /** Areas of the band that are controls (search box, avatar, back button, ...): window coordinates, px */
    private val noDrag = ConcurrentHashMap<Any, IntArray>()

    fun setNoDrag(key: Any, left: Int, top: Int, right: Int, bottom: Int) {
        noDrag[key] = intArrayOf(left, top, right, bottom)
    }

    fun clearNoDrag(key: Any) {
        noDrag.remove(key)
    }

    // ---------------------------------------------------------------------------------------------

    private interface User32Ex : StdCallLibrary {
        fun SetWindowLongPtrW(hwnd: WinDef.HWND, index: Int, proc: Callback): Pointer?
        fun SetWindowLongPtrW(hwnd: WinDef.HWND, index: Int, value: Long): Long
        fun GetWindowLongPtrW(hwnd: WinDef.HWND, index: Int): Long
        fun CallWindowProcW(prev: Pointer, hwnd: WinDef.HWND, msg: Int, wParam: Long, lParam: Long): Long
        fun DefWindowProcW(hwnd: WinDef.HWND, msg: Int, wParam: Long, lParam: Long): Long
        fun GetWindowRect(hwnd: WinDef.HWND, rect: IntArray): Boolean
        fun GetCursorPos(point: IntArray): Boolean
        fun GetClientRect(hwnd: WinDef.HWND, rect: IntArray): Boolean
        fun ClientToScreen(hwnd: WinDef.HWND, point: IntArray): Boolean
        fun IsZoomed(hwnd: WinDef.HWND): Boolean
        fun IsIconic(hwnd: WinDef.HWND): Boolean
        fun ShowWindow(hwnd: WinDef.HWND, cmd: Int): Boolean
        fun GetDpiForWindow(hwnd: WinDef.HWND): Int
        fun GetSystemMetricsForDpi(index: Int, dpi: Int): Int
        fun SetWindowPos(hwnd: WinDef.HWND, after: Pointer?, x: Int, y: Int, cx: Int, cy: Int, flags: Int): Boolean
        /** Several windows are placed in one step (no frame in between where one has moved and the other has not) */
        fun BeginDeferWindowPos(count: Int): Pointer?
        fun DeferWindowPos(handle: Pointer, hwnd: WinDef.HWND, after: Pointer?, x: Int, y: Int, cx: Int, cy: Int, flags: Int): Pointer?
        fun EndDeferWindowPos(handle: Pointer): Boolean
        fun EnumChildWindows(hwnd: WinDef.HWND, cb: WinUser.WNDENUMPROC, data: Pointer?): Boolean
        fun GetClassNameW(hwnd: WinDef.HWND, buf: CharArray, max: Int): Int
        fun MonitorFromWindow(hwnd: WinDef.HWND, flags: Int): Pointer?
        /** [point]: the POINT structure passed by value, x in the low 32 bits and y in the high ones */
        fun MonitorFromPoint(point: Long, flags: Int): Pointer?
        fun GetMonitorInfoW(monitor: Pointer, info: Pointer): Boolean
        fun TrackMouseEvent(event: Pointer): Boolean
        fun PostMessageW(hwnd: WinDef.HWND, msg: Int, wParam: Long, lParam: Long): Boolean
        fun GetAsyncKeyState(vKey: Int): Short
        fun FillRect(hdc: Pointer, rect: IntArray, brush: Pointer): Int
    }

    private interface Gdi32Ex : StdCallLibrary {
        fun CreateSolidBrush(colorRef: Int): Pointer?
        fun DeleteObject(obj: Pointer): Boolean
    }

    interface WndProc : Callback {
        fun callback(hwnd: WinDef.HWND, msg: Int, wParam: Long, lParam: Long): Long
    }

    private val user: User32Ex? by lazy { runCatching { Native.load("user32", User32Ex::class.java) }.getOrNull() }
    private val gdi: Gdi32Ex? by lazy { runCatching { Native.load("gdi32", Gdi32Ex::class.java) }.getOrNull() }
    private val brushLock = Any()
    @Volatile private var bgColorArgb: Int = 0xFF141414.toInt()
    @Volatile private var bgBrush: Pointer? = null

    /** Updates the native brush used to answer WM_ERASEBKGND on the frame and canvas windows so uncovered resize/maximize regions never flash white. */
    fun setBackgroundColor(argb: Int) {
        if (portable) return
        val g = gdi ?: return
        synchronized(brushLock) {
            if (bgBrush != null && bgColorArgb == argb) return
            bgColorArgb = argb
            val r = (argb shr 16) and 0xFF
            val gCh = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            val next = runCatching { g.CreateSolidBrush((b shl 16) or (gCh shl 8) or r) }.getOrNull() ?: return
            val prev = bgBrush
            bgBrush = next
            prev?.let { runCatching { g.DeleteObject(it) } }
        }
    }

    private fun eraseBackground(api: User32Ex, hwnd: WinDef.HWND, wParam: Long): Boolean {
        if (wParam == 0L) return false
        val brush = bgBrush ?: run { setBackgroundColor(bgColorArgb); bgBrush } ?: return false
        val rect = IntArray(4)
        if (!api.GetClientRect(hwnd, rect)) return false
        return api.FillRect(Pointer(wParam), rect, brush) != 0
    }

    private const val GWLP_WNDPROC = -4
    private const val GWL_STYLE = -16
    private const val WS_CAPTION = 0xC00000L
    private const val WS_THICKFRAME = 0x40000L
    internal const val WM_MOVE = 0x0003
    internal const val WM_SIZE = 0x0005
    private const val WM_ERASEBKGND = 0x0014
    private const val WM_SETTINGCHANGE = 0x001A
    private const val WM_DWMCOLORIZATIONCOLORCHANGED = 0x0320
    internal const val WM_WINDOWPOSCHANGED = 0x0047
    internal const val WM_DISPLAYCHANGE = 0x007E
    internal const val WM_DPICHANGED = 0x02E0
    private const val WM_SIZING = 0x0214
    private const val WM_NCACTIVATE = 0x0086
    private const val WM_NCCALCSIZE = 0x0083
    private const val WM_NCHITTEST = 0x0084
    private const val WM_NCMOUSEMOVE = 0x00A0
    private const val WM_NCLBUTTONDOWN = 0x00A1
    private const val WM_NCLBUTTONUP = 0x00A2
    private const val WM_NCLBUTTONDBLCLK = 0x00A3
    private const val WM_SYSCOMMAND = 0x0112
    private const val SC_MINIMIZE = 0xF020
    private const val SC_MAXIMIZE = 0xF030
    private const val SC_RESTORE = 0xF120
    private const val SC_CLOSE = 0xF060
    private const val WM_NCMOUSELEAVE = 0x02A2
    private const val HTCLIENT = 1
    private const val HTLEFT = 10
    private const val HTBOTTOMRIGHT = 17
    private const val HTCAPTION = 2
    private const val HTMINBUTTON = 8
    private const val HTMAXBUTTON = 9
    private const val HTCLOSE = 20
    private const val HTTOP = 12
    private const val HTTOPLEFT = 13
    private const val HTTOPRIGHT = 14
    private const val HTTRANSPARENT = -1
    private const val SM_CXSIZEFRAME = 32
    private const val SM_CYSIZEFRAME = 33
    private const val SM_CXPADDEDBORDER = 92
    private const val SWP_NOSIZE = 0x1
    private const val SWP_NOMOVE = 0x2
    private const val SWP_NOZORDER = 0x4
    private const val SWP_NOACTIVATE = 0x10
    private const val SWP_FRAMECHANGED = 0x20
    private const val SWP_SHOWWINDOW = 0x40
    private const val SW_MAXIMIZE = 3
    private const val SW_RESTORE = 9
    internal val HWND_TOPMOST = Pointer(-1)
    internal val HWND_NOTOPMOST = Pointer(-2)
    private const val MONITOR_DEFAULTTONEAREST = 2
    private const val TME_LEAVE = 0x2
    private const val TME_NONCLIENT = 0x10

    // Keep native callbacks alive only until WM_NCDESTROY. Windows can recycle a canvas handle.
    private const val WM_NCDESTROY = 0x0082
    private val procs = ConcurrentHashMap<Long, WndProc>()
    private var topHwnd: WinDef.HWND? = null

    private const val BUTTON_WIDTH_DP = 46
    private const val BUTTON_HEIGHT_DP = 36
    const val DRAG_HEIGHT_DP = 36

    private fun hwndOf(window: Window): WinDef.HWND = WinDef.HWND(Pointer(Native.getComponentID(window)))

    /** Installs the integrated title bar; returns false (and changes nothing) when it is not available */
    fun install(window: Window): Boolean {
        if (enabled) return true
        if (System.getProperty("cloudstream.titlebar") == "native") return false
        if (portable) return installPortable(window)
        val api = user ?: return false
        return runCatching {
            val hwnd = hwndOf(window)
            topHwnd = hwnd
            subclass(api, hwnd) { prev, target, msg, wp, lp -> handle(api, prev, target, msg, wp, lp) }
            refreshChildren(window)
            // recalculate the client area now: the caption disappears
            api.SetWindowPos(hwnd, null, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_FRAMECHANGED)
            maximized = api.IsZoomed(hwnd)
            invalidateGeometry()
            enabled = true
            java.awt.EventQueue.invokeLater {
                runCatching {
                    syncChildCanvasBounds(window)
                    window.invalidate()
                    window.validate()
                    window.repaint()
                }
            }
            true
        }.getOrDefault(false)
    }

    private inline fun subclass(
        api: User32Ex,
        hwnd: WinDef.HWND,
        crossinline dispatch: (Pointer, WinDef.HWND, Int, Long, Long) -> Long,
    ) {
        val id = Pointer.nativeValue(hwnd.pointer)
        installProcedure(id, api.GetWindowLongPtrW(hwnd, GWLP_WNDPROC), {
            api.SetWindowLongPtrW(hwnd, GWLP_WNDPROC, it)
        }, dispatch)
    }

    internal inline fun installProcedure(
        id: Long,
        initial: Long,
        replace: (WndProc) -> Pointer?,
        crossinline dispatch: (Pointer, WinDef.HWND, Int, Long, Long) -> Long,
    ) {
        // A message can arrive as soon as SetWindowLongPtrW installs the callback.
        check(initial != 0L)
        val proc = object : WndProc {
            @Volatile var previous = Pointer(initial)
            override fun callback(hwnd: WinDef.HWND, msg: Int, wParam: Long, lParam: Long): Long {
                try {
                    return dispatch(previous, hwnd, msg, wParam, lParam)
                } finally {
                    if (msg == WM_NCDESTROY) procs.remove(id, this)
                }
            }
        }
        if (procs.putIfAbsent(id, proc) != null) return
        try {
            proc.previous = checkNotNull(replace(proc))
        } catch (t: Throwable) {
            procs.remove(id, proc)
            throw t
        }
    }

    /**
     * Compose's canvas window decides the hit test first; it must not claim the caption area. Called again from
     * time to time because the canvas can be recreated.
     */
    fun refreshChildren(window: Window) {
        val api = user ?: return
        runCatching {
            val top = hwndOf(window)
            val found = ArrayList<WinDef.HWND>()
            api.EnumChildWindows(top, WinUser.WNDENUMPROC { h, _ ->
                val buf = CharArray(128)
                val n = api.GetClassNameW(h, buf, buf.size)
                if (n > 0 && String(buf, 0, n) == "SunAwtCanvas" &&
                    !procs.containsKey(Pointer.nativeValue(h.pointer)) &&
                    !com.lagradost.desktop.ui.screens.player.NativeVideo.isNativeCanvas(h)) found += h
                true
            }, null)
            for (child in found) {
                subclass(api, child) { prev, target, msg, wp, lp -> handleChild(api, prev, top, target, msg, wp, lp) }
            }
        }
    }

    private fun frame(api: User32Ex, hwnd: WinDef.HWND): Pair<Int, Int> {
        val dpi = runCatching { api.GetDpiForWindow(hwnd) }.getOrDefault(96).takeIf { it > 0 } ?: 96
        val padded = api.GetSystemMetricsForDpi(SM_CXPADDEDBORDER, dpi)
        return (api.GetSystemMetricsForDpi(SM_CXSIZEFRAME, dpi) + padded) to (api.GetSystemMetricsForDpi(SM_CYSIZEFRAME, dpi) + padded)
    }

    /** Reusable 24-byte native TRACKMOUSEEVENT struct for WM_NCMOUSEMOVE (eliminates per-pixel Memory malloc + Cleaner). */
    private val trackMouseMem: Memory by lazy {
        Memory(24).apply {
            setInt(0, 24)
            setInt(4, TME_LEAVE or TME_NONCLIENT)
            setInt(16, 0)
        }
    }

    /** What the screen point in [lParam] is over, for the frame window [top]. Uses cached geometry invalidated on WM_SIZE/MOVE/DPI/DISPLAYCHANGE. */
    private fun hitTest(api: User32Ex, top: WinDef.HWND, lParam: Long): Int {
        val sx = (lParam and 0xFFFF).toShort().toInt()
        val sy = ((lParam shr 16) and 0xFFFF).toShort().toInt()
        val originX: Int
        val originY: Int
        val clientW: Int
        val dpi: Int
        if (top == topHwnd) {
            synchronized(revealLock) {
                refreshGeometryLocked(api, top)
                originX = cachedOriginX
                originY = cachedOriginY
                clientW = cachedClientWidth
                dpi = cachedDpi
            }
            return classify(sx - originX, sy - originY, clientW, (if (dpi > 0) dpi else 96) / 96.0, maximized)
        }
        val origin = intArrayOf(0, 0)
        api.ClientToScreen(top, origin)
        val client = IntArray(4)
        api.GetClientRect(top, client)
        val fallbackDpi = runCatching { api.GetDpiForWindow(top) }.getOrDefault(96).takeIf { it > 0 } ?: 96
        return classify(sx - origin[0], sy - origin[1], client[2] - client[0], fallbackDpi / 96.0, api.IsZoomed(top))
    }

    private fun handleChild(api: User32Ex, prev: Pointer, top: WinDef.HWND, hwnd: WinDef.HWND, msg: Int, wParam: Long, lParam: Long): Long {
        if (msg == WM_ERASEBKGND) {
            if (runCatching { eraseBackground(api, hwnd, wParam) }.getOrDefault(false)) return 1L
        }
        if (msg == WM_NCHITTEST && (!fullscreen || revealed)) {
            try {
                // the frame window answers for the caption buttons, the drag band and the top resize edge
                if (hitTest(api, top, lParam) != HTCLIENT) return HTTRANSPARENT.toLong()
            } catch (_: Throwable) {
                // fall through to the default
            }
        }
        return api.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
    }

    fun performCaptionCommand(id: Int) {
        portableFrame?.let { f -> portableCommand(f, id); return }
        val api = user ?: return
        val hwnd = topHwnd ?: return
        val command = when (id) {
            1 -> SC_MINIMIZE
            2 -> if (fullscreen) {
                com.lagradost.desktop.runtime.AndroidRuntime.host.setFullscreen(false)
                return
            } else if (api.IsZoomed(hwnd)) SC_RESTORE else SC_MAXIMIZE
            else -> SC_CLOSE
        }
        api.PostMessageW(hwnd, WM_SYSCOMMAND, command.toLong(), 0L)
    }

    private fun handle(api: User32Ex, prev: Pointer, hwnd: WinDef.HWND, msg: Int, wParam: Long, lParam: Long): Long {
        try {
            when (msg) {
                WM_ERASEBKGND -> {
                    if (eraseBackground(api, hwnd, wParam)) return 1L
                }
                WM_SETTINGCHANGE, WM_DWMCOLORIZATIONCOLORCHANGED -> {
                    WinTheme.refreshAsync()
                }
                WM_NCACTIVATE -> {
                    // When using custom non-client frame (WM_NCCALCSIZE / DWM), DefWindowProcW with lParam = -1
                    // tells Windows to update the activation state without repainting the non-client title bar.
                    // Bypassing AwtWindow::WmNcActivate avoids acquiring AwtToolkit::GetInstance().GetTreeLock()
                    // on the AWT-Windows toolkit thread, which deadlocks with EDT during owned dialog disposal.
                    return api.DefWindowProcW(hwnd, msg, wParam, -1L)
                }
                WM_NCCALCSIZE -> if (wParam != 0L) {
                    // full screen: the client area is the whole window
                    if (fullscreen) return 0L
                    // let Windows compute the normal frame, then take the caption back for the client area
                    val params = Pointer(lParam)
                    val originalTop = params.getInt(4)
                    val result = api.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                    val zoomed = api.IsZoomed(hwnd)
                    params.setInt(4, if (zoomed) originalTop + frame(api, hwnd).second else originalTop)
                    return result
                }
                WM_SIZE -> {
                    val result = api.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                    maximized = api.IsZoomed(hwnd)
                    invalidateGeometry()
                    return result
                }
                WM_MOVE, WM_WINDOWPOSCHANGED, WM_DPICHANGED, WM_DISPLAYCHANGE -> {
                    val result = api.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                    invalidateGeometry()
                    return result
                }
                // the small window keeps the video's shape while an edge or a corner is dragged
                WM_SIZING -> if (pip && pipAspect > 0f) {
                    keepPipAspect(api, hwnd, wParam.toInt(), Pointer(lParam))
                    return 1L
                }
                WM_NCHITTEST -> {
                    val result = api.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
                    // the small window is resized by the grips of its picture, which keep its shape and let the video follow: the system's
                    // invisible border around it would resize it without the picture following
                    if (pip && result.toInt() in HTLEFT..HTBOTTOMRIGHT) return HTCLIENT.toLong()
                    if (result.toInt() != HTCLIENT || (fullscreen && !revealed)) return result
                    return hitTest(api, hwnd, lParam).toLong()
                }
                WM_NCMOUSEMOVE -> {
                    val prevHover = hover
                    val nextHover = when ((wParam and 0xFFFF).toInt()) {
                        HTMINBUTTON -> 1
                        HTMAXBUTTON -> 2
                        HTCLOSE -> 3
                        else -> 0
                    }
                    if (nextHover != prevHover) hover = nextHover
                    // ask for WM_NCMOUSELEAVE once when entering caption buttons so the highlight clears when leaving the window
                    if (nextHover != 0 && prevHover == 0) {
                        val event = trackMouseMem
                        event.setPointer(8, hwnd.pointer)
                        api.TrackMouseEvent(event)
                    }
                }
                WM_NCMOUSELEAVE -> { hover = 0; pressed = 0 }
                // the caption buttons are acted on here: the default handling does not know about them
                // the strip of the small window drags it; a double click must not maximize it
                WM_NCLBUTTONDBLCLK -> if (pip) return 0L
                WM_NCLBUTTONDOWN -> if (captionId((wParam and 0xFFFF).toInt()) != 0) {
                    pressed = captionId((wParam and 0xFFFF).toInt())
                    return 0L
                }
                WM_NCLBUTTONUP -> {
                    val id = captionId((wParam and 0xFFFF).toInt())
                    val was = pressed
                    pressed = 0
                    if (id != 0) {
                        if (id == was) {
                            performCaptionCommand(id)
                        }
                        return 0L
                    }
                }
            }
        } catch (_: Throwable) {
            // never break the window procedure
        }
        return api.CallWindowProcW(prev, hwnd, msg, wParam, lParam)
    }

    // ---------------------------------------------------------------------------------------------
    private fun captionId(hit: Int): Int = when (hit) {
        HTMINBUTTON -> 1
        HTMAXBUTTON -> 2
        HTCLOSE -> 3
        else -> 0
    }

    // ---------------------------------------------------------------------------------------------
    // full screen

    private var savedRect: IntArray? = null
    private var savedZoomed = false
    private var savedStyle = 0L

    /** Z-order anchor for fullscreen: normal non-topmost so Alt+Tab puts other apps above it while keeping fullscreen active. */
    internal fun fullscreenInsertAfter(): Pointer = HWND_NOTOPMOST

    /** Z-order anchor for picture-in-picture: always-on-top above other windows. */
    internal fun pipInsertAfter(): Pointer = HWND_TOPMOST

    /**
     * Full screen as a borderless window over the monitor the window is on, above the taskbar; leaving it puts
     * the window back (maximized again if it was). Returns false when the integrated window is not installed
     * (the caller then uses the AWT full screen).
     */
    fun setFullscreen(window: Window, on: Boolean): Boolean {
        val api = user ?: return false
        val hwnd = topHwnd ?: return false
        if (!enabled) return false
        if (on == fullscreen) return true
        if (on && pip) setPip(window, false, 1.78f)
        return runCatching {
            if (on) {
                savedZoomed = api.IsZoomed(hwnd)
                if (savedZoomed) api.ShowWindow(hwnd, SW_RESTORE)
                val rect = IntArray(4)
                api.GetWindowRect(hwnd, rect)
                savedRect = rect
                val monitor = api.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) ?: return false
                val info = Memory(40)
                info.setInt(0, 40)
                if (!api.GetMonitorInfoW(monitor, info)) return false
                val left = info.getInt(4)
                val top = info.getInt(8)
                val width = info.getInt(12) - left
                val height = info.getInt(16) - top
                // no frame at all: the system border and the shadow would show as a line around the picture
                savedStyle = api.GetWindowLongPtrW(hwnd, GWL_STYLE)
                api.SetWindowLongPtrW(hwnd, GWL_STYLE, savedStyle and (WS_CAPTION or WS_THICKFRAME).inv())
                fullscreen = true
                hover = 0
                revealed = false
                api.SetWindowPos(hwnd, fullscreenInsertAfter(), left, top, width, height, SWP_FRAMECHANGED or SWP_SHOWWINDOW)
            } else {
                fullscreen = false
                revealed = false
                if (savedStyle != 0L) api.SetWindowLongPtrW(hwnd, GWL_STYLE, savedStyle)
                val r = savedRect
                if (r != null) api.SetWindowPos(hwnd, HWND_NOTOPMOST, r[0], r[1], r[2] - r[0], r[3] - r[1], SWP_FRAMECHANGED or SWP_SHOWWINDOW)
                else api.SetWindowPos(hwnd, HWND_NOTOPMOST, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_FRAMECHANGED)
                if (savedZoomed) api.ShowWindow(hwnd, SW_MAXIMIZE)
                maximized = api.IsZoomed(hwnd)
            }
            invalidateGeometry()
            true
        }.getOrDefault(false)
    }

    private var pipSavedRect: IntArray? = null
    private var pipSavedZoomed = false
    private var pipSavedMinimum: java.awt.Dimension? = null

    /** Where the small window was when it was left (window rectangle), so that it comes back there */
    private var pipRect: IntArray? = null

    /** The picture's width in pixels the user made the small window last time */
    private var pipClientWidth = 0

    /** Width / height of the video in the small window; its window keeps this shape (0: not in picture in picture) */
    @Volatile
    private var pipAspect = 0f

    /** The bar of the small window that shows on hover (title, back to the app, close) */
    const val PIP_STRIP_DP = 30
    private const val PIP_WIDTH_DP = 440
    private const val PIP_MIN_WIDTH_DP = 240

    /** The edge of the screen's work area a dragged small window sticks to within this distance */
    private const val PIP_SNAP_DP = 16

    /**
     * Picture in picture: the window becomes a small borderless one in the corner of the screen's work area, above
     * every other window; leaving restores the size, position and maximized state. [aspect] is width / height of the video.
     * The picture fills the whole window; it is moved by dragging the picture ([pipDragBegin]) and resized by its edges and corners (the
     * window keeps the video's shape, see [keepPipAspect]).
     */
    fun setPip(window: Window, on: Boolean, aspect: Float): Boolean {
        val api = user ?: return false
        val hwnd = topHwnd ?: return false
        if (!enabled) return false
        if (on == pip) return true
        return runCatching {
            if (on) {
                if (fullscreen) setFullscreen(window, false)
                pipSavedZoomed = api.IsZoomed(hwnd)
                if (pipSavedZoomed) api.ShowWindow(hwnd, SW_RESTORE)
                val rect = IntArray(4)
                api.GetWindowRect(hwnd, rect)
                pipSavedRect = rect
                val monitor = api.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) ?: return false
                val info = Memory(40)
                info.setInt(0, 40)
                if (!api.GetMonitorInfoW(monitor, info)) return false
                val scale = (runCatching { api.GetDpiForWindow(hwnd) }.getOrDefault(96).takeIf { it > 0 } ?: 96) / 96.0
                // the window holds invisible resize borders at its left, right and bottom: the picture is what is left inside
                val (fx, fy) = frame(api, hwnd)
                pipAspect = aspect.coerceIn(1f, 2.6f)
                val workWidth = info.getInt(28) - info.getInt(20)
                val pictureWidth = (pipClientWidth.takeIf { it > 0 } ?: (PIP_WIDTH_DP * scale).toInt()).coerceIn((PIP_MIN_WIDTH_DP * scale).toInt(), (workWidth * 0.8).toInt())
                val width = pictureWidth + 2 * fx
                val height = (pictureWidth / pipAspect).toInt() + fy
                val margin = (24 * scale).toInt()
                // where it was last time, when that is still on this monitor
                val last = pipRect
                val x = last?.get(0)?.takeIf { it >= info.getInt(20) && it + width <= info.getInt(28) } ?: (info.getInt(28) - width - margin + fx)
                val y = last?.get(1)?.takeIf { it >= info.getInt(24) && it + height <= info.getInt(32) } ?: (info.getInt(32) - height - margin + fy)
                pipSavedMinimum = window.minimumSize
                window.minimumSize = java.awt.Dimension(0, 0)
                pip = true
                hover = 0
                api.SetWindowPos(hwnd, pipInsertAfter(), x, y, width, height, SWP_FRAMECHANGED or SWP_SHOWWINDOW)
            } else {
                pip = false
                pipAspect = 0f
                pipDragging = false
                val now = IntArray(4)
                if (api.GetWindowRect(hwnd, now)) {
                    pipRect = now
                    pipClientWidth = now[2] - now[0] - 2 * frame(api, hwnd).first
                }
                pipSavedMinimum?.let { window.minimumSize = it }
                val r = pipSavedRect
                if (r != null) api.SetWindowPos(hwnd, HWND_NOTOPMOST, r[0], r[1], r[2] - r[0], r[3] - r[1], SWP_FRAMECHANGED or SWP_SHOWWINDOW)
                else api.SetWindowPos(hwnd, HWND_NOTOPMOST, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_FRAMECHANGED)
                if (pipSavedZoomed) api.ShowWindow(hwnd, SW_MAXIMIZE)
                maximized = api.IsZoomed(hwnd)
            }
            invalidateGeometry()
            true
        }.getOrDefault(false)
    }

    /**
     * WM_SIZING of the small window (an edge of the system's resize border was dragged): the rectangle is corrected like [fitPip] does.
     * The small window has no such border any more (see the hit test), this stays as the safety net.
     */
    private fun keepPipAspect(api: User32Ex, hwnd: WinDef.HWND, edge: Int, rect: Pointer) {
        val r = intArrayOf(rect.getInt(0), rect.getInt(4), rect.getInt(8), rect.getInt(12))
        fitPip(api, hwnd, edge, r)
        rect.setInt(0, r[0])
        rect.setInt(4, r[1])
        rect.setInt(8, r[2])
        rect.setInt(12, r[3])
    }

    /**
     * Corrects the window rectangle [r] (left, top, right, bottom) so that the picture inside it (the window minus its invisible borders at the left,
     * right and bottom) keeps the shape of the video and is not smaller than the minimum; the edge or corner that is not being dragged stays
     * where it is. [edge] numbers as WMSZ_*: left 1, right 2, top 3, topleft 4, topright 5, bottom 6, bottomleft 7, bottomright 8.
     */
    private fun fitPip(api: User32Ex, hwnd: WinDef.HWND, edge: Int, r: IntArray) =
        fitPip(frame(api, hwnd), (runCatching { api.GetDpiForWindow(hwnd) }.getOrDefault(96).takeIf { it > 0 } ?: 96) / 96.0, edge, r)

    /** [frameInsets]: the invisible borders (left and right, bottom) as [frame] measures them; [scale]: the window's dpi / 96 */
    private fun fitPip(frameInsets: Pair<Int, Int>, scale: Double, edge: Int, r: IntArray) {
        var left = r[0]
        var top = r[1]
        var right = r[2]
        var bottom = r[3]
        val (fx, fy) = frameInsets
        var pictureWidth = right - left - 2 * fx
        var pictureHeight = bottom - top - fy
        // the top and bottom edges change the height: the width follows; every other edge or corner: the height follows the width
        if (edge == 3 || edge == 6) pictureWidth = (pictureHeight * pipAspect).toInt() else pictureHeight = (pictureWidth / pipAspect).toInt()
        val minimum = (PIP_MIN_WIDTH_DP * scale).toInt()
        if (pictureWidth < minimum) { pictureWidth = minimum; pictureHeight = (pictureWidth / pipAspect).toInt() }
        val width = pictureWidth + 2 * fx
        val height = pictureHeight + fy
        if (edge == 1 || edge == 4 || edge == 7) left = right - width else right = left + width
        if (edge == 3 || edge == 4 || edge == 5) top = bottom - height else bottom = top + height
        r[0] = left
        r[1] = top
        r[2] = right
        r[3] = bottom
    }

    // resizing the small window by dragging an edge or a corner of the picture (grips drawn by the player page), read like the move below
    private var resizeEdge = 0
    private val resizeCursor = IntArray(2)
    private val resizeWindow = IntArray(4)
    /** The widest the small window may become while it is resized: 90 % of the work area of its screen (measured once per resize) */
    private var resizeMaxWidth = Int.MAX_VALUE
    private var resizeLastRect: IntArray? = null

    /**
     * The controls window of the native video player, measured against the small window: where its edges lie relative to the window's own
     * (left, top, right, bottom). Both are placed in ONE step ([place]); before, the controls window followed through the move events a few
     * frames later and the glass bars wobbled against the picture while the window was dragged.
     */
    private val overlayDelta = IntArray(4)
    private var overlayHandle: WinDef.HWND? = null

    private fun measureOverlay(api: User32Ex, frameRect: IntArray) {
        overlayHandle = null
        val w = com.lagradost.desktop.ui.screens.player.NativeVideo.overlayWindow ?: return
        runCatching {
            if (!w.isShowing) return
            val h = hwndOf(w)
            val r = IntArray(4)
            if (!api.GetWindowRect(h, r)) return
            for (i in 0..3) overlayDelta[i] = r[i] - frameRect[i]
            overlayHandle = h
        }
    }

    /** The small window to [x], [y] (and the size [width] x [height] when given), with the controls window in the same step */
    private fun place(api: User32Ex, hwnd: WinDef.HWND, x: Int, y: Int, width: Int?, height: Int?): Boolean {
        lastPlaceBatched = false
        val flags = SWP_NOZORDER or SWP_NOACTIVATE or (if (width == null) SWP_NOSIZE else 0)
        val w = width ?: 0
        val h = height ?: 0
        val over = overlayHandle
        if (over != null) {
            val batch = api.BeginDeferWindowPos(2)
            if (batch != null) {
                val first = api.DeferWindowPos(batch, hwnd, null, x, y, w, h, flags)
                val second = first?.let {
                    api.DeferWindowPos(
                        it, over, null, x + overlayDelta[0], y + overlayDelta[1],
                        if (width == null) 0 else w + overlayDelta[2] - overlayDelta[0], if (height == null) 0 else h + overlayDelta[3] - overlayDelta[1], flags,
                    )
                }
                // a batch that failed half way is gone: place the window alone
                if (second != null && api.EndDeferWindowPos(second)) { lastPlaceBatched = true; return true }
            }
        }
        return api.SetWindowPos(hwnd, null, x, y, w, h, flags)
    }

    /** Dev / log: the last [place] put both windows in one step (false: the small window alone, or the batch was refused) */
    @Volatile
    private var lastPlaceBatched = false

    fun pipResizeBegin(edge: Int) {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        if (!pip) return
        if (pipDragging) {
            // the pointer was pressed a few pixels ago (a drag only starts after a little movement): measure from there, the window follows at once
            dragCursor.copyInto(resizeCursor)
            dragWindow.copyInto(resizeWindow)
            resizeEdge = edge
        } else {
            cursorPos(api, resizeCursor)
            resizeEdge = if (api.GetWindowRect(hwnd, resizeWindow)) edge else 0
        }
        if (resizeEdge == 0) return
        resizeLastRect = null
        measureOverlay(api, resizeWindow)
        resizeFrame = frame(api, hwnd)
        resizeScale = (runCatching { api.GetDpiForWindow(hwnd) }.getOrDefault(96).takeIf { it > 0 } ?: 96) / 96.0
        resizeMaxWidth = api.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST)?.let { monitor ->
            val info = Memory(40)
            info.setInt(0, 40)
            if (api.GetMonitorInfoW(monitor, info)) ((info.getInt(28) - info.getInt(20)) * 0.9).toInt() else null
        } ?: Int.MAX_VALUE
    }

    private var resizeFrame = 0 to 0
    private var resizeScale = 1.0

    fun pipResizeMove() {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        if (!pip || resizeEdge == 0) return
        val cursor = IntArray(2)
        if (!cursorPos(api, cursor)) return
        val dx = cursor[0] - resizeCursor[0]
        val dy = cursor[1] - resizeCursor[1]
        val r = resizeWindow.clone()
        val edge = resizeEdge
        if (edge == 1 || edge == 4 || edge == 7) r[0] += dx
        if (edge == 2 || edge == 5 || edge == 8) r[2] += dx
        if (edge == 3 || edge == 4 || edge == 5) r[1] += dy
        if (edge == 6 || edge == 7 || edge == 8) r[3] += dy
        fitPip(resizeFrame, resizeScale, edge, r)
        // not larger than the screen's work area
        if (r[2] - r[0] > resizeMaxWidth) return
        // the same rectangle as the last one: nothing to do (a fast mouse reports many positions a frame)
        val last = resizeLastRect
        if (last != null && last.contentEquals(r)) return
        resizeLastRect = r
        place(api, hwnd, r[0], r[1], r[2] - r[0], r[3] - r[1])
        pipMoved = true
    }

    fun pipResizeEnd() {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        if (resizeEdge == 0) return
        resizeEdge = 0
        val now = IntArray(4)
        if (api.GetWindowRect(hwnd, now)) {
            pipRect = now
            pipClientWidth = now[2] - now[0] - 2 * frame(api, hwnd).first
        }
    }

    // moving the small window by dragging the picture. The pointer's own position is read from Windows (the window moves under it, so the
    // position an event carries does not change), which also makes it work from the controls window of the native video player.
    private val dragCursor = IntArray(2)

    /** Dev: a pretend pointer position (screen px) used instead of the real one while dragging the small window */
    @Volatile
    var debugCursor: IntArray? = null

    private fun cursorPos(api: User32Ex, out: IntArray): Boolean {
        debugCursor?.let { out[0] = it[0]; out[1] = it[1]; return true }
        return api.GetCursorPos(out)
    }
    private val dragWindow = IntArray(4)
    private var pipDragging = false
    private var dragMoves = 0

    /** The pointer took the small window somewhere since it was pressed: that release is the end of a drag, not a click */
    @Volatile
    var pipMoved = false

    fun pipDragBegin() {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        if (!pip) return
        cursorPos(api, dragCursor)
        pipDragging = api.GetWindowRect(hwnd, dragWindow)
        dragMoves = 0
        dragLastX = Int.MIN_VALUE
        dragLastY = Int.MIN_VALUE
        dragWork = null
        pipMoved = false
        if (pipDragging) measureOverlay(api, dragWindow)
        android.util.Log.i("WinChrome", "picture in picture drag begins: pointer ${dragCursor.toList()}, window ${dragWindow.toList()}, ok $pipDragging, controls window $overlayHandle")
    }

    /** What a drag needs to know about the screen the pointer is on, measured once per screen and not at every pointer report */
    private class Work(val monitor: Long, val left: Int, val top: Int, val right: Int, val bottom: Int, val snap: Int)

    private var dragWork: Work? = null
    private var dragLastX = Int.MIN_VALUE
    private var dragLastY = Int.MIN_VALUE

    private fun workOf(api: User32Ex, hwnd: WinDef.HWND, monitor: Pointer): Work? {
        val id = Pointer.nativeValue(monitor)
        dragWork?.let { if (it.monitor == id) return it }
        val info = Memory(40)
        info.setInt(0, 40)
        if (!api.GetMonitorInfoW(monitor, info)) return null
        val scale = (runCatching { api.GetDpiForWindow(hwnd) }.getOrDefault(96).takeIf { it > 0 } ?: 96) / 96.0
        val (fx, fy) = frame(api, hwnd)
        // the work area (not under the taskbar); the invisible borders may reach over its edges
        return Work(id, info.getInt(20) - fx, info.getInt(24), info.getInt(28) + fx, info.getInt(32) + fy, (PIP_SNAP_DP * scale).toInt()).also { dragWork = it }
    }

    /** Puts the small window where the pointer has taken it: it stays on a screen and sticks to the edges of the work area it is near */
    fun pipDragMove() {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        if (!pip || !pipDragging) return
        val cursor = IntArray(2)
        if (!cursorPos(api, cursor)) return
        val width = dragWindow[2] - dragWindow[0]
        val height = dragWindow[3] - dragWindow[1]
        var x = dragWindow[0] + cursor[0] - dragCursor[0]
        var y = dragWindow[1] + cursor[1] - dragCursor[1]
        // the screen the pointer is on
        val monitor = api.MonitorFromPoint((cursor[0].toLong() and 0xFFFFFFFFL) or (cursor[1].toLong() shl 32), MONITOR_DEFAULTTONEAREST)
        val work = monitor?.let { workOf(api, hwnd, it) }
        if (work != null) {
            if (Math.abs(x - work.left) < work.snap) x = work.left
            if (Math.abs(x + width - work.right) < work.snap) x = work.right - width
            if (Math.abs(y - work.top) < work.snap) y = work.top
            if (Math.abs(y + height - work.bottom) < work.snap) y = work.bottom - height
            // the whole picture stays on the screen the pointer is on
            x = x.coerceIn(work.left, maxOf(work.left, work.right - width))
            y = y.coerceIn(work.top, maxOf(work.top, work.bottom - height))
        }
        // the same place as the last report: nothing to do (a fast mouse reports many positions in a frame)
        if (x == dragLastX && y == dragLastY) return
        dragLastX = x
        dragLastY = y
        val moved = place(api, hwnd, x, y, null, null)
        if (x != dragWindow[0] || y != dragWindow[1]) pipMoved = true
        if (dragMoves++ < 3) android.util.Log.i("WinChrome", "picture in picture drag: window to $x,$y ok $moved, with the controls window in one step: $lastPlaceBatched")
    }

    fun pipDragEnd() {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        if (!pipDragging) return
        pipDragging = false
        val now = IntArray(4)
        if (api.GetWindowRect(hwnd, now)) pipRect = now
    }

    // Moving the window by its title bar when the bar is drawn by another window: over the native video the revealed bar belongs to the controls
    // window, the frame window never sees the pointer there and so can not start the system's move. The press arrives here ([windowMoveBegin]),
    // and the window follows the pointer for as long as the left button is down (read from Windows, not from the events of a bar that may go away
    // under the pointer when a maximized window comes back to its normal size).
    private val moveCursor = IntArray(2)
    private val moveWindow = IntArray(4)
    @Volatile private var moveArmed = false
    @Volatile private var moveBegun = false
    private const val VK_LBUTTON = 0x01

    /** A window move by the title bar is under way (the bar is held up meanwhile) */
    val moving: Boolean get() = moveArmed

    fun windowMoveBegin() {
        if (portable) return // the bar moves the window itself there (Caption.kt)
        val api = user ?: return
        android.util.Log.i("WinChrome", "title bar pressed: pip=$pip fullscreen=$fullscreen armed=$moveArmed")
        if (pip || fullscreen || topHwnd == null || moveArmed) return
        if (!cursorPos(api, moveCursor)) return
        moveArmed = true
        moveBegun = false
        Thread({
            try {
                while ((api.GetAsyncKeyState(VK_LBUTTON).toInt() and 0x8000) != 0) {
                    runCatching { windowMoveStep(api) }
                    Thread.sleep(8)
                }
                runCatching { windowMoveFinish(api) }
            } finally {
                moveArmed = false
            }
        }, "window-move").apply { isDaemon = true; start() }
    }

    private fun windowMoveStep(api: User32Ex) {
        val hwnd = topHwnd ?: return
        val cursor = IntArray(2)
        if (!api.GetCursorPos(cursor)) return
        if (!moveBegun) {
            // a press without movement is a click, not a move
            if (Math.abs(cursor[0] - moveCursor[0]) < 3 && Math.abs(cursor[1] - moveCursor[1]) < 3) return
            moveBegun = true
            android.util.Log.i("WinChrome", "title bar move begins at ${moveCursor.toList()}, zoomed=${api.IsZoomed(hwnd)}")
            if (api.IsZoomed(hwnd)) {
                // as the system does: the window comes back to its normal size under the pointer, at the same part of its width
                val full = IntArray(4)
                api.GetWindowRect(hwnd, full)
                val ratio = ((moveCursor[0] - full[0]).toDouble() / (full[2] - full[0]).coerceAtLeast(1)).coerceIn(0.0, 1.0)
                api.ShowWindow(hwnd, SW_RESTORE)
                maximized = false
                val normal = IntArray(4)
                api.GetWindowRect(hwnd, normal)
                val scale = (runCatching { api.GetDpiForWindow(hwnd) }.getOrDefault(96).takeIf { it > 0 } ?: 96) / 96.0
                val x = moveCursor[0] - (ratio * (normal[2] - normal[0])).toInt()
                val y = moveCursor[1] - (BUTTON_HEIGHT_DP / 2 * scale).toInt()
                api.SetWindowPos(hwnd, null, x, y, 0, 0, SWP_NOSIZE or SWP_NOZORDER or SWP_NOACTIVATE)
                moveWindow[0] = x
                moveWindow[1] = y
                moveWindow[2] = x + (normal[2] - normal[0])
                moveWindow[3] = y + (normal[3] - normal[1])
            } else {
                api.GetWindowRect(hwnd, moveWindow)
            }
        }
        api.SetWindowPos(hwnd, null, moveWindow[0] + cursor[0] - moveCursor[0], moveWindow[1] + cursor[1] - moveCursor[1], 0, 0, SWP_NOSIZE or SWP_NOZORDER or SWP_NOACTIVATE)
    }

    /** The button was let go: at the top edge of the screen the window is maximized, as the system does for a title bar dragged there */
    private fun windowMoveFinish(api: User32Ex) {
        val hwnd = topHwnd ?: return
        if (!moveBegun) return
        val cursor = IntArray(2)
        if (!api.GetCursorPos(cursor)) return
        val monitor = api.MonitorFromPoint((cursor[0].toLong() and 0xFFFFFFFFL) or (cursor[1].toLong() shl 32), MONITOR_DEFAULTTONEAREST) ?: return
        val info = Memory(40)
        info.setInt(0, 40)
        if (!api.GetMonitorInfoW(monitor, info)) return
        // the monitor's rectangle (the work area stops under the taskbar, the top edge is the same)
        if (cursor[1] <= info.getInt(24) + 1) {
            api.ShowWindow(hwnd, SW_MAXIMIZE)
            maximized = api.IsZoomed(hwnd)
        }
    }

    /** What the pointer is over (window pixels): top resize edge, caption buttons, the drag band or the app */
    fun classify(x: Int, y: Int, width: Int, scale: Double, zoomed: Boolean): Int {
        // resize from the top edge (the system only knows the other edges now)
        val edge = (6 * scale).toInt()
        if (!zoomed && !pip && y < edge) {
            val corner = (12 * scale).toInt()
            return when {
                x < corner -> HTTOPLEFT
                x > width - corner -> HTTOPRIGHT
                else -> HTTOP
            }
        }
        // caption buttons
        val bw = (BUTTON_WIDTH_DP * scale).toInt()
        val bh = (BUTTON_HEIGHT_DP * scale).toInt()
        if (y < bh && !pip && !captionHidden) {
            val fromRight = width - x
            when {
                fromRight in 0 until bw -> return HTCLOSE
                fromRight in bw until bw * 2 -> return HTMAXBUTTON
                fromRight in bw * 2 until bw * 3 -> return HTMINBUTTON
            }
        }
        // draggable band: everything in it that is not a control. The small window has none: it is dragged by its picture (pipDragBegin), which
        // works over the video of the native player too, where the frame window never sees the pointer
        val band = if (pip) 0 else (DRAG_HEIGHT_DP * scale).toInt()
        if (y < band) {
            val inControl = noDrag.values.any { x >= it[0] && x < it[2] && y >= it[1] && y < it[3] }
            if (!inControl) return HTCAPTION
        }
        return HTCLIENT
    }

    /** The size of the window's client area in pixels, which is what the Compose scene should measure; null when unknown or while the window is minimized */
    fun clientSize(): IntArray? {
        val api = user ?: return null
        val hwnd = topHwnd ?: return null
        if (api.IsIconic(hwnd)) return null
        val r = IntArray(4)
        if (!api.GetClientRect(hwnd, r)) return null
        return intArrayOf(r[2] - r[0], r[3] - r[1]).takeIf { it[0] > 0 && it[1] > 0 }
    }

    /** Sends the window its frame and size messages again (WM_NCCALCSIZE, WM_SIZE), which is what a canvas that did not follow a resize needs */
    fun resendFrame() {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        api.SetWindowPos(hwnd, null, 0, 0, 0, 0, SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_FRAMECHANGED or 0x10)
    }

    /**
     * When a window opens maximized at fractional Windows DPI scaling, the child Compose `SunAwtCanvas` can stay stuck
     * at the smaller pre-maximized size in the top-left corner while the outer frame fills the screen. Resizes any stale
     * non-video `SunAwtCanvas` child to match the frame's client area so the swapchain catches up without un-maximizing.
     */
    fun syncChildCanvasBounds(window: Window): Boolean {
        if (portable) return false
        val api = user ?: return false
        val top = topHwnd ?: runCatching { hwndOf(window) }.getOrNull() ?: return false
        if (api.IsIconic(top)) return false
        val client = IntArray(4)
        if (!api.GetClientRect(top, client)) return false
        val cw = client[2] - client[0]
        val ch = client[3] - client[1]
        if (cw <= 0 || ch <= 0) return false
        var resized = false
        runCatching {
            api.EnumChildWindows(top, WinUser.WNDENUMPROC { h, _ ->
                val buf = CharArray(128)
                val n = api.GetClassNameW(h, buf, buf.size)
                if (n > 0 && String(buf, 0, n) == "SunAwtCanvas" &&
                    !com.lagradost.desktop.ui.screens.player.NativeVideo.isNativeCanvas(h)
                ) {
                    val childRect = IntArray(4)
                    if (api.GetClientRect(h, childRect)) {
                        val rw = childRect[2] - childRect[0]
                        val rh = childRect[3] - childRect[1]
                        if (kotlin.math.abs(cw - rw) > maxOf(48, cw / 25) || kotlin.math.abs(ch - rh) > maxOf(48, ch / 25)) {
                            api.SetWindowPos(h, null, 0, 0, cw, ch, SWP_NOZORDER or SWP_NOACTIVATE)
                            resized = true
                        }
                    }
                }
                true
            }, null)
        }
        return resized
    }

    /** Dev: maximize or restore the window */
    fun toggleMaximized(on: Boolean) {
        val api = user ?: return
        val hwnd = topHwnd ?: return
        api.ShowWindow(hwnd, if (on) 3 else 9)
        maximized = api.IsZoomed(hwnd)
        invalidateGeometry()
    }
}
