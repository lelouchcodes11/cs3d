package com.lagradost.desktop.runtime

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared factory for bounded, core-expiring daemon [ThreadPoolExecutor] instances.
 *
 * Uses `corePoolSize = maxThreads` with [ThreadPoolExecutor.allowCoreThreadTimeOut] enabled so that
 * concurrency scales immediately up to [maxThreads] on demand, excess tasks wait in a bounded queue,
 * and idle worker threads exit after [keepAliveSeconds] to release their native thread stacks.
 */
object BoundedExecutors {
    const val DEFAULT_KEEP_ALIVE_SECONDS = 30L
    const val DEFAULT_QUEUE_CAPACITY = 256

    @JvmStatic
    @JvmOverloads
    fun newBoundedPool(
        maxThreads: Int,
        name: String,
        keepAliveSeconds: Long = DEFAULT_KEEP_ALIVE_SECONDS,
        queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
        rejectionHandler: RejectedExecutionHandler = ThreadPoolExecutor.AbortPolicy(),
    ): ThreadPoolExecutor {
        require(maxThreads >= 1) { "maxThreads must be >= 1, was $maxThreads" }
        require(keepAliveSeconds >= 1L) { "keepAliveSeconds must be >= 1, was $keepAliveSeconds" }
        require(queueCapacity >= 1) { "queueCapacity must be >= 1, was $queueCapacity" }
        val seq = AtomicInteger(0)
        val factory = ThreadFactory { runnable ->
            val threadName = if (maxThreads == 1) name else "$name-${seq.incrementAndGet()}"
            Thread(runnable, threadName).apply { isDaemon = true }
        }
        return ThreadPoolExecutor(
            maxThreads,
            maxThreads,
            keepAliveSeconds,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(queueCapacity),
            factory,
            rejectionHandler,
        ).apply {
            allowCoreThreadTimeOut(true)
        }
    }
}
