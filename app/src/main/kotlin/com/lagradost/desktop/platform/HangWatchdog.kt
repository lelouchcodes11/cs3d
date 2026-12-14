package com.lagradost.desktop.platform

import android.util.Log
import com.lagradost.desktop.runtime.AndroidRuntime
import java.awt.EventQueue
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Notices when the UI thread stops answering (the window then looks empty and does not react).
 * - every freeze of 0.7 s or more is appended to `logs/jank.txt` (duration and where the UI thread was stuck), so what makes the app
 *   "hangy" can be found without a profiler;
 * - a freeze of 8 s or more writes every thread's stack to `logs/hang-<time>.txt` in the data folder.
 */
object HangWatchdog {
    internal const val DEFAULT_JANK_MS = 700L
    internal const val HANG_DUMP_MS = 8_000L
    internal const val SLEEP_JUMP_MS = 5_000L
    internal const val UNFOCUSED_INTERVAL_MS = 2_000L
    internal const val MINIMIZED_INTERVAL_MS = 4_000L
    private const val MAX_JANK_FILE = 400_000L

    private val started = AtomicBoolean(false)

    // -Dcloudstream.jank=<ms> lowers it while hunting for stutters that are too short to be called a freeze
    private val jankMs: Long
        get() = System.getProperty("cloudstream.jank")?.toLongOrNull() ?: DEFAULT_JANK_MS

