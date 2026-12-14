package com.lagradost.desktop.platform

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.preference.PreferenceManager
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.BrowserRuntimePolicy
import com.lagradost.desktop.runtime.web.JcefRuntime
import com.lagradost.desktop.runtime.web.WebRuntime
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/** Which of Skia's renderers draws the window (Settings > General > Performance > Graphics renderer) */
enum class RenderChoice(val label: String, val detail: String, val api: String?) {
    Auto("Automatic", "Direct3D. If the app did not start properly twice in a row, a more compatible renderer is used by itself.", null),
    Direct3D("Direct3D", "The fastest on most PCs.", "DIRECT3D"),
    OpenGL("OpenGL", "For older graphics cards and drivers. Try it if the window flickers or shows black or white patches.", "OPENGL"),
    Software("Software", "Drawn by the processor: the most compatible and the slowest. For a PC with no usable graphics driver.", "SOFTWARE_FAST"),
}

/** How much the look costs: Auto looks at this PC, Light always takes load off, Full never does */
enum class PerformanceMode(val label: String, val detail: String) {
    Auto("Automatic", "Light on a PC with little memory or few processor cores, the full look on any other."),
    Light("Light", "Fewer and shorter animations, no moving profile pictures or hover zoom, no seek preview, and a video that stops blending frames. Smaller picture and texture caches."),
    Full("Full", "Everything on, whatever the PC."),
    Smooth("High performance", "The full look, and more of this PC for it: bigger picture and texture caches, more memory before it is tidied up, rows got ready further ahead, and a higher priority for the app. For a PC with plenty of memory."),
}

/** Is this PC a weak one? Memory and processor cores are what decides whether the full look runs smoothly */
object LowEnd {
    /** below this much memory (decimal GB as Windows counts it: a 4 GB PC reports about 3.9) the light look is used in Automatic mode */
    const val MEMORY_GB = 6.0
    const val CORES = 2

    class Facts(val memoryGb: Double, val cores: Int)

    fun facts(): Facts {
        val memory = runCatching { (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).totalMemorySize / 1e9 }.getOrDefault(16.0)
        return Facts(memory, Runtime.getRuntime().availableProcessors())
    }

    fun isLowEnd(f: Facts): Boolean = f.memoryGb < MEMORY_GB || f.cores <= CORES

    private val measured: Facts by lazy { facts() }

    /** Keep the full look on midrange PCs, with less speculative work in Automatic mode.
     * Memory is reported in decimal GB, so 8 GiB is about 8.59 GB. */
    internal fun limitPreloading(mode: PerformanceMode, hardware: Facts = measured): Boolean =
        mode == PerformanceMode.Auto && (hardware.memoryGb <= 8.6 || hardware.cores <= 4)

    /** This PC is weak (Automatic mode switches to the light look); `-Dcloudstream.lowend=true|false` decides it for a test */
    val detected: Boolean by lazy { System.getProperty("cloudstream.lowend")?.toBooleanStrictOrNull() ?: isLowEnd(measured) }

    fun describe(): String = "This PC: %.1f GB memory, %d processor threads.".format(measured.memoryGb, measured.cores)

    /** The light look is in effect (read by the animations and the video path through Appearance.light) */
    fun active(mode: PerformanceMode, forceLightUi: Boolean = Graphics.policy.forceLightUi): Boolean =
        forceLightUi || when (mode) {
            PerformanceMode.Auto -> detected
            PerformanceMode.Light -> true
            PerformanceMode.Full, PerformanceMode.Smooth -> false
        }
}

/**
 * The renderer of the window, chosen before the first window exists. Skia draws with Direct3D by default; on some PCs (old drivers, hybrid graphics,
 * virtual machines) that flickers, shows patches or leaves the window blank. Two ways out:
 *
 *  - the user picks OpenGL or Software (Settings > General > Performance), and the choice is used from the next start;
 *  - Automatic notices a start that did not become healthy (the app was gone or killed within 20 s of the window opening, twice in a row) and moves one
 *    step down the list Direct3D, OpenGL, Software for good, until the user picks Automatic again.
 *
 * The state is `files/graphics.txt` (`level=` the renderer reached, `pending=` starts since the last healthy one). `-Dskiko.renderApi=...` on the command line wins over all of it.
 */
