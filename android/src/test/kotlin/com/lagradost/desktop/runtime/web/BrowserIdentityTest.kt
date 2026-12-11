package com.lagradost.desktop.runtime.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserIdentityTest {

    private fun brandMap(params: org.json.JSONObject, key: String): Map<String, String> {
        val arr = params.getJSONObject("userAgentMetadata").getJSONArray(key)
        return (0 until arr.length()).associate { i ->
            val obj = arr.getJSONObject(i)
            obj.getString("brand") to obj.getString("version")
        }
    }

    @Test
    fun userAgentOverrideParamsCoversWindowsLinuxMacOsAndroidAndEdge() {
        // Windows Chrome
        val winUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
        val win = BrowserIdentity.userAgentOverrideParams(winUa)
        assertEquals(winUa, win.getString("userAgent"))
        assertEquals("Win32", win.getString("platform"))
        val winMeta = win.getJSONObject("userAgentMetadata")
        assertEquals("Windows", winMeta.getString("platform"))
        assertEquals("10.0.0", winMeta.getString("platformVersion"))
        assertEquals("x86", winMeta.getString("architecture"))
        assertEquals("", winMeta.getString("model"))
        assertFalse(winMeta.getBoolean("mobile"))
        assertEquals("146", brandMap(win, "brands")["Google Chrome"])
        assertEquals(JcefRuntime.CHROME_VERSION, brandMap(win, "fullVersionList")["Google Chrome"])

        // Linux Chrome (x86_64)
        val linuxUa = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.6723.91 Safari/537.36"
        val linux = BrowserIdentity.userAgentOverrideParams(linuxUa)
        assertEquals("Linux x86_64", linux.getString("platform"))
        val linuxMeta = linux.getJSONObject("userAgentMetadata")
        assertEquals("Linux", linuxMeta.getString("platform"))
        assertEquals("x86", linuxMeta.getString("architecture"))
        assertFalse(linuxMeta.getBoolean("mobile"))
        assertEquals("130.0.6723.91", linuxMeta.getString("fullVersion"))

        // Linux Chrome (aarch64)
        val linuxArmUa = "Mozilla/5.0 (X11; Linux aarch64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        val linuxArm = BrowserIdentity.userAgentOverrideParams(linuxArmUa)
        assertEquals("Linux aarch64", linuxArm.getString("platform"))
        assertEquals("arm", linuxArm.getJSONObject("userAgentMetadata").getString("architecture"))

        // macOS Chrome
        val macUa = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5_0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val mac = BrowserIdentity.userAgentOverrideParams(macUa)
        assertEquals("MacIntel", mac.getString("platform"))
        val macMeta = mac.getJSONObject("userAgentMetadata")
        assertEquals("macOS", macMeta.getString("platform"))
        assertEquals("14.5.0", macMeta.getString("platformVersion"))
        assertFalse(macMeta.getBoolean("mobile"))

        // Android Mobile Chrome
        val androidUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.100 Mobile Safari/537.36"
        val android = BrowserIdentity.userAgentOverrideParams(androidUa)
        assertEquals("Linux armv81", android.getString("platform"))
        val androidMeta = android.getJSONObject("userAgentMetadata")
        assertEquals("Android", androidMeta.getString("platform"))
        assertEquals("14.0.0", androidMeta.getString("platformVersion"))
        assertEquals("", androidMeta.getString("architecture"))
        assertEquals("Pixel 8", androidMeta.getString("model"))
        assertTrue(androidMeta.getBoolean("mobile"))

        // Microsoft Edge on Windows
        val edgeUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.89 Safari/537.36 Edg/134.0.3124.72"
        val edge = BrowserIdentity.userAgentOverrideParams(edgeUa)
        assertEquals("Win32", edge.getString("platform"))
        val edgeBrands = brandMap(edge, "brands")
        val edgeFull = brandMap(edge, "fullVersionList")
        assertEquals("134", edgeBrands["Chromium"])
        assertEquals("134", edgeBrands["Microsoft Edge"])
        assertFalse(edgeBrands.containsKey("Google Chrome"))
        assertEquals("134.0.3124.72", edgeFull["Microsoft Edge"])
        assertEquals("134.0.6998.89", edgeFull["Chromium"])
    }

    @Test
    fun isMobileUserAgentDetectsMobileAndAndroidCaseInsensitively() {
        assertTrue(BrowserIdentity.isMobileUserAgent("Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 Mobile Safari/537.36"))
        assertTrue(BrowserIdentity.isMobileUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) mobile/15E148"))
        assertTrue(BrowserIdentity.isMobileUserAgent("Mozilla/5.0 (Linux; android 14; Pixel 8)"))
        assertFalse(BrowserIdentity.isMobileUserAgent("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/146.0.0.0 Safari/537.36"))
        assertFalse(BrowserIdentity.isMobileUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/146.0.0.0 Safari/537.36"))
    }

    @Test
    fun configuredUserAgentFollowsHostOperatingSystem() {
        val major = JcefRuntime.CHROME_VERSION.substringBefore('.')

        val linuxUa = JcefRuntime.configuredUserAgentFor("Linux")
        assertTrue(linuxUa.contains("X11; Linux x86_64"), "Expected Linux UA, got: $linuxUa")
        assertTrue(linuxUa.contains("Chrome/$major.0.0.0"))
        assertEquals("Linux", BrowserIdentity.userAgentOverrideParams(linuxUa).getJSONObject("userAgentMetadata").getString("platform"))
        assertEquals("Linux x86_64", BrowserIdentity.userAgentOverrideParams(linuxUa).getString("platform"))

        val winUa = JcefRuntime.configuredUserAgentFor("Windows 11")
        assertTrue(winUa.contains("Windows NT 10.0; Win64; x64"), "Expected Windows UA, got: $winUa")
        assertEquals("Windows", BrowserIdentity.userAgentOverrideParams(winUa).getJSONObject("userAgentMetadata").getString("platform"))

        val macUa = JcefRuntime.configuredUserAgentFor("Mac OS X")
        assertTrue(macUa.contains("Macintosh; Intel Mac OS X"), "Expected macOS UA, got: $macUa")
        assertEquals("macOS", BrowserIdentity.userAgentOverrideParams(macUa).getJSONObject("userAgentMetadata").getString("platform"))
    }
}
