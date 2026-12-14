package com.lagradost.desktop.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.player.MpvPlayer
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.FluentTheme
import com.lagradost.desktop.ui.fluent.ScaledContent
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.delay
import java.awt.Canvas

/** Windows can reuse an HWND. Protect each canvas from chrome hooks through
 * player teardown, then forget it when AWT actually destroys its native peer.
 */
internal class VideoCanvasHandles(private val read: (Canvas) -> Long) {
    private val handles = java.util.concurrent.ConcurrentHashMap<Canvas, Long>()

    fun watch(c: Canvas) {
        c.addHierarchyListener { event ->
            if (event.changeFlags and java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L) {
                if (c.isDisplayable) handle(c) else handles.remove(c)
            }
        }
        if (c.isDisplayable) handle(c)
    }

    fun handle(c: Canvas): Long {
        if (!c.isDisplayable) return 0L
        handles[c]?.let { return it }
        val value = read(c)
        if (value == 0L) return 0L
        handles.putIfAbsent(c, value)?.let { return it }
        // The player worker can finish a lookup after an EDT removal.
        if (!c.isDisplayable) {
            handles.remove(c, value)
            return 0L
        }
        return value
    }

    operator fun contains(value: Long): Boolean = handles.containsValue(value)
}

/**
 * The native video player (beta): mpv draws with its own GPU renderer into a window of its own (a canvas of the page, so it moves and resizes with
 * the app) and the controls are a second, transparent window above it, because a window of the graphics card can not be drawn over by the app's
 * own surface. Tested in `tools/EmbedProto.kt`; SwingPanel's "interop blending" does not show such a window, an owned transparent window does.
 */
object NativeVideo {
    /** The canvas mpv draws into while a native video page is open */
    var canvas by mutableStateOf<Canvas?>(null)

    private val canvasHandles = VideoCanvasHandles { c ->
        runCatching { Pointer.nativeValue(Native.getComponentPointer(c)) }.getOrDefault(0L)
    }

    val canvasHwnd: Long get() = canvas?.let(canvasHandles::handle) ?: 0L

    internal fun watchCanvas(c: Canvas) = canvasHandles.watch(c)

    /** The video's window is on the page (it is added a moment after the page opens, see [NativeVideoHost]) and covers the window's own picture */
    var hostAdded by mutableStateOf(false)

    /** The controls window is up: dialogs and messages are drawn there then (the main window's own layer is behind the video) */
    var overlayActive by mutableStateOf(false)

    /**
     * The controls window has drawn its first frames at its place over the video. Until then the video's window stays hidden and the loading screen is
     * drawn by the main window: the video's window used to be shown first (a black plate for ~0.6 s, then the picture with a corner not yet covered,
     * then the loading screen over a picture that was already playing, then the picture again).
     */
    var overlayPainted by mutableStateOf(false)

    /** The player page has drawn its first frames: only then is the controls window shown (shown while the first page of a run was still being built, it stood
     *  there unpainted, one white frame) */
    @Volatile
    var pageDrawn = false

    /** The controls window itself, so the small window can be moved together with it (see WinChrome.place) */
    @Volatile
    var overlayWindow: java.awt.Window? = null

    /** The native renderer could not be used; the compatible player is used for the rest of this run */
    var broken by mutableStateOf(false)

    fun available(): Boolean = DesktopPlatform.isWindows && Appearance.nativePlayer && !broken && com.lagradost.desktop.platform.Graphics.gpuVideoAllowed


    private interface ClassApi : com.sun.jna.win32.StdCallLibrary {
        fun SetClassLongPtrW(h: Pointer, index: Int, value: Pointer?): Pointer?
        fun GetStockObject(index: Int): Pointer?
    }

    private val classApi: ClassApi? by lazy {
        if (!DesktopPlatform.isWindows) null
        else runCatching { Native.load("user32", ClassApi::class.java) }.getOrNull()
    }
    private val gdiApi: ClassApi? by lazy {
        if (!DesktopPlatform.isWindows) null
        else runCatching { Native.load("gdi32", ClassApi::class.java) }.getOrNull()
    }

    /**
     * Done once at the start (see Warmups): a throwaway window of the video window's kind, off screen, gives that window class its black brush, so
     * that the first video of a run does not open with the white the very first window of the class shows (measured: pure white for about 0.4 s).
     */
    fun warmUp() {
        if (!DesktopPlatform.isWindows || !com.lagradost.desktop.platform.Graphics.gpuVideoAllowed) return
        java.awt.EventQueue.invokeLater {
            runCatching {
                val w = javax.swing.JWindow()
                try {
                    val c = Canvas().apply { background = java.awt.Color.BLACK }
                    w.add(c)
                    w.setBounds(-32000, -32000, 1, 1)
                    w.addNotify() // the windows exist, nothing is shown
                    blackBrush(c)
                } finally {
                    w.dispose()
                }
            }
        }
    }

