package com.lagradost.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import coil3.SingletonImageLoader
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.ImageLoader.buildImageLoader
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ui.DisplaySync
import com.lagradost.desktop.tools.DevServer
import com.lagradost.desktop.ui.DesktopUiHost
import com.lagradost.desktop.platform.DesktopTrayNotifications
import com.lagradost.desktop.platform.SingleInstanceIpc
import com.lagradost.desktop.platform.WindowsProtocols
import java.awt.EventQueue
import java.awt.event.MouseEvent
import java.awt.AWTEvent
import java.awt.Toolkit
import kotlin.system.exitProcess

internal enum class StartupInstanceAction {
    START_PRIMARY,
    START_SECOND_WINDOW,
    FORWARDED,
}

internal fun resolveStartupInstance(
    args: Array<String>,
    isRunning: () -> Boolean = { SingleInstanceIpc.isRunning() },
    becomeSecondWindow: (Array<String>) -> Boolean = { com.lagradost.desktop.platform.MultiInstance.becomeSecondWindow(it) },
    sendArgs: (Array<String>) -> Boolean = { SingleInstanceIpc.sendArgsToExistingInstance(it) },
): StartupInstanceAction {
    if (!isRunning()) return StartupInstanceAction.START_PRIMARY
    if (becomeSecondWindow(args)) return StartupInstanceAction.START_SECOND_WINDOW
    return if (sendArgs(args)) StartupInstanceAction.FORWARDED else StartupInstanceAction.START_PRIMARY
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    // an empty -Dcloudstream.data= is no data folder: File("") is the folder the app was started from, and the app then wrote its whole profile
    // there (seen in a test run) and "Reset app" would delete in it. Every reader of the property falls back to the normal folder once it is gone
    if (System.getProperty("cloudstream.data")?.isBlank() == true) System.clearProperty("cloudstream.data")
    // Java2D starts a Direct3D 9 pipeline of its own for every AWT window. Skia draws this app's window itself, so it is not needed, and creating that
    // device is a known cause of the whole screen flickering for a moment when a Java window opens on a PC with an old graphics driver. Must be set
    // before the first AWT class is touched; `-Dsun.java2d.d3d=true` on the command line brings it back.
    if (System.getProperty("sun.java2d.d3d") == null) System.setProperty("sun.java2d.d3d", "false")
    val startedAt = System.currentTimeMillis()
    com.lagradost.desktop.platform.StartupProfile.mark("main() entered")
    // a restarted instance waits for the previous process to exit (lock, data directory, ports)
    com.lagradost.desktop.platform.AppRestart.awaitPreviousInstance()

    // Atomically bind the primary IPC socket before any initialization; if another instance holds it,
    // claim a secondary window slot or forward arguments to the running primary instance and exit.
    // (a plain start while the app runs opens a second window of its own, see MultiInstance; a link always goes to the first one)
    if (!SingleInstanceIpc.startServer()) {
        if (com.lagradost.desktop.platform.MultiInstance.becomeSecondWindow(args)) {
            println("CloudStream is running: starting window ${com.lagradost.desktop.platform.MultiInstance.number}.")
        } else if (SingleInstanceIpc.sendArgsToExistingInstance(args)) {
            println("Forwarded arguments to running CloudStream instance.")
            exitProcess(0)
        } else if (!SingleInstanceIpc.startServer()) {
            System.err.println("CloudStream IPC port is occupied and the running instance did not respond; exiting.")
            exitProcess(1)
        }
    }

    // Forwarded links exit above without loading the UI, TLS provider, JSON mappers or resource table.
    // Conscrypt must be the first TLS provider before OkHttp is touched for the first time: OkHttp picks its platform (and with it the way
    // HTTP/2 is negotiated) once. Otherwise every connection of the app stayed on HTTP/1.1 (also the DoH lookups: "Incorrect protocol: http/1.1")
    DesktopBootstrap.prepareWindowProviders()
    DesktopBootstrap.preloadResourceIndexAsync()
    val appIdReady = com.lagradost.desktop.platform.AppIcon.setAppIdAsync()
    com.lagradost.desktop.platform.AppIcon.prepareAsync()
    // the engine's start (UI thread) would otherwise initialise this one after the other: the JSON mappers
    com.lagradost.desktop.platform.StartupScheduler.submit(
        com.lagradost.desktop.platform.StartupTaskExecutor.Priority.NON_CRITICAL,
        "main-api-warmup",
    ) {
        runCatching { Class.forName("com.lagradost.cloudstream3.MainAPIKt") }
    }

    // "Reset app" (Settings > Updates & backup): the reset the last run asked for happens before a setting, the log or an extension is opened
    if (com.lagradost.desktop.platform.MultiInstance.number == 1) com.lagradost.desktop.platform.ResetApp.applyPending()

    // Uncaught exceptions are logged (class, message and stack even when toString/printStackTrace fail)
    Thread.setDefaultUncaughtExceptionHandler { thread, e ->
        val summary = runCatching { e.toString() }.getOrElse { e.javaClass.name + " (toString failed: $it)" }
        val stack = runCatching { e.stackTrace.take(40).joinToString("\n\tat ") }.getOrDefault("")
        System.err.println("Uncaught exception in ${thread.name}: $summary\n\tat $stack")
        runCatching { android.util.Log.e("Uncaught", "${thread.name}: $summary\n\tat $stack") }
        var cause = runCatching { e.cause }.getOrNull()
        while (cause != null && cause !== e) {
            System.err.println("Caused by: " + runCatching { cause.toString() }.getOrDefault(cause.javaClass.name))
            cause = runCatching { cause.cause }.getOrNull()
        }
        // Write crash log file in user's app-data directory (WP11)
        runCatching {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else AndroidRuntime.defaultDataDir()
            dir.mkdirs()
            val crashReport = buildString {
                appendLine("CloudStream Desktop Crash Log")
                appendLine("Date: ${java.util.Date()}")
                appendLine("Thread: ${thread.name}")
                appendLine("Exception: $summary")
                appendLine("Stack trace:")
                appendLine(stack)
                var c = e.cause
                while (c != null) {
                    appendLine("Caused by: ${c.javaClass.name}: ${c.message}")
                    appendLine(c.stackTrace.take(30).joinToString("\n\tat "))
                    c = c.cause
                }
            }
            CrashLog.append(java.io.File(dir, "crash.log"), crashReport)
            val filesDir = java.io.File(dir, "files").also { it.mkdirs() }
            // "safe mode" (no extensions at the next start) only for a crash right after the start, which is when a bad
            // extension takes the app down; a stray exception in a background thread later must not empty the app
            if (System.currentTimeMillis() - startedAt < 60_000) java.io.File(filesDir, "last_error").writeText(crashReport)
        }
    }
    // what the app logs is also kept in logs/app.log (the last two runs' worth, 3 MB each at most)
    runCatching { com.lagradost.desktop.runtime.LogBuffer.startFile(java.io.File(if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else (System.getProperty("cloudstream.data")?.let { java.io.File(it) } ?: AndroidRuntime.defaultDataDir()), "logs"), if (com.lagradost.desktop.platform.MultiInstance.number > 1) "app-${com.lagradost.desktop.platform.MultiInstance.number}.log" else "app.log") }
    // the text stack (native Skia, the font manager and a first shaped paragraph) loads here, next to the engine start-up on the UI thread,
    // and not in front of the first frame
    com.lagradost.desktop.platform.StartupScheduler.submit(
        com.lagradost.desktop.platform.StartupTaskExecutor.Priority.CRITICAL_LEAF,
        "ui-warmup",
    ) {
        runCatching {
            org.jetbrains.skia.impl.Library.staticLoad()
            val fonts = org.jetbrains.skia.FontMgr.default
            fonts.familiesCount
            val collection = org.jetbrains.skia.paragraph.FontCollection().setDefaultFontManager(fonts)
            val builder = org.jetbrains.skia.paragraph.ParagraphBuilder(org.jetbrains.skia.paragraph.ParagraphStyle(), collection)
            builder.pushStyle(org.jetbrains.skia.paragraph.TextStyle().setFontSize(14f))
            builder.addText("CloudStream 0123 abc")
            builder.build().layout(300f)
        }
        runCatching { com.lagradost.desktop.ui.fluent.FluentFonts.warmup() }
    }
    // set to the user's choice (or the safe fall back) once the preferences exist, below; this is the default
    val renderApiOnCommandLine = System.getProperty("skiko.renderApi") != null
    System.setProperty("skiko.renderApi", System.getProperty("skiko.renderApi") ?: "DIRECT3D")
    // a native video window (see NativeVideo) is a window of its own: Compose must not copy the Swing paint of it
    System.setProperty("compose.interop.blending", System.getProperty("compose.interop.blending") ?: "false")
    // Android dimensions (dp) must match the Compose density of the screen before anything resolves them
    runCatching {
        val gc = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
        val scale = gc.defaultTransform.scaleX.toFloat()
        val bounds = gc.bounds
        DisplaySync.sync(scale, 1f, (bounds.width * scale).toInt(), (bounds.height * scale).toInt())
    }
    val isLink = { arg: String -> arg.contains("://") || com.lagradost.desktop.platform.ShareLinks.isShareOrRedirect(arg) }
    com.lagradost.desktop.platform.StartupProfile.mark("instance checks done")
    DesktopBootstrap.initWindowApplication()
    AndroidRuntime.host = DesktopUiHost()
    com.lagradost.desktop.platform.WindowGeometry.preload()
    com.lagradost.desktop.platform.StartupProfile.mark("android runtime ready")
    // The preferences exist now: the renderer is the user's choice (or the safe fall back after starts that did not become healthy; see Graphics), and the
    // caches are sized for the PC. Skia keeps up to 256 MB of textures by default; on a PC with integrated graphics that is the app's own RAM. 64 MB holds every
    // poster of a screen (measured: about 100 MB less memory after browsing a few pages), 32 MB on a weak PC.
    com.lagradost.desktop.platform.Graphics.applyAtStart(renderApiOnCommandLine, com.lagradost.desktop.platform.Graphics.choiceFromArgs(args))
    val lightPc = com.lagradost.desktop.ui.fluent.Appearance.lightFromPrefs()
    com.lagradost.desktop.platform.Graphics.installBrowserRuntimePolicy(lowEndFallback = lightPc)
    // High performance (Settings > General > Performance): more of this PC for a smooth window, see HighPerformance
    val highPc = !lightPc && com.lagradost.desktop.ui.fluent.Appearance.highPerformanceFromPrefs()
    System.setProperty("skiko.gpu.resourceCacheLimit", System.getProperty("skiko.gpu.resourceCacheLimit") ?: if (lightPc) "33554432" else if (highPc) "268435456" else "67108864")
    // the normal target too: the launcher's fixed -XX:SoftMaxHeapSize=512m left the collector no room on a PC with 32 GB or more (see HighPerformance.softMax)
    com.lagradost.desktop.platform.HighPerformance.applyMode(lightPc, highPc)
    com.lagradost.cloudstream3.utils.ImageLoader.applyPerformanceMode(lightPc, highPc)
    com.lagradost.desktop.platform.StartupProfile.startSamplerIfRequested()
    com.lagradost.desktop.platform.StartupProfile.mark("application initialised")
    // upstream CloudStreamApp is the SingletonImageLoader.Factory, so the loader exists before any activity
    SingletonImageLoader.setSafe { buildImageLoader(AndroidRuntime.context) }
    Warmups.startWindow(lightPc)
    // Attach MainActivity synchronously so DesktopBootstrap.activity is non-null before NativeWindow() composes,
    // and run engine startup (outbound clients, TrustStore await, themes/locale, cache, downloads, OAuth) on a background thread.
    DesktopBootstrap.startEngineAsync()
    com.lagradost.desktop.platform.StartupScheduler.submit(
        com.lagradost.desktop.platform.StartupTaskExecutor.Priority.NON_CRITICAL,
        "video-cache-prune",
    ) {
        runCatching { com.lagradost.desktop.player.VideoDiskCache.pruneStale() }
    }
    com.lagradost.desktop.core.NativeUi.active = true
    com.lagradost.desktop.platform.StartupProfile.mark("engine start launched")
    System.getProperty("cloudstream.devport")?.toIntOrNull()?.let { DevServer.start(it) }

    // A diagnostic copy or archive training run must never claim the installed app's links.
    if (System.getProperty("cloudstream.devport") == null) {
        com.lagradost.desktop.platform.StartupScheduler.submit(
            com.lagradost.desktop.platform.StartupTaskExecutor.Priority.NON_CRITICAL,
            "windows-protocols",
        ) { WindowsProtocols.registerCurrentExecutable() }
    }

    // Initialize desktop tray notifications (WP10.1)
    // (the first window owns the tray icon and the new-episode checks)
    if (com.lagradost.desktop.platform.MultiInstance.number == 1) DesktopTrayNotifications.init { DesktopUiHost.window }

    // Attach UI callback to the already-bound single instance IPC listener (WP10.2) and drain any queued arguments
    SingleInstanceIpc.setOnArgsReceived { receivedArgs ->
        EventQueue.invokeLater {
            DesktopUiHost.window?.let { w ->
                w.isVisible = true
                // a minimised window stayed on the taskbar
                if (w is java.awt.Frame && (w.extendedState and java.awt.Frame.ICONIFIED) != 0) w.extendedState = w.extendedState and java.awt.Frame.ICONIFIED.inv()
                w.toFront()
                w.requestFocus()
            }
            receivedArgs.firstOrNull(isLink)?.let { NativeLinks.open(it) }
        }
    }

    // Mouse "back" button navigates back, like Android's back gesture (respects open player menus/panels/fullscreen first)
    Toolkit.getDefaultToolkit().addAWTEventListener({ event ->
        if (event is MouseEvent && event.id == MouseEvent.MOUSE_RELEASED && event.button == 4) {
            if (!com.lagradost.desktop.ui.shell.PinLock.covered &&
                com.lagradost.desktop.ui.fluent.Overlays.dialogs.isEmpty() &&
                com.lagradost.desktop.ui.DesktopUiHost.androidDialogs.isEmpty()
            ) {
                if (com.lagradost.desktop.ui.screens.player.PlayerKeys.onBack?.invoke() != true) {
                    com.lagradost.desktop.core.Navigator.back()
                }
            }
        }
    }, AWTEvent.MOUSE_EVENT_MASK)

    // Single EDT barrier for UI-thread affinity work and Compose snapshot state pre-touching before the first composition:
    // objects that hold Compose state are created here on the EDT so a background thread cannot create them inside a running composition.
    EventQueue.invokeAndWait {
        com.lagradost.desktop.ui.DesktopUiHost.androidDialogs
        com.lagradost.desktop.DesktopLifecycle.windowActive
        com.lagradost.desktop.ui.Startup.stage
        com.lagradost.desktop.ui.fluent.Appearance.navPosition
        // the video window's object was first touched by its warm-up thread 2.5 s after the start, and, on a busy PC, by the composition at the same
        // moment: the composition then read a state another thread had made after its snapshot and the whole window stayed blank (measured 2026-10-11,
        // only 1.1 GB of memory free). The update state is read by the coroutines of the updater in the same way.
        com.lagradost.desktop.ui.screens.player.NativeVideo.overlayActive
        com.lagradost.desktop.ui.screens.player.PlayerDev.hold
        com.lagradost.desktop.net.CheckWindow.showing
        com.lagradost.desktop.update.UpdateCheck.status
        com.lagradost.desktop.platform.DiscordRpc.status
        com.lagradost.desktop.ui.shell.CommandPalette.open
        // Pre-touch singletons holding Compose snapshot state that background startup threads (onCreate/updateLocale/plugins)
        // can also touch concurrently with the first composition snapshot.
        com.lagradost.desktop.i18n.Tr.preTouchState()
        com.lagradost.desktop.net.ExtensionIcons.version
        com.lagradost.desktop.net.ExtensionPriority.names
        com.lagradost.desktop.core.Kids.version
        com.lagradost.desktop.ui.Toasts.current
        com.lagradost.desktop.notify.UpdateNotices.unread
        com.lagradost.desktop.ui.screens.home.HomeLayout.mixed()
        com.lagradost.desktop.tmdb.Tmdb.matchVersion
        // A deep link on the command line is handled on the EDT like an intent
        args.firstOrNull(isLink)?.let { NativeLinks.open(it) }
    }

    // Start the EDT hang watchdog after the EDT barrier so pre-window startup is not polled.
    com.lagradost.desktop.platform.HangWatchdog.start()

    // Ensure the Windows AUMID is registered before the first window opens.
    runCatching { appIdReady.get() }
    com.lagradost.desktop.platform.DiscordRpc.connectIfEnabled()

    application(exitProcessOnExit = false) {
        // An exception in the UI (e.g. an extension view) is logged, the window keeps running.
        // Compose's default handler shows a modal dialog that stops the whole window.
        CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides UiExceptionHandlerFactory) {
            NativeWindow()
        }
    }
    // Stop background services (downloads, torrent server, Discord IPC) and exit
    runCatching { com.lagradost.desktop.platform.DiscordRpc.disconnect() }
    exitProcess(0)
}