object Graphics {
    private const val TAG = "Graphics"
    private const val PREF_KEY = "desktop_gfx_renderer"
    private const val HEALTHY_AFTER_MS = 20_000L
    // Direct3D exists only on Windows (skiko refuses it elsewhere and the window is never made): Linux starts with OpenGL
    private val windows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    private val chain = if (windows) listOf("DIRECT3D", "OPENGL", "SOFTWARE_FAST") else listOf("OPENGL", "SOFTWARE_FAST")

    /** What the renderer is in this run, and why (for the diagnostics) */
    @Volatile
    var note = "not chosen yet"
        private set

    @Volatile
    var api: String = chain[0]
        private set

    private var apiState by mutableStateOf(chain[0])

    private fun updateApi(value: String) {
        api = value
        apiState = value
    }

    /** The automatic choice stepped down from Direct3D (the app did not start properly with the faster renderers) */
    @Volatile
    var fellBack = false
        private set

    @Volatile
    private var safeGraphicsRequested = false

    init {
        installBrowserRuntimePolicy()
    }

    internal fun installBrowserRuntimePolicy(lowEndFallback: Boolean? = null) {
        val gpuAllowed: () -> Boolean = { gpuVideoAllowed && !safeGraphicsRequested }
        JcefRuntime.gpuAllowedProvider = gpuAllowed
        WebRuntime.policyProvider = {
            BrowserRuntimePolicy(
                gpuAllowed = gpuAllowed(),
                lowEnd = runCatching {
                    com.lagradost.desktop.ui.fluent.Appearance.effectiveLight(lowEndFallback)
                }.getOrElse { lowEndFallback ?: false },
            )
        }
    }

    /** Runtime graphics and playback capability gates derived from the active window renderer and fallback state */
    data class CapabilityPolicy(
        val gpuVideoAllowed: Boolean,
        val hwdecAllowed: Boolean,
        val softwareRenderer: Boolean = false,
        val forceLightUi: Boolean = !gpuVideoAllowed || !hwdecAllowed,
        val minGovernorLevel: Int = if (!gpuVideoAllowed || !hwdecAllowed) 1 else 0,
        val shadowsAllowed: Boolean = gpuVideoAllowed && hwdecAllowed,
        val offscreenCompositingAllowed: Boolean = gpuVideoAllowed && hwdecAllowed,
        val reason: String? = null,
    ) {
        val restricted: Boolean get() = !gpuVideoAllowed || !hwdecAllowed

        fun summary(): String = "gpuVideo=${if (gpuVideoAllowed) "allowed" else "blocked"}, hwdec=${if (hwdecAllowed) "allowed" else "blocked"}" +
            (reason?.let { " ($it)" } ?: "")
    }

    /** Whether a renderer change or Direct3D retry requires restarting the app to take effect */
    var restartRequired by mutableStateOf(false)

    internal fun isSoftwareRenderApi(renderApi: String): Boolean {
        val normalized = renderApi.trim().uppercase(Locale.ROOT)
        return normalized == "SOFTWARE" || normalized.startsWith("SOFTWARE_")
    }

    /** Whether the active Skiko window renderer is software-based (`SOFTWARE` / `SOFTWARE_FAST`). */
    val isSoftwareRenderer: Boolean get() = isSoftwareRenderApi(apiState)