    private interface SolidBrushApi : com.sun.jna.win32.StdCallLibrary {
        fun CreateSolidBrush(colorRef: Int): Pointer?
        fun DeleteObject(h: Pointer): Boolean
    }

    private val brushApi: SolidBrushApi? by lazy {
        if (!DesktopPlatform.isWindows) null
        else runCatching { Native.load("gdi32", SolidBrushApi::class.java) }.getOrNull()
    }
    private var mainBrush: Pointer? = null

    /**
     * The background brush of the app window's class is the page colour. A child window that appears (the video's) invalidates the part of the window it
     * does not cover and Windows erases it with the class brush, which is white, until the window's own Direct3D picture is presented again (one frame): on
     * the first video of a run that showed as a half-white frame as the page changed (measured with a real-screen capture: left half white, right half
     * the black video window, the frame before still the Home page, the one after black). In the colour of the page there is nothing to see.
     */
    fun paintClassBackground(window: java.awt.Window, argb: Int) {
        if (!DesktopPlatform.isWindows) return
        runCatching {
            val h = Native.getComponentPointer(window) ?: return
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            val brush = brushApi?.CreateSolidBrush((b shl 16) or (g shl 8) or r) ?: return
            val old = classApi?.SetClassLongPtrW(h, -10, brush) // GCLP_HBRBACKGROUND
            mainBrush?.let { brushApi?.DeleteObject(it) }
            mainBrush = brush
            if (old == null) return
        }
    }

    /** The window's own background brush is black from its first paint (a new window of the default class is white until something paints it) */
    fun blackBrush(c: java.awt.Component) {
        if (!DesktopPlatform.isWindows) return
        runCatching {
            val h = Native.getComponentPointer(c) ?: return
            val brush = gdiApi?.GetStockObject(4) ?: return // BLACK_BRUSH
            classApi?.SetClassLongPtrW(h, -10, brush) // GCLP_HBRBACKGROUND
        }
    }

    /** Checks whether [h] is the canvas window mpv draws into, so WinChrome does not subclass it */
    fun isNativeCanvas(h: com.sun.jna.platform.win32.WinDef.HWND?): Boolean {
        if (h == null) return false
        val hwndVal = Pointer.nativeValue(h.pointer)
        return hwndVal != 0L && (hwndVal in canvasHandles || hwndVal == canvasHwnd)
    }

    private val win32Executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "native-video-win32").apply { isDaemon = true }
    }
    private val fitChildrenPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lastFitLog = java.util.concurrent.atomic.AtomicLong(0L)

    /** Runs a Win32 task on the dedicated off-EDT worker thread. */
    internal fun runOffEdt(task: () -> Unit) {
        win32Executor.execute { runCatching(task) }
    }

    /**
     * Schedules [fitChildren] on the dedicated off-EDT Win32 worker, coalescing rapid resize bursts.
     */
    fun fitChildrenAsync() {
        if (!DesktopPlatform.isWindows || canvasHwnd == 0L) return
        if (!fitChildrenPending.compareAndSet(false, true)) return
        win32Executor.execute {
            fitChildrenPending.set(false)
            fitChildrenNow()
        }
    }

    /**
     * mpv's own window is a child of the canvas and keeps the size it was given at its start. After the page's window was enlarged, shrunk or
     * snapped it could stay at the old size: the picture sat too low and was cut at the bottom (a report with a 1246 x 764 window and a video
     * window of 1246 x 828). Every child of the canvas is put back to the canvas's client size when it differs.
     * Never executes Win32 calls on the AWT EDT; EDT callers are dispatched to the dedicated Win32 worker.
     */
    fun fitChildren() {
        if (!DesktopPlatform.isWindows) return
        if (java.awt.EventQueue.isDispatchThread()) {
            fitChildrenAsync()
            return
        }
        fitChildrenNow()
    }

    private fun fitChildrenNow() {
        if (!DesktopPlatform.isWindows) return
        val parentPtr = canvasHwnd.takeIf { it != 0L } ?: return
        runCatching {
            val u = com.sun.jna.platform.win32.User32.INSTANCE
            val parent = com.sun.jna.platform.win32.WinDef.HWND(Pointer(parentPtr))
            val client = com.sun.jna.platform.win32.WinDef.RECT()
            if (!u.GetClientRect(parent, client)) return
            val w = client.right - client.left
            val h = client.bottom - client.top
            if (w <= 0 || h <= 0) return
            u.EnumChildWindows(parent, { child, _ ->
                // direct children only (mpv's window), not what it may hold itself
                if (Pointer.nativeValue(u.GetParent(child)?.pointer ?: Pointer.NULL) == parentPtr) {
                    val r = com.sun.jna.platform.win32.WinDef.RECT()
                    if (u.GetClientRect(child, r)) {
                        val cw = r.right - r.left
                        val ch = r.bottom - r.top
                        if (cw != w || ch != h) {
                            u.SetWindowPos(child, null, 0, 0, w, h, 0x0004 or 0x0010) // SWP_NOZORDER | SWP_NOACTIVATE
                            val now = System.currentTimeMillis()
                            val prev = lastFitLog.get()
                            if (now - prev > 5_000 && lastFitLog.compareAndSet(prev, now)) {
                                android.util.Log.i("NativeVideo", "video window was ${cw}x$ch, canvas is ${w}x$h: resized")
                            }
                        }
                    }
                }
                true
            }, null)
        }
    }

    /** The window handle of [canvas] for mpv; waits up to 3 s for the canvas to have a window (never on the UI thread: 0 then) */
    fun handle(): Long {
        val deadline = System.currentTimeMillis() + 3_000
        while (true) {
            val handle = canvasHwnd
            if (handle != 0L) return handle
            if (System.currentTimeMillis() > deadline || java.awt.EventQueue.isDispatchThread()) return 0L
            Thread.sleep(50)
        }
    }
}

