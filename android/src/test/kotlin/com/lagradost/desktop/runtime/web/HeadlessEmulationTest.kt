package com.lagradost.desktop.runtime.web

import android.content.ContextWrapper
import android.webkit.WebView
import android.webkit.WebView2Engine
import com.lagradost.desktop.runtime.web.wv2.Com
import com.lagradost.desktop.runtime.web.wv2.WebView2Runtime
import com.lagradost.desktop.runtime.web.wv2.Wv2Browser
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HeadlessEmulationTest {

    private interface RefFn : Callback {
        fun invoke(self: Pointer?): Int
    }

    private interface QueryFn : Callback {
        fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int
    }

    private interface GetPtrFn : Callback {
        fun invoke(self: Pointer?, out: Pointer?): Int
    }

    private interface PutBoolFn : Callback {
        fun invoke(self: Pointer?, value: Int): Int
    }

    private interface PutWStringFn : Callback {
        fun invoke(self: Pointer?, value: WString?): Int
    }

    private interface DevToolsFn : Callback {
        fun invoke(self: Pointer?, method: WString?, params: WString?, handler: Pointer?): Int
    }

    private interface AddFilterFn : Callback {
        fun invoke(self: Pointer?, uri: WString?, ctx: Int): Int
    }

    private interface AddHandlerFn : Callback {
        fun invoke(self: Pointer?, handler: Pointer?, tokenOut: Pointer?): Int
    }

    /** Minimal in-memory COM object backed by JNA Memory + CallbackReference for WebView2 unit tests. */
    private class FakeComObject(slotCount: Int = 64) {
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
                override fun invoke(self: Pointer?): Int = refs.incrementAndGet()
            })
            setSlot(2, object : RefFn {
                override fun invoke(self: Pointer?): Int = refs.decrementAndGet()
            })
            obj.setPointer(0, vtable)
        }

        fun setSlot(index: Int, callback: Callback) {
            keepAlive.add(callback)
            vtable.setPointer(index.toLong() * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(callback))
        }
    }

    private class FakeWebView2Core {
        val putUserAgents = mutableListOf<String>()
        val devToolsCalls = mutableListOf<Pair<String, String>>()

        private val settings2 = FakeComObject(slotCount = 24).apply {
            setSlot(22, object : PutWStringFn {
                override fun invoke(self: Pointer?, value: WString?): Int {
                    putUserAgents.add(value?.toString().orEmpty())
                    return Com.S_OK
                }
            })
        }

        private val settings = FakeComObject(slotCount = 24).apply {
            setSlot(0, object : QueryFn {
                override fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int {
                    if (riid != null && ppv != null) {
                        val queried = com.sun.jna.platform.win32.Guid.GUID(riid).apply { read() }
                        if (queried.toGuidString().equals(Wv2Browser.IID_SETTINGS2.toGuidString(), ignoreCase = true)) {
                            Com.addRef(settings2.pointer)
                            ppv.setPointer(0, settings2.pointer)
                            return Com.S_OK
                        }
                    }
                    return Com.E_NOINTERFACE
                }
            })
            setSlot(8, object : PutBoolFn {
                override fun invoke(self: Pointer?, value: Int): Int = Com.S_OK
            })
        }

        val core = FakeComObject(slotCount = 64).apply {
            setSlot(3, object : GetPtrFn {
                override fun invoke(self: Pointer?, out: Pointer?): Int {
                    Com.addRef(settings.pointer)
                    out?.setPointer(0, settings.pointer)
                    return Com.S_OK
                }
            })
            setSlot(36, object : DevToolsFn {
                override fun invoke(self: Pointer?, method: WString?, params: WString?, handler: Pointer?): Int {
                    devToolsCalls.add(method?.toString().orEmpty() to params?.toString().orEmpty())
                    return Com.S_OK
                }
            })
            setSlot(57, object : AddFilterFn {
                override fun invoke(self: Pointer?, uri: WString?, ctx: Int): Int = Com.S_OK
            })
            for (eventSlot in listOf(11, 15, 21, 44, 55)) {
                setSlot(eventSlot, object : AddHandlerFn {
                    override fun invoke(self: Pointer?, handler: Pointer?, tokenOut: Pointer?): Int {
                        tokenOut?.setLong(0, 1L)
                        return Com.S_OK
                    }
                })
            }
        }
    }

    @Test
    fun jcefHeadlessAppliesUserAgentOverrideWhenUserAgentIsNull() {
        val linuxDefault = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
        val calls = mutableListOf<Pair<String, JSONObject>>()

        JcefHeadless.applyInitialEmulation(userAgent = null, defaultUserAgent = linuxDefault) { method, params ->
            calls.add(method to params)
        }

        assertEquals(2, calls.size)
        val (metricsMethod, metricsParams) = calls[0]
        assertEquals("Emulation.setDeviceMetricsOverride", metricsMethod)
        assertFalse(metricsParams.getBoolean("mobile"))

        val (uaMethod, uaParams) = calls[1]
        assertEquals("Emulation.setUserAgentOverride", uaMethod)
        assertEquals(linuxDefault, uaParams.getString("userAgent"))
        assertEquals("Linux x86_64", uaParams.getString("platform"))
        assertEquals("Linux", uaParams.getJSONObject("userAgentMetadata").getString("platform"))
        assertFalse(uaParams.getJSONObject("userAgentMetadata").getBoolean("mobile"))
    }

    @Test
    fun jcefHeadlessSetsMobileMetricsForMobileUserAgent() {
        val mobileUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.100 Mobile Safari/537.36"
        val calls = mutableListOf<Pair<String, JSONObject>>()

        JcefHeadless.applyInitialEmulation(userAgent = mobileUa) { method, params ->
            calls.add(method to params)
        }

        assertEquals(2, calls.size)
        val (metricsMethod, metricsParams) = calls[0]
        assertEquals("Emulation.setDeviceMetricsOverride", metricsMethod)
        assertTrue(metricsParams.getBoolean("mobile"))

        val (uaMethod, uaParams) = calls[1]
        assertEquals("Emulation.setUserAgentOverride", uaMethod)
        assertEquals(mobileUa, uaParams.getString("userAgent"))
        assertTrue(uaParams.getJSONObject("userAgentMetadata").getBoolean("mobile"))
        assertEquals("Android", uaParams.getJSONObject("userAgentMetadata").getString("platform"))
    }

    @Test
    fun wv2HeadlessSetupDispatchesUserAgentOverrideAndMobileMetricsForCustomMobileUa() {
        val mobileUa = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
        val headless = Wv2Headless(
            userAgent = mobileUa,
            onRequest = { HeadlessBrowser.Decision.CONTINUE },
            onPageFinished = null,
        )
        val fake = FakeWebView2Core()
        try {
            val setupMethod = Wv2Headless::class.java.getDeclaredMethod("setup", Pointer::class.java)
            setupMethod.isAccessible = true
            setupMethod.invoke(headless, fake.core.pointer)

            assertEquals(listOf(mobileUa), fake.putUserAgents)
            val uaOverride = fake.devToolsCalls.firstOrNull { it.first == "Emulation.setUserAgentOverride" }
            assertTrue(uaOverride != null, "Expected Emulation.setUserAgentOverride call")
            val uaJson = JSONObject(uaOverride.second)
            assertEquals(mobileUa, uaJson.getString("userAgent"))
            assertEquals("Android", uaJson.getJSONObject("userAgentMetadata").getString("platform"))
            assertTrue(uaJson.getJSONObject("userAgentMetadata").getBoolean("mobile"))

            val metricsCall = fake.devToolsCalls.firstOrNull { it.first == "Emulation.setDeviceMetricsOverride" }
            assertTrue(metricsCall != null, "Expected Emulation.setDeviceMetricsOverride call for mobile UA")
            assertTrue(JSONObject(metricsCall.second).getBoolean("mobile"))

            // Reverting to a desktop UA clears mobile device metrics override
            val desktopUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
            headless.applyUserAgentNow(fake.core.pointer, desktopUa)
            assertTrue(fake.devToolsCalls.any { it.first == "Emulation.clearDeviceMetricsOverride" })
        } finally {
            WebView2Runtime.unregister(headless)
        }
    }

    @Test
    fun webView2EngineSynchronizesUserAgentOverrideAndMobileMetricsOnPostInitUpdates() {
        val webView = WebView(ContextWrapper(null))
        val engine = WebView2Engine(webView)
        val fake = FakeWebView2Core()
        try {
            val mobileUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.100 Mobile Safari/537.36"
            val desktopUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"

            engine.applyUserAgentNow(fake.core.pointer, mobileUa)
            assertEquals(listOf(mobileUa), fake.putUserAgents)
            assertEquals(2, fake.devToolsCalls.size)
            assertEquals("Emulation.setUserAgentOverride", fake.devToolsCalls[0].first)
            val mobileUaJson = JSONObject(fake.devToolsCalls[0].second)
            assertEquals(mobileUa, mobileUaJson.getString("userAgent"))
            assertTrue(mobileUaJson.getJSONObject("userAgentMetadata").getBoolean("mobile"))
            assertEquals("Emulation.setDeviceMetricsOverride", fake.devToolsCalls[1].first)
            assertTrue(JSONObject(fake.devToolsCalls[1].second).getBoolean("mobile"))

            // Switch back to desktop UA after init -> must clear mobile device metrics
            engine.applyUserAgentNow(fake.core.pointer, desktopUa)
            assertEquals(listOf(mobileUa, desktopUa), fake.putUserAgents)
            assertEquals(4, fake.devToolsCalls.size)
            assertEquals("Emulation.setUserAgentOverride", fake.devToolsCalls[2].first)
            val desktopUaJson = JSONObject(fake.devToolsCalls[2].second)
            assertEquals(desktopUa, desktopUaJson.getString("userAgent"))
            assertFalse(desktopUaJson.getJSONObject("userAgentMetadata").getBoolean("mobile"))
            assertEquals("Emulation.clearDeviceMetricsOverride", fake.devToolsCalls[3].first)

            // Applying desktop UA again should not emit redundant clearDeviceMetricsOverride
            engine.applyUserAgentNow(fake.core.pointer, desktopUa)
            assertEquals(5, fake.devToolsCalls.size)
            assertEquals("Emulation.setUserAgentOverride", fake.devToolsCalls[4].first)
        } finally {
            WebView2Runtime.unregister(engine)
        }
    }
}
