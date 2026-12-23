package com.lagradost.desktop.tools

import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.lagradost.desktop.runtime.LogBuffer
import kotlinx.coroutines.async
import okhttp3.Request
import com.lagradost.desktop.ui.BackHandlers
import com.lagradost.desktop.ui.DesktopUiHost

import com.sun.jna.Memory
import androidx.compose.ui.unit.dp
import com.sun.jna.Native
import com.sun.jna.platform.win32.GDI32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinGDI
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.awt.Component
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import androidx.compose.ui.graphics.asSkiaBitmap
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities

/**
 * Development only (started with -Dcloudstream.devport=<port>, bound to 127.0.0.1): lets tooling
 * look at and drive the real window without bringing it to the front, to test the UI end to end.
 * Requests must use a loopback Host/Origin and present the per-run secret from `devserver-<port>.token`
 * in the user data directory via `Authorization: Bearer <token>` or `X-DevServer-Token: <token>`.
 * Coordinates are window content pixels (the screenshot's pixels).
 *
 * GET /screenshot                                   PNG of the window content (PrintWindow)
 * GET /click?x=&y=[&button=right][&count=2]         GET /move?x=&y=
 * GET /scroll?x=&y=&amount=  (positive = down)      GET /drag?x1=&y1=&x2=&y2=
 * GET /key?name=ESCAPE|ENTER|TAB|BACK_SPACE|DOWN|...[&ctrl=1&shift=1&alt=1]
 * GET /type?text=...                                GET /navigate?id=navigation_home
 * GET /back   GET /state   GET /log?lines=200
 */
object DevServer {
    private interface UserDbg : com.sun.jna.win32.StdCallLibrary {
        fun IsIconic(h: com.sun.jna.Pointer): Boolean
        fun GetLastActivePopup(h: com.sun.jna.Pointer): com.sun.jna.Pointer?
        fun SwitchToThisWindow(h: com.sun.jna.Pointer, altTab: Boolean)
        fun OpenIcon(h: com.sun.jna.Pointer): Boolean
        fun SendMessageTimeoutW(h: com.sun.jna.Pointer, msg: Int, wParam: Long, lParam: Long, flags: Int, timeout: Int, result: LongArray): Long
        fun GetWindow(h: com.sun.jna.Pointer, cmd: Int): com.sun.jna.Pointer?
    }
    private val userDbg: UserDbg by lazy { Native.load("user32", UserDbg::class.java) }
    private var mouseListenerOn = false
    private val mouseCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val mouseLog = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private val lifecycleLock = Any()
    private val shutdownHookRegistered = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var activeServer: HttpServer? = null
    @Volatile private var activeExecutor: java.util.concurrent.ExecutorService? = null
    @Volatile private var activeTokenFile: java.io.File? = null
    @Volatile private var activePort: Int = -1

    private fun dataDir(): java.io.File =
        System.getProperty("cloudstream.data")?.let { java.io.File(it) }
            ?: com.lagradost.desktop.runtime.AndroidRuntime.defaultDataDir()

    internal fun tokenFile(port: Int): java.io.File =
        java.io.File(dataDir(), "devserver-$port.token")

    internal fun burstOutputDir(): java.io.File =
        java.io.File(dataDir(), "devserver-burst")