    internal class WatchdogMonitor(
        private val jankThresholdMs: Long = DEFAULT_JANK_MS,
        private val hangThresholdMs: Long = HANG_DUMP_MS,
        private val idleIntervalMs: Long = StartupPolicy.STANDARD_WATCHDOG_IDLE_MS,
        private val overdueIntervalMs: Long = StartupPolicy.WATCHDOG_OVERDUE_MS,
        private val clock: () -> Long = System::currentTimeMillis,
        private val isMinimized: () -> Boolean = { false },
        private val isUnfocused: () -> Boolean = { false },
        private val postProbe: (() -> Unit) -> Unit,
        private val sampleEdtStack: (Thread?) -> String,
        private val onLogJank: (durationMs: Long, first: String, last: String) -> Unit,
        private val onDumpHang: (stuckMs: Long) -> Unit,
    ) {
        @Volatile
        internal var edt: Thread? = null

        @Volatile
        private var lastAnswer = clock()

        @Volatile
        private var probeSentAt = clock()

        internal val probePending = AtomicBoolean(false)

        private var reported = false
        private var jankSince = 0L
        private var firstStack = ""
        private var lastStack = ""

        val effectiveIdleIntervalMs: Long
            get() = if (jankThresholdMs < StartupPolicy.STANDARD_WATCHDOG_IDLE_MS) {
                minOf(idleIntervalMs, jankThresholdMs.coerceAtLeast(50L))
            } else {
                idleIntervalMs
            }

        val effectiveOverdueIntervalMs: Long
            get() = minOf(overdueIntervalMs, jankThresholdMs.coerceAtLeast(50L))

        private val probeCallback: () -> Unit = {
            edt = Thread.currentThread()
            lastAnswer = clock()
            probePending.set(false)
        }

        /** Enqueues a single EDT probe if none is currently pending, and returns the sleep interval for this tick. */
        fun prepareTick(): Long {
            val wasPending = probePending.get()
            if (!wasPending && jankSince == 0L && isMinimized()) {
                return MINIMIZED_INTERVAL_MS
            }
            if (!wasPending && probePending.compareAndSet(false, true)) {
                probeSentAt = clock()
                postProbe(probeCallback)
            }
            if (wasPending || jankSince != 0L) return effectiveOverdueIntervalMs
            val base = effectiveIdleIntervalMs
            return if (isUnfocused()) maxOf(base, UNFOCUSED_INTERVAL_MS) else base
        }

        /** Evaluates EDT responsiveness after sleeping from [beforeSleepMs] until [afterSleepMs]. */
        fun onAfterSleep(beforeSleepMs: Long, afterSleepMs: Long) {
            // a short sleep that took seconds: the PC was asleep (or the app suspended), not the UI thread stuck.
            if (afterSleepMs - beforeSleepMs > SLEEP_JUMP_MS) {
                probeSentAt = afterSleepMs
                lastAnswer = afterSleepMs
                jankSince = 0L
                firstStack = ""
                lastStack = ""
                reported = false
                return
            }

            if (!probePending.get()) {
                if (jankSince != 0L) {
                    val duration = (lastAnswer - jankSince).coerceAtLeast(1L)
                    onLogJank(duration, firstStack, lastStack)
                    jankSince = 0L
                    firstStack = ""
                    lastStack = ""
                }
                reported = false
                return
            }

            val stuck = (afterSleepMs - probeSentAt).coerceAtLeast(0L)
            if (stuck >= jankThresholdMs) {
                if (jankSince == 0L) jankSince = probeSentAt
                val s = sampleEdtStack(edt)
                if (firstStack.isEmpty()) firstStack = s
                lastStack = s
            }
            if (stuck > hangThresholdMs && !reported) {
                reported = true
                onDumpHang(stuck)
            } else if (stuck < 3_000L) {
                reported = false
            }
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val policy = StartupPolicy.current()
        val monitor = WatchdogMonitor(
            jankThresholdMs = jankMs,
            hangThresholdMs = HANG_DUMP_MS,
            idleIntervalMs = policy.watchdogIdleIntervalMs,
            overdueIntervalMs = policy.watchdogOverdueIntervalMs,
            isMinimized = { com.lagradost.desktop.DesktopLifecycle.windowMinimized },
            isUnfocused = { !com.lagradost.desktop.DesktopLifecycle.windowActive },
            postProbe = { runnable -> EventQueue.invokeLater(runnable) },
            sampleEdtStack = ::summary,
            onLogJank = ::logJank,
            onDumpHang = ::dump,
        )
        thread(name = "cloudstream-hang-watchdog", isDaemon = true) {
            while (true) {
                val sleepMs = monitor.prepareTick()
                val before = System.currentTimeMillis()
                Thread.sleep(sleepMs)
                val now = System.currentTimeMillis()
                monitor.onAfterSleep(before, now)
            }
        }
    }

    /** The first frames of the cached UI thread that are not JDK class loading plumbing */
    internal fun summary(t: Thread?): String = runCatching {
        val frames = t?.stackTrace.orEmpty().filter {
            !it.className.startsWith("java.lang.ClassLoader") && !it.className.startsWith("jdk.internal.loader") &&
                !it.className.startsWith("java.security.SecureClassLoader")
        }
        frames.take(40).joinToString("\n    at ")
    }.getOrDefault("")

    private fun logJank(durationMs: Long, first: String, last: String) {
        runCatching {
            if (!AndroidRuntime.isInitialized) return
            val dir = File(AndroidRuntime.dataDir, "logs").also { it.mkdirs() }
            val file = File(dir, "jank.txt")
            // a full log starts again (the previous one kept as jank.txt.1): it used to stop, and the newest freezes are the ones that matter
            if (file.length() > MAX_JANK_FILE) File(dir, "jank.txt.1").let { old -> old.delete(); file.renameTo(old) }
            file.appendText(buildString {
                appendLine("${SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date())}  UI thread frozen for $durationMs ms")
                appendLine("  first seen at:\n    at $first")
                if (last != first) appendLine("  last seen at:\n    at $last")
                appendLine()
            })
        }
    }

    private fun dump(stuckMs: Long) {
        runCatching {
            val text = buildString {
                appendLine("The UI thread did not answer for $stuckMs ms (${Date()})")
                for ((t, stack) in Thread.getAllStackTraces()) {
                    appendLine()
                    appendLine("\"${t.name}\" ${t.state}")
                    stack.take(40).forEach { appendLine("\tat $it") }
                }
            }
            Log.e("HangWatchdog", text.lineSequence().take(60).joinToString("\n"))
            if (AndroidRuntime.isInitialized) {
                val dir = File(AndroidRuntime.dataDir, "logs").also { it.mkdirs() }
                File(dir, "hang-" + SimpleDateFormat("yyyyMMdd-HHmmss").format(Date()) + ".txt").writeText(text)
            }
        }
    }
}
