package com.lagradost.desktop.isolate

import com.lagradost.desktop.platform.HighPerformance
import com.lagradost.desktop.ui.fluent.Appearance

/**
 * Immutable resource budget for the out-of-process extension sandbox worker ([IsolatedHost] and [WorkerCds]).
 *
 * Normal mode keeps full desktop limits, 5-minute browsing retention, eager startup prewarm, and AppCDS training.
 * Low-end mode tightens Windows Job Object and JVM memory caps, shortens idle eviction timers, caps concurrent
 * plugin reloads to 2, defers worker boot until first extension demand, and disables AppCDS training.
 */
data class WorkerResourceBudget(
    val profileKey: String,
    val jobMemoryLimitBytes: Long,
    val initialHeapMb: Int,
    val maxHeapMb: Int,
    val maxMetaspaceMb: Int,
    val threadStackMb: Int,
    val maxHeapFreeRatio: Int,
    val minHeapFreeRatio: Int,
    val idleTimeoutMs: Long,
    val playbackIdleTimeoutMs: Long,
    val maxReloadConcurrency: Int,
    val allowPrewarm: Boolean,
    val allowCdsTraining: Boolean,
) {
    /** JVM memory and GC flags for launching [ExtensionWorker] under this resource budget. */
    fun jvmMemoryFlags(): List<String> = listOf(
        "-Xms${initialHeapMb}m",
        "-Xmx${maxHeapMb}m",
        "-XX:MaxMetaspaceSize=${maxMetaspaceMb}m",
        "-Xss${threadStackMb}m",
        "-XX:+UseSerialGC",
        "-XX:MaxHeapFreeRatio=$maxHeapFreeRatio",
        "-XX:MinHeapFreeRatio=$minHeapFreeRatio",
    )

    companion object {
        const val PROFILE_NORMAL = "normal"
        const val PROFILE_LOW_END = "low-end"

        const val NORMAL_JOB_MEMORY_LIMIT_BYTES = 1_536L * 1024 * 1024
        const val LOW_END_JOB_MEMORY_LIMIT_BYTES = 768L * 1024 * 1024

        const val NORMAL_IDLE_TIMEOUT_MS = 5 * 60_000L
        const val NORMAL_PLAYBACK_IDLE_TIMEOUT_MS = 60_000L
        const val LOW_END_IDLE_TIMEOUT_MS = 60_000L
        const val LOW_END_PLAYBACK_IDLE_TIMEOUT_MS = 15_000L

        val lowEnd = WorkerResourceBudget(
            profileKey = PROFILE_LOW_END,
            jobMemoryLimitBytes = LOW_END_JOB_MEMORY_LIMIT_BYTES,
            initialHeapMb = 16,
            maxHeapMb = 384,
            maxMetaspaceMb = 192,
            threadStackMb = 1,
            maxHeapFreeRatio = 20,
            minHeapFreeRatio = 5,
            idleTimeoutMs = LOW_END_IDLE_TIMEOUT_MS,
            playbackIdleTimeoutMs = LOW_END_PLAYBACK_IDLE_TIMEOUT_MS,
            maxReloadConcurrency = 2,
            allowPrewarm = false,
            allowCdsTraining = false,
        )

        fun normal(availableProcessors: Int = Runtime.getRuntime().availableProcessors()): WorkerResourceBudget =
            WorkerResourceBudget(
                profileKey = PROFILE_NORMAL,
                jobMemoryLimitBytes = NORMAL_JOB_MEMORY_LIMIT_BYTES,
                initialHeapMb = 64,
                maxHeapMb = 768,
                maxMetaspaceMb = 384,
                threadStackMb = 2,
                maxHeapFreeRatio = 30,
                minHeapFreeRatio = 10,
                idleTimeoutMs = NORMAL_IDLE_TIMEOUT_MS,
                playbackIdleTimeoutMs = NORMAL_PLAYBACK_IDLE_TIMEOUT_MS,
                maxReloadConcurrency = availableProcessors.coerceIn(2, 6),
                allowPrewarm = true,
                allowCdsTraining = true,
            )

        val normal: WorkerResourceBudget
            get() = normal(Runtime.getRuntime().availableProcessors())

        fun forMode(
            lowEnd: Boolean,
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): WorkerResourceBudget = if (lowEnd) this.lowEnd else normal(availableProcessors)

        /** Resolves the live runtime budget from [Appearance.light], falling back to [HighPerformance.lightAtStart]. */
        fun current(availableProcessors: Int = Runtime.getRuntime().availableProcessors()): WorkerResourceBudget =
            forMode(
                lowEnd = runCatching { Appearance.light }.getOrElse { HighPerformance.lightAtStart },
                availableProcessors = availableProcessors,
            )

        /** Resolves the startup budget from [HighPerformance.lightAtStart] before UI preferences are loaded. */
        fun atStart(availableProcessors: Int = Runtime.getRuntime().availableProcessors()): WorkerResourceBudget =
            forMode(
                lowEnd = HighPerformance.lightAtStart,
                availableProcessors = availableProcessors,
            )
    }
}
