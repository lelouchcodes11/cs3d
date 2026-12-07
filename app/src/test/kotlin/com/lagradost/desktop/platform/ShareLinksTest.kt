package com.lagradost.desktop.platform

import androidx.fragment.app.FragmentActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.base64Encode
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.NativeUi
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.ui.DropOpen
import java.awt.EventQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShareLinksTest {
    @Test
    fun windowsProtocolsRegistersCsshareScheme() {
        assertTrue(WindowsProtocols.SCHEMES.contains("csshare"), "WindowsProtocols.SCHEMES must register csshare")
    }

    @Test
    fun multiInstanceRecognizesCsshareAndCsredirectAsDeepLinks() {
        assertTrue(MultiInstance.isDeepLink(arrayOf("csshare:UHJpbWVWaWRlb00=?eyJpZCI6IjEyMyJ9")))
        assertTrue(MultiInstance.isDeepLink(arrayOf("CSSHARE:UHJpbWVWaWRlb00=?eyJpZCI6IjEyMyJ9")))
        assertTrue(
            MultiInstance.isDeepLink(
                arrayOf("https://recloudstream.github.io/csredirect?redirectto=csshare%3AUHJpbWVWaWRlb00%3D%3FeyJpZCI6IjEyMyJ9")
            )
        )
    }

    @Test
    fun dropOpenRecognizesCsredirectShareLinksAsAppLinks() {
        val url = "https://recloudstream.github.io/csredirect?redirectto=csshare%3AUHJpbWVWaWRlb00%3D%3FeyJpZCI6IjEyMyJ9"
        assertTrue(DropOpen.isAppLink(url), "csredirect URL must be recognized as an app link, not a video URL")
        assertTrue(DropOpen.isLink(url))
    }

    @Test
    fun buildsAndParsesAndroidRedirectShareLinks() {
        val apiName = "PrimeVideoM"
        val url = """{"id":"0FJTYK2JJYPK3ZA10FUL8HSSXI"}"""
        val redirectUrl = ShareLinks.buildRedirectUrl(apiName, url)
        assertTrue(redirectUrl.startsWith("https://recloudstream.github.io/csredirect?redirectto=csshare%3A"), redirectUrl)
        assertEquals(ShareLinks.Target(apiName, url), ShareLinks.parse(redirectUrl))
    }

    @Test
    fun parsesCsshareBrowserQuirksAndPreservesBase64Plus() {
        // String whose UTF-8 base64 contains '+' (0x3E -> '+' in base64: ">>?" encodes to "Pj4/")
        val apiName = "Test+Api"
        val url = "https://example.com/watch?v=>>>&a=1"
        val nameB64 = base64Encode(apiName.toByteArray(Charsets.UTF_8))
        val urlB64 = base64Encode(url.toByteArray(Charsets.UTF_8))

        // Standard csshare:
        assertEquals(ShareLinks.Target(apiName, url), ShareLinks.parse("csshare:$nameB64?$urlB64"))
        // Uppercase scheme + csshare:// + trailing slash appended by Chromium/Edge
        assertEquals(ShareLinks.Target(apiName, url), ShareLinks.parse("CSSHARE://$nameB64?$urlB64/"))
        // Percent-encoded '?' and '=' while keeping literal '+' in base64
        val pctEncoded = "csshare:${nameB64.replace("=", "%3D")}%3F${urlB64.replace("=", "%3D")}"
        assertEquals(ShareLinks.Target(apiName, url), ShareLinks.parse(pctEncoded))
        // Unpadded URL-safe base64
        val urlSafe = "csshare:${nameB64.trimEnd('=').replace('+', '-').replace('/', '_')}?${urlB64.trimEnd('=').replace('+', '-').replace('/', '_')}"
        assertEquals(ShareLinks.Target(apiName, url), ShareLinks.parse(urlSafe))

        // Malformed links return null safely
        assertNull(ShareLinks.parse("csshare:"))
        assertNull(ShareLinks.parse("csshare:onlyonepart"))
        assertNull(ShareLinks.parse("https://example.com/not-a-share-link"))
    }

    @Test
    fun fragmentActivityLoadResultOpensNativeDetailsWhenNativeUiIsActive() {
        val prevActive = NativeUi.active
        EventQueue.invokeAndWait {
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
        NativeUi.active = true
        try {
            val activity = FragmentActivity()
            activity.loadResult("""{"id":"123"}""", "PrimeVideoM", "")
            var top: Route? = null
            EventQueue.invokeAndWait { top = Navigator.stack.lastOrNull()?.route }
            assertEquals(Route.Details("""{"id":"123"}""", "PrimeVideoM", "", null, 0, 0), top)
        } finally {
            NativeUi.active = prevActive
            EventQueue.invokeAndWait {
                Navigator.stack.clear()
                Navigator.stack.add(Entry(Route.Home))
            }
        }
    }

    @Test
    fun mainActivityHandleAppIntentUrlOpensNativeDetailsForCsredirectAndCsshare() {
        val prevActive = NativeUi.active
        EventQueue.invokeAndWait {
            Navigator.stack.clear()
            Navigator.stack.add(Entry(Route.Home))
        }
        NativeUi.active = true
        try {
            val activity = FragmentActivity()
            val url = """{"id":"0FJTYK2JJYPK3ZA10FUL8HSSXI"}"""
            val redirectLink = ShareLinks.buildRedirectUrl("PrimeVideoM", url)
            assertTrue(MainActivity.handleAppIntentUrl(activity, redirectLink, false, null))
            var top: Route? = null
            EventQueue.invokeAndWait { top = Navigator.stack.lastOrNull()?.route }
            assertEquals(Route.Details(url, "PrimeVideoM", "", null, 0, 0), top)
        } finally {
            NativeUi.active = prevActive
            EventQueue.invokeAndWait {
                Navigator.stack.clear()
                Navigator.stack.add(Entry(Route.Home))
            }
        }
    }
}