/**
 * The video window: fills its place on the page. It stays hidden until [visible] (the first picture is there): a window of its own shows white
 * for a moment when it opens (measured: about 0.4 s of pure white after Play) and the loading screen of the page is seen instead.
 */
@Composable
fun NativeVideoHost(modifier: Modifier, visible: Boolean = true) {
    val canvas = remember {
        Canvas().apply {
            isVisible = false
            background = java.awt.Color.BLACK
            NativeVideo.watchCanvas(this)
            addHierarchyListener { if (isDisplayable) NativeVideo.blackBrush(this) }
        }
    }
    DisposableEffect(canvas) {
        NativeVideo.canvas = canvas
        MpvPlayer.nativeWindow = NativeVideo::handle
        onDispose {
            if (NativeVideo.canvas === canvas) {
                NativeVideo.canvas = null
                // A replacement host may already own the active player during navigation.
                MpvPlayer.nativeWindow = null
                MpvPlayer.active?.detachNativeWindow()
            }
        }
    }
    // The video window exists from the start (mpv asks for its handle when the page opens, on the UI thread) but is not SHOWN until the page's first
    // composition is done. On the first video of a run that composition is heavy (the code of the whole player is loaded, 250 ms and more with the UI
    // thread busy), and a window of its own that is shown in the middle of it stands on the screen unpainted, plain white, until the thread is free
    // again (measured: the whole window white for 250 to 370 ms in 3 of 5 first videos; a second video was clean).
    var added by remember { mutableStateOf(false) }
    // the panel that holds the video's window: black at first, hidden while the main window shows the loading screen, shown again with the video
    val panel = remember {
        javax.swing.JPanel(null).apply {
            background = java.awt.Color.BLACK; isOpaque = true
            // no layout manager: the hidden video window keeps the panel's size (mpv makes its picture at that size before it is shown)
            add(canvas)
            addComponentListener(object : java.awt.event.ComponentAdapter() {
                override fun componentResized(e: java.awt.event.ComponentEvent?) { canvas.setBounds(0, 0, width, height) }
            })
        }
    }
    // see-through only after the page has drawn (the loading screen under it): from the start it showed white while the page was being built
    var seeThrough by remember { mutableStateOf(false) }
    // the containers made black for the player and their own colours, given back when the page goes
    var darkened by remember { mutableStateOf<List<Pair<java.awt.Component, java.awt.Color?>>>(emptyList()) }
    DisposableEffect(Unit) { onDispose { NativeVideo.pageDrawn = false } }
    DisposableEffect(Unit) { onDispose { darkened.forEach { (c, color) -> runCatching { c.background = color } } } }
    LaunchedEffect(canvas) {
        withFrameNanos { }; withFrameNanos { }
        NativeVideo.pageDrawn = true
        // the page has drawn its first frames (the loading screen): the black panel steps aside so it is seen (hidden before that, the window's
        // unpainted white showed for ~0.4 s while the page was being built)
        // (the containers behind it are made black first: their default grey-white showed for two frames when the panel stepped aside)
        val behind = generateSequence(panel.parent) { it.parent }.takeWhile { it !is java.awt.Window }.toList()
        val before = behind.map { it.background }
        behind.forEach { it.background = java.awt.Color.BLACK }
        darkened = behind.zip(before)
        panel.isVisible = false
        seeThrough = true
        // shown once the controls window (with the same loading screen) lies over it, or after 1.5 s whatever happens (no controls window at all)
        val start = System.currentTimeMillis()
        while (!NativeVideo.overlayPainted && System.currentTimeMillis() - start < 1_500) delay(16)
        canvas.setBounds(0, 0, panel.width, panel.height)
        canvas.isVisible = true
        panel.isVisible = true
        added = true
    }
    DisposableEffect(added) {
        NativeVideo.hostAdded = added
        onDispose { NativeVideo.hostAdded = false }
    }
    // a black panel around the video window (the default one is light grey) and the window's own background brush black (the default one is white):
    // both showed as a bright flash for about 0.4 s when the page opened
    SwingPanel(
        factory = { panel },
        modifier = modifier, background = if (seeThrough && !added) androidx.compose.ui.graphics.Color.Transparent else androidx.compose.ui.graphics.Color.Black,
    )
}

