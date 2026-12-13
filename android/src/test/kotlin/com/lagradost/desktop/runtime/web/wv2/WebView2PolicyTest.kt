package com.lagradost.desktop.runtime.web.wv2

import android.webkit.WebView
import android.webkit.WebView2Engine
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.BrowserRuntimePolicy
import com.lagradost.desktop.runtime.web.WebRuntime
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebView2PolicyTest {
    private val previousPolicyProvider = WebRuntime.policyProvider

    private interface RefFn : Callback {
        fun invoke(self: Pointer?): Int
    }

    private class MinimalComObject {
        val releaseCalls = AtomicInteger()
        private val keepAlive = mutableListOf<Callback>()
        private val vtable = Memory(3L * Native.POINTER_SIZE)
        private val obj = Memory(Native.POINTER_SIZE.toLong())
        val pointer: Pointer get() = obj

        init {
            vtable.clear()
            val noop = object : RefFn {
                override fun invoke(self: Pointer?): Int = 0
            }
            val release = object : RefFn {
                override fun invoke(self: Pointer?): Int {
                    releaseCalls.incrementAndGet()
                    return 0
                }
            }
            keepAlive += noop
            keepAlive += release
            vtable.setPointer(0L, CallbackReference.getFunctionPointer(noop))
            vtable.setPointer(Native.POINTER_SIZE.toLong(), CallbackReference.getFunctionPointer(noop))
            vtable.setPointer(2L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(release))
            obj.setPointer(0, vtable)
        }
    }

    @AfterTest
    fun tearDown() {
        WebRuntime.policyProvider = previousPolicyProvider
        WebView2Runtime.setEnvironmentForTest(null, null)
        WebView2Runtime.setLastUserLeftForTest(0L)
        WebView2Runtime.postForTest = null
        WebView2Runtime.isWebViewThreadForTest = null
        WebView2Runtime.isWindowForTest = null
        WebView2Runtime.destroyWindowForTest = null
    }

    @Test
    fun buildBrowserArgsHonorsGpuAllowedAndLowEndPolicy() {
        val normalArgs = WebView2Runtime.buildBrowserArgs(BrowserRuntimePolicy(gpuAllowed = true, lowEnd = false))
        assertTrue("--renderer-process-limit=4" in normalArgs)
        assertFalse("--disable-gpu" in normalArgs)
        assertFalse("--disable-gpu-compositing" in normalArgs)
        assertTrue("--disable-background-timer-throttling" in normalArgs)
        assertTrue("--disable-renderer-backgrounding" in normalArgs)
        assertTrue("--disable-backgrounding-occluded-windows" in normalArgs)

        val safeGpuArgs = WebView2Runtime.buildBrowserArgs(BrowserRuntimePolicy(gpuAllowed = false, lowEnd = false))
        assertTrue("--renderer-process-limit=4" in safeGpuArgs)
        assertTrue("--disable-gpu" in safeGpuArgs)
        assertTrue("--disable-gpu-compositing" in safeGpuArgs)

        val lowEndSafeArgs = WebView2Runtime.buildBrowserArgs(BrowserRuntimePolicy(gpuAllowed = false, lowEnd = true))
        assertTrue("--renderer-process-limit=2" in lowEndSafeArgs)
        assertTrue("--disable-gpu" in lowEndSafeArgs)
        assertTrue("--disable-gpu-compositing" in lowEndSafeArgs)
    }

    @Test
    fun parkAndIdleShutdownTimersScaleInLowEndMode() {
        val normal = BrowserRuntimePolicy(gpuAllowed = true, lowEnd = false)
        val lowEnd = BrowserRuntimePolicy(gpuAllowed = true, lowEnd = true)

        assertEquals(120_000L, WebView2Runtime.parkAfterMs(normal))
        assertEquals(30_000L, WebView2Runtime.parkAfterMs(lowEnd))
        assertEquals(30_000L, WebView2Runtime.idleShutdownMs(normal))
        assertEquals(15_000L, WebView2Runtime.idleShutdownMs(lowEnd))

        val env = MinimalComObject()
        val env2 = MinimalComObject()
        WebView2Runtime.setEnvironmentForTest(env.pointer, env2.pointer)
        val base = 1_000_000L
        WebView2Runtime.setLastUserLeftForTest(base)

        // In normal mode, 20s is not enough to shut down
        assertFalse(WebView2Runtime.shutdownIfIdle(now = base + 20_000L, policy = normal))
        assertNotNull(WebView2Runtime.environment)

        // In low-end mode, 14s is not enough, 15s shuts down the environment
        assertFalse(WebView2Runtime.shutdownIfIdle(now = base + 14_999L, policy = lowEnd))
        assertNotNull(WebView2Runtime.environment)
        assertTrue(WebView2Runtime.shutdownIfIdle(now = base + 15_000L, policy = lowEnd))
        assertNull(WebView2Runtime.environment)
        assertEquals(1, env.releaseCalls.get())
        assertEquals(1, env2.releaseCalls.get())
    }

    @Test
    fun webView2EngineParksForgottenHiddenPageAfter30SecondsInLowEndMode() {
        WebView2Runtime.postForTest = { it() }
        WebView2Runtime.isWebViewThreadForTest = { true }
        WebView2Runtime.isWindowForTest = { false }
        WebView2Runtime.destroyWindowForTest = {}

        val view = WebView(ContextImpl.create())
        val engine = WebView2Engine(view)
        try {
            val stateField = Wv2Browser::class.java.getDeclaredField("state").apply { isAccessible = true }
            stateField.set(engine, Wv2Browser.State.READY)
            val base = 500_000L
            engine.lastActivity = base

            // Normal mode: still ready at 30s
            WebRuntime.policyProvider = { BrowserRuntimePolicy(lowEnd = false) }
            engine.parkIfForgotten(base + 30_000L)
            assertEquals(Wv2Browser.State.READY, engine.state)

            // Low-end mode: still ready at 29.999s, parked at 30s
            WebRuntime.policyProvider = { BrowserRuntimePolicy(lowEnd = true) }
            engine.parkIfForgotten(base + 29_999L)
            assertEquals(Wv2Browser.State.READY, engine.state)
            engine.parkIfForgotten(base + 30_000L)
            assertEquals(Wv2Browser.State.NONE, engine.state)
        } finally {
            WebView2Runtime.unregister(engine)
        }
    }
}
