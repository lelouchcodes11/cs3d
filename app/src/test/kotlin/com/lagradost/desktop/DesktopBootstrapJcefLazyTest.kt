package com.lagradost.desktop

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopBootstrapJcefLazyTest {

    @Test
    fun jcefStartsLazilyByDefaultAndOnlyEarlyWhenExplicitlyRequested() {
        // Default headless Linux run: JCEF must NOT start eagerly
        assertFalse(DesktopBootstrap.shouldStartJcefEarly(isWorker = false, usesWebView2 = false, earlyProperty = null))
        assertFalse(DesktopBootstrap.shouldStartJcefEarly(isWorker = false, usesWebView2 = false, earlyProperty = "false"))

        // Opt-in via -Dcloudstream.jcefearly=true on JCEF host
        assertTrue(DesktopBootstrap.shouldStartJcefEarly(isWorker = false, usesWebView2 = false, earlyProperty = "true"))

        // Never starts early in sandbox worker or on WebView2 hosts
        assertFalse(DesktopBootstrap.shouldStartJcefEarly(isWorker = true, usesWebView2 = false, earlyProperty = "true"))
        assertFalse(DesktopBootstrap.shouldStartJcefEarly(isWorker = false, usesWebView2 = true, earlyProperty = "true"))
    }
}
