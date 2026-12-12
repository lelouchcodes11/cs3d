package com.lagradost.desktop.runtime.web

import org.cef.CefClient
import org.cef.browser.CefBrowser
import sun.misc.Unsafe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JcefHeadlessFailureTest {

    private val directExecutor = Executor { it.run() }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateWithoutConstructor(cls: Class<T>): T {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        val unsafe = f.get(null) as Unsafe
        return unsafe.allocateInstance(cls) as T
    }

    @Test
    fun clientCreationFailurePopulatesFailedReasonAndInvokesEvaluateOnError() {
        val headless = JcefHeadless(
            userAgent = null,
            onRequest = { HeadlessBrowser.Decision.Continue },
            clientFactory = {
                throw ExecutionException(IllegalStateException("libcef.so missing"))
            },
            initExecutor = directExecutor,
        )

        assertEquals("libcef.so missing", headless.failedReason)

        val latch = CountDownLatch(1)
        val reportedError = AtomicReference<String?>()
        headless.evaluate(
            script = "1+1",
            callback = { error("callback must not be called on init failure when onError is provided") },
            onError = { err ->
                reportedError.set(err)
                latch.countDown()
            },
        )
        assertTrue(latch.await(2, TimeUnit.SECONDS), "onError callback must be invoked promptly")
        assertEquals("libcef.so missing", reportedError.get())
    }

    @Test
    fun browserCreationFailurePopulatesFailedReason() {
        val stubClient = allocateWithoutConstructor(CefClient::class.java)
        val headless = JcefHeadless(
            userAgent = null,
            onRequest = { HeadlessBrowser.Decision.Continue },
            clientFactory = { stubClient },
            browserFactory = { _, _ -> throw RuntimeException("failed to spawn OSR browser") },
            initExecutor = directExecutor,
        )

        val reason = headless.failedReason
        assertNotNull(reason)
        assertTrue(
            reason.contains("failed to spawn OSR browser") || reason.isNotBlank(),
            "Expected non-blank failedReason, got: $reason",
        )
    }
}