/** Where the video window is on the screen (its panel's place when it is hidden); null while the page is not on screen */
private fun videoOrigin(canvas: Canvas): java.awt.Point? {
    if (canvas.isShowing) return canvas.locationOnScreen
    // hidden (it is until the controls window has drawn): the first showing window above it, plus the offsets on the way
    var x = canvas.x
    var y = canvas.y
    var c: java.awt.Component? = canvas.parent
    while (c != null && !c.isShowing) { x += c.x; y += c.y; c = c.parent }
    if (c == null) return null
    return c.locationOnScreen.also { it.translate(x, y) }
}

internal fun isOverlayOwnerPaused(window: java.awt.Window?): Boolean {
    if (window == null || !window.isShowing) return true
    if (window is java.awt.Frame && (window.extendedState and java.awt.Frame.ICONIFIED) != 0) return true
    return false
}

internal class RecursiveContainerWatcher(
    private val root: java.awt.Container,
    private val onChildAdded: () -> Unit,
) {
    private val watched = LinkedHashSet<java.awt.Container>()
    private val listener = object : java.awt.event.ContainerListener {
        override fun componentAdded(e: java.awt.event.ContainerEvent?) {
            (e?.child as? java.awt.Container)?.let { attachTree(it) }
            onChildAdded()
        }

        override fun componentRemoved(e: java.awt.event.ContainerEvent?) {
            (e?.child as? java.awt.Container)?.let { detachTree(it) }
        }
    }

    fun attach() {
        attachTree(root)
    }

    fun detach() {
        val snapshot = synchronized(watched) {
            val copy = watched.toList()
            watched.clear()
            copy
        }
        snapshot.forEach { it.removeContainerListener(listener) }
    }

    private fun attachTree(container: java.awt.Container) {
        val added = synchronized(watched) { watched.add(container) }
        if (added) container.addContainerListener(listener)
        container.components.forEach { child ->
            if (child is java.awt.Container) attachTree(child)
        }
    }

    private fun detachTree(container: java.awt.Container) {
        val removed = synchronized(watched) { watched.remove(container) }
        if (removed) container.removeContainerListener(listener)
        container.components.forEach { child ->
            if (child is java.awt.Container) detachTree(child)
        }
    }
}

private fun applyBounds(d: java.awt.Window, position: WindowPosition, size: DpSize) {
    if (position !is WindowPosition.Absolute || !size.isSpecified) return
    val x = position.x.value.toInt(); val y = position.y.value.toInt()
    val w = size.width.value.toInt(); val h = size.height.value.toInt()
    if (w > 0 && h > 0 && (d.x != x || d.y != y || d.width != w || d.height != h)) d.setBounds(x, y, w, h)
}

/** EDT-only. A window being drawn off screen is already available for playback.
 * Cancelling the timer on checkout prevents it from hiding live controls.
 */
internal class IdleOverlay<W : java.awt.Window>(
    private val idleMs: Int = 90_000,
    private val warmMs: Int = 400,
) {
    private var window: W? = null
    private var timer: javax.swing.Timer? = null
    val occupied get() = window != null

    fun take(): W? {
        timer?.stop()
        timer = null
        val result = window
        window = null
        if (result?.isVisible == true) result.isVisible = false
        return result
    }

    fun keep(d: W, warming: Boolean = false) {
        if (occupied || !d.isDisplayable) {
            d.dispose()
            return
        }
        window = d
        timer = javax.swing.Timer(if (warming) warmMs else idleMs) { event ->
            if (timer !== event.source) return@Timer
            if (warming) {
                take()
                keep(d)
            } else {
                take()?.dispose()
            }
        }.apply { isRepeats = false; start() }
    }
}