/** Logs UI exceptions instead of Compose's modal error dialog, keeping the window usable */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private object UiExceptionHandlerFactory : androidx.compose.ui.window.WindowExceptionHandlerFactory {
    override fun exceptionHandler(window: java.awt.Window) = androidx.compose.ui.window.WindowExceptionHandler { throwable ->
        android.util.Log.e("UI", "Uncaught exception in the window", throwable)
        com.lagradost.cloudstream3.mvvm.logError(throwable)
        noteFailure(throwable)
    }

    private val recent = ArrayDeque<Long>()
    @Volatile private var restarting = false
    private const val LAST_RESTART_KEY = "desktop_ui_broken_restart_at"

    /**
     * Most errors leave the window working. One that breaks Compose's own layout state does not: every frame after it fails with "layout state is not
     * idle" and the app looks frozen (2026-11-15: an extension's settings screen called a Material dialog the app lacked). Then the app restarts by
     * itself, keeping all data, at most once in 10 minutes so that a fault that comes back at once can not loop.
     */
    private fun noteFailure(t: Throwable) {
        if (restarting) return
        val now = System.currentTimeMillis()
        val burst = synchronized(recent) {
            recent.addLast(now)
            while (recent.isNotEmpty() && now - recent.first() > 5_000) recent.removeFirst()
            recent.size
        }
        val broken = t is IllegalStateException && t.message.orEmpty().contains("layout state is not idle") || burst >= 8
        if (!broken) return
        val prefs = runCatching { androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context) }.getOrNull()
        val last = prefs?.getLong(LAST_RESTART_KEY, 0L) ?: 0L
        if (now - last < 10 * 60_000L) {
            android.util.Log.w("UI", "the window's drawing is broken, but the app restarted for this less than 10 minutes ago: not again")
            return
        }
        restarting = true
        runCatching { prefs?.edit()?.putLong(LAST_RESTART_KEY, now)?.commit() }
        android.util.Log.w("UI", "the window's drawing is broken (${t.javaClass.simpleName}: ${t.message?.take(80)}): the app restarts")
        com.lagradost.desktop.platform.AppRestart.request()
    }
}