    internal fun evaluatePolicy(renderApi: String, didFallBack: Boolean): CapabilityPolicy = when {
        isSoftwareRenderApi(renderApi) -> CapabilityPolicy(
            gpuVideoAllowed = false,
            hwdecAllowed = false,
            softwareRenderer = true,
            forceLightUi = true,
            minGovernorLevel = 1,
            shadowsAllowed = false,
            offscreenCompositingAllowed = false,
            reason = if (didFallBack) "automatic fallback to software renderer" else "safe graphics / software renderer",
        )
        didFallBack -> CapabilityPolicy(
            gpuVideoAllowed = false,
            hwdecAllowed = false,
            softwareRenderer = false,
            forceLightUi = true,
            minGovernorLevel = 1,
            shadowsAllowed = false,
            offscreenCompositingAllowed = false,
            reason = "automatic fallback from Direct3D",
        )
        else -> CapabilityPolicy(
            gpuVideoAllowed = true,
            hwdecAllowed = true,
            softwareRenderer = false,
            forceLightUi = false,
            minGovernorLevel = 0,
            shadowsAllowed = true,
            offscreenCompositingAllowed = true,
        )
    }

    /** Effective runtime graphics capability policy derived from [api] and [fellBack] */
    val policy: CapabilityPolicy get() = evaluatePolicy(api, fellBack)

    /** Whether native GPU video output (`vo=gpu` / `gpu-api=d3d11`) and GLSL upscaling shaders are allowed in this run */
    val gpuVideoAllowed: Boolean get() = policy.gpuVideoAllowed

    /** Whether hardware video decoding (`hwdec`) is allowed in this run */
    val hwdecAllowed: Boolean get() = policy.hwdecAllowed

    internal fun setRuntimeStateForTest(
        renderApi: String,
        didFallBack: Boolean,
        runtimeNote: String = note,
        needsRestart: Boolean = restartRequired,
        safeGraphicsArg: Boolean = false,
    ) {
        updateApi(renderApi)
        fellBack = didFallBack
        note = runtimeNote
        restartRequired = needsRestart
        safeGraphicsRequested = safeGraphicsArg
    }

    private fun prefs() = PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    fun choice(): RenderChoice = runCatching { RenderChoice.valueOf(prefs().getString(PREF_KEY, null) ?: "Auto") }.getOrDefault(RenderChoice.Auto)

    fun setChoice(c: RenderChoice) {
        runCatching { prefs().edit().putString(PREF_KEY, c.name).apply() }
        // picking Automatic again is the way back to Direct3D after an automatic fall back
        if (c == RenderChoice.Auto) {
            autoLevel = -1
            writeState(State(0, 0))
        }
    }

    /** Resets automatic fallback state to Direct3D (`State(0, 0)`), persists [RenderChoice.Auto], and flags [restartRequired]. */
    fun retryDirect3D() {
        autoLevel = -1
        setChoice(RenderChoice.Auto)
        writeState(State(0, 0))
        restartRequired = true
    }

    class State(val level: Int, val pending: Int)

    internal fun parseState(text: String?): State {
        fun value(key: String) = text?.lineSequence()?.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.trim()?.toIntOrNull()
        return State((value("level") ?: 0).coerceIn(0, chain.size - 1), (value("pending") ?: 0).coerceAtLeast(0))
    }

    private fun stateFile() = File(File(AndroidRuntime.dataDir, "files").also { it.mkdirs() }, "graphics.txt")

    internal fun readState(): State = parseState(runCatching { stateFile().takeIf { it.isFile }?.readText() }.getOrNull())

    internal fun writeState(s: State) {
        runCatching { stateFile().writeText("level=${s.level}\npending=${s.pending}\n") }
    }

    /**
     * What an automatic start does with the state it finds: [State.pending] starts did not become healthy; the third start in a row steps down one renderer
     * (a start counts as unhealthy until [markHealthy]), and the count starts again at the new level.
     */
    internal fun next(prev: State): State {
        val stepDown = prev.pending >= 2 && prev.level < chain.size - 1
        return if (stepDown) State(prev.level + 1, 1) else State(prev.level, prev.pending + 1)
    }