    /**
     * Resolves a `/burst?save=` relative filename inside [baseDir], rejecting absolute paths,
     * drive-qualified paths, NUL bytes, and any path traversal outside [baseDir].
     */
    internal fun resolveBurstSaveFile(rawPath: String, baseDir: java.io.File = burstOutputDir()): java.io.File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || '\u0000' in trimmed) return null
        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) return null
        if (trimmed.length >= 2 && trimmed[0].isLetter() && trimmed[1] == ':') return null
        val normalizedName = trimmed.replace('\\', '/')
        val segments = normalizedName.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        val basePath = baseDir.toPath().toAbsolutePath().normalize()
        val resolved = basePath.resolve(normalizedName).normalize()
        if (resolved == basePath || !resolved.startsWith(basePath)) return null
        val baseCanonical = runCatching { baseDir.canonicalFile.toPath() }.getOrElse { basePath }
        val resolvedCanonical = runCatching { resolved.toFile().canonicalFile.toPath() }.getOrNull() ?: return null
        if (resolvedCanonical == baseCanonical || !resolvedCanonical.startsWith(baseCanonical)) return null
        return resolvedCanonical.toFile()
    }

    private fun newToken(port: Int): Pair<String, java.io.File> {
        val bytes = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        val file = tokenFile(port)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(token, Charsets.UTF_8)
            restrictTokenPermissions(file)
            file.deleteOnExit()
        }.onFailure {
            System.err.println("Dev server could not write token file ${file.absolutePath}: $it")
        }
        return token to file
    }

    private fun restrictTokenPermissions(file: java.io.File) {
        val posixApplied = runCatching {
            val perms = java.util.EnumSet.of(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            )
            java.nio.file.Files.setPosixFilePermissions(file.toPath(), perms)
            true
        }.getOrDefault(false)
        if (!posixApplied) {
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
            }
        }
    }

    private fun sameToken(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun isAuthorized(ex: HttpExchange, expectedToken: String): Boolean {
        if (expectedToken.isBlank()) return false
        val headerTokens = ex.requestHeaders["X-DevServer-Token"]
        val authHeaders = ex.requestHeaders["Authorization"]
        if (headerTokens != null && headerTokens.size != 1) return false
        if (authHeaders != null && authHeaders.size != 1) return false
        if (headerTokens == null && authHeaders == null) return false

        if (headerTokens != null) {
            val supplied = headerTokens[0].trim()
            if (supplied.isEmpty() || !sameToken(supplied, expectedToken)) return false
        }
        if (authHeaders != null) {
            val auth = authHeaders[0].trim()
            if (auth.length <= 7 || !auth.regionMatches(0, "Bearer ", 0, 7, ignoreCase = true)) return false
            val supplied = auth.substring(7).trim()
            if (supplied.isEmpty() || !sameToken(supplied, expectedToken)) return false
        }
        return true
    }

    fun start(port: Int) {
        synchronized(lifecycleLock) {
            stop()
            val server = try {
                HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
            } catch (e: java.io.IOException) {
                System.err.println("Dev server not started, port $port: $e")
                return
            }
            val boundPort = server.address.port
            val (token, tokenPath) = newToken(boundPort)
            server.createContext("/") { ex ->
                if (!PrivateNetworkHttp.validateLoopbackRequest(ex)) return@createContext
                if (!isAuthorized(ex, token)) {
                    ex.responseHeaders.add("WWW-Authenticate", "Bearer realm=\"DevServer\"")
                    respond(ex, 401, "text/plain; charset=utf-8", "unauthorized".toByteArray())
                    return@createContext
                }
                try {
                    handle(ex)
                } catch (t: Throwable) {
                    respond(ex, 500, "text/plain", t.stackTraceToString().toByteArray())
                }
            }
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "dev-server").also { it.isDaemon = true } }
            server.executor = executor
            server.start()
            activeServer = server
            activeExecutor = executor
            activeTokenFile = tokenPath
            activePort = boundPort
            if (shutdownHookRegistered.compareAndSet(false, true)) {
                runCatching { Runtime.getRuntime().addShutdownHook(Thread({ stop() }, "dev-server-shutdown")) }
            }
            println("Dev server on http://127.0.0.1:$boundPort")
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            runCatching { activeServer?.stop(0) }
            activeServer = null
            runCatching { activeExecutor?.shutdownNow() }
            activeExecutor = null
            runCatching { activeTokenFile?.delete() }
            activeTokenFile = null
            activePort = -1
        }
    }

    internal fun boundPort(): Int = activePort

    private fun findWebView(view: android.view.View): android.webkit.WebView? {
        if (view is android.webkit.WebView) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.getChildCount()) findWebView(view.getChildAt(i) ?: continue)?.let { return it }
        }
        return null
    }

    private fun query(ex: HttpExchange): Map<String, String> =
        (ex.requestURI.rawQuery ?: "").split('&').filter { it.contains('=') }.associate {
            val (k, v) = it.split('=', limit = 2)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

    private fun respond(ex: HttpExchange, code: Int, type: String, body: ByteArray) {
        ex.responseHeaders.add("Content-Type", type)
        ex.sendResponseHeaders(code, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }

    /** MainActivity's NavController (nav_host_fragment), if MainActivity is created */
    private fun mainNavController(): androidx.navigation.NavController? {
        val act = com.lagradost.desktop.DesktopBootstrap.activityOrNull() ?: return null
        val host = act.getSupportFragmentManager().findFragmentById(com.lagradost.cloudstream3.R.id.nav_host_fragment)
        return (host as? androidx.navigation.fragment.NavHostFragment)?.navController
    }

    @Volatile private var boundsLog = StringBuffer()

    private fun ok(ex: HttpExchange, text: String = "ok") = respond(ex, 200, "text/plain; charset=utf-8", text.toByteArray())

    private fun window(): Frame = DesktopUiHost.window ?: error("no window")

    private fun content(): Component = (window() as? JFrame)?.contentPane ?: window()

    /** Window pixels per AWT user space unit */
    private fun scale(): Double = window().graphicsConfiguration.defaultTransform.scaleX

    private fun onEdt(block: () -> Unit) = EventQueue.invokeAndWait(block)
    private fun <T> onEdtResult(block: () -> T): T { var r: Result<T>? = null; EventQueue.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }

    // ---------------------------------------------------------------------------------------------
    // Capture: PrintWindow renders the window even when other windows cover it

    private fun capture(frame: java.awt.Window = window()): BufferedImage {
        val hwnd = WinDef.HWND(Native.getComponentPointer(frame))
        val rect = WinDef.RECT()
        User32.INSTANCE.GetWindowRect(hwnd, rect)
        val w = rect.right - rect.left
        val h = rect.bottom - rect.top
        val hdcWindow = User32.INSTANCE.GetDC(hwnd)
        val hdcMem = GDI32.INSTANCE.CreateCompatibleDC(hdcWindow)
        val bitmap = GDI32.INSTANCE.CreateCompatibleBitmap(hdcWindow, w, h)
        val old = GDI32.INSTANCE.SelectObject(hdcMem, bitmap)
        try {
            User32.INSTANCE.PrintWindow(hwnd, hdcMem, 2) // PW_RENDERFULLCONTENT
            val bmi = WinGDI.BITMAPINFO()
            bmi.bmiHeader.biWidth = w
            bmi.bmiHeader.biHeight = -h
            bmi.bmiHeader.biPlanes = 1
            bmi.bmiHeader.biBitCount = 32
            bmi.bmiHeader.biCompression = WinGDI.BI_RGB
            val buffer = Memory(w.toLong() * h * 4)
            GDI32.INSTANCE.GetDIBits(hdcWindow, bitmap, 0, h, buffer, bmi, WinGDI.DIB_RGB_COLORS)
            val full = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            full.setRGB(0, 0, w, h, buffer.getIntArray(0, w * h), 0, w)
            // crop to the content pane
            val s = scale()
            val origin = SwingUtilities.convertPoint(content(), 0, 0, frame)
            val cx = (origin.x * s).toInt().coerceIn(0, w - 1)
            val cy = (origin.y * s).toInt().coerceIn(0, h - 1)
            val cw = (content().width * s).toInt().coerceAtMost(w - cx)
            val ch = (content().height * s).toInt().coerceAtMost(h - cy)
            return full.getSubimage(cx, cy, cw, ch)
        } finally {
            GDI32.INSTANCE.SelectObject(hdcMem, old)
            GDI32.INSTANCE.DeleteObject(bitmap)
            GDI32.INSTANCE.DeleteDC(hdcMem)
            User32.INSTANCE.ReleaseDC(hwnd, hdcWindow)
        }
    }

    /**
     * The controls window of the native video player (transparent, owned by the main window): its last frame as Skia drew it, laid over a grey
     * so that the alpha shows. (PrintWindow gives black for such a window and the screen must not be captured.) Null when there is none.
     */
    private fun skiaLayerOf(c: java.awt.Container): org.jetbrains.skiko.SkiaLayer? {
        for (ch in c.components) {
            if (ch is org.jetbrains.skiko.SkiaLayer) return ch
            if (ch is java.awt.Container) skiaLayerOf(ch)?.let { return it }
        }
        return null
    }

    private fun componentsDump(c: java.awt.Component, depth: Int): String {
        val sb = StringBuilder("\n" + "  ".repeat(depth) + c.javaClass.name + " keyListeners=" + c.keyListeners.size + " focusable=" + c.isFocusable + " hasFocus=" + c.hasFocus())
        if (c is java.awt.Container) for (ch in c.components) sb.append(componentsDump(ch, depth + 1))
        return sb.toString()
    }

    private fun keyComponentOf(c: java.awt.Container): java.awt.Component? {
        for (ch in c.components) {
            if (ch.keyListeners.isNotEmpty()) return ch
            if (ch is java.awt.Container) keyComponentOf(ch)?.let { return it }
        }
        return null
    }

    private fun captureOverlayWindow(): java.awt.Window? = java.awt.Window.getWindows().firstOrNull { it is java.awt.Dialog && it.isShowing && it.isUndecorated }

    private fun captureOverlay(): BufferedImage? {
        val overlay = captureOverlayWindow() ?: return null
        return skiaShot(overlay)
    }

    /** What Skia drew into [target]'s layer, laid over a grey ground so that transparency shows */
    private fun skiaShot(target: java.awt.Window): BufferedImage? {
        fun find(c: java.awt.Container): org.jetbrains.skiko.SkiaLayer? {
            for (ch in c.components) {
                if (ch is org.jetbrains.skiko.SkiaLayer) return ch
                if (ch is java.awt.Container) find(ch)?.let { return it }
            }
            return null
        }
        val layer = find(target) ?: return null
        val bitmap = layer.screenshot() ?: return null
        val png = bitmap.use { bmp ->
            org.jetbrains.skia.Image.makeFromBitmap(bmp).use { img ->
                img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
            }
        } ?: return null
        val src = ImageIO.read(java.io.ByteArrayInputStream(png))
        val out = BufferedImage(src.width, src.height, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.color = java.awt.Color(0x4A5568)
        g.fillRect(0, 0, src.width, src.height)
        g.drawImage(src, 0, 0, null)
        g.dispose()
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // Input: AWT events dispatched to the component under the point (no focus stealing)

    private fun target(x: Int, y: Int): Pair<Component, Point> {
        val s = scale()
        val ux = (x / s).toInt()
        val uy = (y / s).toInt()
        val root = content()
        val comp = SwingUtilities.getDeepestComponentAt(root, ux, uy) ?: root
        return comp to SwingUtilities.convertPoint(root, ux, uy, comp)
    }

    private fun mouse(comp: Component, id: Int, p: Point, modifiers: Int, clickCount: Int, button: Int) {
        comp.dispatchEvent(MouseEvent(comp, id, System.currentTimeMillis(), modifiers, p.x, p.y, clickCount, false, button))
    }

    private fun click(x: Int, y: Int, right: Boolean, count: Int) = onEdt {
        val (comp, p) = target(x, y)
        val button = if (right) MouseEvent.BUTTON3 else MouseEvent.BUTTON1
        val mask = if (right) InputEvent.BUTTON3_DOWN_MASK else InputEvent.BUTTON1_DOWN_MASK
        mouse(comp, MouseEvent.MOUSE_MOVED, p, 0, 0, MouseEvent.NOBUTTON)
        for (i in 1..count) {
            mouse(comp, MouseEvent.MOUSE_PRESSED, p, mask, i, button)
            mouse(comp, MouseEvent.MOUSE_RELEASED, p, 0, i, button)
            mouse(comp, MouseEvent.MOUSE_CLICKED, p, 0, i, button)
        }
    }

    /** win=overlay on /key and /type: the keys go to the native player's controls window (its menu's text boxes) */
    @Volatile private var keysToOverlay = false

    private fun keyTarget(): Component {
        if (keysToOverlay) captureOverlayWindow()?.let { w -> return w.focusOwner ?: javax.swing.SwingUtilities.getDeepestComponentAt(w, w.width / 2, w.height / 2) ?: w }
        val w = window()
        return w.mostRecentFocusOwner ?: target(content().width / 2, content().height / 2).first
    }

    private fun key(code: Int, modifiers: Int, char: Char = KeyEvent.CHAR_UNDEFINED) = onEdt {
        val comp = keyTarget()
        val now = System.currentTimeMillis()
        comp.dispatchEvent(KeyEvent(comp, KeyEvent.KEY_PRESSED, now, modifiers, code, char))
        if (char != KeyEvent.CHAR_UNDEFINED) comp.dispatchEvent(KeyEvent(comp, KeyEvent.KEY_TYPED, now, modifiers, KeyEvent.VK_UNDEFINED, char))
        comp.dispatchEvent(KeyEvent(comp, KeyEvent.KEY_RELEASED, now, modifiers, code, char))
    }

    private fun dim(v: Int) = when (v) {
        -1 -> "MATCH"
        -2 -> "WRAP"
        else -> v.toString()
    }

    private fun dumpView(v: android.view.View, depth: Int, sb: StringBuilder) {
        val ctx = v.getContext()
        val idName = if (v.getId() != android.view.View.NO_ID) runCatching { ctx.resources.getResourceEntryName(v.getId()) }.getOrDefault("0x" + Integer.toHexString(v.getId())) else ""
        sb.append("  ".repeat(depth)).append(v.javaClass.simpleName)
        if (idName.isNotEmpty()) sb.append(" #").append(idName)
        val lp = v.getLayoutParams()
        if (lp != null) {
            sb.append(" lp=").append(dim(lp.width)).append('x').append(dim(lp.height))
            (lp as? android.view.ViewGroup.MarginLayoutParams)?.let {
                if (it.leftMargin or it.topMargin or it.rightMargin or it.bottomMargin != 0) sb.append(" m=").append(it.leftMargin).append(',').append(it.topMargin).append(',').append(it.rightMargin).append(',').append(it.bottomMargin)
            }
            (lp as? android.widget.LinearLayout.LayoutParams)?.let { if (it.weight != 0f) sb.append(" weight=").append(it.weight); if (it.gravity != -1) sb.append(" lg=0x").append(Integer.toHexString(it.gravity)) }
        }
        if (v.getPaddingLeft() or v.getPaddingTop() or v.getPaddingRight() or v.getPaddingBottom() != 0) {
            sb.append(" p=").append(v.getPaddingLeft()).append(',').append(v.getPaddingTop()).append(',').append(v.getPaddingRight()).append(',').append(v.getPaddingBottom())
        }
        if (v.getVisibility() != android.view.View.VISIBLE) sb.append(" vis=").append(v.getVisibility())
        sb.append(" @").append(v.getLeft()).append(',').append(v.getTop()).append(' ').append(v.getWidth()).append('x').append(v.getHeight())
        if (v is android.widget.LinearLayout) sb.append(if (v.getOrientation() == 1) " vertical" else " horizontal").append(" g=0x").append(Integer.toHexString(v.getGravity()))
        if (v is androidx.recyclerview.widget.RecyclerView) sb.append(" items=").append(v.getAdapter()?.getItemCount() ?: -1).append(" children=").append(v.getChildCount()).append(" lm=").append(v.getLayoutManager()?.javaClass?.simpleName).append(" adapter=").append(v.getAdapter()?.javaClass?.simpleName)
        if (v is android.widget.AdapterView<*>) sb.append(" items=").append(v.getAdapter()?.getCount() ?: -1)
        if (v is android.widget.TextView) {
            sb.append(" text=\"").append(v.getText().toString().take(40)).append('"')
            v.getHint()?.let { sb.append(" hint=\"").append(it).append('"') }
            sb.append(" size=").append(v.getTextSize()).append(" color=#").append(Integer.toHexString(v.getCurrentTextColor()))
            sb.append(" caps=").append(v.isAllCaps()).append(" gravity=0x").append(Integer.toHexString(v.getGravity()))
        }
        v.getBackground()?.let { bg ->
            sb.append(" bg=").append(bg.javaClass.simpleName)
            (bg as? android.graphics.drawable.ColorDrawable)?.let { sb.append("#").append(Integer.toHexString(it.getColor())) }
            (bg as? android.graphics.drawable.GradientDrawable)?.getColor()?.let { sb.append("#").append(Integer.toHexString(it.defaultColor)) }
        }
        v.getBackgroundTintList()?.let { sb.append(" tint=#").append(Integer.toHexString(it.defaultColor)) }
        sb.append('\n')
        if (v is android.view.ViewGroup) for (c in v.children.toList()) dumpView(c, depth + 1, sb)
    }

    private fun handle(ex: HttpExchange) {
        val q = query(ex)
        when (ex.requestURI.path) {
            "/focusevent" -> {
                // dev: what the app does when its window loses or gains the focus, without taking the focus from the owner's windows: /focusevent?gained=0|1
                onEdt { com.lagradost.desktop.DesktopLifecycle.windowFocus(q["gained"] != "0") }
                ok(ex, "windowActive=${com.lagradost.desktop.DesktopLifecycle.windowActive}")
            }
            "/winstate" -> {
                // dev: what Windows thinks of the windows: /winstate ; /winstate?act=minimize|restore|front|back to change them first
                val u = com.sun.jna.platform.win32.User32.INSTANCE
                val hwnd = WinDef.HWND(Native.getComponentPointer(window()))
                when (q["act"]) {
                    "minimize" -> u.ShowWindow(hwnd, 6)
                    "restore" -> u.PostMessage(hwnd, 0x0112, WinDef.WPARAM(0xF120), WinDef.LPARAM(0))
                    "front" -> userDbg.SwitchToThisWindow(hwnd.pointer, true)
                    "sendrestore" -> { val r = userDbg.SendMessageTimeoutW(hwnd.pointer, 0x0112, 0xF120L, 0L, 2, 3000, LongArray(1)); android.util.Log.i("DevServer", "SendMessageTimeout SC_RESTORE -> $r") }
                    "open" -> userDbg.OpenIcon(hwnd.pointer)
                    "showna" -> u.ShowWindow(hwnd, 9)
                    "back" -> u.SetWindowPos(hwnd, WinDef.HWND(com.sun.jna.Pointer.createConstant(1)), 0, 0, 0, 0, 0x0013)
                    // restored (so it draws) but never activated and under every other window: tests while the owner works
                    "behind" -> { u.ShowWindow(hwnd, 4); u.SetWindowPos(hwnd, WinDef.HWND(com.sun.jna.Pointer.createConstant(1)), 0, 0, 0, 0, 0x0013) }
                }
                Thread.sleep(700)
                val overlay = java.awt.Window.getWindows().firstOrNull { it is java.awt.Dialog && it.isShowing && it.isUndecorated }?.let { WinDef.HWND(Native.getComponentPointer(it)) }
                fun exStyle(h: WinDef.HWND?) = if (h == null) "-" else "0x" + Integer.toHexString(u.GetWindowLong(h, -20))
                fun st(h: WinDef.HWND?) = if (h == null) "-" else "0x" + Integer.toHexString(u.GetWindowLong(h, -16))
                val buf = CharArray(128)
                val fg = u.GetForegroundWindow()
                if (fg != null) u.GetWindowText(fg, buf, 128)
                ok(ex, "main=$hwnd iconic=${userDbg.IsIconic(hwnd.pointer)} visible=${u.IsWindowVisible(hwnd)} exstyle=${exStyle(hwnd)} style=${st(hwnd)}\n"
                    + "foreground=$fg (${String(buf).trim { it == '\u0000' }.take(40)}) isMain=${fg == hwnd}\n"
                    + "lastActivePopup=${userDbg.GetLastActivePopup(hwnd.pointer)} overlay=$overlay overlayVisible=${overlay?.let { u.IsWindowVisible(it) }} overlayEx=${exStyle(overlay)}\n"
                    + "owner of overlay=${overlay?.let { userDbg.GetWindow(it.pointer, 4) }}" + "\nmainEnabled=${u.IsWindowEnabled(hwnd)} overlayModality=${(java.awt.Window.getWindows().firstOrNull { it is java.awt.Dialog && it.isShowing && it.isUndecorated } as? java.awt.Dialog)?.modalityType}")
            }
            "/wipe" -> {
                // dev: does to the data store what a sync extension did on 14, 16 and 18 Oct, to see that WipeGuard holds: /wipe?mode=clear|singles|plugins
                val prefs = com.lagradost.desktop.runtime.AndroidRuntime.context.getSharedPreferences("rebuild_preference", 0)
                val before = prefs.all.size
                when (q["mode"] ?: "clear") {
                    "singles" -> for (k in prefs.all.keys.toList()) prefs.edit().remove(k).apply()
                    "plugins" -> prefs.edit().remove("PLUGINS_KEY").remove("REPOSITORIES_KEY").apply()
                    else -> prefs.edit().clear().apply()
                }
                Thread.sleep(600)
                ok(ex, "keys before=$before after=${prefs.all.size} PLUGINS_KEY=${prefs.contains("PLUGINS_KEY")} REPOSITORIES_KEY=${prefs.contains("REPOSITORIES_KEY")}")
            }
            "/profileeditor" -> {
                // dev: the "Edit profile" window of the first profile (or a made-up one); /profileeditor?sheet=Characters|Anime|Movies shows that group big instead
                if (q["sheet"] != null) {
                    com.lagradost.desktop.ui.fluent.Overlays.show(
                        com.lagradost.desktop.ui.fluent.Overlays.Dialog("Characters", close = "Close", width = 760.dp) {
                            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                                for (ch in com.lagradost.desktop.ui.shell.animatedAvatars.filter { c -> q["sheet"] == "1" || c.group.startsWith(q["sheet"]!!, true) }) {
                                    com.lagradost.desktop.ui.shell.ProfileAvatar(null, 110.dp, look = com.lagradost.desktop.ui.shell.ProfileLook(com.lagradost.desktop.ui.shell.AvatarStyle.Animated, ch.bg, ch.id), animated = true, playing = true)
                                }
                            }
                        },
                    )
                } else {
                    val account = runCatching { com.lagradost.cloudstream3.utils.DataStoreHelper.getAccounts(com.lagradost.desktop.DesktopBootstrap.activity).let { all -> all.firstOrNull { it.keyIndex == q["key"]?.toIntOrNull() } ?: all.firstOrNull() } }.getOrNull()
                        ?: com.lagradost.cloudstream3.utils.DataStoreHelper.Account(keyIndex = 0, name = "Test", defaultImageIndex = 0)
                    com.lagradost.desktop.ui.shell.showProfileEditor(account)
                }
                ok(ex)
            }
            "/winrects" -> {
                // dev: where the windows are right now, fast (no waiting): the main window, the native controls window and their visibility
                val u = com.sun.jna.platform.win32.User32.INSTANCE
                fun rect(h: WinDef.HWND?): String {
                    if (h == null) return "-"
                    val r = WinDef.RECT()
                    u.GetWindowRect(h, r)
                    return "${r.left},${r.top} ${r.right - r.left}x${r.bottom - r.top} ${if (u.IsWindowVisible(h)) "shown" else "hidden"}"
                }
                val main = WinDef.HWND(Native.getComponentPointer(window()))
                val overlay = java.awt.Window.getWindows().firstOrNull { it is java.awt.Dialog && it.isShowing && it.isUndecorated }?.let { runCatching { WinDef.HWND(Native.getComponentPointer(it)) }.getOrNull() }
                val canvas = com.lagradost.desktop.ui.screens.player.NativeVideo.canvasHwnd.takeIf { it != 0L }?.let { WinDef.HWND(com.sun.jna.Pointer(it)) }
                ok(ex, "main ${rect(main)} | overlay ${rect(overlay)} | canvas ${rect(canvas)}")
            }
            "/skiainfo" -> {
                // dev: the sizes behind the picture: the Java-side bounds of the window tree (AWT user space units), the scale and the Compose scene (px)
                val out = StringBuilder()
                onEdt {
                    val w = window()
                    out.append("scale=${scale()} window=${w.bounds} insets=${w.insets}\n")
                    fun walk(c: Component, depth: Int) {
                        out.append("  ".repeat(depth)).append(c.javaClass.name).append(' ').append(c.bounds).append(if (c.isLightweight) " light" else " heavy").append('\n')
                        if (c is java.awt.Container) c.components.forEach { walk(it, depth + 1) }
                    }
                    walk(w, 0)
                    val dm = com.lagradost.desktop.runtime.AndroidRuntime.displayMetrics
                    out.append("scene(px)=${dm.widthPixels}x${dm.heightPixels} density=${dm.density}\n")
                }
                ok(ex, out.toString())
            }
            "/burst" -> {
                // dev: frames of the window right after Play, as numbers: /burst?play=<url>&n=40&gap=30 (mean brightness of the area under the title bar, 0 = black, 255 = white); &save=<relative-file> keeps the brightest frame under <data>/devserver-burst/
                val saveFile = q["save"]?.let { raw ->
                    resolveBurstSaveFile(raw) ?: return respond(ex, 400, "text/plain; charset=utf-8", "invalid save path".toByteArray())
                }
                val n = q["n"]?.toInt() ?: 30
                val gap = q["gap"]?.toLong() ?: 30L
                q["play"]?.let { url ->
                    val link = kotlinx.coroutines.runBlocking { com.lagradost.cloudstream3.utils.newExtractorLink("Burst", "Burst", url) { quality = 1080 } }
                    onEdt { com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(listOf(link), emptyList()), 0, null)) }
                }
                val started = System.nanoTime()
                val out = StringBuilder()
                var best = -1.0
                var bestImg: BufferedImage? = null
                repeat(n) { i ->
                    val img = runCatching { capture() }.getOrNull()
                    val at = (System.nanoTime() - started) / 1_000_000
                    if (img == null) { out.append("$at ms: no frame\n") } else {
                        var sum = 0L
                        var count = 0
                        var y = img.height / 8
                        while (y < img.height) { var x = 0; while (x < img.width) { val rgb = img.getRGB(x, y); sum += ((rgb shr 16) and 0xFF) + ((rgb shr 8) and 0xFF) + (rgb and 0xFF); count += 3; x += 16 }; y += 16 }
                        val lum = if (count == 0) 0.0 else sum.toDouble() / count
                        out.append("$at ms: ${String.format("%.0f", lum)}\n")
                        if (lum > best) { best = lum; bestImg = img }
                    }
                    Thread.sleep(gap)
                }
                if (saveFile != null) {
                    bestImg?.let {
                        saveFile.parentFile?.mkdirs()
                        ImageIO.write(it, "png", saveFile)
                    }
                }
                ok(ex, out.toString())
            }
            "/seekthumb" -> {
                // dev: the seek-bar preview at /seekthumb?f=0.5 (fraction of the video) as a PNG; "none" while there is no frame
                val t = com.lagradost.desktop.ui.screens.player.PlayerSession.active?.seekThumbs
                val bmp = t?.frameAt(q["f"]?.toFloatOrNull() ?: 0.5f)
                if (bmp == null) ok(ex, "none (frames: ${t?.ready})") else {
                    val bytes = org.jetbrains.skia.Image.makeFromBitmap(bmp.asSkiaBitmap()).use { img ->
                        img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
                    } ?: ByteArray(0)
                    respond(ex, 200, "image/png", bytes)
                }
            }
            "/overlayshot" -> {
                // dev: the native player's controls window alone (what the screenshot of the main window does not show)
                val img = captureOverlay() ?: return ok(ex, "no overlay window")
                val out = ByteArrayOutputStream()
                ImageIO.write(img, "png", out)
                respond(ex, 200, "image/png", out.toByteArray())
            }
            "/screenshot" -> {
                val out = ByteArrayOutputStream()
                // ?sk=1: what Skia drew (the window's Skia layer), for when PrintWindow returns a blank window (screen locked, window covered)
                // ?dialog=1: the newest window of the app that is shown other than the main one (a check window)
                if (q["dialog"] != null) {
                    val d = java.awt.Window.getWindows().lastOrNull { it.isShowing && it !== window() && it.width > 200 } ?: return ok(ex, "no dialog")
                    ImageIO.write(capture(d), "png", out)
                } else                 if (q["sk"] != null) {
                    val img = skiaShot(window()) ?: return ok(ex, "no skia layer")
                    ImageIO.write(img, "png", out)
                } else ImageIO.write(capture(), "png", out)
                respond(ex, 200, "image/png", out.toByteArray())
            }
            "/bookmark" -> {
                // dev: puts a title into the Local library (Watching): /bookmark?name=Heat&type=Movie ; &type=Anime for an anime ; delete=1 removes it again
                val name = q["name"]!!
                val id = q["id"]?.toInt() ?: name.hashCode()
                val data = com.lagradost.cloudstream3.utils.DataStoreHelper
                if (q["delete"] != null) data.deleteBookmarkedData(id) else {
                    val now = System.currentTimeMillis()
                    data.setBookmarkedData(id, com.lagradost.cloudstream3.utils.DataStoreHelper.BookmarkedData(now, id, now, name, q["url"] ?: "https://example.invalid/$id", q["api"] ?: "Dev",
                        com.lagradost.cloudstream3.TvType.valueOf(q["type"] ?: "Movie"), q["poster"], null))
                    data.setResultWatchState(id, com.lagradost.cloudstream3.ui.WatchType.WATCHING.internalId)
                }
                ok(ex)
            }
            "/pip" -> {
                // dev: picture in picture on or off (as the I key does): /pip?on=1
                val session = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                onEdt { session.setPip(q["on"] != "0") }
                Thread.sleep(600)
                ok(ex, "pip=${com.lagradost.desktop.platform.WinChrome.pip}")
            }
            "/pipdrag" -> {
                // dev: the small window dragged by (dx, dy) screen pixels, as a pointer would (a pretend pointer, the real one stays): /pipdrag?dx=-300&dy=-200
                val chrome = com.lagradost.desktop.platform.WinChrome
                chrome.debugCursor = intArrayOf(q["x"]?.toInt() ?: 1000, q["y"]?.toInt() ?: 600)
                chrome.pipDragBegin()
                chrome.debugCursor = intArrayOf((q["x"]?.toInt() ?: 1000) + (q["dx"]?.toInt() ?: 0), (q["y"]?.toInt() ?: 600) + (q["dy"]?.toInt() ?: 0))
                chrome.pipDragMove()
                chrome.pipDragEnd()
                chrome.debugCursor = null
                ok(ex, "done")
            }
            "/details" -> {
                // dev: opens a title page: /details?url=<address>&api=<provider name>&name=<title> (a library item of AniList has api=AniList)
                val nav = com.lagradost.desktop.core.Navigator
                q["tab"]?.let { com.lagradost.desktop.ui.screens.details.DetailsDev.tab = it }
                nav.go(com.lagradost.desktop.core.Route.Details(q["url"]!!, q["api"] ?: "", q["name"] ?: "", null, q["action"]?.toIntOrNull() ?: 0, null))
                ok(ex)
            }
            "/click" -> {
                click(q["x"]!!.toInt(), q["y"]!!.toInt(), q["button"] == "right", q["count"]?.toInt() ?: 1)
                ok(ex)
            }
            "/move" -> {
                onEdt {
                    val (comp, p) = target(q["x"]!!.toInt(), q["y"]!!.toInt())
                    mouse(comp, MouseEvent.MOUSE_MOVED, p, 0, 0, MouseEvent.NOBUTTON)
                }
                ok(ex)
            }
            "/scroll" -> {
                onEdt {
                    val (comp, p) = target(q["x"]!!.toInt(), q["y"]!!.toInt())
                    // &precise=0.3: a touchpad-like fractional step
                    val precise = q["precise"]?.toDoubleOrNull()
                    if (precise != null) comp.dispatchEvent(MouseWheelEvent(comp, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, p.x, p.y, p.x, p.y, 0, false,
                        MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 0, precise))
                    else {
                    val amount = q["amount"]?.toInt() ?: 3
                    comp.dispatchEvent(
                        MouseWheelEvent(comp, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, p.x, p.y, 0, false,
                            MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, amount)
                    )
                    }
                }
                ok(ex)
            }
            "/drag" -> {
                // &hold=<ms>: press, wait (a long press that starts an Android drag and drop), then move in steps and release
                q["hold"]?.toLongOrNull()?.let { hold ->
                    var comp: java.awt.Component? = null
                    var p1: Point? = null
                    var p2: Point? = null
                    onEdt {
                        val t = target(q["x1"]!!.toInt(), q["y1"]!!.toInt())
                        comp = t.first; p1 = t.second
                        p2 = SwingUtilities.convertPoint(content(), (q["x2"]!!.toInt() / scale()).toInt(), (q["y2"]!!.toInt() / scale()).toInt(), t.first)
                        mouse(t.first, MouseEvent.MOUSE_PRESSED, t.second, InputEvent.BUTTON1_DOWN_MASK, 1, MouseEvent.BUTTON1)
                    }
                    Thread.sleep(hold)
                    val a = p1!!; val b = p2!!
                    for (i in 1..20) {
                        onEdt { mouse(comp!!, MouseEvent.MOUSE_DRAGGED, Point(a.x + (b.x - a.x) * i / 20, a.y + (b.y - a.y) * i / 20), InputEvent.BUTTON1_DOWN_MASK, 0, MouseEvent.NOBUTTON) }
                        Thread.sleep(25)
                    }
                    onEdt { mouse(comp!!, MouseEvent.MOUSE_RELEASED, b, 0, 1, MouseEvent.BUTTON1) }
                    return ok(ex)
                }
                onEdt {
                    val (comp, p1) = target(q["x1"]!!.toInt(), q["y1"]!!.toInt())
                    val (_, p2raw) = target(q["x2"]!!.toInt(), q["y2"]!!.toInt())
                    val p2 = SwingUtilities.convertPoint(content(), (q["x2"]!!.toInt() / scale()).toInt(), (q["y2"]!!.toInt() / scale()).toInt(), comp)
                    mouse(comp, MouseEvent.MOUSE_PRESSED, p1, InputEvent.BUTTON1_DOWN_MASK, 1, MouseEvent.BUTTON1)
                    for (i in 1..10) {
                        val p = Point(p1.x + (p2.x - p1.x) * i / 10, p1.y + (p2.y - p1.y) * i / 10)
                        mouse(comp, MouseEvent.MOUSE_DRAGGED, p, InputEvent.BUTTON1_DOWN_MASK, 0, MouseEvent.NOBUTTON)
                    }
                    mouse(comp, MouseEvent.MOUSE_RELEASED, p2, 0, 1, MouseEvent.BUTTON1)
                    @Suppress("UNUSED_VARIABLE") val unused = p2raw
                }
                ok(ex)
            }
            "/key" -> {
                keysToOverlay = q["win"] == "overlay"
                val code = KeyEvent::class.java.getField("VK_" + q["name"]!!.uppercase()).getInt(null)
                var modifiers = 0
                if (q["ctrl"] == "1") modifiers = modifiers or InputEvent.CTRL_DOWN_MASK
                if (q["shift"] == "1") modifiers = modifiers or InputEvent.SHIFT_DOWN_MASK
                if (q["alt"] == "1") modifiers = modifiers or InputEvent.ALT_DOWN_MASK
                val char = when (code) {
                    KeyEvent.VK_ENTER -> '\n'
                    KeyEvent.VK_BACK_SPACE -> '\b'
                    KeyEvent.VK_TAB -> '\t'
                    else -> KeyEvent.CHAR_UNDEFINED
                }
                key(code, modifiers, char)
                ok(ex)
            }
            "/keyhold" -> {
                // dev: a key held down for ms (with the repeats a held key makes) and then let go: /keyhold?name=SPACE&ms=700
                val code = KeyEvent::class.java.getField("VK_" + q["name"]!!.uppercase()).getInt(null)
                val ms = q["ms"]?.toLong() ?: 700L
                fun send(id: Int) = onEdt {
                    val comp = keyTarget()
                    comp.dispatchEvent(KeyEvent(comp, id, System.currentTimeMillis(), 0, code, KeyEvent.CHAR_UNDEFINED))
                }
                send(KeyEvent.KEY_PRESSED)
                val start = System.currentTimeMillis()
                val end = start + ms
                var next = start + 500
                var during = "?"
                while (System.currentTimeMillis() < end) {
                    Thread.sleep(10)
                    if (System.currentTimeMillis() >= next) { send(KeyEvent.KEY_PRESSED); next += 35 }
                    if (during == "?" && System.currentTimeMillis() - start > ms * 7 / 10) during = com.lagradost.desktop.ui.screens.player.PlayerSession.active?.let { "boosting=${it.boosting} speed=${it.boostSpeed}" } ?: "no player"
                }
                send(KeyEvent.KEY_RELEASED)
                Thread.sleep(150)
                ok(ex, "during the hold: $during; after: ${com.lagradost.desktop.ui.screens.player.PlayerSession.active?.let { "boosting=${it.boosting} paused=${!it.showsPause}" }}")
            }
            "/type" -> {
                keysToOverlay = q["win"] == "overlay"
                for (c in q["text"] ?: "") key(KeyEvent.getExtendedKeyCodeForChar(c.code), 0, c)
                ok(ex)
            }
            "/oclick" -> {
                // dev: a click in the native player's controls window (overlay shot pixels): /oclick?x=1000&y=270
                onEdt {
                    val w = captureOverlayWindow()
                    if (w != null) {
                        val s = scale()
                        val ux = (q["x"]!!.toInt() / s).toInt()
                        val uy = (q["y"]!!.toInt() / s).toInt()
                        val comp = SwingUtilities.getDeepestComponentAt(w, ux, uy) ?: w
                        val p = SwingUtilities.convertPoint(w, ux, uy, comp)
                        mouse(comp, MouseEvent.MOUSE_MOVED, p, 0, 0, MouseEvent.NOBUTTON)
                        mouse(comp, MouseEvent.MOUSE_PRESSED, p, InputEvent.BUTTON1_DOWN_MASK, 1, MouseEvent.BUTTON1)
                        mouse(comp, MouseEvent.MOUSE_RELEASED, p, 0, 1, MouseEvent.BUTTON1)
                        mouse(comp, MouseEvent.MOUSE_CLICKED, p, 0, 1, MouseEvent.BUTTON1)
                    }
                }
                ok(ex)
            }
            "/otype" -> {
                // dev: text typed into whatever has the keyboard in the controls window (a search box of the player menu)
                onEdt {
                    val w = captureOverlayWindow()
                    val comp: java.awt.Component? = w?.let { keyComponentOf(it) }
                    if (comp != null) {
                        for (c in q["text"] ?: "") {
                            val now = System.currentTimeMillis()
                            val code = KeyEvent.getExtendedKeyCodeForChar(c.code)
                            comp.dispatchEvent(KeyEvent(comp, KeyEvent.KEY_PRESSED, now, 0, code, c))
                            comp.dispatchEvent(KeyEvent(comp, KeyEvent.KEY_TYPED, now, 0, KeyEvent.VK_UNDEFINED, c))
                            comp.dispatchEvent(KeyEvent(comp, KeyEvent.KEY_RELEASED, now, 0, code, c))
                        }
                    }
                }
                ok(ex, "typed into: " + captureOverlayWindow()?.let { keyComponentOf(it) }?.javaClass?.name)
            }
            "/hit" -> {
                // dev: what the integrated title bar reports for a window pixel (screenshot pixels), e.g. /hit?x=1800&y=20
                val scale = DesktopUiHost.window?.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
                val width = ((DesktopUiHost.window?.width ?: 0) * scale).toInt()
                val names = mapOf(1 to "CLIENT", 2 to "CAPTION", 8 to "MINBUTTON", 9 to "MAXBUTTON", 20 to "CLOSE", 12 to "TOP", 13 to "TOPLEFT", 14 to "TOPRIGHT")
                val code = com.lagradost.desktop.platform.WinChrome.classify(q["x"]!!.toInt(), q["y"]!!.toInt(), width, scale, com.lagradost.desktop.platform.WinChrome.maximized)
                ok(ex, "$code ${names[code] ?: ""} enabled=${com.lagradost.desktop.platform.WinChrome.enabled} maximized=${com.lagradost.desktop.platform.WinChrome.maximized} width=$width scale=$scale")
            }
            "/placement" -> {
                // dev: /placement?v=floating|maximized
                val st = DesktopUiHost.windowState
                onEdt { st?.placement = if (q["v"] == "maximized") androidx.compose.ui.window.WindowPlacement.Maximized else androidx.compose.ui.window.WindowPlacement.Floating }
                ok(ex)
            }
            "/resize" -> {
                // dev: window size in dp, e.g. /resize?w=900&h=600
                val w = q["w"]!!.toInt()
                val h = q["h"]!!.toInt()
                onEdt { DesktopUiHost.window?.setSize(w, h) }
                ok(ex)
            }
            "/nav" -> {
                // native UI: route=home|search|library|downloads|extensions|settings|back, q= for search
                val nav = com.lagradost.desktop.core.Navigator
                when (q["route"] ?: "home") {
                    "home" -> nav.goTab(com.lagradost.desktop.core.Tab.Home)
                    "search" -> nav.search(q["q"], q["only"])
                    "explore" -> nav.goTab(com.lagradost.desktop.core.Tab.Search)
                    "history" -> nav.go(com.lagradost.desktop.core.Route.History)
                    "schedule" -> nav.go(com.lagradost.desktop.core.Route.Schedule)
                    "stats" -> nav.go(com.lagradost.desktop.core.Route.Stats)
                    "person" -> nav.go(com.lagradost.desktop.core.Route.Person((q["q"] ?: "287").toInt(), q["name"] ?: "", null))
                    "library" -> nav.goTab(com.lagradost.desktop.core.Tab.Library)
                    "downloads" -> nav.goTab(com.lagradost.desktop.core.Tab.Downloads)
                    "extensions" -> nav.goTab(com.lagradost.desktop.core.Tab.Extensions)
                    "settings" -> nav.go(com.lagradost.desktop.core.Route.Settings(q["q"]))
                    "back" -> nav.back()
                    "icons" -> nav.go(com.lagradost.desktop.core.Route.Icons(q["q"] ?: "E700"))
                }
                ok(ex)
            }
            "/navigate" -> {
                val id = com.lagradost.cloudstream3.R.id::class.java.getField(q["id"]!!).getInt(null)
                onEdt { mainNavController()?.navigate(id) }
                ok(ex)
            }
            "/back" -> {
                var handled = false
                onEdt { handled = BackHandlers.dispatch() }
                ok(ex, handled.toString())
            }
            "/layout" -> {
                // inflates an app layout (R.layout.<name>) into a dialog to check how it renders.
                // show=0 inflates only, so a sweep of every layout does not stack dialogs.
                // url= loads that address into the first WebView (dialog scale checks).
                val name = q["name"] ?: error("give name=<layout>")
                val show = q["show"] != "0"
                val page = q["url"]
                var result = "ok"
                onEdt {
                    try {
                        val act = com.lagradost.desktop.DesktopBootstrap.activity
                        val id = act.resources.getIdentifier(name, "layout", null)
                        if (id == 0) {
                            result = "no layout $name"
                        } else {
                            val view = android.view.LayoutInflater.from(act).inflate(id, null, false)
                            if (page != null) findWebView(view)?.loadUrl(page)
                            if (show) {
                                val d = android.app.Dialog(act)
                                d.setContentView(view)
                                d.show()
                            }
                        }
                    } catch (t: Throwable) {
                        result = "EX " + t.javaClass.name + ": " + (t.message ?: "")
                        android.util.Log.e("DevServer", "layout $name", t)
                    }
                }
                ok(ex, result)
            }
            "/handlers" -> {
                // which uncaught exception handlers are installed (diagnostics)
                val sb = StringBuilder()
                sb.append("default=").append(Thread.getDefaultUncaughtExceptionHandler()?.javaClass?.name).append('\n')
                onEdt { sb.append("edt=").append(Thread.currentThread().uncaughtExceptionHandler?.javaClass?.name).append('\n') }
                sb.append("err=").append(System.err.javaClass.name).append('\n')
                ok(ex, sb.toString())
            }
            "/state" -> {
                val sb = StringBuilder()
                onEdt {
                    val ctx = com.lagradost.desktop.runtime.AndroidRuntime.context
                    sb.append("native=").append(com.lagradost.desktop.core.Navigator.stack.joinToString(" > ") { it.route.toString().take(80) }).append('\n')
                    sb.append("fluentDialogs=").append(com.lagradost.desktop.ui.fluent.Overlays.dialogs.size).append('\n')
                    sb.append("activities=").append(com.lagradost.desktop.ActivityStack.activities.joinToString { it.javaClass.simpleName }).append('\n')
                    val wc = com.lagradost.desktop.platform.WinChrome
                    sb.append("chrome: enabled=${wc.enabled} maximized=${wc.maximized} keepBar=${wc.keepBar} autoHides=${wc.autoHides} windowedBar=${wc.windowedBar} revealed=${wc.revealed} overlayActive=${com.lagradost.desktop.ui.screens.player.NativeVideo.overlayActive} overlayPainted=${com.lagradost.desktop.ui.screens.player.NativeVideo.overlayPainted}\n")
                    for (e in mainNavController()?.backStackSnapshot().orEmpty()) {
                        val id = e.destination.id
                        sb.append(runCatching { ctx.resources.getResourceEntryName(id) }.getOrDefault(id.toString())).append('\n')
                    }
                    sb.append("dialogs=").append(DesktopUiHost.androidDialogs.size).append('\n')
                    sb.append("layoutReports=").append(com.lagradost.desktop.runtime.ui.LayoutReporter.reports)
                        .append(" flushed=").append(com.lagradost.desktop.runtime.ui.LayoutReporter.flushed).append('\n')
                    sb.append("scale=").append(scale()).append(" size=").append(content().size).append('\n')
                }
                ok(ex, sb.toString())
            }
            "/plugins" -> {
                val sb = StringBuilder()
                for ((path, p) in com.lagradost.cloudstream3.plugins.PluginManager.plugins.toMap()) {
                    val settings = (p as? com.lagradost.cloudstream3.plugins.Plugin)?.openSettings != null
                    sb.append(p.javaClass.name).append(" settings=").append(settings).append(' ').append(path.substringAfterLast('\\').substringAfterLast('/')).append('\n')
                }
                ok(ex, sb.toString())
            }
            "/plugin-settings" -> {
                val name = q["name"]!!.lowercase()
                val plugin = com.lagradost.cloudstream3.plugins.PluginManager.plugins.toMap().entries.firstOrNull { (path, p) ->
                    p.javaClass.name.lowercase().contains(name) || path.lowercase().contains(name)
                }?.value as? com.lagradost.cloudstream3.plugins.Plugin ?: error("no plugin $name")
                val open = plugin.openSettings ?: error("${plugin.javaClass.name} has no settings")
                onEdt { open(com.lagradost.desktop.DesktopBootstrap.activity) }
                ok(ex)
            }
            "/viewtree" -> {
                val sb = StringBuilder()
                onEdt {
                    if (q["root"] == "activity") {
                        dumpView(com.lagradost.desktop.DesktopBootstrap.activity.getWindow().getDecorView(), 0, sb)
                        return@onEdt
                    }
                    val dialogs = DesktopUiHost.androidDialogs.toList()
                    val index = q["dialog"]?.toInt() ?: (dialogs.size - 1)
                    val dialog = dialogs.getOrNull(index)
                    val w = dialog?.getWindow()
                    if (w != null) {
                        sb.append("window gravity=").append(w.gravityState).append(" w=").append(w.layoutWidthState)
                            .append(" h=").append(w.layoutHeightState).append(" dialog=").append(dialog.javaClass.name).append('\n')
                        dumpView(w.getDecorView(), 0, sb)
                    } else sb.append("no dialog\n")
                }
                ok(ex, sb.toString())
            }
            "/plugin-res" -> {
                // dumps an XML resource (layout/drawable/...) of a plugin: ?name=jellyfin&type=drawable&res=button_red
                val name = q["name"]!!.lowercase()
                val plugin = com.lagradost.cloudstream3.plugins.PluginManager.plugins.toMap().entries.firstOrNull { (path, p) ->
                    p.javaClass.name.lowercase().contains(name) || path.lowercase().contains(name)
                }?.value as? com.lagradost.cloudstream3.plugins.Plugin ?: error("no plugin $name")
                val res = plugin.resources ?: error("plugin has no resources")
                val type = q["type"] ?: "drawable"
                val sb = StringBuilder()
                val resName = q["res"]
                if (resName == null) {
                    // list the resources of that type
                    for (id in 0x7f000000..0x7fffffff step 1) break
                    sb.append("give res=<name>")
                } else {
                    val pkg = res.javaClass.getMethod("getResourcePackageName", Int::class.javaPrimitiveType)
                    var id = res.getIdentifier(resName, type, null)
                    if (id == 0) id = res.getIdentifier(resName, type, "com.lagradost.cloudstream3")
                    if (id == 0) error("not found $type/$resName")
                    val parser = res.getXml(id)
                    var depth = 0
                    var event = parser.getEventType()
                    while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                        when (event) {
                            org.xmlpull.v1.XmlPullParser.START_TAG -> {
                                sb.append("  ".repeat(depth)).append('<').append(parser.getName())
                                for (i in 0 until parser.getAttributeCount()) {
                                    sb.append(' ').append(parser.getAttributeName(i)).append("=\"").append(parser.getAttributeValue(i)).append('"')
                                }
                                sb.append(">\n")
                                depth++
                            }
                            org.xmlpull.v1.XmlPullParser.END_TAG -> depth--
                        }
                        event = parser.next()
                    }
                    @Suppress("UNUSED_VARIABLE") val unused = pkg
                }
                ok(ex, sb.toString())
            }
            "/find" -> {
                // window pixel center of Android views whose text, hint or content description contains ?text=
                val needle = q["text"]!!.lowercase()
                val sb = StringBuilder()
                onEdt {
                    for ((root, pos) in com.lagradost.desktop.runtime.ui.HostPositions.positions.toMap()) {
                        fun walk(v: android.view.View, x: Int, y: Int) {
                            if (v.getVisibility() != android.view.View.VISIBLE) return
                            val label = when (v) {
                                is android.widget.TextView -> v.getText().toString() + " " + (v.getHint() ?: "")
                                else -> ""
                            } + " " + (v.getContentDescription() ?: "")
                            if (label.lowercase().contains(needle)) {
                                sb.append(v.javaClass.simpleName).append(" \"").append(label.trim().take(40)).append("\" x=")
                                    .append((pos.x + x + v.getWidth() / 2).toInt()).append(" y=").append((pos.y + y + v.getHeight() / 2).toInt()).append('\n')
                            }
                            if (v is android.view.ViewGroup) for (c in v.children.toList()) {
                                val sx = if (v is android.widget.ScrollView) v.getScrollY() else 0
                                walk(c, x + c.getLeft(), y + c.getTop() - sx)
                            }
                        }
                        walk(root, 0, 0)
                    }
                }
                ok(ex, sb.toString())
            }
            "/substyle" -> {
                // dev: change the subtitle font as the style editor does (saved for every video, sent to the player): /substyle?font=Netflix | font=none | file=C:/Windows/Fonts/arial.ttf
                with(com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion) {
                    val old = subtitleStyleState.value
                    val style = when {
                        q["file"] != null -> old.copy(font = com.lagradost.cloudstream3.ui.subtitles.SubtitleFont.Custom, typefaceFilePath = q["file"])
                        q["font"] == "none" -> old.copy(font = null, typefaceFilePath = null)
                        q["font"] != null -> old.copy(font = com.lagradost.cloudstream3.ui.subtitles.SubtitleFont.valueOf(q["font"]!!), typefaceFilePath = null)
                        else -> old
                    }
                    subtitleStyleState.value = style
                    com.lagradost.desktop.runtime.AndroidRuntime.context.saveStyle(style)
                    applyStyleEvent.invoke(style)
                    ok(ex, "font=${style.font} file=${style.typefaceFilePath} saved=${getCurrentSavedStyle().font}")
                }
            }
            "/subsync" -> {
                // dev: automatic subtitle timing: /subsync?start=1 starts it on the playing video, /subsync shows where it is
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                if (q["start"] == "1") com.lagradost.desktop.ui.screens.player.SubtitleSync.start(s)
                ok(ex, "${com.lagradost.desktop.ui.screens.player.SubtitleSync.state} delay=${s.subtitleDelayMs}")
            }
            "/addsub" -> {
                // dev: add an external subtitle file to the playing video and select it
                val p = com.lagradost.desktop.player.MpvPlayer.active ?: return ok(ex, "no player")
                val file = java.io.File(q["file"]!!)
                val sd = com.lagradost.cloudstream3.ui.player.SubtitleData(q["name"] ?: "Test", "", file.toURI().toString(), com.lagradost.cloudstream3.ui.player.SubtitleOrigin.DOWNLOADED_FILE, "application/x-subrip", emptyMap(), q["lang"])
                p.setActiveSubtitles(setOf(sd))
                // &second=1: as the second subtitle (mpv secondary-sid), the way a signs & songs track is added from the search dialog
                if (q["second"] != null) p.setSecondarySubtitle(sd) else p.setPreferredSubtitles(sd)
                ok(ex, "second=${q["second"] != null} ownPlaces=${p.secondaryKeepsPlaces()}")
            }
            "/mpv" -> {
                // dev: read (and set) an mpv property of the playing video: /mpv?name=sub-use-margins&set=no
                val p = com.lagradost.desktop.player.MpvPlayer.active ?: return ok(ex, "no player")
                val name = q["name"]!!
                q["set"]?.let { p.setMpvProperty(name, it) }
                ok(ex, "$name=${p.getMpvPropertyString(name)}")
            }
            "/mpvshot" -> {
                // dev: what mpv itself draws, as a PNG file: /mpvshot?file=C:/x/a.png&mode=subtitles|video|window (the native player's own window can not be captured from outside)
                val p = com.lagradost.desktop.player.MpvPlayer.active ?: return ok(ex, "no player")
                val file = java.io.File(q["file"]!!)
                val rc = p.mpvCommandResult("screenshot-to-file", file.absolutePath, q["mode"] ?: "subtitles")
                ok(ex, "rc=$rc size=${file.length()}")
            }
            "/mpvcmd" -> {
                // dev: any mpv command, arguments separated by | : /mpvcmd?args=sub-add|C:/x/signs.ass|auto
                val p = com.lagradost.desktop.player.MpvPlayer.active ?: return ok(ex, "no player")
                ok(ex, "rc=${p.mpvCommandResult(*q["args"]!!.split('|').toTypedArray())}")
            }
            "/mem" -> {
                // dev: where the memory of this process is: heap, other JVM memory, threads, classes, direct buffers, native libraries, and what Windows reports as the working set
                val mx = java.lang.management.ManagementFactory.getMemoryMXBean()
                val rt = Runtime.getRuntime()
                val cl = java.lang.management.ManagementFactory.getClassLoadingMXBean()
                val th = java.lang.management.ManagementFactory.getThreadMXBean()
                val direct = java.lang.management.ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean::class.java).joinToString(", ") { it.name + " " + it.memoryUsed / 1_048_576 + " MB" }
                val mb = { v: Long -> (v / 1_048_576).toString() + " MB" }
                ok(ex, "heap used " + mb(mx.heapMemoryUsage.used) + " / committed " + mb(mx.heapMemoryUsage.committed) + " / max " + mb(mx.heapMemoryUsage.max) + "\n" +
                    "non-heap used " + mb(mx.nonHeapMemoryUsage.used) + " / committed " + mb(mx.nonHeapMemoryUsage.committed) + "\n" +
                    "classes " + cl.loadedClassCount + ", threads " + th.threadCount + "\n" + "buffers: " + direct)
            }
            "/edtprofile" -> {
                // dev: what the UI thread spends its busy time on: /edtprofile?start=1 ... do something ... /edtprofile?stop=1&top=40
                if (q["start"] != null) { com.lagradost.desktop.tools.EdtSampler.start(q["ms"]?.toLongOrNull() ?: 4L, q["thread"]?.ifBlank { null }); ok(ex, "sampling") }
                else if (q["threads"] != null) ok(ex, com.lagradost.desktop.tools.EdtSampler.threads(q["top"]?.toIntOrNull() ?: 14))
                else if (q["jank"] != null) ok(ex, com.lagradost.desktop.tools.EdtSampler.jank(q["s"]?.toIntOrNull() ?: 10, q["jank"]?.toIntOrNull() ?: 50, q["top"]?.toIntOrNull() ?: 14))
                else ok(ex, com.lagradost.desktop.tools.EdtSampler.stop(q["top"]?.toIntOrNull() ?: 40))
            }
            "/gpubench" -> {
                // dev: first-draw cost of a row of posters: /gpubench?mode=row|bare&n=12&reps=3
                com.lagradost.desktop.tools.GpuBench.holdMs = q["hold"]?.toLongOrNull() ?: 0L
                val runs = kotlinx.coroutines.runBlocking { com.lagradost.desktop.tools.GpuBench.run(q["mode"] ?: "row", q["n"]?.toIntOrNull() ?: 12, q["reps"]?.toIntOrNull() ?: 3) }
                ok(ex, runs.joinToString("\n") { f -> "max=" + (f.maxOrNull() ?: 0) + " >33=" + f.count { it > 33 } + " >50=" + f.count { it > 50 } + " stall=" + f.sumOf { maxOf(0L, it - 17) } + " ms | " + f.take(14).joinToString(" ") })
            }
            "/composetrace" -> {
                // dev: composition cost per composable: /composetrace?start=1 ... do something ... /composetrace?stop=1&top=40
                if (q["start"] != null) { com.lagradost.desktop.tools.ComposeTrace.start(); ok(ex, "tracing") }
                else ok(ex, com.lagradost.desktop.tools.ComposeTrace.stop(q["top"]?.toIntOrNull() ?: 40))
            }
            "/textaudit" -> {
                // dev: texts that did not fit (cut by an ellipsis) since the last clear; needs -Dcloudstream.textaudit=1. /textaudit?clear=1 empties the list first
                if (q["clear"] != null) com.lagradost.desktop.ui.fluent.TextAudit.clear()
                ok(ex, com.lagradost.desktop.ui.fluent.TextAudit.report())
            }
            "/framestats" -> ok(ex, com.lagradost.desktop.tools.FrameStats.report(q["s"]?.toInt() ?: 10) + (q["worst"]?.toIntOrNull()?.let { "\n" + com.lagradost.desktop.tools.FrameStats.worst(q["s"]?.toInt() ?: 10, it) } ?: ""))
            "/videostats" -> {
                // dev: how the video frames keep up (render thread) and what mpv says about timing
                val p = com.lagradost.desktop.player.MpvPlayer.active ?: return ok(ex, "no player")
                val surface = com.lagradost.desktop.ui.screens.player.PlayerSession.active?.surface
                val props = listOf("time-pos", "speed", "avsync", "total-avsync-change", "frame-drop-count", "decoder-frame-drop-count", "vo-delayed-frame-count", "mistimed-frame-count", "container-fps", "estimated-vf-fps", "video-params/w", "video-params/h", "hwdec-current", "paused-for-cache", "demuxer-cache-duration")
                ok(ex, "surface: ${surface?.stats?.last}\npresent: ${surface?.present?.last}\npacer: ${com.lagradost.desktop.player.FramePacer.last}\nsmooth: ${surface?.smoothLast} useful=${surface?.blendUseful}\n" + props.joinToString("\n") { "$it=${p.getMpvPropertyString(it)}" })
            }
            "/mpvsample" -> {
                // dev: hitches in the picture and in the audio timeline: /mpvsample?s=30 samples the frame counter, time-pos and audio-pts every 5 ms and
                // lists every gap of 70+ ms between frames and every jump of the audio clock against the wall clock
                val p = com.lagradost.desktop.player.MpvPlayer.active ?: return ok(ex, "no player")
                val seconds = q["s"]?.toInt() ?: 30
                val sb = StringBuilder()
                val t0 = System.nanoTime()
                var lastFrame = -1L; var lastFrameAt = 0.0
                var lastAudio = Double.NaN; var lastAudioAt = 0.0
                var frames = 0; var gaps = 0; var jumps = 0; var maxGap = 0.0
                while ((System.nanoTime() - t0) / 1e9 < seconds) {
                    val now = (System.nanoTime() - t0) / 1e9
                    val frame = p.getMpvPropertyString("estimated-frame-number")?.toLongOrNull()
                    if (frame != null && frame != lastFrame) {
                        if (lastFrame >= 0) { frames++; val gap = (now - lastFrameAt) * 1000; if (gap > maxGap) maxGap = gap; if (gap >= 70) { gaps++; sb.append("frame gap %.0f ms at %.2f s (frame %d)\n".format(gap, now, frame)) } }
                        lastFrame = frame; lastFrameAt = now
                    }
                    val audio = p.getMpvPropertyString("audio-pts")?.toDoubleOrNull()
                    if (audio != null && audio != lastAudio) {
                        if (!lastAudio.isNaN()) {
                            val drift = (audio - lastAudio) - (now - lastAudioAt)
                            if (kotlin.math.abs(drift) > 0.08) { jumps++; sb.append("audio clock jump %+.0f ms at %.2f s\n".format(drift * 1000, now)) }
                        }
                        lastAudio = audio; lastAudioAt = now
                    }
                    Thread.sleep(5)
                }
                ok(ex, sb.toString() + "frames=$frames gaps(70+ms)=$gaps maxGap=%.0f ms audioJumps=$jumps".format(maxGap))
            }
            "/osdl" -> {
                // dev: the OpenSubtitles download request in several variants (which one is answered with the link and which with a block page)
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                val repo = com.lagradost.cloudstream3.ui.player.GeneratorPlayer.subsProviders.firstOrNull { it.idPrefix == "opensubtitles" } ?: return ok(ex, "no provider")
                val auth = repo.authData() ?: return ok(ex, "not signed in")
                val sb = StringBuilder()
                kotlinx.coroutines.runBlocking {
                    val entity = s.searchSubtitles(q["q"] ?: s.defaultSubtitleQuery, "en").firstOrNull { it.idPrefix == "opensubtitles" } ?: return@runBlocking
                    val id = entity.data
                    val key = com.lagradost.cloudstream3.syncproviders.providers.OpenSubtitlesApi.API_KEY
                    val host = com.lagradost.cloudstream3.syncproviders.providers.OpenSubtitlesApi.HOST
                    val bearer = "Bearer ${auth.token.accessToken}"
                    val browser = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                    suspend fun run(name: String, ua: String, json: Boolean, accept: String?) {
                        val headers = buildMap { put("user-agent", ua); put("Api-Key", key); put("Authorization", bearer); put("Content-Type", "application/json"); accept?.let { put("Accept", it) } }
                        val r = runCatching {
                            if (json) com.lagradost.cloudstream3.app.post("$host/download", headers = headers, json = mapOf("file_id" to id.toInt()))
                            else com.lagradost.cloudstream3.app.post("$host/download", headers = headers, data = mapOf("file_id" to id))
                        }
                        sb.append(name).append(": ").append(r.fold({ x -> "${x.code} " + x.text.take(40).replace("\n", " ") }, { e -> "error ${e.message}" })).append('\n')
                        val link = r.getOrNull()?.text?.let { Regex("\"link\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
                        if (link != null) {
                            val f = runCatching { com.lagradost.cloudstream3.app.get(link, headers = mapOf("user-agent" to ua)) }
                            sb.append("    file: ").append(f.fold({ x -> "${x.code} ${x.okhttpResponse.header("Content-Type")} " + x.text.take(50).replace("\n", " ") }, { e -> "error ${e.message}" })).append('\n')
                        }
                    }
                    run("form, Cloudstream UA, Accept */*", "Cloudstream3 v0.2", false, "*/*")
                    run("json, Cloudstream UA, Accept */*", "Cloudstream3 v0.2", true, "*/*")
                    run("json, Cloudstream UA, no Accept", "Cloudstream3 v0.2", true, null)
                    run("json, browser UA, Accept json", browser, true, "application/json")
                    run("form, browser UA", browser, false, null)
                }
                ok(ex, sb.toString())
            }
            "/dns" -> {
                // dev: how this process resolves a name: the JVM, and the HTTP client's Dns.SYSTEM / default proxy selector
                val host = q["host"]!!
                val a = runCatching { java.net.InetAddress.getAllByName(host).joinToString { it.hostAddress } }.getOrElse { "FAILED $it" }
                val b = runCatching { okhttp3.Dns.SYSTEM.lookup(host).joinToString { it.hostAddress } }.getOrElse { "FAILED $it" }
                val c = runCatching { java.net.ProxySelector.getDefault()?.javaClass?.name + " -> " + java.net.ProxySelector.getDefault()?.select(java.net.URI("https://$host/")).toString() }.getOrElse { "FAILED $it" }
                val d = runCatching { com.lagradost.cloudstream3.app.baseClient.dns.lookup(host).joinToString { it.hostAddress } }.getOrElse { "FAILED $it" }
                ok(ex, "InetAddress: $a\nDns.SYSTEM: $b\nThe app's client (with the public DNS fallback): $d\nProxySelector: $c\n")
            }
            "/sublist" -> {
                // dev: the subtitles the player page offers (name, language, origin, link) and the one that shows
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                val cur = s.currentSubtitle()
                val fit = runCatching { s.subtitleFitNotes() }.getOrDefault(emptyMap())
                ok(ex, s.subtitles().joinToString("\n") { "${if (it == cur) "*" else " "} ${it.name.trim()} | lang=${it.languageCode} | ${it.origin} | ${fit[it.getId()] ?: "-"} | ${it.url.take(110)}" })
            }
            "/open" -> {
                // dev: the title page of an item by address: /open?api=Cinemeta&url=stremio://item/movie/tt1254207&name=Big Buck Bunny
                onEdt { com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Details(q["url"]!!, q["api"]!!, q["name"] ?: "Title")) }
                ok(ex)
            }
            "/stremio" -> {
                // dev: /stremio?add=<url> | remove=<url> | enable=<url>&on=0|1 | streams=<type>|<id> | list=1
                val out = StringBuilder()
                kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    q["add"]?.let { u -> out.append(com.lagradost.desktop.stremio.StremioAddons.add(u).fold({ "added ${it.name}" }, { "FAILED ${it.message}" })).append('\n') }
                    q["remove"]?.let { com.lagradost.desktop.stremio.StremioAddons.remove(com.lagradost.desktop.stremio.StremioClient.normalizeManifestUrl(it)); out.append("removed\n") }
                    q["enable"]?.let { com.lagradost.desktop.stremio.StremioAddons.setEnabled(com.lagradost.desktop.stremio.StremioClient.normalizeManifestUrl(it), q["on"] != "0"); out.append("ok\n") }
                    q["streams"]?.let { t ->
                        val (type, id) = t.split('|', limit = 2)
                        val subs = ArrayList<String>()
                        val links = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
                        val ok = kotlinx.coroutines.withTimeoutOrNull(60_000) {
                            com.lagradost.desktop.stremio.StremioStreams.collect(com.lagradost.desktop.stremio.StremioStreams.Target(type, id), { s -> synchronized(subs) { subs.add(s.lang) } }, { l -> synchronized(links) { links.add(l) } })
                        }
                        out.append("collected=$ok links=${links.size} subs=${subs.size} ${subs.groupingBy { it }.eachCount()}\n")
                        links.take(12).forEach { out.append(" ${it.type} q=${it.quality} ${it.name.take(110)}\n") }
                        // &play=1: those links in the player, in the order the player sorts them (torrents by seeders, then quality)
                        if (q["play"] == "1" && links.isNotEmpty()) onEdt {
                            com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(links.toList(), emptyList()), 0, null))
                        }
                    }
                    com.lagradost.desktop.stremio.StremioAddons.addons.forEach { a -> out.append("${if (a.enabled) "on " else "off"} ${a.name} ${a.manifest?.version} catalogs=${a.manifest?.catalogs?.size} stream=${a.manifest?.providesStreams} subs=${a.manifest?.providesSubtitles} ${a.manifestUrl.take(70)}\n") }
                }
                ok(ex, out.toString())
            }
            "/installplugin" -> {
                // dev: install and load one extension through the app's own installer (into the data folder this run uses):
                // /installplugin?url=https://raw.githubusercontent.com/OWNER/REPO/builds/Name.cs3&name=Name&repo=<repository url>
                val act = com.lagradost.desktop.DesktopBootstrap.activity
                val ok = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    com.lagradost.cloudstream3.plugins.PluginManager.downloadPlugin(act, q["url"]!!, null, q["name"]!!, q["repo"] ?: q["url"]!!, true)
                }
                ok(ex, "installed=$ok providers=${com.lagradost.cloudstream3.APIHolder.allProviders.map { it.name }.filter { it.contains(q["name"]!!, true) }}")
            }
            "/nepusolve" -> {
                // dev: Nepu's own Cloudflare solver window (a page in an AlertDialog with a Cancel button) opened the way the extension opens it after a blocked
                // request: /nepusolve?wait=20000 ; answers true / false / null (still open after the wait: the window is closed) and the time it took
                val plugin = com.lagradost.cloudstream3.plugins.PluginManager.plugins.toMap().values.firstOrNull { it.javaClass.name.contains("nepu", true) } ?: return ok(ex, "no Nepu")
                val m = plugin.javaClass.classLoader.loadClass("com.csksy.nepu.NepuCFKt").getMethod("solveNepuCloudflare", String::class.java, kotlin.coroutines.Continuation::class.java)
                val started = System.currentTimeMillis()
                val result = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(q["wait"]?.toLong() ?: 20_000L) {
                        kotlinx.coroutines.suspendCancellableCoroutine<Any?> { cont ->
                            val r = m.invoke(null, "https://nepu.io/", cont)
                            if (r !== kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) cont.resumeWith(Result.success(r))
                        }
                    }
                }
                ok(ex, "result=$result after ${System.currentTimeMillis() - started} ms")
            }
            "/offline" -> {
                // dev: pretend the internet is gone (/offline?on=1: every web request of the app goes to a port nobody answers) or back (on=0)
                val on = q["on"] == "1"
                for (p in listOf("http", "https")) {
                    if (on) { System.setProperty("$p.proxyHost", "127.0.0.1"); System.setProperty("$p.proxyPort", "9") }
                    else { System.clearProperty("$p.proxyHost"); System.clearProperty("$p.proxyPort") }
                }
                System.setProperty("http.nonProxyHosts", "localhost|127.0.0.1")
                ok(ex, "offline=$on")
            }
            "/torrenton" -> {
                // dev: what "Turn on and download" in the torrent notice does (the notice is in the player's window, out of /click's reach)
                com.lagradost.desktop.torrent.TorrentEngine.chooseEnabled(true)
                com.lagradost.desktop.torrent.TorrentEngine.install { ok -> android.util.Log.i("DevServer", "torrent engine install: $ok") }
                ok(ex, "installing")
            }
            "/support" -> {
                // dev: the star / donation / news window shown every two days, now
                onEdt { com.lagradost.desktop.ui.shell.SupportPrompt.show() }
                ok(ex)
            }
            "/download" -> {
                // dev: downloads as the buttons do. On a title page: /download?start=1 (the film, or the &ep=<n>th episode shown, default the first).
                // /download = what the downloader says of every download; /download?act=Pause|Resume|Stop&id=<id> ; /download?delete=<id>
                val dm = com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
                val ctx = com.lagradost.desktop.DesktopBootstrap.activity
                if (q["start"] != null) {
                    val vm = com.lagradost.desktop.core.Navigator.current.vms.get<com.lagradost.cloudstream3.ui.result.ResultViewModel2>()
                    val film = (vm.movie.value as? com.lagradost.cloudstream3.mvvm.Resource.Success)?.value?.second
                    val ep = film ?: (vm.episodes.value as? com.lagradost.cloudstream3.mvvm.Resource.Success)?.value?.getOrNull(q["ep"]?.toIntOrNull() ?: 0) ?: return ok(ex, "nothing to download on this page")
                    onEdt { vm.handleAction(com.lagradost.cloudstream3.ui.result.EpisodeClickEvent(com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_EPISODE, ep)) }
                    return ok(ex, "started id=${ep.id} ${ep.name} (${ep.headerName})")
                }
                // /download?url=<address>&name=<n>: a download of that address as a film of its own (the test server's failures: dropped, refused, too big)
                q["url"]?.let { u ->
                    val name = q["name"] ?: "Dev download"
                    val id = (u + name).hashCode() and 0x3fffffff
                    val ep = com.lagradost.cloudstream3.ui.result.buildResultEpisode(
                        headerName = name, name = name, episode = 1, data = u, apiName = "Dev", id = id, index = 0,
                        tvType = com.lagradost.cloudstream3.TvType.Movie, parentId = id + 1,
                    )
                    val link = kotlinx.coroutines.runBlocking {
                        com.lagradost.cloudstream3.utils.newExtractorLink("Dev", name, u, com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO)
                    }
                    com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager.addToQueue(
                        com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadQueueItem(
                            ep, true, name, com.lagradost.cloudstream3.TvType.Movie, null, "Dev", id + 1, u, listOf(link), emptyList(),
                        ).toWrapper(),
                    )
                    return ok(ex, "queued id=$id")
                }
                q["why"]?.let { id -> return ok(ex, "${dm.downloadStatus[id.toInt()]} | ${dm.failureReasons[id.toInt()]}") }
                q["act"]?.let { a -> dm.downloadEvent.invoke(q["id"]!!.toInt() to com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.DownloadActionType.valueOf(a)); return ok(ex, "$a sent") }
                q["delete"]?.let { id ->
                    com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager.cancelDownload(id.toInt())
                    dm.deleteFilesAndUpdateSettings(ctx, setOf(id.toInt()), kotlinx.coroutines.MainScope())
                    return ok(ex, "delete asked")
                }
                // /download?play=<id>: the saved file is played as a click on its row does
                q["play"]?.let { id ->
                    val saved = with(com.lagradost.cloudstream3.utils.DataStore) {
                        ctx.getKeys(com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE).mapNotNull { k -> ctx.getKey<com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadEpisodeCached>(k) }.firstOrNull { it.id == id.toInt() }
                    } ?: return ok(ex, "no saved episode $id")
                    onEdt { com.lagradost.cloudstream3.ui.download.DownloadButtonSetup.handleDownloadClick(com.lagradost.cloudstream3.ui.download.DownloadClickEvent(com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PLAY_FILE, saved)) }
                    return ok(ex, "playing ${saved.name} E${saved.episode}")
                }
                val sb = StringBuilder()
                // where a download started now would be saved
                with(com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement) { sb.append("folder: ${runCatching { ctx.getBasePath().let { it.first?.filePath() + " (setting: " + it.second + ")" } }.getOrElse { it.toString() }}\n") }
                for ((id, type) in dm.downloadStatus.toMap()) {
                    val info = runCatching { dm.getDownloadFileInfo(ctx, id) }.getOrNull()
                    sb.append("$id $type file=${info?.fileLength} of ${info?.totalBytes} ${info?.path}\n")
                }
                ok(ex, sb.toString().ifEmpty { "no downloads this run" })
            }
            "/boundslog" -> {
                // dev: every change of place, size or visibility of the app's windows and of the video's own window, sampled every 2 ms for &ms= (default 3000):
                // /boundslog?ms=4000 starts it (answers at once), then e.g. /playurl?url=..., then /boundslog?get=1 ; what moves when a video starts
                if (q["get"] != null) return ok(ex, boundsLog.toString())
                val ms = q["ms"]?.toLongOrNull() ?: 3000L
                val out = StringBuffer().also { boundsLog = it }
                val last = HashMap<String, String>()
                val started = System.nanoTime()
                Thread {
                while ((System.nanoTime() - started) / 1_000_000 < ms) {
                    val now = LinkedHashMap<String, String>()
                    for (w in java.awt.Window.getWindows()) if (w.isDisplayable) now["${w.javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(w))}"] = "${w.x},${w.y} ${w.width}x${w.height} ${if (w.isVisible) "shown" else "hidden"}"
                    com.lagradost.desktop.ui.screens.player.NativeVideo.canvas?.let { c -> now["video"] = "${c.x},${c.y} ${c.width}x${c.height} ${if (c.isVisible) "shown" else "hidden"} parent=${c.parent?.let { p -> "${p.x},${p.y} ${p.width}x${p.height} ${if (p.isVisible) "shown" else "hidden"}" }}" }
                    for ((k, v) in now) if (last[k] != v) { out.append((System.nanoTime() - started) / 1_000_000).append(" ms  ").append(k).append("  ").append(v).append('\n'); last[k] = v }
                    for (k in last.keys.toList()) if (k !in now) { out.append((System.nanoTime() - started) / 1_000_000).append(" ms  ").append(k).append("  gone\n"); last.remove(k) }
                    Thread.sleep(2)
                }
                }.start()
                ok(ex, "sampling for $ms ms")
            }
            "/clonesite" -> {
                // dev: Settings > General > Clone site without the dialog: /clonesite?api=Kickassanime&name=Kick2&url=https://example.org (then /apisearch?name=Kick2&q=...)
                val api = com.lagradost.cloudstream3.APIHolder.allProviders.firstOrNull { it.name.equals(q["api"], true) } ?: return ok(ex, "no provider")
                val parent = (api as? com.lagradost.desktop.isolate.RemoteMainAPI)?.className ?: api::class.simpleName ?: return ok(ex, "no class name")
                val site = com.lagradost.cloudstream3.ui.settings.SettingsGeneral.CustomSite(parent, q["name"]!!, q["url"] ?: api.mainUrl, api.lang)
                val key = com.lagradost.cloudstream3.utils.USER_PROVIDER_API
                val now = com.lagradost.cloudstream3.CloudStreamApp.getKey<Array<com.lagradost.cloudstream3.ui.settings.SettingsGeneral.CustomSite>>(key)?.toMutableList() ?: mutableListOf()
                now.add(site)
                com.lagradost.cloudstream3.CloudStreamApp.setKey(key, now.toTypedArray())
                com.lagradost.cloudstream3.MainActivity.afterPluginsLoadedEvent.invoke(false)
                ok(ex, "saved a copy of $parent (${if (api is com.lagradost.desktop.isolate.RemoteMainAPI) "in the sandbox" else "in the app"}) as ${site.name} ${site.url}")
            }
            "/apisearch" -> {
                // dev: one provider's search by name, with the error if it throws: /apisearch?name=Zinkmovies%20Monster&q=leo
                val api = com.lagradost.cloudstream3.APIHolder.allProviders.firstOrNull { it.name.equals(q["name"], true) } ?: return ok(ex, "no provider")
                val out = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { kotlinx.coroutines.withTimeout(90_000) { api.search(q["q"]!!, 1) } }
                        .fold({ r -> "${api.name} ${api.mainUrl}: ${r?.items?.size} results ${r?.items?.take(5)?.map { it.name + " " + it.url }}" }, { "${api.name} ${api.mainUrl}: threw $it\n" + it.stackTraceToString().lineSequence().take(12).joinToString("\n") })
                }
                ok(ex, out)
            }
            "/subpick" -> {
                // dev: choose the n-th entry of the subtitle list (-1 = off) as the Subtitles menu does: /subpick?n=1
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                val list = s.subtitles()
                val n = q["n"]!!.toInt()
                onEdt { s.selectSubtitle(list.getOrNull(n)) }
                ok(ex, "picked ${list.getOrNull(n)?.name?.trim() ?: "none"} of ${list.size}")
            }
            "/suburl" -> {
                // dev: an online subtitle by link, the way an extension or a subtitle site delivers it: /suburl?url=http://...&name=Test
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                val url = q["url"]!!
                onEdt {
                    s.addAndSelectSubtitles(com.lagradost.cloudstream3.ui.player.SubtitleData(q["name"] ?: "Online test", "", url, com.lagradost.cloudstream3.ui.player.SubtitleOrigin.URL, "application/x-subrip", emptyMap(), q["lang"]))
                }
                ok(ex)
            }
            "/subtable" -> ok(ex, com.lagradost.desktop.ui.screens.player.PlayerSession.active?.debugSubtitleTable() ?: "no player page")
            "/subdeliver" -> {
                // dev: subtitles delivered by an "extension" while playing, left to the automatic choice: /subdeliver?urls=http://a.srt|http://b.srt&names=English 0|English 1&lang=en
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                val names = q["names"]?.split('|') ?: emptyList()
                val subs = q["urls"]!!.split('|').mapIndexed { i, url ->
                    com.lagradost.cloudstream3.ui.player.SubtitleData(names.getOrNull(i) ?: "English $i", "", url, com.lagradost.cloudstream3.ui.player.SubtitleOrigin.URL, "application/x-subrip", emptyMap(), q["lang"] ?: "en")
                }
                onEdt { s.debugDeliverSubtitles(*subs.toTypedArray()) }
                ok(ex)
            }
            "/subfile" -> {
                // dev: the "Add subtitle file" path without the native dialog: /subfile?file=C:/path/x.srt
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                onEdt { s.addSubtitleFile(java.io.File(q["file"]!!)) }
                ok(ex)
            }
            "/ossub" -> {
                // dev: online subtitle search + apply of the n-th result in the playing video: /ossub?q=<title>&lang=en&n=0
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                // &block=1 behaves as if www.opensubtitles.com were blocked (the older interface answers search and download)
                if (q["block"] != null) com.lagradost.cloudstream3.syncproviders.providers.OpenSubtitlesLegacy.markComBlocked()
                val out = kotlinx.coroutines.runBlocking {
                    val list = s.searchSubtitles(q["q"] ?: s.defaultSubtitleQuery, q["lang"] ?: "en").filter { q["provider"] == null || it.idPrefix == q["provider"] }
                    val n = q["n"]?.toInt() ?: 0
                    "results=${list.size} first=${list.take(3).map { it.name }}\n" + (list.getOrNull(n)?.let { "apply[$n]: " + s.applyOnlineSubtitle(it) } ?: "no result $n")
                }
                ok(ex, out)
            }
            "/mpvtest" -> {
                // dev: hand a link to mpv the way the mpv action does: /mpvtest?url=https://...mp4&exe=C:/path/mpv.exe&ref=https://site/&sub=1 (no exe: the chosen or found mpv)
                val ref = q["ref"]
                val link = kotlinx.coroutines.runBlocking { com.lagradost.cloudstream3.utils.newExtractorLink("test", "test", q["url"]!!) { if (ref != null) headers = mapOf("Referer" to ref, "Cookie" to "a=b") } }
                val exe = q["exe"]?.let { java.io.File(it) } ?: com.lagradost.desktop.player.ExternalPlayers.mpvPath()
                val outcome = com.lagradost.desktop.player.ExternalPlayers.openInMpv(link, "CloudStream test", emptyList(), q["at"]?.toDouble(), exe, q["x"]?.split('|').orEmpty())
                ok(ex, "ok=${outcome.ok} ${outcome.message ?: ""} mpv=$exe")
            }
            "/keymap" -> {
                // dev: the player's shortcuts and speed: /keymap (list), /keymap?add=<action id>&combo=<C S A:keyCode> (says why it was refused), /keymap?remove=..&combo=.., /keymap?reset=all|<action id>
                val km = com.lagradost.desktop.ui.screens.player.PlayerKeymap
                val byId = { id: String -> com.lagradost.desktop.ui.screens.player.PlayerAction.entries.first { it.id == id } }
                val combo = q["combo"]?.let { com.lagradost.desktop.ui.screens.player.KeyCombo.decode(it) }
                val result = when {
                    q["add"] != null -> "add: " + (onEdtResult { km.add(byId(q["add"]!!), combo!!) } ?: "added")
                    q["remove"] != null -> { onEdtResult { km.remove(byId(q["remove"]!!), combo!!) }; "removed" }
                    q["reset"] == "all" -> { onEdtResult { km.resetAll() }; "reset all" }
                    q["reset"] != null -> { onEdtResult { km.reset(byId(q["reset"]!!)) }; "reset" }
                    else -> ""
                }
                val list = com.lagradost.desktop.ui.screens.player.PlayerAction.entries.joinToString("\n") { a -> "${a.id} [${a.group.title}]: " + km.keysOf(a).joinToString(", ") { it.label + " (" + it.encode() + ")" } + if (km.isDefault(a)) "" else "  *changed" }
                val speed = com.lagradost.desktop.ui.screens.player.PlayerSession.active?.let { "speed=${it.speed} boosting=${it.boosting}" } ?: "no player"
                ok(ex, "$result\n$speed\n$list")
            }
            "/energytest" -> {
                // dev: hand a link to Energy Media Player the way its action does: /energytest?url=https://...mp4&ref=https://site/ (ref: goes through the header server)
                val ref = q["ref"]
                val link = kotlinx.coroutines.runBlocking { com.lagradost.cloudstream3.utils.newExtractorLink("test", "test", q["url"]!!) { if (ref != null) this.referer = ref } }
                val outcome = com.lagradost.desktop.player.ExternalPlayers.openInEnergy(link, q["title"] ?: "CloudStream test")
                ok(ex, "ok=${outcome.ok} ${outcome.message ?: ""} installed=${com.lagradost.desktop.player.ExternalPlayers.energyInstalled()} needsHeaders=${com.lagradost.desktop.player.ExternalPlayers.needsHeaders(link)}")
            }
            "/vlctest" -> {
                // dev: hand a link to VLC the way the VLC action does: /vlctest?url=https://...mp4 (VLC opens; it quits itself after 4 s)
                val link = kotlinx.coroutines.runBlocking { com.lagradost.cloudstream3.utils.newExtractorLink("test", "test", q["url"]!!) {} }
                val outcome = com.lagradost.desktop.player.ExternalPlayers.openInVlc(link, "CloudStream test", emptyList(), null, listOf("--play-and-exit", "--run-time=4", "--no-audio"))
                ok(ex, "ok=${outcome.ok} ${outcome.message ?: ""} vlc=${com.lagradost.desktop.player.ExternalPlayers.vlcPath()}")
            }
            "/mouseevents" -> {
                // dev: which windows get REAL mouse events (counts by window class and event kind since the first call; the first call installs the listener): /mouseevents
                if (!mouseListenerOn) {
                    mouseListenerOn = true
                    java.awt.Toolkit.getDefaultToolkit().addAWTEventListener({ ev ->
                        if (ev is MouseEvent) {
                            val w = SwingUtilities.getWindowAncestor(ev.component) ?: (ev.component as? java.awt.Window)
                            val key = "${w?.javaClass?.simpleName ?: "?"}/${w?.focusableWindowState}:${MouseEvent.getMouseModifiersText(0).ifEmpty { "" }}${ev.id}"
                            mouseCounts.merge(key, 1, Int::plus)
                            if (true) { mouseLog.add("${System.currentTimeMillis() % 100000} ${ev.id} btn=${ev.button} down=${ev.modifiersEx and 0x400} ${ev.x},${ev.y}"); while (mouseLog.size > 300) mouseLog.poll() }
                        }
                    }, java.awt.AWTEvent.MOUSE_EVENT_MASK or java.awt.AWTEvent.MOUSE_MOTION_EVENT_MASK)
                    return ok(ex, "listening")
                }
                if (q["log"] != null) {
                    val text = mouseLog.joinToString("\n")
                    if (q["clear"] != null) mouseLog.clear()
                    return ok(ex, text.ifEmpty { "no events" })
                }
                ok(ex, mouseCounts.entries.sortedBy { it.key }.joinToString("\n") { "${it.key} x${it.value}" }.ifEmpty { "no mouse events" })
            }
            "/windows" -> {
                // dev: the AWT windows of the app (class, title, shown, bounds in screen px)
                ok(ex, java.awt.Window.getWindows().joinToString("\n") { w -> "${w.javaClass.simpleName} '${(w as? java.awt.Dialog)?.title ?: (w as? java.awt.Frame)?.title ?: ""}' shown=${w.isShowing} ${w.bounds.x},${w.bounds.y} ${w.bounds.width}x${w.bounds.height} opacity=${w.opacity} focusable=${w.focusableWindowState}" })
            }
            "/cfgate" -> {
                // dev: what the Cloudflare gate thinks of an extension: /cfgate?api=AnimePahe
                val gate = com.lagradost.desktop.runtime.web.CloudflareGate
                // /cfgate?fake=<host>: a pretend solve of 25 s, to look at the corner chip
                q["fake"]?.let { h -> val solve = gate.beginSolve(h) {}; Thread { Thread.sleep(25_000); gate.endSolve(solve) }.apply { isDaemon = true }.start(); return ok(ex, "pretend solve of $h") }
                val api = com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(q["api"]!!)
                val host = api?.let { runCatching { java.net.URI(it.mainUrl).host }.getOrNull() }
                ok(ex, "active=${gate.activeApis()} host=$host apisOfHost=${host?.let { gate.apisOfHost(it) }} apisOfLoader=${api?.let { gate.apisOfLoader(it.javaClass.classLoader) }} inUseHost=${host?.let { gate.inUseHost(it) }} inUseOwner=${api?.let { gate.inUseOwner(it.javaClass) }} allowsSolving=${host?.let { gate.allowsSolving(it) }}")
            }
            "/ytstreams" -> {
                // dev: the YouTube streams the app's own fallback finds for a trailer: /ytstreams?url=https://www.youtube.com/watch?v=<id>
                val links = kotlinx.coroutines.runBlocking { com.lagradost.desktop.net.YouTubeStreams.links(q["url"]!!) }
                ok(ex, links.joinToString("\n") { "${it.name} ${it.quality}p audio=${it.audioTracks.size} ${it.url.take(70)}" }.ifBlank { "no streams" })
            }
            "/playurl" -> {
                // dev: play a plain link in the player to look at its controls: /playurl?url=https://...mp4&name=Title
                // a ClearKey channel: &kid=<hex>&key=<hex> (and &cookie=...)
                val link = kotlinx.coroutines.runBlocking {
                    val sent = buildMap { q["ua"]?.let { put("User-Agent", it) }; q["cookie"]?.let { put("Cookie", it) } }
                    if (q["key"] != null) com.lagradost.cloudstream3.utils.newDrmExtractorLink(q["name"] ?: "Test source", q["name"] ?: "Test source", q["url"]!!, uuid = com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID) {
                        quality = 1080; headers = sent; kid = q["kid"]; key = q["key"]; q["referer"]?.let { r -> referer = r }
                    } else com.lagradost.cloudstream3.utils.newExtractorLink(q["name"] ?: "Test source", q["name"] ?: "Test source", q["url"]!!) { quality = 1080; headers = sent; q["referer"]?.let { r -> referer = r } }
                }
                onEdt {
                    com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(listOf(link), emptyList()), 0, null))
                }
                ok(ex)
            }
            "/drop" -> {
                // dev: what a drop of files does (the drag itself can not be made here): /drop?file=C:/a.mp4|C:/b.srt ; /drop?text=<link>
                val files = q["file"]?.split('|')?.map { java.io.File(it) }
                var done = false
                onEdt { done = if (files != null) com.lagradost.desktop.ui.DropOpen.openFiles(files) else com.lagradost.desktop.ui.DropOpen.openText(q["text"] ?: "") }
                ok(ex, done.toString())
            }
            "/torrentdl" -> {
                // dev: what a torrent download reads: /torrentdl?magnet=<magnet>&mb=4 asks the engine for the address (TorrentEngine.downloadLink),
                // reads the first &mb= MB of it as the downloader would, then lets go of the torrent
                val out = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    val started = System.currentTimeMillis()
                    runCatching {
                        val src = com.lagradost.cloudstream3.utils.newExtractorLink("dev", "dev", q["magnet"]!!, com.lagradost.cloudstream3.utils.ExtractorLinkType.MAGNET)
                        val local = com.lagradost.desktop.torrent.TorrentEngine.downloadLink(src)
                        try {
                            val want = (q["mb"]?.toLongOrNull() ?: 4L) * 1024 * 1024
                            val c = java.net.URL(local.url).openConnection() as java.net.HttpURLConnection
                            c.setRequestProperty("Range", "bytes=0-${want - 1}")
                            val total = c.getHeaderField("Content-Range") ?: c.getHeaderField("Content-Length")
                            var read = 0L
                            c.inputStream.use { s -> val b = ByteArray(65536); while (read < want) { val n = s.read(b); if (n < 0) break; read += n } }
                            "address ${local.url}\nHTTP ${c.responseCode} size $total\nread ${read / 1024} KB in ${System.currentTimeMillis() - started} ms"
                        } finally { com.lagradost.desktop.torrent.TorrentEngine.downloadDone(local) }
                    }.getOrElse { "failed: $it" }
                }
                ok(ex, out)
            }
            "/torrents" -> {
                // dev: the torrent picker of a title: /torrents?q=Overgeared&ep=6
                onEdt { com.lagradost.desktop.ui.screens.details.TorrentPicker.show(q["q"] ?: "Overgeared", q["ep"]?.toIntOrNull(), q["poster"], null, season = q["season"]?.toIntOrNull()) }
                ok(ex)
            }
            "/sandboxstats" -> {
                // dev: how much memory the extension sandbox's program uses
                ok(ex, kotlinx.coroutines.runBlocking { com.lagradost.desktop.isolate.IsolatedHost.call("stats", com.lagradost.cloudstream3.mapper.createObjectNode(), 20_000) }.toString())
            }
            "/sandboxtrace" -> {
                // dev (run with -Dcloudstream.workerprobe=1): what a site sees of the app's own requests and of the sandbox's: /sandboxtrace?url=https://www.cloudflare.com/cdn-cgi/trace
                val url = q["url"] ?: "https://www.cloudflare.com/cdn-cgi/trace"
                val mine = kotlinx.coroutines.runBlocking { runCatching { com.lagradost.cloudstream3.app.get(url).text }.getOrElse { it.toString() } }
                val theirs = kotlinx.coroutines.runBlocking { com.lagradost.desktop.isolate.IsolatedHost.call("probe", com.lagradost.cloudstream3.mapper.createObjectNode().put("trace", url), 60_000) }
                ok(ex, "APP:\n$mine\nSANDBOX:\n${theirs.get("trace")?.asText()}")
            }
            "/sandboxweb" -> {
                // dev (run with -Dcloudstream.workerprobe=1): a browser view built in the extension sandbox, as an extension builds one, optionally shown in a dialog:
                // /sandboxweb?url=http://localhost:8899/page&seconds=20 answers with what the extension in the sandbox saw
                com.lagradost.desktop.isolate.RemoteBrowserHost.owns = { true }
                val body = com.lagradost.cloudstream3.mapper.createObjectNode().put("webUrl", q["url"]).put("webAs", "dev-probe").put("webDialogSeconds", q["seconds"]?.toIntOrNull() ?: 0)
                Thread({ val answer = runCatching { kotlinx.coroutines.runBlocking { com.lagradost.desktop.isolate.IsolatedHost.call("probe", body, 150_000) }.toString() }.getOrElse { it.toString() }; android.util.Log.i("sandboxweb", "result: $answer") }, "sandboxweb").apply { isDaemon = true }.start()
                ok(ex, "started: the answer is in the log (sandboxweb)")
            }
            "/playurls" -> {
                // dev: several plain links as the sources of one video, best first: /playurls?urls=http://a.mp4%7Chttp://b.mp4&names=One%7CTwo
                val urls = q["urls"]!!.split('|')
                val names = q["names"]?.split('|') ?: emptyList()
                val links = kotlinx.coroutines.runBlocking { urls.mapIndexed { i, u -> com.lagradost.cloudstream3.utils.newExtractorLink(names.getOrNull(i) ?: "Source $i", names.getOrNull(i) ?: "Source $i", u) { quality = 1000 - i * 100 } } }
                onEdt { com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(links, emptyList()), 0, null)) }
                ok(ex)
            }
            "/pick" -> {
                // dev: choose the n-th source (0 = first in the list) as the Sources dialog does: /pick?n=1
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player page")
                val list = s.sources()
                val n = q["n"]!!.toInt()
                onEdt { s.selectSource(list[n].link) }
                ok(ex, "picked ${list[n].name} of ${list.joinToString { it.name + if (it.usable) "" else "(failed)" }}")
            }
            "/border" -> {
                // dev: how 1 px borders are drawn: /border?mode=stroke|ring&width=1 (every border redraws at once)
                val style = com.lagradost.desktop.ui.fluent.EdgeStyle
                q["mode"]?.let { style.mode = it }
                q["width"]?.toFloatOrNull()?.let { style.width = it }
                ok(ex, "mode=${style.mode} width=${style.width}")
            }
            "/pref" -> {
                // dev: set a string preference: /pref?key=player_default_key&value=...
                val act = com.lagradost.desktop.DesktopBootstrap.activity
                if (q["value"] != null) androidx.preference.PreferenceManager.getDefaultSharedPreferences(act).edit().putString(q["key"]!!, q["value"]!!).apply()
                val now = androidx.preference.PreferenceManager.getDefaultSharedPreferences(act).getString(q["key"]!!, null)
                ok(ex, "value=$now action=${com.lagradost.cloudstream3.ui.result.EpisodeAdapter.getPlayerAction(act)} ids=${com.lagradost.cloudstream3.actions.VideoClickActionHolder.allVideoClickActions.map { it.uniqueId() }}")
            }
            "/update" -> {
                // dev: /update?do=now starts the update of the release the last check found; /update?do=restart installs the downloaded one; state in the answer
                val uc = com.lagradost.desktop.update.UpdateCheck
                when (q["do"]) {
                    "now" -> (uc.status as? com.lagradost.desktop.update.UpdateCheck.Status.Available)?.let { uc.startUpdate(it.release) }
                    "restart" -> (uc.status as? com.lagradost.desktop.update.UpdateCheck.Status.Ready)?.let { uc.showReadyDialog(it.release, it.file) }
                }
                val st = uc.status
                ok(ex, "kind=${uc.installKind} status=${st.javaClass.simpleName}" + when (st) {
                    is com.lagradost.desktop.update.UpdateCheck.Status.Downloading -> " ${st.done}/${st.total}"
                    is com.lagradost.desktop.update.UpdateCheck.Status.Available -> " ${st.release.tag} installer=${st.release.installerFor(uc.installKind)?.name}"
                    is com.lagradost.desktop.update.UpdateCheck.Status.Ready -> " ${st.file}"
                    is com.lagradost.desktop.update.UpdateCheck.Status.Failed -> " ${st.reason}"
                    else -> ""
                })
            }
            "/updatecheck" -> {
                // dev: Settings > About > Check now: /updatecheck ; /updatecheck?reset=1 forgets the last check and the skipped version first
                if (q["reset"] != null) androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.DesktopBootstrap.activity).edit()
                    .remove("desktop_update_checked_at").remove("desktop_update_skipped").apply()
                com.lagradost.desktop.update.UpdateCheck.checkNow()
                ok(ex)
            }
            "/trychannel" -> {
                // dev: play a channel of a provider the way the UI does (search, load, links, player), muted, and answer with the verdict:
                // /trychannel?provider=1&q=ETV+Plus[&i=0][&wait=30]   (one at a time, call /back between channels)
                val name = q["provider"]!!
                val api = com.lagradost.cloudstream3.APIHolder.allProviders.firstOrNull { it.name == name } ?: return ok(ex, "NO PROVIDER $name")
                val hits = kotlinx.coroutines.runBlocking { api.search(q["q"]!!) } ?: emptyList()
                val hit = hits.getOrNull(q["i"]?.toIntOrNull() ?: 0) ?: return ok(ex, "NO RESULT for ${q["q"]} (${hits.size} results)")
                val loaded = kotlinx.coroutines.runBlocking { api.load(hit.url) } ?: return ok(ex, "LOAD FAILED ${hit.name}")
                val data = (loaded as? com.lagradost.cloudstream3.LiveStreamLoadResponse)?.dataUrl ?: return ok(ex, "NOT A LIVE ITEM ${loaded.javaClass.simpleName}")
                val links = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
                kotlinx.coroutines.runBlocking { api.loadLinks(data, false, {}, { links.add(it) }) }
                if (links.isEmpty()) return ok(ex, "NO LINKS ${hit.name}")
                val before = com.lagradost.desktop.ui.screens.player.PlayerSession.active
                onEdt { com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(links, emptyList()), 0, null)) }
                val deadline = System.currentTimeMillis() + (q["wait"]?.toLongOrNull() ?: 30) * 1000
                var verdict = "TIMEOUT"
                var line = ""
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(500)
                    com.lagradost.desktop.player.MpvPlayer.active?.runCatching { setMpvProperty("mute", "yes") }
                    val session = com.lagradost.desktop.ui.screens.player.PlayerSession.active?.takeIf { it !== before } ?: continue
                    line = session.debugLine()
                    // the mpv part of the line can still be the previous channel's: a loaded file whose position moves is a playing one
                    val pos = Regex("""pos=(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    if (line.contains("fileLoaded=true") && line.contains("firstFrame=true") && pos > 1500) { verdict = "PLAYING"; break }
                    if (!line.contains("failure=null")) { verdict = "FAILED"; break }
                }
                val l = links.first()
                ok(ex, "$verdict | ${hit.name} | ${l.type} drm=${l.javaClass.simpleName} ${l.url.substringBefore('?').take(90)} | " + line.replace('\n', ' ').take(160))
            }
            "/cfdialog" -> {
                // dev: a page in a dialog with a Cancel button, like the solver window of Nepu: shown (and closed after ?hold= ms), or refused by Settings > General >
                // Pass Cloudflare checks / the guard against dialogs that keep coming; answers whether it was shown and whether Cancel was pressed
                val act = com.lagradost.desktop.DesktopBootstrap.activity
                var cancelled = false
                var shown: androidx.appcompat.app.AlertDialog? = null
                onEdt {
                    val root = android.widget.FrameLayout(act)
                    root.addView(android.webkit.WebView(act))
                    val cancel = android.widget.Button(act)
                    cancel.setText("Cancel")
                    cancel.setOnClickListener { cancelled = true; shown?.dismiss() }
                    if (q["nocancel"] == null) root.addView(cancel)
                    val d = androidx.appcompat.app.AlertDialog.Builder(act).setView(root).setCancelable(false).create()
                    shown = d
                    d.show()
                }
                Thread.sleep((q["hold"]?.toLong() ?: 400L))
                // &keep=1: the window stays open for a real click on its Cancel (the server answers one call at a time)
                if (q["keep"] != null) return ok(ex, "opened")
                var showing = false
                onEdt { showing = shown?.isShowing() == true; if (showing) shown?.dismiss() }
                ok(ex, "shown=$showing cancelled=$cancelled")
            }
            "/addrepo" -> {
                // dev: save a repository without the dialog and read it once: /addrepo?url=...&name=...
                val url = q["url"]!!
                val out = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    com.lagradost.cloudstream3.plugins.RepositoryManager.addRepository(com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData(null, q["name"] ?: url, url))
                    val list = com.lagradost.cloudstream3.plugins.RepositoryManager.getRepoPlugins(com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData(null, q["name"] ?: url, url))
                    "plugins=${list?.size} problem=${com.lagradost.cloudstream3.plugins.RepositoryManager.problems[url]}"
                }
                ok(ex, out)
            }
            "/picture" -> {
                // dev: one picture through the app's picture loader: /picture?url=... ; prints the result, the reason of a failure and the time
                val started = System.currentTimeMillis()
                val out = kotlinx.coroutines.runBlocking {
                    val loader = coil3.SingletonImageLoader.get(coil3.PlatformContext.INSTANCE)
                    val r = loader.execute(coil3.request.ImageRequest.Builder(coil3.PlatformContext.INSTANCE).data(q["url"]!!).memoryCachePolicy(coil3.request.CachePolicy.DISABLED).build())
                    if (r is coil3.request.ErrorResult) "error ${r.throwable.javaClass.simpleName}: ${r.throwable.message}" else "ok ${r.image?.width}x${r.image?.height}"
                }
                ok(ex, "$out in ${System.currentTimeMillis() - started} ms")
            }
            "/cfkiller" -> {
                // dev: one request through the app's built-in Cloudflare handler (the one many extensions use as `interceptor = CloudflareKiller()`: a
                // hidden browser, no dialog, no click): /cfkiller?url=https://animepahe.pw/api?m=search&q=naruto ; prints the status, the time and the start of the body
                val url = q["url"]!!
                val started = System.currentTimeMillis()
                // &bg=1: the request runs on a thread of its own and the answer goes to the log (this server answers one request at a time: a minute-long check would hold every other call)
                if (q["bg"] != null) {
                    Thread {
                        val r = runCatching { kotlinx.coroutines.runBlocking { com.lagradost.cloudstream3.app.get(url, interceptor = com.lagradost.cloudstream3.network.CloudflareKiller(), timeout = 120).code } }
                        android.util.Log.i("DevServer", "cfkiller $url: ${r.getOrNull() ?: r.exceptionOrNull()} after ${(System.currentTimeMillis() - started) / 1000.0} s")
                    }.start()
                    return ok(ex, "started")
                }
                val out = kotlinx.coroutines.runBlocking {
                    runCatching {
                        val r = com.lagradost.cloudstream3.app.get(url, interceptor = com.lagradost.cloudstream3.network.CloudflareKiller(), timeout = 120)
                        "HTTP ${r.code} ${r.okhttpResponse.header("content-type")}\n${r.text.take(200)}"
                    }.getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message}" }
                }
                ok(ex, "${(System.currentTimeMillis() - started) / 1000.0} s\n$out")
            }
            "/signin" -> {
                // dev: the first half of a browser sign-in without the browser: /signin?service=mal arms the callback and returns the address the
                // browser would open; the answer is then posted to http://127.0.0.1:52526/_cb like the callback page does ("id\n?search\n#hash")
                val repo = com.lagradost.cloudstream3.syncproviders.AccountManager.allApis.firstOrNull { it.idPrefix == q["service"] }
                val page = repo?.api?.loginRequest()
                if (repo == null || page == null) return ok(ex, "no such service / no login page")
                com.lagradost.cloudstream3.syncproviders.AuthRepo.setOAuthPayload(repo.idPrefix, page.payload)
                com.lagradost.desktop.net.OAuthCallback.arm { link -> com.lagradost.desktop.NativeLinks.open(link) }
                ok(ex, page.url)
            }
            "/toast" -> {
                // dev: show an in-app toast: /toast?text=hello
                com.lagradost.desktop.ui.Toasts.show(q["text"] ?: "toast", q["long"] == "1")
                ok(ex)
            }
            "/backup" -> {
                // dev: Settings > Back up data without the dialog: /backup writes where the button does
                com.lagradost.cloudstream3.utils.BackupUtils.backup(com.lagradost.desktop.DesktopBootstrap.activity)
                ok(ex)
            }
            "/restore" -> {
                // dev: Settings > Restore data without the file dialog: /restore?file=C:/path/CS3_Backup_x.txt
                com.lagradost.cloudstream3.utils.BackupUtils.restoreFromUri(com.lagradost.desktop.DesktopBootstrap.activity, android.net.Uri.fromFile(java.io.File(q["file"]!!)))
                ok(ex)
            }
            "/maximize" -> {
                // dev: /maximize?on=0 restores the window, on=1 maximizes it
                com.lagradost.desktop.platform.WinChrome.toggleMaximized(q["on"] != "0")
                ok(ex)
            }
            "/quality" -> {
                // dev: the player's qualities as the menu lists them (current marked), /quality?pick=<id> picks one like the menu
                val s = com.lagradost.desktop.ui.screens.player.PlayerSession.active ?: return ok(ex, "no player")
                q["pick"]?.let { id -> onEdt { s.videoTracks().firstOrNull { it.id == id }?.let { s.selectVideo(it) } } }
                val cur = s.currentVideo()?.id
                ok(ex, s.videoTracks().joinToString("\n") { (if (it.id == cur) "* " else "  ") + "${it.id} ${it.label} ${it.height}" })
            }
            "/pretendmax" -> {
                // dev: the window acts maximized without being maximized (title bar hidden, revealed at the top edge): /pretendmax?on=1
                onEdt { com.lagradost.desktop.platform.WinChrome.devPretendMaximized(q["on"] == "1") }
                ok(ex)
            }
            "/pointer" -> {
                // dev: pretend the pointer is at window pixel (x, y) for the auto-hiding window bar: /pointer?x=900&y=2 ; /pointer?off=1 goes back to the real one
                com.lagradost.desktop.platform.WinChrome.debugPointer = if (q["off"] != null) null else intArrayOf(q["x"]!!.toInt(), q["y"]!!.toInt())
                ok(ex)
            }
            "/link" -> {
                // dev: a deep link as if Windows had started the app with it (OAuth redirects): /link?u=cloudstreamapp://anilistlogin%23access_token=x
                val u = q["u"]!!
                onEdt { com.lagradost.desktop.NativeLinks.open(u) }
                ok(ex)
            }
            "/webstate" -> ok(ex, com.lagradost.desktop.runtime.web.wv2.WebView2Runtime.describe())
            "/resolvetest" -> {
                // dev: WebViewResolver (the hidden browser of extractors): loads url, returns the first request matching `match` and how long it took
                val url = q["url"] ?: "https://httpbin.org/html"
                val match = Regex(q["match"] ?: """httpbin\.org/(html|get)""")
                val started = System.currentTimeMillis()
                val text = runCatching {
                    kotlinx.coroutines.runBlocking {
                        val resolver = com.lagradost.cloudstream3.network.WebViewResolver(match, timeout = 30_000L)
                        val (found, extra) = resolver.resolveUsingWebView(okhttp3.Request.Builder().url(url).build()) { true }
                        "found=${found?.url} extra=${extra.size} ms=${System.currentTimeMillis() - started}"
                    }
                }.getOrElse { "error: $it" }
                ok(ex, text)
            }
            "/setcookie" -> {
                // dev: put a cookie in the jar like a page or an extension does: /setcookie?url=https://example.com&value=cf_clearance=x;Max-Age=3600 ; prints the jar
                q["url"]?.let { u -> q["value"]?.let { v -> android.webkit.CookieManager.getInstance().setCookie(u, v) } }
                Thread.sleep(1500)
                ok(ex, com.lagradost.desktop.runtime.web.WebCookies.all().joinToString("\n") { it.domain + "|" + it.name + "|" + it.path + "|" + it.value.take(12) })
            }
            "/okget" -> {
                // dev: a request from the app's own HTTP client with the browser's cookies and User-Agent (is a Cloudflare pass usable outside the browser?):
                // /okget?url=https://animepahe.pw/&tls=jdk|app&h2=0
                val url = q["url"]!!
                val base = com.lagradost.cloudstream3.app.baseClient
                val client = base.newBuilder().apply {
                    if (q["tls"] == "jdk") {
                        val ctx = javax.net.ssl.SSLContext.getInstance("TLS", "SunJSSE").apply { init(null, null, null) }
                        val tm = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as java.security.KeyStore?) }.trustManagers[0] as javax.net.ssl.X509TrustManager
                        sslSocketFactory(ctx.socketFactory, tm)
                    }
                    if (q["h2"] == "0") protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                    q["ip"]?.let { v -> dns(object : okhttp3.Dns { override fun lookup(hostname: String) = okhttp3.Dns.SYSTEM.lookup(hostname).filter { if (v == "4") it is java.net.Inet4Address else it is java.net.Inet6Address } }) }
                }.build()
                val ua = q["ua"] ?: com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent
                val cookie = com.lagradost.desktop.runtime.web.WebCookies.header(url)?.let { c -> if (q["only"] == "cf") c.split("; ").filter { it.startsWith("cf_clearance=") }.joinToString("; ") else c }
                val req = okhttp3.Request.Builder().url(url).header("User-Agent", ua).apply { if (q["ext"] != null) { header("accept-language", "en-US,en;q=0.9"); if ("r" in q["ext"]!!) header("referer", "https://animepahe.pw/"); if ("c" in q["ext"]!!) header("Cache-Control", "max-age=0") } }.apply { if (q["ch"] == "1") { header("sec-ch-ua", "\"Chromium\";v=\"158\", \"Microsoft Edge\";v=\"158\", \"Not/A)Brand\";v=\"99\""); header("sec-ch-ua-mobile", "?0"); header("sec-ch-ua-platform", "\"Windows\""); header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"); header("Accept-Language", "en-US,en;q=0.9"); header("Sec-Fetch-Dest", "document"); header("Sec-Fetch-Mode", "navigate"); header("Sec-Fetch-Site", "none"); header("Upgrade-Insecure-Requests", "1") } }.apply { cookie?.let { header("Cookie", it) } }.build()
                val out = runCatching {
                    client.newCall(req).execute().use { r -> "code=${r.code} protocol=${r.protocol} tls=${r.handshake?.tlsVersion} cipher=${r.handshake?.cipherSuite} mitigated=${r.header("cf-mitigated")} title=${Regex("<title>([^<]*)").find(r.body.string())?.groupValues?.get(1)}" }
                }.getOrElse { "error $it" }
                ok(ex, "$out\nua=$ua\nclearance=${cookie?.contains("cf_clearance=") == true} provider=${javax.net.ssl.SSLContext.getDefault().provider.name}")
            }
            "/cookietest" -> {
                // dev: what a plugin login sees: a WebView page sets a cookie, onPageFinished reads it with CookieManager.getCookie (UI thread)
                val url = q["url"] ?: "https://httpbin.org/cookies/set?ui=test${System.currentTimeMillis() % 100000}"
                val result = java.util.concurrent.CompletableFuture<String>()
                onEdt {
                    val wv = android.webkit.WebView(com.lagradost.desktop.DesktopBootstrap.activity)
                    wv.getSettings().setJavaScriptEnabled(true)
                    wv.setWebViewClient(object : android.webkit.WebViewClient() {
                        override fun onPageFinished(view: android.webkit.WebView?, url: String?) {
                            // &js=<script>: runs it, waits 3 s, answers with the page title (a permission test sets it: getUserMedia -> "denied:NotAllowedError")
                            q["js"]?.let { js ->
                                view?.evaluateJavascript(js, null)
                                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ view?.evaluateJavascript("document.title") { t -> result.complete("title=$t"); view.destroy() } }, 3000)
                                return
                            }
                            val c = android.webkit.CookieManager.getInstance().getCookie(url)
                            val jar = com.lagradost.desktop.runtime.web.WebCookies.all().joinToString { it.domain + "|" + it.name + "|" + it.path }
                            result.complete("page=$url cookie=$c jar=[$jar] webview2=${com.lagradost.desktop.runtime.web.WebRuntime.usesWebView2}")
                            view?.destroy()
                        }
                    })
                    wv.loadUrl(url)
                }
                ok(ex, runCatching { result.get(40, java.util.concurrent.TimeUnit.SECONDS) }.getOrElse { "timeout: ${it.message}" })
            }
            "/look" -> {
                // dev: change the appearance without saving it: /look?nav=Top&radius=20&backdrop=Solid&player=Classic&style=Labels
                val a = com.lagradost.desktop.ui.fluent.Appearance
                onEdt {
                    q["nav"]?.let { v -> a.navPosition = com.lagradost.desktop.ui.fluent.NavPosition.valueOf(v) }
                    q["style"]?.let { v -> a.navStyle = com.lagradost.desktop.ui.fluent.NavStyle.valueOf(v) }
                    q["dockhide"]?.let { v -> a.dockAutoHide = v == "true" }
                    q["radius"]?.let { v -> a.cornerRadius = v.toInt() }
                    q["backdrop"]?.let { v -> a.backdrop = com.lagradost.desktop.ui.fluent.Backdrop.valueOf(v) }
                    q["player"]?.let { v -> a.playerStyle = com.lagradost.desktop.ui.fluent.PlayerStyle.valueOf(v) }
                    q["scale"]?.let { v -> a.uiScale = v.toFloat() }
                    q["poster"]?.let { v -> a.posterSize = com.lagradost.desktop.ui.fluent.PosterSize.valueOf(v) }
                    q["smooth"]?.let { v -> a.smoothMotion = v == "true" }
                    q["native"]?.let { v -> a.nativePlayer = v == "true" }
                    q["anime4k"]?.let { v -> a.upscaler = if (v == "true") com.lagradost.desktop.ui.fluent.Upscaler.Anime4kA else com.lagradost.desktop.ui.fluent.Upscaler.Off }
                    q["upscaler"]?.let { v -> a.upscaler = com.lagradost.desktop.ui.fluent.Upscaler.entries.firstOrNull { it.name.equals(v, true) } ?: com.lagradost.desktop.ui.fluent.Upscaler.Off }
                    q["blend"]?.let { v -> com.lagradost.desktop.ui.screens.player.blendDebug = v }
                    // &theme=midnight (a theme id), &glow=false, &mode=Light|Dark|System, &rawtitles=true|false, &autoplaytrailers=true|false
                    q["theme"]?.let { v -> a.theme = v }
                    q["glow"]?.let { v -> a.themeGlow = v == "true" }
                    q["rawtitles"]?.let { v -> a.showRawTitles = v == "true" }
                    q["autoplaytrailers"]?.let { v -> a.autoPlayTrailers = v == "true" }
                    q["mode"]?.let { v -> com.lagradost.desktop.ui.fluent.FluentSettings.themeMode = com.lagradost.desktop.ui.fluent.ThemeMode.valueOf(v) }
                }
                ok(ex, "nav=${a.navPosition} style=${a.navStyle} radius=${a.cornerRadius} backdrop=${a.backdrop} player=${a.playerStyle} scale=${a.uiScale} rawTitles=${a.showRawTitles} autoPlayTrailers=${a.autoPlayTrailers}")
            }
            "/upscaler" -> {
                // dev: the player's Upscaling menu: /upscaler?mode=Fsr (Off, Sharp, Quality, Fsr, Anime4kA, Anime4kB, Anime4kC, Anime4kAHq); the same as a click there
                val mode = com.lagradost.desktop.ui.fluent.Upscaler.entries.firstOrNull { it.name.equals(q["mode"], true) } ?: return ok(ex, "modes: " + com.lagradost.desktop.ui.fluent.Upscaler.entries.joinToString())
                onEdt {
                    com.lagradost.desktop.ui.fluent.Appearance.upscaler = mode
                    com.lagradost.desktop.player.MpvPlayer.active?.applyUpscaler()
                }
                val p = com.lagradost.desktop.player.MpvPlayer.active
                ok(ex, "mode=$mode " + listOf("scale", "cscale", "dscale", "glsl-shaders").joinToString(" ") { "$it=" + (p?.getMpvPropertyString(it) ?: "-").take(300) })
            }
            "/playlive" -> {
                // dev: open a live channel in the player: /playlive?provider=livxow&link=WILLOW (first main-page item with such a link)
                val providerName = q["provider"]!!.lowercase()
                val wanted = q["link"]!!
                val api = com.lagradost.cloudstream3.APIHolder.apis.firstOrNull { it.name.lowercase().contains(providerName) } ?: return ok(ex, "no provider")
                val found = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    // &q=<text>: the first search results instead of the main page (series too: their first episode)
                    val searched = q["q"]?.let { text -> runCatching { api.search(text, 1)?.items?.take(5) }.getOrNull() }
                    for (page in if (searched != null) listOf(null) else api.mainPage.take(3)) {
                        val items = searched ?: page?.let { p -> runCatching { api.getMainPage(1, com.lagradost.cloudstream3.MainPageRequest(p.name, p.data, p.horizontalImages)) }.getOrNull()?.items?.flatMap { it.list }?.take(20) } ?: continue
                        for (item in items) {
                            val data = when (val r = runCatching { api.load(item.url) }.getOrNull()) {
                                is com.lagradost.cloudstream3.LiveStreamLoadResponse -> r.dataUrl
                                is com.lagradost.cloudstream3.MovieLoadResponse -> r.dataUrl
                                is com.lagradost.cloudstream3.TvSeriesLoadResponse -> r.episodes.firstOrNull()?.data
                                is com.lagradost.cloudstream3.AnimeLoadResponse -> r.episodes.values.flatten().firstOrNull()?.data
                                else -> null
                            } ?: continue
                            val links = java.util.Collections.synchronizedList(ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>())
                            kotlinx.coroutines.withTimeoutOrNull(40_000) { runCatching { api.loadLinks(data, false, {}, { links.add(it) }) } }
                            links.firstOrNull { it.name.contains(wanted, true) }?.let { return@runBlocking item.name to it }
                        }
                    }
                    null
                } ?: return ok(ex, "no such link")
                onEdt {
                    com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(listOf(found.second), emptyList()), 0, null))
                }
                ok(ex, "playing ${found.first} / ${found.second.name}")
            }
            "/repolinks" -> {
                // dev: the links of the first search hit, collected the way the app collects them (APIRepository.loadLinks: link repairs applied), each with
                // the answer of a 4 KB range request made with the link's own headers: /repolinks?provider=cinestream&q=Inception&only=MovieBox
                val providerName = q["provider"]!!.lowercase()
                val only = q["only"] ?: ""
                val api = com.lagradost.cloudstream3.APIHolder.apis.firstOrNull { it.name.lowercase().contains(providerName) } ?: return ok(ex, "no provider")
                val out = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    val hit = api.search(q["q"]!!, 1)?.items?.firstOrNull() ?: return@runBlocking "no search result"
                    val data = when (val r = api.load(hit.url)) {
                        is com.lagradost.cloudstream3.MovieLoadResponse -> r.dataUrl
                        is com.lagradost.cloudstream3.TvSeriesLoadResponse -> r.episodes.firstOrNull()?.data
                        is com.lagradost.cloudstream3.AnimeLoadResponse -> r.episodes.values.firstOrNull()?.firstOrNull()?.data
                        else -> null
                    } ?: return@runBlocking "no data for ${hit.name}"
                    val links = java.util.Collections.synchronizedList(ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>())
                    kotlinx.coroutines.withTimeoutOrNull(60_000) { com.lagradost.cloudstream3.ui.APIRepository(api).loadLinks(data, false, {}, { links.add(it) }) }
                    val sb = StringBuilder("${hit.name}: ${links.size} links\n")
                    for (l in synchronized(links) { links.filter { it.name.contains(only, true) }.take(12) }) {
                        val sent = buildMap { putAll(l.headers); if (l.referer.isNotBlank() && keys.none { it.equals("Referer", true) }) put("Referer", l.referer) }
                        val code = runCatching {
                            val b = Request.Builder().url(l.url).header("Range", "bytes=0-4095")
                            for ((k, v) in sent) b.header(k, v)
                            com.lagradost.cloudstream3.app.baseClient.newBuilder().callTimeout(java.time.Duration.ofSeconds(20)).build().newCall(b.build()).execute().use { it.code.toString() }
                        }.getOrElse { "ERR ${it.javaClass.simpleName}" }
                        sb.append("${l.name.take(30)} | ${runCatching { java.net.URI(l.url).host }.getOrNull()} | referer=${sent.entries.firstOrNull { it.key.equals("Referer", true) }?.value} | HTTP $code\n")
                    }
                    sb.toString()
                }
                ok(ex, out)
            }
            "/playsearch" -> {
                // dev: search a provider, open the first movie found and play its first link (whose name has `link`): /playsearch?provider=istreamflare&q=Inception&link=IStreamCDN
                val providerName = q["provider"]!!.lowercase()
                val wanted = q["link"] ?: ""
                val api = com.lagradost.cloudstream3.APIHolder.apis.firstOrNull { it.name.lowercase().contains(providerName) } ?: return ok(ex, "no provider")
                val subs = java.util.Collections.synchronizedList(ArrayList<com.lagradost.cloudstream3.SubtitleFile>())
                val allLinks = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
                val found = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    val results = runCatching { api.search(q["q"]!!, 1)?.items ?: emptyList() }.getOrDefault(emptyList())
                    for (item in results.take(3)) {
                        // a movie, or the first episode of a series
                        val data = when (val r = runCatching { api.load(item.url) }.getOrNull()) {
                            is com.lagradost.cloudstream3.MovieLoadResponse -> r.dataUrl
                            is com.lagradost.cloudstream3.TvSeriesLoadResponse -> r.episodes.firstOrNull()?.data
                            else -> null
                        } ?: continue
                        val links = java.util.Collections.synchronizedList(ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>())
                        kotlinx.coroutines.withTimeoutOrNull(40_000) { runCatching { api.loadLinks(data, false, { subs.add(it) }, { links.add(it) }) } }
                        // all=1: every link (best first, like the player sorts them) with the subtitles, instead of the first matching one
                        if (q["all"] == "1" && links.isNotEmpty()) { allLinks.addAll(links.sortedByDescending { it.quality }); return@runBlocking item.name to allLinks.first() }
                        links.firstOrNull { it.name.contains(wanted, true) }?.let { return@runBlocking item.name to it }
                    }
                    null
                } ?: return ok(ex, "no such link")
                onEdt {
                    com.lagradost.desktop.core.Navigator.go(com.lagradost.desktop.core.Route.Player(com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator(allLinks.ifEmpty { listOf(found.second) }, subs.map { com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper.getSubtitleData(it) }), 0, null))
                }
                ok(ex, "playing ${found.first} / ${found.second.name} ${found.second.type}; links ${allLinks.size}: ${allLinks.joinToString { it.name + " " + it.quality }}; subtitles ${subs.size}: ${subs.joinToString { it.lang }}")
            }
            "/provider" -> {
                // dev: select the Home provider by name, optionally search in it only: /provider?name=Kisskh&q=squid
                val name = q["name"]!!
                onEdt {
                    com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>().loadAndCancel(name, forceReload = true, fromUI = true)
                    com.lagradost.desktop.core.Navigator.goTab(com.lagradost.desktop.core.Tab.Home)
                    q["q"]?.let { com.lagradost.desktop.core.Navigator.search(it, only = name) }
                }
                ok(ex)
            }
            "/tracks" -> {
                // dev: what mpv has (track list, selected tracks)
                val p = com.lagradost.desktop.player.MpvPlayer.active
                val sb = StringBuilder()
                if (p == null) sb.append("no player\n") else {
                    sb.append("sid=").append(p.getMpvPropertyString("sid")).append(" aid=").append(p.getMpvPropertyString("aid")).append(" vid=").append(p.getMpvPropertyString("vid")).append(" pos=").append(p.getMpvPropertyString("time-pos")).append(" cachedAhead=").append(p.getMpvPropertyString("demuxer-cache-duration")).append("\n")
                    p.tracks().forEach { sb.append(it.type).append(" #").append(it.id).append(" sel=").append(it.selected).append(" ext=").append(it.external).append(" lang=").append(it.lang).append(" title=").append(it.title).append(" codec=").append(it.codec).append(" file=").append(it.externalFile?.take(80)).append("\n") }
                }
                ok(ex, sb.toString())
            }
            "/restart" -> {
                // dev: what extensions do for "restart the app" (launcher intent, then kill the process)
                ok(ex)
                Thread {
                    val ctx = com.lagradost.desktop.runtime.AndroidRuntime.context
                    val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                    ctx.startActivity(android.content.Intent.makeRestartActivityTask(launch?.component))
                    Runtime.getRuntime().exit(0)
                }.start()
            }
            "/i18n" -> {
                // dev: the texts shown without a translation in the language of the app (/i18n), or switch the language first (/i18n?lang=tr)
                q["lang"]?.let { tag -> onEdt { com.lagradost.cloudstream3.CommonActivity.setLocale(com.lagradost.desktop.DesktopBootstrap.activity, tag) } }
                // &res=default_account: what the Android string of that name says in this language
                q["res"]?.let { name ->
                    if (name == "@account") {
                        val ds = com.lagradost.cloudstream3.utils.DataStoreHelper
                        return ok(ex, "default=${ds.getDefaultAccount(com.lagradost.desktop.DesktopBootstrap.activity).name} current=${ds.getCurrentAccount()?.name} key=${ds.selectedKeyIndex} accounts=${ds.accounts.map { it.keyIndex.toString() + ':' + it.name }}")
                    }
                    val text = runCatching {
                        val id = com.lagradost.cloudstream3.R.string::class.java.getField(name).getInt(null)
                        com.lagradost.desktop.DesktopBootstrap.activity.getString(id)
                    }.getOrElse { "error: $it" }
                    return ok(ex, "$name = $text")
                }
                ok(ex, com.lagradost.desktop.i18n.Tr.code + " rtl=" + com.lagradost.desktop.i18n.Tr.rtl + "\n" + com.lagradost.desktop.i18n.Tr.misses.joinToString("\n"))
            }
            "/quit" -> {
                ok(ex)
                EventQueue.invokeLater {
                    val w = window()
                    w.dispatchEvent(java.awt.event.WindowEvent(w, java.awt.event.WindowEvent.WINDOW_CLOSING))
                }
            }
            "/skipcheck" -> {
                // dev: what the skip providers answer for an episode (recaps, openings, credits): /skipcheck?title=Jujutsu%20Kaisen&mal=40748&ep=3&dur=1435000
                val title = q["title"] ?: "Test"
                val ep = q["ep"]?.toInt() ?: 1
                val out = StringBuilder()
                kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    val maker = object : com.lagradost.cloudstream3.MainAPI() { override var name = "Dev"; override var mainUrl = "https://dev.invalid" }
                    val data = with(maker) {
                        newAnimeLoadResponse(title, "https://dev.invalid/$title", com.lagradost.cloudstream3.TvType.Anime) {
                            q["mal"]?.toIntOrNull()?.let { with(com.lagradost.cloudstream3.LoadResponse) { addMalId(it) } }
                        }
                    }
                    val episode = com.lagradost.cloudstream3.ui.result.buildResultEpisode(title, null, null, ep, null, q["season"]?.toInt(), "x", "Dev", 1, 0, null, null, null, com.lagradost.cloudstream3.TvType.Anime, 1)
                    for (api in listOf(com.lagradost.cloudstream3.utils.videoskip.AniSkip(), com.lagradost.cloudstream3.utils.videoskip.TheIntroDBSkip(), com.lagradost.cloudstream3.utils.videoskip.IntroDbSkip(), com.lagradost.cloudstream3.utils.videoskip.AnimeSkip())) {
                        val stamps = runCatching { api.stamps(data, episode, q["dur"]?.toLong() ?: 0L) }.fold({ it.toString() }, { "ERROR $it" })
                        out.append(api.name).append(": ").append(stamps).append("\n")
                    }
                }
                ok(ex, out.toString())
            }
            "/player" -> {
                // dev: the player page state in one line (loading text, status, source, mpv flags)
                // dev: external subtitles from the test server (scratchpad/subtest/SubServer.java): /player?subs=good|crlf|utf16 ; /player?pick=good (or off)
                q["subs"]?.let { names ->
                    com.lagradost.desktop.ui.screens.player.PlayerSession.active?.debugDeliverSubtitles(
                        *names.split('|').map { n -> com.lagradost.cloudstream3.ui.player.SubtitleData(n, "", "http://127.0.0.1:8871/s/$n.srt", com.lagradost.cloudstream3.ui.player.SubtitleOrigin.URL, "application/x-subrip", emptyMap(), "en") }.toTypedArray(),
                    )
                }
                q["pick"]?.let { n ->
                    val session = com.lagradost.desktop.ui.screens.player.PlayerSession.active
                    onEdt { session?.selectSubtitle(if (n == "off") null else session.subtitles().firstOrNull { it.originalName == n }) }
                }
                // dev: /player?second=<subtitle name> shows that subtitle as the second one (or off); &inplace=1|0 keeps its own places or not
                q["second"]?.let { n ->
                    val session = com.lagradost.desktop.ui.screens.player.PlayerSession.active
                    onEdt { session?.selectSecondarySubtitle(if (n == "off") null else session.subtitles().firstOrNull { it.originalName == n }) }
                }
                q["inplace"]?.let { v -> com.lagradost.desktop.ui.screens.player.PlayerSession.active?.let { s -> onEdt { s.setSecondaryInPlace(v == "1") } } }
                // dev: /player?seekto=<ms> seeks the playing video as a click on the seek bar would (a live channel: inside its window)
                q["seekto"]?.toLongOrNull()?.let { ms -> val session = com.lagradost.desktop.ui.screens.player.PlayerSession.active; onEdt { session?.seekTo(ms) } }
                q["hold"]?.let { v -> onEdt { com.lagradost.desktop.ui.screens.player.PlayerDev.hold = v == "1" } }
                q["menu"]?.let { v -> onEdt { com.lagradost.desktop.ui.screens.player.PlayerDev.menu = v } }
                q["seekhover"]?.let { v -> onEdt { com.lagradost.desktop.ui.screens.player.PlayerDev.seekHover = v.toFloatOrNull()?.takeIf { it >= 0f } } }
                // dev: artwork and story for the pause screen of a plain link (it has no title page): /player?logo=<url>&plot=<text>
                q["logo"]?.let { com.lagradost.desktop.ui.screens.player.PlayerDev.pauseLogo = it.takeIf { v -> v.isNotBlank() } }
                q["plot"]?.let { com.lagradost.desktop.ui.screens.player.PlayerDev.pausePlot = it.takeIf { v -> v.isNotBlank() } }
                q["pausenow"]?.let { v -> onEdt { com.lagradost.desktop.ui.screens.player.PlayerDev.pauseNow = v == "1" } }
                // dev: /player?perf=0..3 sets the step of the performance governor by hand; the answer line has its last note
                q["perf"]?.toIntOrNull()?.let { com.lagradost.desktop.player.PlaybackGovernor.force(it) }
                q["stamp"]?.let { type -> com.lagradost.desktop.ui.screens.player.PlayerSession.active?.debugStamp(com.lagradost.cloudstream3.utils.videoskip.SkipType.valueOf(type), q["from"]?.toLong() ?: 0L, q["to"]?.toLong() ?: 60_000L) }
                if (q["fail"] != null) com.lagradost.desktop.ui.screens.player.PlayerSession.active?.debugFail()
                if (q["end"] != null) com.lagradost.desktop.ui.screens.player.PlayerSession.active?.debugEnd()
                val dev = com.lagradost.desktop.ui.screens.player.PlayerDev
                ok(ex, (com.lagradost.desktop.ui.screens.player.PlayerSession.active?.debugLine() ?: "no player page") +
                    " controls=${dev.controlsShown} pokes=${dev.pokes} overControls=${dev.overControls} pip=${com.lagradost.desktop.platform.WinChrome.pip}" +
                    " governor=${com.lagradost.desktop.player.PlaybackGovernor.level}/${com.lagradost.desktop.ui.screens.player.PlayerSession.active?.governor?.lastNote}" +
                    " guard=[${com.lagradost.desktop.ui.screens.player.ControlsGuard.summary()}] nativeBroken=${com.lagradost.desktop.ui.screens.player.NativeVideo.broken} pinned=${dev.pinned}")
            }
            "/tlsinfo" -> {
                // dev: which TLS stack and HTTP version the app's client and a plain OkHttp client get
                val sb = StringBuilder()
                sb.appendLine("providers: " + java.security.Security.getProviders().take(4).joinToString { it.name })
                sb.appendLine("okhttp platform: " + okhttp3.internal.platform.Platform.get().javaClass.name)
                val base = com.lagradost.cloudstream3.app.baseClient
                sb.appendLine("baseClient protocols=${base.protocols} sslSocketFactory=${base.sslSocketFactory.javaClass.name} dns=${base.dns.javaClass.simpleName}")
                val url = q["url"] ?: "https://www.google.com/"
                fun probe(label: String, c: okhttp3.OkHttpClient) {
                    val r = runCatching { c.newCall(Request.Builder().url(url).build()).execute().use { "${it.protocol} ${it.code}" } }.getOrElse { "FAIL $it" }
                    sb.appendLine("$label: $r")
                }
                probe("baseClient", base)
                probe("plain OkHttpClient", okhttp3.OkHttpClient())
                probe("base without custom ssl", base.newBuilder().sslSocketFactory(
                    javax.net.ssl.SSLContext.getDefault().socketFactory,
                    (javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).also { it.init(null as java.security.KeyStore?) }.trustManagers[0] as javax.net.ssl.X509TrustManager),
                ).build())
                ok(ex, sb.toString())
            }
            "/notify" -> {
                // dev: posts a notification the way an extension or a download does (tray balloon, always silent)
                val n = android.app.Notification().also { it.title = q["title"] ?: "CloudStream"; it.text = q["text"] ?: "Test notification" }
                com.lagradost.desktop.runtime.Notifications.post(null, 4242, n)
                ok(ex)
            }
            "/httpprobe" -> {
                // dev: ONE request through the app's own HTTP client, nothing secret in it: /httpprobe?url=https://api.subdl.com/login&post=1 (empty JSON body)
                // [&os=1 adds the headers OpenSubtitles wants]; prints the status, protocol, content type and the start of the body, or the exception
                val url = q["url"]!!
                var extra = if (q["os"] != null) com.lagradost.cloudstream3.syncproviders.providers.OpenSubtitlesApi.headers else emptyMap()
                // [&cookiekey=ANIMEPAHE_CF_COOKIES&uakey=ANIMEPAHE_CF_USER_AGENT]: the cookie and the user agent a plugin saved (read here, never printed)
                q["cookiekey"]?.let { k -> com.lagradost.cloudstream3.CloudStreamApp.getKey<String>(k)?.let { extra = extra + ("Cookie" to it) } }
                q["uakey"]?.let { k -> com.lagradost.cloudstream3.CloudStreamApp.getKey<String>(k)?.let { extra = extra + ("User-Agent" to it) } }
                q["referer"]?.let { extra = extra + ("Referer" to it) }
                val out = kotlinx.coroutines.runBlocking {
                    runCatching {
                        val r = if (q["post"] != null) com.lagradost.cloudstream3.app.post(url, json = emptyMap<String, String>(), headers = extra, timeout = 20)
                        else com.lagradost.cloudstream3.app.get(url, headers = extra, timeout = 20)
                        // [&find=<regex>] shows what matches in the body instead of its start, [&max=n] a longer start
                        "HTTP ${r.code} ${r.okhttpResponse.protocol} ${r.okhttpResponse.header("content-type")} ${r.text.length} chars\n" +
                            (q["find"]?.let { pat -> Regex(pat).findAll(r.text).take(12).joinToString("\n") { m -> r.text.substring(maxOf(0, m.range.first - 60), minOf(r.text.length, m.range.last + 120)).replace("\n", " ") } } ?: r.text.take(q["max"]?.toInt() ?: 300))
                    }.getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message}" }
                }
                ok(ex, out)
            }
            "/netcheck" -> {
                // dev: the app's own HTTP client asks url=<a,b> n times each (4 at a time, 12 s limit); prints ok/failed counts and the error kinds
                val urls = (q["url"] ?: "https://api.themoviedb.org/3/").split(",")
                val n = q["n"]?.toInt() ?: 20
                val gate = kotlinx.coroutines.sync.Semaphore(4)
                val out = kotlinx.coroutines.runBlocking {
                    urls.map { u ->
                        this.async(kotlinx.coroutines.Dispatchers.IO) {
                            val results = (1..n).map {
                                this.async {
                                    gate.acquire()
                                    try {
                                        val t0 = System.currentTimeMillis()
                                        val r = runCatching { kotlinx.coroutines.withTimeout(12_000) { com.lagradost.cloudstream3.app.get(u, timeout = 12) } }
                                        val ms = System.currentTimeMillis() - t0
                                        r.fold({ "ok ${it.code} ${it.okhttpResponse.protocol} ${ms}ms" }, { e -> "FAIL ${e.javaClass.simpleName}: ${e.message?.take(70)} ${ms}ms" })
                                    } finally {
                                        gate.release()
                                    }
                                }
                            }.map { it.await() }
                            val good = results.count { it.startsWith("ok") }
                            val protocols = results.filter { it.startsWith("ok") }.groupingBy { it.split(" ").getOrElse(2) { "?" } }.eachCount()
                            "$u  ok=$good/$n  protocols=$protocols\n" + results.filter { !it.startsWith("ok") }.groupingBy { r -> r.replace(Regex("\\d+ms"), "").trim() }.eachCount().entries.joinToString("\n") { "    ${it.value}x ${it.key}" }
                        }
                    }.map { it.await() }
                }
                ok(ex, out.joinToString("\n"))
            }
            "/searchreport" -> {
                // dev: every installed extension searched with q=<text> (like the Search page, 4 at a time), one line each: result count or the error
                val text = q["q"] ?: "inception"
                val limit = q["timeout"]?.toLong() ?: 30_000L
                val gate = kotlinx.coroutines.sync.Semaphore(q["parallel"]?.toInt() ?: 4)
                val lines = kotlinx.coroutines.runBlocking {
                    val repos = com.lagradost.cloudstream3.APIHolder.apis.map { com.lagradost.cloudstream3.ui.APIRepository(it) }
                    repos.map { r ->
                        this.async(kotlinx.coroutines.Dispatchers.IO) {
                            gate.acquire()
                            try {
                                val t0 = System.currentTimeMillis()
                                val res = kotlinx.coroutines.withTimeoutOrNull(limit) { r.search(text, 1) }
                                val ms = System.currentTimeMillis() - t0
                                val verdict = when (res) {
                                    null -> "TIMEOUT"
                                    is com.lagradost.cloudstream3.mvvm.Resource.Success -> if (res.value.items.isEmpty()) "EMPTY" else "OK ${res.value.items.size}"
                                    is com.lagradost.cloudstream3.mvvm.Resource.Failure -> "FAIL ${res.errorString.replace('\n', ' ').take(160)}"
                                    else -> "?"
                                }
                                "%-26s %6d ms  %s".format(r.name, ms, verdict)
                            } finally {
                                gate.release()
                            }
                        }
                    }.map { it.await() }
                }
                ok(ex, lines.joinToString("\n"))
            }
            "/log" -> {
                val lines = q["lines"]?.toInt() ?: 200
                ok(ex, LogBuffer.snapshot().takeLast(lines).joinToString("\n"))
            }
            else -> respond(ex, 404, "text/plain", "unknown".toByteArray())
        }
    }
}