/**
 * The controls window is made once and kept, hidden, between videos. A new one for every video meant a new Direct3D device, swap chain and first
 * draw on the UI thread each time the video page opened: measured with the GPU player, 380 ms on the first video of a run, then 138 ms and 1.2 s
 * on the next ones (the shake of the switch into a video that never went away). After 10 minutes without a video the window is let go.
 * -Dcloudstream.overlaypool=off makes a new window every time, as before.
 */
internal object OverlayPool {
    private val idle = IdleOverlay<androidx.compose.ui.awt.ComposeDialog>()

    fun acquire(owner: java.awt.Window?): androidx.compose.ui.awt.ComposeDialog {
        idle.take()?.let { d ->
            if (d.isDisplayable && d.owner === owner) return d
            d.dispose()
        }
        return androidx.compose.ui.awt.ComposeDialog(owner, java.awt.Dialog.ModalityType.MODELESS).apply {
            isUndecorated = true
            isTransparent = true
            isResizable = false
        }
    }

    fun release(d: androidx.compose.ui.awt.ComposeDialog) {
        d.isVisible = false
        // the page's controls end with the page (their effects stop now); the window and its drawing surface stay briefly for quick next-episode reuse
        runCatching { d.setContent { } }
        if (System.getProperty("cloudstream.overlaypool") == "off" || com.lagradost.desktop.ui.fluent.Appearance.light) {
            d.dispose()
        } else {
            idle.keep(d)
        }
    }

    /** Disposes any hidden pooled overlay window immediately (called when the app is minimized). */
    fun trimIdle() {
        val dispose = {
            idle.take()?.dispose()
            Unit
        }
        if (java.awt.EventQueue.isDispatchThread()) dispose() else java.awt.EventQueue.invokeLater(dispose)
    }

    /**
     * The first video's window, made ahead (UI thread, while Home is calm; see ScreenWarmup): shown for a moment far off screen, small and without
     * the focus, so its Direct3D device and first frame are done, then kept hidden. Measured without it: 198 ms on the first video after a start.
     */
    fun prewarm(owner: java.awt.Window) {
        if (idle.occupied || System.getProperty("cloudstream.overlaypool") == "off") return
        val d = acquire(owner)
        runCatching {
            d.focusableWindowState = false
            d.isAutoRequestFocus = false
            d.setBounds(-32000, -32000, 64, 64)
            d.setContent { }
            d.isVisible = true
        }.onFailure { d.dispose(); return }
        idle.keep(d, warming = true)
    }
}

/**
 * The controls window: transparent, owned by the main window (so it is always above it and goes with it when it is minimised), kept exactly over
 * the video. It does not take the keyboard focus unless [focusable] (a dialog with a text field is open): the keys stay with the main window.
 */