    /**
     * `--safe-graphics` (or `--software`), `--opengl` and `--direct3d` on the command line: a renderer choice that is saved, for a window that flickers or
     * is blank so badly that Settings can not be reached (the "CloudStream (safe graphics)" shortcut of the installer and the portable folder use it).
     */
    fun choiceFromArgs(args: Array<String>): RenderChoice? = args.firstNotNullOfOrNull {
        when (it.lowercase()) {
            "--safe-graphics", "--software" -> RenderChoice.Software
            "--opengl" -> RenderChoice.OpenGL
            "--direct3d" -> RenderChoice.Direct3D
            "--auto-graphics" -> RenderChoice.Auto
            else -> null
        }
    }

    /** Called once at the start, after the preferences exist and before the first window: sets `skiko.renderApi` and starts the health timer */
    fun applyAtStart(explicitProperty: Boolean, fromArgs: RenderChoice? = null) {
        installBrowserRuntimePolicy()
        safeGraphicsRequested = fromArgs == RenderChoice.Software
        runCatching {
            if (fromArgs != null) {
                setChoice(fromArgs)
                thread(name = "graphics-notice", isDaemon = true) {
                    Thread.sleep(6_000)
                    com.lagradost.desktop.ui.Toasts.show("Drawing with ${fromArgs.label} from now on. Change it in Settings > General > Performance.", true)
                }
            }
            if (explicitProperty) {
                updateApi(System.getProperty("skiko.renderApi"))
                fellBack = false
                note = "$api (set on the command line)"
                return
            }
            val choice = choice()
            if (choice != RenderChoice.Auto && (windows || choice != RenderChoice.Direct3D)) {
                updateApi(choice.api!!)
                fellBack = false
                System.setProperty("skiko.renderApi", api)
                note = "$api (your choice)"
                return
            }
            val before = readState()
            // another window of a running app: it uses the level reached and leaves the count of the first window alone
            if (MultiInstance.number > 1) {
                updateApi(chain[before.level])
                System.setProperty("skiko.renderApi", api)
                fellBack = before.level > 0
                note = "$api (automatic)"
                return
            }
            val now = next(before)
            com.lagradost.desktop.core.ioTask { runCatching { writeState(now) } }
            updateApi(chain[now.level])
            System.setProperty("skiko.renderApi", api)
            fellBack = now.level > 0
            note = if (now.level == 0) "$api (automatic)" else "$api (automatic: the app did not start properly with the faster renderers)"
            Log.i(TAG, "renderer $api (level ${now.level}, start ${now.pending} since the last healthy one)")
            if (now.level > before.level) {
                com.lagradost.desktop.core.ioTask {
                    kotlinx.coroutines.delay(6_000L)
                    com.lagradost.desktop.ui.Toasts.show("The app did not start properly last time, so it now draws with $api. Change it in Settings > General > Performance.", true)
                }
            }
            autoLevel = now.level
            com.lagradost.desktop.core.ioTask {
                kotlinx.coroutines.delay(HEALTHY_AFTER_MS)
                markHealthy()
            }
        }.onFailure { Log.w(TAG, "could not choose the renderer: ${it.message}") }
    }

    /** The level this automatic start chose (-1: not an automatic start, or this start already counted as healthy) */
    @Volatile
    private var autoLevel = -1

    /** The level stays, only the count of unhealthy starts goes back to zero */
    private fun markHealthy() {
        val level = autoLevel
        if (level < 0) return
        autoLevel = -1
        writeState(State(level, 0))
    }

    /**
     * The user pressed or scrolled inside the app's own drawing (even the window's buttons are drawn by the app), so the window shows what it should and this
     * start is a good one, also when it is closed within 20 s. Before, opening and closing the app quickly three times in a row (or the app restarting itself
     * after a restore) moved it to a slower renderer for good, and the app stayed laggy. A blank window has nothing to press, so that case still steps down.
     */
    fun markUsed() {
        val level = autoLevel
        if (level < 0) return
        autoLevel = -1
        com.lagradost.desktop.core.ioTask { runCatching { writeState(State(level, 0)) } }
    }
}
