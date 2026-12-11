package com.lagradost.desktop.platform

import android.util.Log
import java.lang.management.ManagementFactory

/**
 * Settings > General > Performance > High performance: the app takes more of the PC so the window stays smooth under load.
 *
 *  - Memory: the garbage collector aims at a 2 GB heap instead of 768 MB (`SoftMaxHeapSize`, changeable while running), so it runs far less often
 *    while pages and pictures come and go (each run takes processor time from the window and the video).
 *  - Priority: the app's process runs above normal, so another program busy on the PC does not take the window's and the player's turns.
 *  - At the next start (Main, ImageModuleCoil): 512 MB of decoded pictures instead of 160, 256 MB of graphics textures instead of 64 and 1.5 GB of
 *    pictures on the disk instead of 400 MB, so pages that were seen before come back without being fetched, decoded and uploaded again; 32 pictures
 *    of a site at once instead of 16; and pages get the rows below the window ready further ahead (ComposeAhead).
 *
 * Applied at start and whenever the setting changes; switching back restores the normal values. The extension sandbox keeps its low priority.
 */
object HighPerformance {
    private const val TAG = "HighPerformance"
    internal const val NORMAL_SOFT_MAX = 512L * 1024 * 1024
    /** The light look (a weak PC): the heap is tidied up sooner still, its pages go back to Windows */
    internal const val LIGHT_SOFT_MAX = 320L * 1024 * 1024
    internal const val SMOOTH_SOFT_MAX = 2048L * 1024 * 1024
    internal const val NORMAL_PRIORITY_CLASS = 0x00000020
    internal const val ABOVE_NORMAL_PRIORITY_CLASS = 0x00008000

    /** Chosen when the app started (the caches are sized once, at start) */
    val atStart: Boolean by lazy { runCatching { !com.lagradost.desktop.ui.fluent.Appearance.lightFromPrefs() && com.lagradost.desktop.ui.fluent.Appearance.highPerformanceFromPrefs() }.getOrDefault(false) }

    /** The light look when the app started */
    val lightAtStart: Boolean by lazy { runCatching { com.lagradost.desktop.ui.fluent.Appearance.lightFromPrefs() }.getOrDefault(false) }

    /** What is in force now, for the diagnostics */
    @Volatile
    var note = "not applied"
        private set

    /**
     * The SoftMaxHeapSize for a heap target: Shenandoah keeps ShenandoahEvacReserve (5 %, experimental and not readable through the MXBean) of the
     * MAXIMUM heap free for its own copying and takes it out of SoftMaxHeapSize. A fixed 512 MB left ~14 MB of room on a 32 GB PC (8 GB max heap,
     * 402 MB reserve), under the 10 % minimum, and the collector ran back-to-back while idle: 641 cycles in 10 s, ~20 % CPU (issue #3; the light
     * look's 320 MB did the same on a 16 GB PC). The target plus the reserve: 5 cycles in 10 s.
     */
    internal fun softMax(target: Long): Long {
        val max = Runtime.getRuntime().maxMemory()
        return (target + max / 100 * 5).coerceAtMost(max)
    }

    /** Unified runtime mode transition for heap target (`SoftMaxHeapSize`) and Windows process priority. */
    fun applyMode(light: Boolean, highPerformance: Boolean) = applyMode(
        light = light,
        highPerformance = highPerformance,
        isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win"),
        setSoftMaxHeapSize = { want ->
            ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean::class.java)
                .setVMOption("SoftMaxHeapSize", want.toString())
        },
        setPriorityClass = { priorityClass ->
            val k = com.sun.jna.platform.win32.Kernel32.INSTANCE
            k.SetPriorityClass(k.GetCurrentProcess(), com.sun.jna.platform.win32.WinDef.DWORD(priorityClass.toLong()))
        },
    )

    internal fun applyMode(
        light: Boolean,
        highPerformance: Boolean,
        isWindows: Boolean,
        setSoftMaxHeapSize: (Long) -> Unit,
        setPriorityClass: (Int) -> Boolean,
    ) {
        val effectiveHigh = highPerformance && !light
        val target = when {
            light -> LIGHT_SOFT_MAX
            effectiveHigh -> SMOOTH_SOFT_MAX
            else -> NORMAL_SOFT_MAX
        }
        val label = when {
            light -> "light"
            effectiveHigh -> "on"
            else -> "off"
        }
        val parts = ArrayList<String>()
        runCatching {
            val want = softMax(target)
            setSoftMaxHeapSize(want)
            parts += "heap target ${target / (1024 * 1024)} MB (soft max ${want / (1024 * 1024)} MB)"
        }.onFailure { parts += "heap target unchanged (${it.message})" }
        if (isWindows) {
            runCatching {
                val priorityClass = if (effectiveHigh) ABOVE_NORMAL_PRIORITY_CLASS else NORMAL_PRIORITY_CLASS
                val ok = setPriorityClass(priorityClass)
                parts += if (ok) "priority ${if (effectiveHigh) "above normal" else "normal"}" else "priority unchanged"
            }.onFailure { parts += "priority unchanged (${it.message})" }
        }
        note = "$label: " + parts.joinToString(", ")
        Log.i(TAG, note)
    }

    /** The light look at start: a smaller heap target (the app's live data is 60-150 MB; the rest of a 512 MB heap is room for garbage) */
    fun applyLight() = applyMode(light = true, highPerformance = false)

    fun apply(on: Boolean) = applyMode(light = false, highPerformance = on)
}
