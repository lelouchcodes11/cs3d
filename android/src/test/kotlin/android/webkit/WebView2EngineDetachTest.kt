package android.webkit

import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.wv2.Com
import com.lagradost.desktop.runtime.web.wv2.WebView2Runtime
import com.lagradost.desktop.runtime.web.wv2.Wv2Browser
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebView2EngineDetachTest {
    private interface RefFn : Callback {
        fun invoke(self: Pointer?): Int
    }

    private interface QueryFn : Callback {
        fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int
    }

    private interface GetPtrFn : Callback {
        fun invoke(self: Pointer?, out: Pointer?): Int
    }

    /** Minimal in-memory COM object backed by JNA Memory + CallbackReference (no native DLLs required). */
    private class FakeComObject(slotCount: Int = 26) {
        val addRefCalls = AtomicInteger()
        val releaseCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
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
                    return refs.decrementAndGet()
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
            obj.setPointer(0, vtable)
        }

        fun setSlot(index: Int, callback: Callback) {
            keepAlive.add(callback)
            vtable.setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(callback))
        }
    }

    private fun fakeHwnd(id: Long): WinDef.HWND = WinDef.HWND(Pointer.createConstant(id))

    private inline fun withHooks(block: () -> Unit) {
        val prevPost = WebView2Runtime.postForTest
        val prevIsWebViewThread = WebView2Runtime.isWebViewThreadForTest
        val prevIsWindow = WebView2Runtime.isWindowForTest
        val prevSetParent = WebView2Runtime.setParentForTest
        val prevMoveWindow = WebView2Runtime.moveWindowForTest
        val prevDestroyWindow = WebView2Runtime.destroyWindowForTest
        val prevParking = WebView2Runtime.parkingForTest
        try {
            block()
        } finally {
            WebView2Runtime.postForTest = prevPost
            WebView2Runtime.isWebViewThreadForTest = prevIsWebViewThread
            WebView2Runtime.isWindowForTest = prevIsWindow
            WebView2Runtime.setParentForTest = prevSetParent
            WebView2Runtime.moveWindowForTest = prevMoveWindow
            WebView2Runtime.destroyWindowForTest = prevDestroyWindow
            WebView2Runtime.parkingForTest = prevParking
        }
    }

    private fun newEngine(): WebView2Engine = WebView2Engine(WebView(ContextImpl.create()))

    @Test
    fun removeNotifyParksAsynchronouslyOnStaThreadAndResizesHost() = withHooks {
        val posted = ArrayDeque<() -> Unit>()
        var onStaThread = false
        val setParentCalls = mutableListOf<Pair<WinDef.HWND, WinDef.HWND>>()
        val moveWindowCalls = mutableListOf<Pair<WinDef.HWND, Pair<Int, Int>>>()
        val parkingHwnd = fakeHwnd(0x1000)
        val hostHwnd = fakeHwnd(0x2000)
        val screenHwnd = fakeHwnd(0x3000)

        WebView2Runtime.postForTest = { posted.addLast(it) }
        WebView2Runtime.isWebViewThreadForTest = { onStaThread }
        WebView2Runtime.parkingForTest = parkingHwnd
        WebView2Runtime.isWindowForTest = { it == hostHwnd }
        WebView2Runtime.setParentForTest = { child, parent ->
            setParentCalls.add(child to parent)
            true
        }
        WebView2Runtime.moveWindowForTest = { hwnd, _, _, w, h, _ ->
            moveWindowCalls.add(hwnd to (w to h))
        }

        val engine = newEngine()
        try {
            WebView2Runtime.registerHostForTest(hostHwnd, engine)
            engine.setHostForTest(hostHwnd)
            engine.setScreenParentForTest(screenHwnd)
            val canvas = assertNotNull(engine.uiComponent())

            // Caller thread (simulating AWT EDT): must NOT invoke SetParent synchronously
            canvas.removeNotify()
            assertTrue(setParentCalls.isEmpty(), "removeNotify must never call SetParent synchronously on the caller thread")
            assertTrue(moveWindowCalls.isEmpty(), "removeNotify must not resize host synchronously on the caller thread")
            assertEquals(1, posted.size, "removeNotify must post one async detach task")

            // Drain posted task on simulated webview2 STA thread
            onStaThread = true
            while (posted.isNotEmpty()) posted.removeFirst().invoke()

            assertEquals(listOf(hostHwnd to parkingHwnd), setParentCalls, "Posted task must park host on STA thread")
            assertEquals(1, moveWindowCalls.size, "Successful park must resize host to hiddenSize()")
            assertEquals(hostHwnd, moveWindowCalls.single().first)
            assertEquals(1280 to 720, moveWindowCalls.single().second)
            assertEquals(hostHwnd, engine.hostForTest())
        } finally {
            WebView2Runtime.forgetHost(hostHwnd)
            WebView2Runtime.unregister(engine)
            WebView2Runtime.release(engine)
        }
    }

    @Test
    fun deadHostWindowDuringDetachRecoversViaResumeUrlAndParksBrowser() = withHooks {
        val posted = ArrayDeque<() -> Unit>()
        var onStaThread = false
        val setParentCalls = AtomicInteger()
        val destroyWindowCalls = AtomicInteger()
        val parkingHwnd = fakeHwnd(0x1100)
        val hostHwnd = fakeHwnd(0x2100)
        val controller = FakeComObject(slotCount = 26)
        val core = FakeComObject(slotCount = 26)
        val core2 = FakeComObject(slotCount = 4)

        WebView2Runtime.postForTest = { posted.addLast(it) }
        WebView2Runtime.isWebViewThreadForTest = { onStaThread }
        WebView2Runtime.parkingForTest = parkingHwnd
        // Simulate Windows destroying the child host HWND during super.removeNotify() before STA runs
        WebView2Runtime.isWindowForTest = { false }
        WebView2Runtime.setParentForTest = { _, _ -> setParentCalls.incrementAndGet(); true }
        WebView2Runtime.destroyWindowForTest = { destroyWindowCalls.incrementAndGet() }

        val engine = newEngine()
        try {
            engine.attachPointersForTest(controller.pointer, core.pointer, core2.pointer, state = Wv2Browser.State.READY)
            WebView2Runtime.registerHostForTest(hostHwnd, engine)
            engine.setHostForTest(hostHwnd)
            engine.setUrlsForTest(loaded = "https://example.com/challenge", last = "https://cdn.example.com/ad")
            engine.setPageFlagsForTest(bridgeId = "bridge-42", mobileMetrics = true)
            val canvas = assertNotNull(engine.uiComponent())

            canvas.removeNotify()
            assertEquals(0, setParentCalls.get(), "No synchronous SetParent on caller thread")
            assertEquals(1, posted.size)

            onStaThread = true
            while (posted.isNotEmpty()) posted.removeFirst().invoke()

            assertEquals(0, setParentCalls.get(), "Dead host window must not be passed to SetParent")
            assertEquals(0, destroyWindowCalls.get(), "Dead host window must not be passed to DestroyWindow")
            assertFalse(WebView2Runtime.hasHostForTest(hostHwnd), "Dead host handle must be removed from hosts map")
            assertNull(engine.hostForTest(), "Dead host reference must be cleared")
            assertEquals("https://example.com/challenge", engine.resumeUrlForTest(), "resumeUrl must preserve loadedUrl ?: lastUrl")
            assertNull(engine.bridgeScriptIdForTest(), "bridgeScriptId must be reset for future reopen")
            assertFalse(engine.mobileMetricsAppliedForTest(), "mobileMetricsApplied must be reset for future reopen")
            assertEquals(Wv2Browser.State.NONE, engine.state, "Wv2Browser.park() must transition state to NONE")
            assertFalse(engine.hasLivePointersForTest(), "Wv2Browser.park() must release COM pointers")
            assertEquals(1, controller.closeCalls.get(), "Wv2Browser.park() must close controller")
            assertEquals(1, controller.releaseCalls.get())
            assertEquals(1, core.releaseCalls.get())
            assertEquals(1, core2.releaseCalls.get())
        } finally {
            WebView2Runtime.forgetHost(hostHwnd)
            WebView2Runtime.unregister(engine)
            WebView2Runtime.release(engine)
        }
    }

    @Test
    fun destroyedOrReattachedOrReplacedHostSkipsParking() = withHooks {
        val posted = ArrayDeque<() -> Unit>()
        var onStaThread = false
        val setParentCalls = AtomicInteger()
        val moveWindowCalls = AtomicInteger()
        val parkingHwnd = fakeHwnd(0x1200)
        val hostHwnd1 = fakeHwnd(0x2200)
        val hostHwnd2 = fakeHwnd(0x2201)
        val newScreenParent = fakeHwnd(0x3200)

        WebView2Runtime.postForTest = { posted.addLast(it) }
        WebView2Runtime.isWebViewThreadForTest = { onStaThread }
        WebView2Runtime.parkingForTest = parkingHwnd
        WebView2Runtime.isWindowForTest = { true }
        WebView2Runtime.setParentForTest = { _, _ -> setParentCalls.incrementAndGet(); true }
        WebView2Runtime.moveWindowForTest = { _, _, _, _, _, _ -> moveWindowCalls.incrementAndGet() }

        // 1) Destroyed before removeNotify(): posts nothing and never parks
        val destroyedEngine = newEngine()
        try {
            destroyedEngine.setHostForTest(hostHwnd1)
            val canvas = assertNotNull(destroyedEngine.uiComponent())
            destroyedEngine.destroy()
            posted.clear() // discard close() task

            canvas.removeNotify()
            assertTrue(posted.isEmpty(), "Destroyed engine must not post a park task from removeNotify")
            assertEquals(0, setParentCalls.get())
        } finally {
            WebView2Runtime.unregister(destroyedEngine)
            WebView2Runtime.release(destroyedEngine)
        }

        // 2) Destroyed after removeNotify() queued task but before STA runs
        val destroyedAfterRemove = newEngine()
        try {
            destroyedAfterRemove.setHostForTest(hostHwnd1)
            val canvas = assertNotNull(destroyedAfterRemove.uiComponent())
            canvas.removeNotify()
            assertEquals(1, posted.size)
            val detachTask = posted.removeFirst()

            destroyedAfterRemove.destroy()
            posted.clear()

            onStaThread = true
            detachTask.invoke()
            onStaThread = false
            assertEquals(0, setParentCalls.get(), "Detach task must skip parking after destroy()")
            assertEquals(0, moveWindowCalls.get())
        } finally {
            WebView2Runtime.unregister(destroyedAfterRemove)
            WebView2Runtime.release(destroyedAfterRemove)
        }

        // 3) Re-attached (screenParent != null) before STA runs
        val reattachedEngine = newEngine()
        try {
            reattachedEngine.setHostForTest(hostHwnd1)
            val canvas = assertNotNull(reattachedEngine.uiComponent())
            canvas.removeNotify()
            assertEquals(1, posted.size)

            reattachedEngine.setScreenParentForTest(newScreenParent)
            onStaThread = true
            while (posted.isNotEmpty()) posted.removeFirst().invoke()
            onStaThread = false
            assertEquals(0, setParentCalls.get(), "Re-attached view must skip parking")
            assertEquals(0, moveWindowCalls.get())
        } finally {
            WebView2Runtime.unregister(reattachedEngine)
            WebView2Runtime.release(reattachedEngine)
        }

        // 4) Host changed before STA runs
        val replacedHostEngine = newEngine()
        try {
            replacedHostEngine.setHostForTest(hostHwnd1)
            val canvas = assertNotNull(replacedHostEngine.uiComponent())
            canvas.removeNotify()
            assertEquals(1, posted.size)

            replacedHostEngine.setHostForTest(hostHwnd2)
            onStaThread = true
            while (posted.isNotEmpty()) posted.removeFirst().invoke()
            onStaThread = false
            assertEquals(0, setParentCalls.get(), "Detach task must skip parking when host changed")
            assertEquals(0, moveWindowCalls.get())
        } finally {
            WebView2Runtime.unregister(replacedHostEngine)
            WebView2Runtime.release(replacedHostEngine)
        }
    }

    @Test
    fun runtimeParkRefusesOffThreadAndDestroyHostGuardsWithIsWindow() = withHooks {
        val setParentCalls = AtomicInteger()
        val destroyWindowCalls = AtomicInteger()
        val parkingHwnd = fakeHwnd(0x1300)
        val liveHwnd = fakeHwnd(0x2300)
        val deadHwnd = fakeHwnd(0x2301)

        var onStaThread = false
        WebView2Runtime.isWebViewThreadForTest = { onStaThread }
        WebView2Runtime.parkingForTest = parkingHwnd
        WebView2Runtime.isWindowForTest = { it == liveHwnd }
        WebView2Runtime.setParentForTest = { _, _ -> setParentCalls.incrementAndGet(); true }
        WebView2Runtime.destroyWindowForTest = { destroyWindowCalls.incrementAndGet() }

        val engine = newEngine()
        try {
            // Off STA thread: park must refuse without calling SetParent
            assertFalse(WebView2Runtime.park(liveHwnd))
            assertEquals(0, setParentCalls.get())

            // On STA thread, dead HWND: park returns false without calling SetParent
            onStaThread = true
            assertFalse(WebView2Runtime.park(deadHwnd))
            assertEquals(0, setParentCalls.get())

            // On STA thread, live HWND: park succeeds
            assertTrue(WebView2Runtime.park(liveHwnd))
            assertEquals(1, setParentCalls.get())

            // destroyHost removes dead HWND from hosts map without calling DestroyWindow
            WebView2Runtime.registerHostForTest(deadHwnd, engine)
            assertTrue(WebView2Runtime.hasHostForTest(deadHwnd))
            WebView2Runtime.destroyHost(deadHwnd)
            assertFalse(WebView2Runtime.hasHostForTest(deadHwnd))
            assertEquals(0, destroyWindowCalls.get())

            // destroyHost removes live HWND and calls DestroyWindow
            WebView2Runtime.registerHostForTest(liveHwnd, engine)
            assertTrue(WebView2Runtime.hasHostForTest(liveHwnd))
            WebView2Runtime.destroyHost(liveHwnd)
            assertFalse(WebView2Runtime.hasHostForTest(liveHwnd))
            assertEquals(1, destroyWindowCalls.get())
        } finally {
            WebView2Runtime.forgetHost(liveHwnd)
            WebView2Runtime.forgetHost(deadHwnd)
            WebView2Runtime.unregister(engine)
            WebView2Runtime.release(engine)
        }
    }

    @Test
    fun bridgeCallReturns503JsonErrorAndReleasesDeferralOnRejection() = withHooks {
        val engine = newEngine()
        try {
            data class CapturedResponse(
                val status: Int,
                val reason: String,
                val headers: List<Pair<String, String>>,
                val body: ByteArray?,
            )
            val captured = mutableListOf<CapturedResponse>()
            engine.respondForTest = { _, status, reason, headers, body ->
                captured.add(CapturedResponse(status, reason, headers, body))
            }

            val completeCalls = AtomicInteger()
            val fakeDeferral = FakeComObject(slotCount = 4)
            fakeDeferral.setSlot(3, object : RefFn {
                override fun invoke(self: Pointer?): Int {
                    completeCalls.incrementAndGet()
                    return Com.S_OK
                }
            })
            val fakeArgs = FakeComObject(slotCount = 8)
            fakeArgs.setSlot(6, object : GetPtrFn {
                override fun invoke(self: Pointer?, out: Pointer?): Int {
                    out?.setPointer(0, fakeDeferral.pointer)
                    return Com.S_OK
                }
            })
            val fakeRequest = FakeComObject(slotCount = 8)
            fakeRequest.setSlot(7, object : GetPtrFn {
                override fun invoke(self: Pointer?, out: Pointer?): Int {
                    out?.setPointer(0, Pointer.NULL)
                    return Com.S_OK
                }
            })

            engine.bridgeCall(
                a = fakeArgs.pointer,
                request = fakeRequest.pointer,
                url = "${JsBridge.ORIGIN}/w1/Bridge/ping",
                executor = Executor { throw RejectedExecutionException("JavaBridge saturated") },
            )

            assertEquals(1, captured.size, "Rejected bridge call must respond with HTTP 503")
            val resp = captured.single()
            assertEquals(503, resp.status)
            assertEquals("Service Unavailable", resp.reason)
            val headersMap = resp.headers.toMap()
            assertEquals("application/json; charset=utf-8", headersMap["Content-Type"])
            assertEquals("*", headersMap["Access-Control-Allow-Origin"])
            val bodyJson = JSONObject(String(assertNotNull(resp.body), Charsets.UTF_8))
            assertEquals("JavaBridge executor saturated", bodyJson.getString("e"))

            assertEquals(1, completeCalls.get(), "Deferral must be completed on rejection")
            assertEquals(1, fakeDeferral.releaseCalls.get(), "Deferral must be released on rejection")
            assertEquals(1, fakeArgs.addRefCalls.get(), "Event args must be AddRef'd before dispatch")
            assertEquals(1, fakeArgs.releaseCalls.get(), "Event args must be released on rejection")
        } finally {
            WebView2Runtime.unregister(engine)
            WebView2Runtime.release(engine)
        }
    }

    @Test
    fun bridgeCallReleasesComRefsEvenWhenRespondThrows() = withHooks {
        val posted = ArrayDeque<() -> Unit>()
        WebView2Runtime.postForTest = { posted.addLast(it) }

        val engine = newEngine()
        try {
            engine.respondForTest = { _, _, _, _, _ ->
                throw IllegalStateException("WebView2 closing")
            }

            fun newBridgeComObjects(): Triple<FakeComObject, FakeComObject, AtomicInteger> {
                val completeCalls = AtomicInteger()
                val deferral = FakeComObject(slotCount = 4)
                deferral.setSlot(3, object : RefFn {
                    override fun invoke(self: Pointer?): Int {
                        completeCalls.incrementAndGet()
                        return Com.S_OK
                    }
                })
                val args = FakeComObject(slotCount = 8)
                args.setSlot(6, object : GetPtrFn {
                    override fun invoke(self: Pointer?, out: Pointer?): Int {
                        out?.setPointer(0, deferral.pointer)
                        return Com.S_OK
                    }
                })
                return Triple(args, deferral, completeCalls)
            }

            val fakeRequest = FakeComObject(slotCount = 8)
            fakeRequest.setSlot(7, object : GetPtrFn {
                override fun invoke(self: Pointer?, out: Pointer?): Int {
                    out?.setPointer(0, Pointer.NULL)
                    return Com.S_OK
                }
            })

            // 1) Rejection path throws during respond()
            val (rejectArgs, rejectDeferral, rejectComplete) = newBridgeComObjects()
            assertFailsWith<IllegalStateException> {
                engine.bridgeCall(
                    a = rejectArgs.pointer,
                    request = fakeRequest.pointer,
                    url = "${JsBridge.ORIGIN}/w1/Bridge/ping",
                    executor = Executor { throw RejectedExecutionException("saturated") },
                )
            }
            assertEquals(1, rejectComplete.get(), "Deferral must complete in finally on rejection respond failure")
            assertEquals(1, rejectDeferral.releaseCalls.get(), "Deferral must release in finally on rejection respond failure")
            assertEquals(1, rejectArgs.releaseCalls.get(), "Event args must release in finally on rejection respond failure")

            // 2) Normal completion path throws during respond() inside rt.post
            val (okArgs, okDeferral, okComplete) = newBridgeComObjects()
            engine.bridgeCall(
                a = okArgs.pointer,
                request = fakeRequest.pointer,
                url = "${JsBridge.ORIGIN}/w1/Bridge/ping",
                executor = Executor { it.run() },
            )
            assertEquals(1, posted.size)
            assertFailsWith<IllegalStateException> {
                posted.removeFirst().invoke()
            }
            assertEquals(1, okComplete.get(), "Deferral must complete in finally when rt.post respond throws")
            assertEquals(1, okDeferral.releaseCalls.get(), "Deferral must release in finally when rt.post respond throws")
            assertEquals(1, okArgs.releaseCalls.get(), "Event args must release in finally when rt.post respond throws")
        } finally {
            WebView2Runtime.unregister(engine)
            WebView2Runtime.release(engine)
        }
    }
}
