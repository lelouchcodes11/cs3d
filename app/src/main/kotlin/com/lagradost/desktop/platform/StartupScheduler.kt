package com.lagradost.desktop.platform

import java.util.concurrent.CompletableFuture
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Priority-ordered, core-expiring bounded executor for startup tasks.
 *
 * Critical leaf tasks ([Priority.CRITICAL_LEAF]) run ahead of dependent engine startup
 * ([Priority.CRITICAL_ENGINE]), which in turn runs ahead of non-critical background setup
 * ([Priority.NON_CRITICAL]). Keeping only leaf tasks above [Priority.CRITICAL_ENGINE] guarantees
 * acyclic completion without deadlock even when capped at 2 workers on low-end PCs.
 */
class StartupTaskExecutor(
    val maxWorkers: Int,
    name: String = "startup-worker",
    keepAliveSeconds: Long = 15L,
) {
    enum class Priority(val rank: Int) {
        /** Independent pre-window leaf work (`resource-index`, `providerReady`, `trust-store-init`, `ui-warmup`). */
        CRITICAL_LEAF(0),

        /** Engine startup (`desktop-engine-start`) that may await [CRITICAL_LEAF] futures. */
        CRITICAL_ENGINE(1),

        /** Non-critical startup setup (`windows-protocols`, `AppIcon`, `MainAPIKt` warmup). */
        NON_CRITICAL(2),
    }

    private class PrioritizedTask(
        val priority: Priority,
        val sequence: Long,
        val taskName: String,
        private val block: () -> Unit,
    ) : Runnable, Comparable<PrioritizedTask> {
        override fun compareTo(other: PrioritizedTask): Int {
            val byPriority = priority.rank.compareTo(other.priority.rank)
            return if (byPriority != 0) byPriority else sequence.compareTo(other.sequence)
        }

        override fun run() {
            val thread = Thread.currentThread()
            val previousName = thread.name
            try {
                thread.name = "$previousName[$taskName]"
                block()
            } finally {
                thread.name = previousName
            }
        }
    }

    private val seq = AtomicLong(0)
    private val workerSeq = AtomicInteger(0)
    private val executor: ThreadPoolExecutor

    init {
        require(maxWorkers >= 1) { "maxWorkers must be >= 1, was $maxWorkers" }
        val factory = ThreadFactory { runnable ->
            Thread(runnable, "$name-${workerSeq.incrementAndGet()}").apply { isDaemon = true }
        }
        executor = ThreadPoolExecutor(
            maxWorkers,
            maxWorkers,
            keepAliveSeconds,
            TimeUnit.SECONDS,
            PriorityBlockingQueue(),
            factory,
        ).apply {
            allowCoreThreadTimeOut(true)
        }
    }

    fun submit(priority: Priority, taskName: String, block: () -> Unit) {
        executor.execute(PrioritizedTask(priority, seq.incrementAndGet(), taskName, block))
    }

    fun <T> submitFuture(priority: Priority, taskName: String, block: () -> T): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        submit(priority, taskName) {
            try {
                future.complete(block())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        return future
    }

    fun shutdown() {
        executor.shutdown()
    }

    fun shutdownNow() {
        executor.shutdownNow()
    }
}

/** Shared bounded startup executor sized by [StartupPolicy.startupWorkerCountFor]. */
object StartupScheduler {
    @Volatile
    private var delegate: StartupTaskExecutor = StartupTaskExecutor(
        maxWorkers = StartupPolicy.startupWorkerCountFor(LowEnd.detected),
        name = "startup-worker",
    )

    val maxWorkers: Int get() = delegate.maxWorkers

    fun submit(priority: StartupTaskExecutor.Priority, taskName: String, block: () -> Unit) {
        delegate.submit(priority, taskName, block)
    }

    fun <T> submitFuture(priority: StartupTaskExecutor.Priority, taskName: String, block: () -> T): CompletableFuture<T> =
        delegate.submitFuture(priority, taskName, block)
}
