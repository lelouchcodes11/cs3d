package com.lagradost.desktop.runtime.web.wv2

import com.lagradost.desktop.runtime.web.HeadlessBrowser
import com.lagradost.desktop.runtime.web.WebCookies
import com.lagradost.desktop.runtime.web.Wv2Headless
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wv2CrashRecoveryTest {
    private interface RefFn : Callback {
        fun invoke(self: Pointer?): Int
    }

    private interface QueryFn : Callback {
        fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int
    }

    private interface AddHandlerFn : Callback {
        fun invoke(self: Pointer?, handler: Pointer?, tokenOut: Pointer?): Int
    }

    private interface GetIntFn : Callback {
        fun invoke(self: Pointer?, out: Pointer?): Int
    }

    /** Minimal in-memory COM object backed by JNA Memory + CallbackReference (no native DLLs required). */
    private class FakeComObject(slotCount: Int = 26) {
        val addRefCalls = AtomicInteger()
        val releaseCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val registeredHandlers = mutableListOf<Pointer>()
        private val refs = AtomicInteger(1)
        private val keepAlive = mutableListOf<Callback>()
        private val vtable = Memory(slotCount.toLong() * Native.POINTER_SIZE)
        private val obj = Memory(Native.POINTER_SIZE.toLong())
        val pointer: Pointer get() = obj

        init {
            vtable.clear()
            setSlot(0, object : QueryFn {
                override fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int = Com.E_NOINTERFACE
            })
            setSlot(1, object : RefFn {
                override fun invoke(self: Pointer?): Int {
                    addRefCalls.incrementAndGet()
                    return refs.incrementAndGet()
                }
            })
            setSlot(2, object : RefFn {
                override fun invoke(self: Pointer?): Int {
                    releaseCalls.incrementAndGet()
                    val remaining = refs.decrementAndGet()
                    if (remaining == 0) {
                        val toRelease = registeredHandlers.toList()
                        registeredHandlers.clear()
                        toRelease.forEach { Com.release(it) }
                    }
                    return remaining
                }
            })
            if (slotCount > 24) {
                setSlot(24, object : RefFn {
                    override fun invoke(self: Pointer?): Int {
                        closeCalls.incrementAndGet()
                        return Com.S_OK
                    }
                })
            }
            if (slotCount > 25) {
                setSlot(25, object : AddHandlerFn {
                    override fun invoke(self: Pointer?, handler: Pointer?, tokenOut: Pointer?): Int {
                        if (handler != null) {
                            Com.addRef(handler)
                            registeredHandlers.add(handler)
                        }
                        tokenOut?.setLong(0, registeredHandlers.size.toLong())
                        return Com.S_OK
                    }
                })
            }
            obj.setPointer(0, vtable)
        }

        fun setSlot(index: Int, callback: Callback) {
            keepAlive.add(callback)
            vtable.setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(callback))
        }
    }

    private fun fakeProcessFailedArgs(kind: Int): FakeComObject = FakeComObject(slotCount = 4).apply {
        setSlot(3, object : GetIntFn {
            override fun invoke(self: Pointer?, out: Pointer?): Int {
                out?.setInt(0, kind)
                return Com.S_OK
            }
        })
    }

    private class TestBrowser : Wv2Browser() {
        val processFailedKinds = mutableListOf<Int>()
        var dropCount = 0

        override fun setup(core: Pointer) {}

        override fun onProcessFailed(kind: Int) {
            processFailedKinds.add(kind)
        }

        override fun dropAfterCrash() {
            dropCount++
            super.dropAfterCrash()
        }
    }

    private inline fun withRuntimeIsolated(block: () -> Unit) {
        val prevPost = WebView2Runtime.postForTest
        val prevEnv = WebView2Runtime.environment
        val prevEnv2 = WebView2Runtime.environment2
        val prevBackend = WebCookies.backend
        val createdBrowsers = mutableListOf<Wv2Browser>()
        try {
            block()
        } finally {
            createdBrowsers.forEach { WebView2Runtime.unregister(it); WebView2Runtime.release(it) }
            WebView2Runtime.postForTest = prevPost
            WebView2Runtime.setEnvironmentForTest(prevEnv, prevEnv2)
            WebView2Runtime.setCookieStateForTest(null, given = false, installBackend = false)
            WebCookies.backend = prevBackend
        }
    }

    @Test
    fun dropAfterCrashReleasesComPointersWithoutCallingCloseAndDropsLiveHandlers() = withRuntimeIsolated {
        val baselineLive = ComObject.liveCountForTest()
        val env = FakeComObject(slotCount = 4)
        val controller = FakeComObject(slotCount = 26)
        val core = FakeComObject(slotCount = 26)
        val core2 = FakeComObject(slotCount = 4)
        val browser = TestBrowser()
        try {
            browser.attachPointersForTest(controller.pointer, core.pointer, core2.pointer)
            browser.registerProcessFailed(core.pointer, env.pointer)

            assertEquals(1, core.registeredHandlers.size, "IID_PROCESS_FAILED handler must be registered on core slot 25")
            assertEquals(baselineLive + 1, ComObject.liveCountForTest(), "Registered ComObject handler should be live before crash")

            browser.dropAfterCrash()

            assertEquals(1, core2.releaseCalls.get(), "dropAfterCrash must release core2 via Com.release")
            assertEquals(1, core.releaseCalls.get(), "dropAfterCrash must release core via Com.release")
            assertEquals(1, controller.releaseCalls.get(), "dropAfterCrash must release controller via Com.release")
            assertEquals(0, controller.closeCalls.get(), "dropAfterCrash must never call ICoreWebView2Controller.Close (slot 24)")
            assertFalse(browser.hasLivePointersForTest(), "All COM pointer fields must be cleared")
            assertEquals(Wv2Browser.State.NONE, browser.state)
            assertFalse(WebView2Runtime.isUserForTest(browser), "Browser must release its runtime user registration")
            assertEquals(baselineLive, ComObject.liveCountForTest(), "Releasing core must drop all ComObject handlers from ComObject.live")
        } finally {
            WebView2Runtime.unregister(browser)
            WebView2Runtime.release(browser)
        }
    }

    @Test
    fun wv2HeadlessProcessFailedMarksDestroyedUnregistersAndReleasesPointers() = withRuntimeIsolated {
        val baselineLive = ComObject.liveCountForTest()
        val env = FakeComObject(slotCount = 4)
        val env2 = FakeComObject(slotCount = 4)
        val controller = FakeComObject(slotCount = 26)
        val core = FakeComObject(slotCount = 26)
        val core2 = FakeComObject(slotCount = 4)
        val headless = Wv2Headless(userAgent = null, onRequest = { HeadlessBrowser.Decision.CONTINUE }, onPageFinished = null)
        try {
            WebView2Runtime.postForTest = { it() }
            WebView2Runtime.setEnvironmentForTest(env.pointer, env2.pointer)
            WebView2Runtime.setCookieStateForTest(core2.pointer, given = true, installBackend = true)
            headless.attachPointersForTest(controller.pointer, core.pointer, core2.pointer)
            headless.registerProcessFailed(core.pointer, env.pointer)

            assertFalse(headless.destroyed)
            assertTrue(WebView2Runtime.hasBrowserForTest(headless))
            assertEquals(1, core.registeredHandlers.size)

            // Fire ProcessFailed with kind = 0 (browser process exited)
            val args = fakeProcessFailedArgs(kind = 0)
            Com.call(core.registeredHandlers.first(), 3, core.pointer, args.pointer)

            assertTrue(headless.destroyed, "Wv2Headless.destroyed must become true after browser process exit")
            assertEquals(Wv2Browser.State.CLOSED, headless.state, "Wv2Headless state must transition to CLOSED after crash")
            assertFalse(WebView2Runtime.hasBrowserForTest(headless), "Wv2Headless must unregister from WebView2Runtime on crash")
            assertFalse(WebView2Runtime.isUserForTest(headless), "Wv2Headless must release runtime user registration on crash")
            assertEquals(1, core2.releaseCalls.get())
            assertEquals(1, core.releaseCalls.get())
            assertEquals(1, controller.releaseCalls.get())
            assertEquals(0, controller.closeCalls.get())
            assertEquals(1, env2.releaseCalls.get())
            assertEquals(1, env.releaseCalls.get())
            assertNull(WebView2Runtime.environment)
            assertNull(WebView2Runtime.environment2)
            assertFalse(WebView2Runtime.hasCoreForTest(core2.pointer))
            assertFalse(WebView2Runtime.cookiesGivenForTest())
            assertFalse(WebView2Runtime.isCookieBackendInstalledForTest())
            assertEquals(baselineLive, ComObject.liveCountForTest(), "No ComObject handlers may remain leaked after crash recovery")
        } finally {
            WebView2Runtime.unregister(headless)
            WebView2Runtime.release(headless)
        }
    }

    @Test
    fun onBrowserProcessExitedGuardsAgainstNullAndStaleEnvironments() = withRuntimeIsolated {
        val oldEnv = FakeComObject(slotCount = 4)
        val oldEnv2 = FakeComObject(slotCount = 4)
        val newEnv = FakeComObject(slotCount = 4)
        val newEnv2 = FakeComObject(slotCount = 4)
        val controller = FakeComObject(slotCount = 26)
        val core = FakeComObject(slotCount = 26)
        val core2 = FakeComObject(slotCount = 4)
        val browser = TestBrowser()
        try {
            browser.attachPointersForTest(controller.pointer, core.pointer, core2.pointer)

            // 1) When env == null, onBrowserProcessExited is a no-op
            WebView2Runtime.setEnvironmentForTest(null, null)
            WebView2Runtime.onBrowserProcessExited(oldEnv.pointer)
            assertEquals(0, browser.dropCount, "Must not drop browsers when env is already null")

            // 2) When a newer environment is active, a stale expectedEnv must not tear it down
            WebView2Runtime.setEnvironmentForTest(newEnv.pointer, newEnv2.pointer)
            WebView2Runtime.setCookieStateForTest(core2.pointer, given = true, installBackend = true)
            WebView2Runtime.onBrowserProcessExited(oldEnv.pointer)
            assertEquals(0, browser.dropCount, "Stale expectedEnv must not drop active browsers")
            assertEquals(0, newEnv.releaseCalls.get(), "Stale expectedEnv must not release new env")
            assertEquals(0, newEnv2.releaseCalls.get(), "Stale expectedEnv must not release new env2")
            assertEquals(newEnv.pointer, WebView2Runtime.environment)
            assertTrue(WebView2Runtime.cookiesGivenForTest())

            // 3) Matching expectedEnv tears down once; duplicate callback is ignored
            WebView2Runtime.onBrowserProcessExited(newEnv.pointer)
            WebView2Runtime.onBrowserProcessExited(newEnv.pointer)
            assertEquals(1, browser.dropCount)
            assertEquals(1, newEnv.releaseCalls.get())
            assertEquals(1, newEnv2.releaseCalls.get())
            assertNull(WebView2Runtime.environment)
            assertNull(WebView2Runtime.environment2)
            assertFalse(WebView2Runtime.cookiesGivenForTest())
            assertFalse(WebView2Runtime.isCookieBackendInstalledForTest())
            assertEquals(0, oldEnv.releaseCalls.get())
            assertEquals(0, oldEnv2.releaseCalls.get())
        } finally {
            WebView2Runtime.unregister(browser)
            WebView2Runtime.release(browser)
        }
    }

    @Test
    fun processFailedNonZeroKindInvokesHookWithoutExitingRuntime() = withRuntimeIsolated {
        val env = FakeComObject(slotCount = 4)
        val env2 = FakeComObject(slotCount = 4)
        val controller = FakeComObject(slotCount = 26)
        val core = FakeComObject(slotCount = 26)
        val core2 = FakeComObject(slotCount = 4)
        val browser = TestBrowser()
        try {
            var posted = 0
            WebView2Runtime.postForTest = { block ->
                posted++
                block()
            }
            WebView2Runtime.setEnvironmentForTest(env.pointer, env2.pointer)
            browser.attachPointersForTest(controller.pointer, core.pointer, core2.pointer)
            browser.registerProcessFailed(core.pointer, env.pointer)

            val args = fakeProcessFailedArgs(kind = 1)
            Com.call(core.registeredHandlers.first(), 3, core.pointer, args.pointer)

            assertEquals(listOf(1), browser.processFailedKinds, "onProcessFailed must receive kind=1")
            assertEquals(0, posted, "Non-zero ProcessFailed kind must not post onBrowserProcessExited")
            assertEquals(0, browser.dropCount, "Non-zero ProcessFailed kind must not drop browser")
            assertEquals(env.pointer, WebView2Runtime.environment)

            // Clean up handler refs before returning
            browser.dropAfterCrash()
        } finally {
            WebView2Runtime.unregister(browser)
            WebView2Runtime.release(browser)
        }
    }
}
