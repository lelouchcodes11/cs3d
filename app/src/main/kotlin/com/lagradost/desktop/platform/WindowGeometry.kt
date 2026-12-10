package com.lagradost.desktop.platform

import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import com.lagradost.desktop.runtime.AndroidRuntime
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.io.File
import java.util.Properties

/** Remembers the main window's floating bounds and maximized state between launches */
object WindowGeometry {
    private val file: File get() = File(AndroidRuntime.dataDir, "window.properties")

    private data class Bounds(val x: Int, val y: Int, val width: Int, val height: Int)

    /** Immutable snapshot of window bounds captured on the UI thread and safe to persist on [kotlinx.coroutines.Dispatchers.IO]. */
    data class Snapshot(
        val placement: WindowPlacement,
        val position: WindowPosition,
        val size: DpSize,
        val skip: Boolean,
    )

    private val lock = Any()
    private var lastFloating: Bounds? = null
    private var maximized = false

    @Volatile
    private var preloaded: Pair<String, Pair<Bounds, Boolean>?>? = null

    /** Captures immutable window bounds and chrome flags on the UI thread. */
    fun capture(state: WindowState): Snapshot = Snapshot(
        placement = state.placement,
        position = state.position,
        size = state.size,
        skip = WinChrome.fullscreen || WinChrome.pip,
    )

    /** Reads `window.properties` off the EDT during startup so [initialState] avoids disk I/O during composition. */
    fun preload() {
        val target = file
        preloaded = target.absolutePath to loadFromDisk(target)
    }

    /** Work areas (screen bounds minus taskbars) in window coordinates, the primary screen first */
    private fun workAreas(): List<Rectangle> {
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val primary = env.defaultScreenDevice
        return (listOf(primary) + env.screenDevices.filter { it !== primary }).map { device ->
            val gc = device.defaultConfiguration
            val b = gc.bounds
            val i = Toolkit.getDefaultToolkit().getScreenInsets(gc)
            Rectangle(b.x + i.left, b.y + i.top, b.width - i.left - i.right, b.height - i.top - i.bottom)
        }
    }

    private fun loadFromDisk(target: File): Pair<Bounds, Boolean>? = runCatching {
        if (!target.isFile) return null
        val p = Properties().apply { target.inputStream().use { load(it) } }
        Bounds(p.getProperty("x").toInt(), p.getProperty("y").toInt(), p.getProperty("width").toInt(), p.getProperty("height").toInt()) to
            (p.getProperty("maximized") == "true")
    }.getOrNull()

    private fun load(): Pair<Bounds, Boolean>? {
        val target = file
        val cached = preloaded
        if (cached != null && cached.first == target.absolutePath) {
            preloaded = null
            return cached.second
        }
        return loadFromDisk(target)
    }

    private fun saveLocked() {
        // only the first window remembers its place; the others are put beside it
        if (MultiInstance.number > 1) return
        val b = lastFloating ?: return
        runCatching {
            val target = file
            val p = Properties()
            p.setProperty("x", b.x.toString())
            p.setProperty("y", b.y.toString())
            p.setProperty("width", b.width.toString())
            p.setProperty("height", b.height.toString())
            p.setProperty("maximized", maximized.toString())
            target.outputStream().use { p.store(it, "CloudStream window") }
            preloaded = target.absolutePath to (b to maximized)
        }
    }

    /** The saved window if it is still visible on a screen, else 85% of the primary work area, centered */
    fun initialState(): WindowState {
        val areas = workAreas()
        val saved = load()
        val visible = saved?.first?.let { b ->
            val r = Rectangle(b.x, b.y, b.width, b.height)
            b.width >= 400 && b.height >= 300 && areas.any { a -> a.intersection(r).let { it.width >= 200 && it.height >= 150 } }
        } == true
        if (saved != null && visible && MultiInstance.number > 1 && !saved.second) {
            // another window: the same size as the first, a little down and to the right of it
            val b = saved.first
            val shift = 40 * (MultiInstance.number - 1)
            return WindowState(position = WindowPosition((b.x + shift).dp, (b.y + shift).dp), size = DpSize(b.width.dp, b.height.dp))
        }
        if (saved != null && visible && MultiInstance.number == 1) {
            val b = saved.first
            synchronized(lock) {
                lastFloating = b
                maximized = saved.second
            }
            return WindowState(
                placement = if (saved.second) WindowPlacement.Maximized else WindowPlacement.Floating,
                position = WindowPosition(b.x.dp, b.y.dp),
                size = DpSize(b.width.dp, b.height.dp),
            )
        }
        val area = areas.firstOrNull() ?: Rectangle(0, 0, 1280, 800)
        val w = minOf(1280, (area.width * 0.85).toInt())
        val h = minOf(860, (area.height * 0.85).toInt())
        return WindowState(position = WindowPosition(Alignment.Center), size = DpSize(w.dp, h.dp))
    }

    /** Persists an immutable [Snapshot] captured on the UI thread; safe to call from [kotlinx.coroutines.Dispatchers.IO]. */
    fun persist(snapshot: Snapshot) {
        if (snapshot.skip) return
        synchronized(lock) {
            when (snapshot.placement) {
                WindowPlacement.Floating -> {
                    maximized = false
                    val pos = snapshot.position
                    if (pos is WindowPosition.Absolute && snapshot.size.width.value > 0f && snapshot.size.height.value > 0f) {
                        lastFloating = Bounds(pos.x.value.toInt(), pos.y.value.toInt(), snapshot.size.width.value.toInt(), snapshot.size.height.value.toInt())
                    }
                }
                WindowPlacement.Maximized -> maximized = true
                WindowPlacement.Fullscreen -> return
            }
            saveLocked()
        }
    }

    /** Called whenever the window moves, resizes or changes placement; fullscreen keeps the last state */
    fun update(state: WindowState) {
        persist(capture(state))
    }

    internal fun hasPreloadedForCurrentFile(): Boolean = preloaded?.first == file.absolutePath

    internal fun resetForTest() {
        synchronized(lock) {
            lastFloating = null
            maximized = false
            preloaded = null
        }
    }
}