@Composable
fun NativeOverlayWindow(focusable: Boolean, content: @Composable () -> Unit) {
    val canvas = NativeVideo.canvas ?: return
    // -Dcloudstream.overlaytest=gone: the controls window is never made (ControlsGuard has to give up on it)
    if (System.getProperty("cloudstream.overlaytest") == "gone") return
    // the window is not shown before it has its place over the video: it used to appear small at the top left of the screen and then jump
    var placed by remember(canvas) { mutableStateOf(false) }
    val state = rememberDialogState(
        position = runCatching { videoOrigin(canvas)?.let { WindowPosition(it.x.dp, it.y.dp) } }.getOrNull() ?: WindowPosition(0.dp, 0.dp),
        size = if (canvas.width > 0 && canvas.height > 0) DpSize(canvas.width.dp, canvas.height.dp) else DpSize(400.dp, 300.dp),
    )
    // the real window of the controls (to put its bounds right by hand when the dialog state and the window disagree)
    val shown = remember(canvas) { arrayOfNulls<java.awt.Window>(1) }
    // -Dcloudstream.overlaytest=hidden / blind breaks the controls window on purpose, to test ControlsGuard (it must put it right or give it up)
    val overlayTest = remember { System.getProperty("cloudstream.overlaytest") }
    // the window belongs to the app's window (above it, minimised with it)
    val owner = remember(canvas) {
        javax.swing.SwingUtilities.getWindowAncestor(canvas) ?: java.awt.Window.getWindows().firstOrNull { it is androidx.compose.ui.awt.ComposeWindow && it.isShowing }
    }
    val position = state.position
    val size = state.size
    DialogWindow(
        visible = placed && overlayTest != "hidden",
        // the overlay window takes OS focus for dialogs (Search subtitles, Subtitle style, Keyboard shortcuts) and menu text boxes:
        // forward keys here too so shortcut recording, Esc/Enter in dialogs and player shortcuts keep working
        onPreviewKeyEvent = preview@{ e ->
            KeyRecorder.listener?.let { return@preview it(e) }
            com.lagradost.desktop.ui.fluent.InputMode.lastInputAt = System.currentTimeMillis()
            if (com.lagradost.desktop.ui.shell.PinLock.covered) return@preview false
            // forward keys for both Compose Overlays and Android dialogs (e.g. QualityProfileDialog) hosted in the overlay window
            if (hasPlayerModalDialog()) {
                return@preview com.lagradost.desktop.NativeKeys.onPreviewKey(e)
            }
            if (e.key == Key.Escape) return@preview false
            if (e.type == KeyEventType.KeyUp) {
                val r = PlayerKeys.handler?.invoke(e) == true
                PlayerKeys.observe(e)
                r
            } else {
                PlayerKeys.observe(e)
                if (e.type == KeyEventType.KeyDown) {
                    if (e.key == Key.F11) {
                        val host = com.lagradost.desktop.runtime.AndroidRuntime.host
                        host.setFullscreen(!host.isFullscreen())
                        true
                    } else PlayerKeys.handler?.invoke(e) == true
                } else false
            }
        },
        onKeyEvent = { e ->
            if (hasPlayerModalDialog()) {
                com.lagradost.desktop.NativeKeys.onKey(e)
            } else if (e.key == Key.Escape) {
                PlayerKeys.handler?.invoke(e) == true
            } else false
        },
        // one window kept for every video (see OverlayPool), not a new one per video
        create = { OverlayPool.acquire(owner).also { applyBounds(it, position, size) } },
        dispose = { OverlayPool.release(it) },
        update = { d ->
            if (d.focusableWindowState != focusable) d.focusableWindowState = focusable
            applyBounds(d, position, size)
        },
    ) {
        shown[0] = window
        // drawn at its place: the video's window may be shown under it now (see NativeVideo.overlayPainted)
        LaunchedEffect(placed) {
            if (placed) { withFrameNanos { }; withFrameNanos { }; delay(32); NativeVideo.overlayPainted = true }
        }
        DisposableEffect(Unit) { onDispose { NativeVideo.overlayPainted = false } }
        // a new window of this class is white until something paints it (the first frame of the first video of a run showed it as one half-white frame at the
        // moment the page changes): its own background brush is black from its first paint, like the video's window
        remember(window) {
            // the window is used again by the next video: its listener is added once
            if (window.rootPane.getClientProperty("cs.blackBrush") == null) {
                window.rootPane.putClientProperty("cs.blackBrush", true)
                window.addHierarchyListener { if (window.isDisplayable) NativeVideo.blackBrush(window) }
            }
            if (window.isDisplayable) NativeVideo.blackBrush(window)
        }
        // NOT here: a fade-in with window.opacity (0 until the first frames, then 1). On the owner's PC (measured 2026-10-22 with real mouse and touch input)
        // the see-through window was click-through after it: Windows gave every click to the window below, so no button worked and no controls showed. The
        // white flash of the first video is cured by what NativeVideoHost and EvenPixels.hold do, not by this.
        // the controls window is what a finger touches over a native video: register once on displayability and on child additions (off-EDT)
        DisposableEffect(window, overlayTest) {
            if (!DesktopPlatform.isWindows) return@DisposableEffect onDispose {}
            fun registerTouchAndTestHook() {
                if (!window.isDisplayable) return
                com.lagradost.desktop.platform.WindowsTouch.installAsync(window)
                if (overlayTest == "blind") {
                    NativeVideo.runOffEdt {
                        com.lagradost.desktop.platform.WinProbe.makeClickThrough(com.lagradost.desktop.platform.WinProbe.handleOf(window))
                    }
                }
            }
            val displayListener = java.awt.event.HierarchyListener { e ->
                if ((e.changeFlags and java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED.toLong()) != 0L && window.isDisplayable) {
                    registerTouchAndTestHook()
                }
            }
            val containerWatcher = RecursiveContainerWatcher(window) {
                registerTouchAndTestHook()
            }
            window.addHierarchyListener(displayListener)
            containerWatcher.attach()
            if (window.isDisplayable) registerTouchAndTestHook()
            onDispose {
                window.removeHierarchyListener(displayListener)
                containerWatcher.detach()
            }
        }
        LaunchedEffect(placed, overlayTest) {
            if (placed && overlayTest == "blind" && DesktopPlatform.isWindows) {
                NativeVideo.runOffEdt {
                    com.lagradost.desktop.platform.WinProbe.makeClickThrough(com.lagradost.desktop.platform.WinProbe.handleOf(window))
                }
            }
        }
        // a picture of a whole number of pixels at 125 / 150 / 175 %: the 1 px edges of the glass pills and menus are not smeared by a stretch
        remember(window) { com.lagradost.desktop.platform.EvenPixels.install(window) }
        // a subtitle file or a video dropped on the video (this window is over it)
        LaunchedEffect(window) { delay(500); com.lagradost.desktop.ui.DropOpen.install(window) }
        DisposableEffect(Unit) {
            // Compose makes a dialog window modal, and a modal one DISABLES the window it belongs to: the app's window could not be brought
            // back from the taskbar, did not take the keys, and closing the modal dialog (leaving the page, above all from full screen) was
            // what froze the app. This is only a layer over the video: a modeless one is all that is needed.
            val d = window
            if (d.modalityType != java.awt.Dialog.ModalityType.MODELESS) {
                val wasVisible = d.isVisible
                if (wasVisible) d.isVisible = false
                d.modalityType = java.awt.Dialog.ModalityType.MODELESS
                if (wasVisible) d.isVisible = true
            }
            NativeVideo.overlayActive = true
            NativeVideo.overlayWindow = d
            val focusListener = object : java.awt.event.WindowAdapter() {
                override fun windowGainedFocus(e: java.awt.event.WindowEvent) = com.lagradost.desktop.DesktopLifecycle.windowFocus(true)
                override fun windowLostFocus(e: java.awt.event.WindowEvent) {
                    if (e.oppositeWindow === com.lagradost.desktop.ui.DesktopUiHost.window) return
                    com.lagradost.desktop.DesktopLifecycle.windowFocus(false)
                }
            }
            d.addWindowFocusListener(focusListener)
            onDispose {
                d.removeWindowFocusListener(focusListener)
                NativeVideo.overlayActive = false
                if (NativeVideo.overlayWindow === d) NativeVideo.overlayWindow = null
            }
        }
        FluentTheme {
            androidx.compose.foundation.layout.Box {
                ScaledContent { content() }
                // the video under this window is darkened with the rest of the app
                com.lagradost.desktop.ui.DropHint()
                com.lagradost.desktop.ui.fluent.DimmerLayer()
            }
        }
    }
    // The window follows the video's place via AWT lifecycle events (ComponentListener, HierarchyBoundsListener, WindowStateListener,
    // WindowFocusListener) with zero idle polling once placed, and pauses sync while the owning window is hidden or iconified.
    LaunchedEffect(canvas) {
        var lastX = Int.MIN_VALUE; var lastY = 0; var lastW = 0; var lastH = 0
        var paused = false
        val openedAt = System.currentTimeMillis()
        val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val pendingRestore = java.util.concurrent.atomic.AtomicBoolean(false)
        val componentListener = object : java.awt.event.ComponentAdapter() {
            override fun componentMoved(e: java.awt.event.ComponentEvent?) { wake.trySend(Unit) }
            override fun componentResized(e: java.awt.event.ComponentEvent?) { wake.trySend(Unit) }
            override fun componentShown(e: java.awt.event.ComponentEvent?) { wake.trySend(Unit) }
            override fun componentHidden(e: java.awt.event.ComponentEvent?) { wake.trySend(Unit) }
        }
        val hierarchyBoundsListener = object : java.awt.event.HierarchyBoundsAdapter() {
            override fun ancestorMoved(e: java.awt.event.HierarchyEvent?) { wake.trySend(Unit) }
            override fun ancestorResized(e: java.awt.event.HierarchyEvent?) { wake.trySend(Unit) }
        }
        val hierarchyListener = java.awt.event.HierarchyListener { e ->
            val mask = java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() or
                java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() or
                java.awt.event.HierarchyEvent.PARENT_CHANGED.toLong()
            if ((e.changeFlags and mask) != 0L) wake.trySend(Unit)
        }
        val windowStateListener = java.awt.event.WindowStateListener { e ->
            if ((e.oldState and java.awt.Frame.ICONIFIED) != 0 && (e.newState and java.awt.Frame.ICONIFIED) == 0) {
                pendingRestore.set(true)
            }
            wake.trySend(Unit)
        }
        val windowFocusListener = object : java.awt.event.WindowAdapter() {
            override fun windowGainedFocus(e: java.awt.event.WindowEvent?) { wake.trySend(Unit) }
            override fun windowLostFocus(e: java.awt.event.WindowEvent?) { wake.trySend(Unit) }
        }
        val trackedWindow = javax.swing.SwingUtilities.getWindowAncestor(canvas) ?: owner
        val chain = LinkedHashSet<java.awt.Component>().apply {
            generateSequence<java.awt.Component>(canvas) { it.parent }.forEach { add(it) }
            trackedWindow?.let { add(it) }
        }.toList()
        chain.forEach { it.addComponentListener(componentListener) }
        canvas.addHierarchyBoundsListener(hierarchyBoundsListener)
        canvas.addHierarchyListener(hierarchyListener)
        trackedWindow?.addWindowStateListener(windowStateListener)
        trackedWindow?.addWindowFocusListener(windowFocusListener)
        try {
            while (true) {
                val activeOwner = javax.swing.SwingUtilities.getWindowAncestor(canvas) ?: trackedWindow
                val ownerPaused = isOverlayOwnerPaused(activeOwner)
                if (ownerPaused) {
                    paused = true
                } else {
                    val restored = paused || pendingRestore.getAndSet(false)
                    paused = false
                    var shouldFitChildren = restored
                    runCatching {
                        val at = videoOrigin(canvas)
                        if (at != null) {
                            if (at.x != lastX || at.y != lastY) {
                                state.position = WindowPosition(at.x.dp, at.y.dp)
                                lastX = at.x; lastY = at.y
                            }
                            val sizeChanged = canvas.width != lastW || canvas.height != lastH
                            if (sizeChanged) {
                                state.size = DpSize(canvas.width.dp, canvas.height.dp)
                                lastW = canvas.width; lastH = canvas.height
                                if (lastW > 0 && lastH > 0) shouldFitChildren = true
                            }
                            // in place: let the window take its bounds, then show it
                            if (!placed && lastW > 0 && lastH > 0 && NativeVideo.pageDrawn) {
                                delay(80); placed = true
                                shouldFitChildren = true
                                android.util.Log.i("NativeVideo", "controls window placed ${System.currentTimeMillis() - openedAt} ms after the page opened (${lastW}x$lastH at $lastX,$lastY)")
                            }
                            // the window itself must have the bounds of the video: after a maximise, a snap or a move to another display the
                            // state said the right thing and the window kept its old size (the controls then covered only a part of the picture)
                            if (placed) shown[0]?.let { w ->
                                if (lastW > 0 && lastH > 0 && (w.x != at.x || w.y != at.y || w.width != lastW || w.height != lastH)) {
                                    w.setBounds(at.x, at.y, lastW, lastH)
                                }
                            }
                        }
                        // Never leave the page without its controls: a controls window that is still not placed after 1.5 s (the video panel is not
                        // shown or has no size yet) is put over the app window's client area, and the listeners above correct it as soon as the video's
                        // own place is known. Without it the video played with nothing to click and no title bar, and only the taskbar could end it.
                        if (!placed && System.currentTimeMillis() - openedAt > 1_500) {
                            val top = activeOwner
                            if (top != null && top.isShowing && top.width > 0 && top.height > 0) {
                                val origin = top.locationOnScreen
                                val ins = top.insets
                                val x = origin.x + ins.left; val y = origin.y + ins.top
                                val w = top.width - ins.left - ins.right; val h = top.height - ins.top - ins.bottom
                                if (w > 0 && h > 0) {
                                    state.position = WindowPosition(x.dp, y.dp); state.size = DpSize(w.dp, h.dp)
                                    lastX = x; lastY = y; lastW = w; lastH = h
                                    android.util.Log.w("NativeVideo", "controls window not placed after 1.5 s (canvas showing=${canvas.isShowing}, size=${canvas.width}x${canvas.height}): placed over the window ${w}x$h at $x,$y")
                                    delay(80); placed = true
                                    shouldFitChildren = true
                                }
                            }
                        }
                    }
                    if (shouldFitChildren) NativeVideo.fitChildrenAsync()
                }
                // Once placed (or while the owning window is hidden/iconified), wait indefinitely for an AWT event;
                // keep the 16 ms check only until initial placement completes so the 1.5 s fallback can run.
                if (placed || ownerPaused) {
                    wake.receive()
                    delay(8)
                } else {
                    kotlinx.coroutines.withTimeoutOrNull(16L) { wake.receive() }
                    delay(8)
                }
            }
        } finally {
            chain.forEach { it.removeComponentListener(componentListener) }
            canvas.removeHierarchyBoundsListener(hierarchyBoundsListener)
            canvas.removeHierarchyListener(hierarchyListener)
            trackedWindow?.removeWindowStateListener(windowStateListener)
            trackedWindow?.removeWindowFocusListener(windowFocusListener)
        }
    }
}
