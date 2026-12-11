package com.lagradost.desktop.runtime.web

import android.webkit.JsBridge
import org.cef.CefClient
import org.cef.browser.CefBrowserHeadlessOsr
import org.cef.handler.CefScreenInfo
import sun.misc.Unsafe
import java.awt.Point
import java.awt.Rectangle
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JcefParityTest {

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateWithoutConstructor(cls: Class<T>): T {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        val unsafe = f.get(null) as Unsafe
        return unsafe.allocateInstance(cls) as T
    }

    @Test fun headlessOsrBrowserConstructsWithoutAwtCanvasOrHeadlessException() {
        val stubClient = allocateWithoutConstructor(CefClient::class.java)
        val browser = CefBrowserHeadlessOsr(stubClient, "about:blank")

        assertNull(browser.uiComponent)
        assertSame(browser, browser.renderHandler)
        assertEquals(Rectangle(0, 0, 1280, 720), browser.getViewRect(browser))
        assertEquals(Point(42, 99), browser.getScreenPoint(browser, Point(42, 99)))

        val screenInfo = CefScreenInfo()
        assertTrue(browser.getScreenInfo(browser, screenInfo))
        assertEquals(1.0, screenInfo.device_scale_factor)
        assertEquals(1280, screenInfo.width)
        assertEquals(720, screenInfo.height)
        assertEquals(1280, screenInfo.available_width)
        assertEquals(720, screenInfo.available_height)
        assertFalse(browser.onCursorChange(browser, 0))
        assertFalse(browser.startDragging(browser, null, 0, 0, 0))
    }

    @Test fun userAgentMetadataMatchesDesktopWindowsLinuxMacOsAndMobileAndroid() {
        // Desktop Windows Chrome (reduced version expands to CHROME_VERSION)
        val winUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
        val winParams = JcefRuntime.userAgentOverrideParams(winUa)
        assertEquals(winUa, winParams.getString("userAgent"))
        val winMeta = winParams.getJSONObject("userAgentMetadata")
        assertEquals("Windows", winMeta.getString("platform"))
        assertEquals("10.0.0", winMeta.getString("platformVersion"))
        assertEquals("x86", winMeta.getString("architecture"))
        assertEquals("", winMeta.getString("model"))
        assertFalse(winMeta.getBoolean("mobile"))
        val winBrands = (0 until winMeta.getJSONArray("brands").length()).map {
            val b = winMeta.getJSONArray("brands").getJSONObject(it)
            b.getString("brand") to b.getString("version")
        }.toMap()
        assertEquals("146", winBrands["Chromium"])
        assertEquals("146", winBrands["Google Chrome"])
        assertTrue(winBrands.containsKey("Not:A-Brand"))
        val winFull = (0 until winMeta.getJSONArray("fullVersionList").length()).map {
            val b = winMeta.getJSONArray("fullVersionList").getJSONObject(it)
            b.getString("brand") to b.getString("version")
        }.toMap()
        assertEquals(JcefRuntime.CHROME_VERSION, winFull["Google Chrome"])

        // Desktop Linux Chrome
        val linuxUa = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.6723.91 Safari/537.36"
        val linuxMeta = JcefRuntime.userAgentOverrideParams(linuxUa).getJSONObject("userAgentMetadata")
        assertEquals("Linux", linuxMeta.getString("platform"))
        assertEquals("x86", linuxMeta.getString("architecture"))
        assertFalse(linuxMeta.getBoolean("mobile"))
        assertEquals("130.0.6723.91", linuxMeta.getString("fullVersion"))

        // Desktop macOS Chrome
        val macUa = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5_0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val macMeta = JcefRuntime.userAgentOverrideParams(macUa).getJSONObject("userAgentMetadata")
        assertEquals("macOS", macMeta.getString("platform"))
        assertEquals("14.5.0", macMeta.getString("platformVersion"))
        assertFalse(macMeta.getBoolean("mobile"))

        // Mobile Android Chrome
        val androidUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.100 Mobile Safari/537.36"
        val androidMeta = JcefRuntime.userAgentOverrideParams(androidUa).getJSONObject("userAgentMetadata")
        assertEquals("Android", androidMeta.getString("platform"))
        assertEquals("14.0.0", androidMeta.getString("platformVersion"))
        assertEquals("", androidMeta.getString("architecture"))
        assertEquals("Pixel 8", androidMeta.getString("model"))
        assertTrue(androidMeta.getBoolean("mobile"))
        val androidBrands = (0 until androidMeta.getJSONArray("brands").length()).map {
            val b = androidMeta.getJSONArray("brands").getJSONObject(it)
            b.getString("brand") to b.getString("version")
        }.toMap()
        assertEquals("131", androidBrands["Chromium"])
        assertEquals("131", androidBrands["Google Chrome"])
    }

    @Test fun helperExecutableMatchesLinuxAndWindowsBinariesInsideInstallDirOnly() {
        val linuxDir = File("/tmp/cloudstream/jcef")
        assertTrue(JcefRuntime.isHelperExecutable("/tmp/cloudstream/jcef/jcef_helper", linuxDir))
        assertTrue(JcefRuntime.isHelperExecutable("/tmp/cloudstream/jcef/bin/lib/linux64/jcef_helper", linuxDir))
        assertTrue(JcefRuntime.isHelperExecutable("/tmp/cloudstream/jcef/jcef_helper.exe", linuxDir))
        assertFalse(JcefRuntime.isHelperExecutable("/usr/bin/jcef_helper", linuxDir))
        assertFalse(JcefRuntime.isHelperExecutable("/tmp/cloudstream/jcef-other/jcef_helper", linuxDir))
        assertFalse(JcefRuntime.isHelperExecutable("/tmp/cloudstream/jcef/other_helper", linuxDir))
        assertFalse(JcefRuntime.isHelperExecutable("/tmp/cloudstream/jcef/jcef_helper.sh", linuxDir))

        val winDir = File("/tmp/cloudstream/win-jcef")
        val winPrefix = winDir.absoluteFile.path.replace('/', '\\')
        assertTrue(JcefRuntime.isHelperExecutable("$winPrefix\\jcef_helper.exe", winDir))
        assertTrue(JcefRuntime.isHelperExecutable("$winPrefix\\JCEF_HELPER.EXE", winDir))
        assertFalse(JcefRuntime.isHelperExecutable("$winPrefix-backup\\jcef_helper.exe", winDir))
    }

    @Test fun bridgeOriginEqualsJsBridgeOrigin() {
        assertEquals(JsBridge.ORIGIN, JcefRuntime.BRIDGE_ORIGIN)
    }
}
