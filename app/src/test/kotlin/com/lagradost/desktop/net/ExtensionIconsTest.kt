package com.lagradost.desktop.net

import com.lagradost.cloudstream3.plugins.PluginData
import java.awt.EventQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The icon address of an extension: the favicon service is asked for the site's real icon, not a stretched 16 px one */
class ExtensionIconsTest {
    @AfterTest
    fun tearDown() {
        ExtensionIcons.resetForTest()
    }

    @Test
    fun googleFaviconBecomesTheRealIconOfTheSite() {
        assertEquals(
            "https://t3.gstatic.com/faviconV2?client=SOCIAL&type=FAVICON&fallback_opts=TYPE,SIZE,URL&url=https://nimegami.id&size=256",
            ExtensionIcons.sharper("https://www.google.com/s2/favicons?domain=nimegami.id&sz=%size%"),
        )
        assertEquals(
            "https://t3.gstatic.com/faviconV2?client=SOCIAL&type=FAVICON&fallback_opts=TYPE,SIZE,URL&url=https://example.org&size=256",
            ExtensionIcons.sharper("https://www.google.com/s2/favicons?sz=64&domain_url=https%3A%2F%2Fexample.org%2Fpath"),
        )
    }

    @Test
    fun otherAddressesOnlyGetTheirSizeFilledIn() {
        assertEquals("https://cdn.example.org/logo.png", ExtensionIcons.sharper("https://cdn.example.org/logo.png"))
        assertEquals("https://icons.example.org/x?s=128", ExtensionIcons.sharper("https://icons.example.org/x?s=%size%"))
    }

    @Test
    fun iconForFileSchedulesRefreshOffEdtAndPrunesUninstalledPlugins() {
        ExtensionIcons.resetForTest()
        val pluginPath = "ext/sample.cs3"
        val pluginUrl = "https://repo.example.invalid/sample.cs3"
        val iconUrl = "https://cdn.example.invalid/sample.png"
        ExtensionIcons.putIconForTest(pluginUrl, iconUrl)

        val calledOnEdt = AtomicBoolean(false)
        val refreshedOffEdt = CountDownLatch(1)
        val installed = AtomicReference(
            arrayOf(PluginData("SampleProvider", pluginUrl, true, pluginPath, 1)),
        )
        ExtensionIcons.pluginsOnlineProvider = {
            if (EventQueue.isDispatchThread()) {
                calledOnEdt.set(true)
            } else {
                refreshedOffEdt.countDown()
            }
            installed.get()
        }

        // First lookup during composition on EDT must not synchronously scan installed plugins on EDT
        var initialResult: String? = "sentinel"
        EventQueue.invokeAndWait {
            initialResult = ExtensionIcons.iconForFile(pluginPath)
        }
        assertNull(initialResult)
        assertFalse(calledOnEdt.get(), "iconForFile must never run PluginManager.getPluginsOnline() synchronously on EDT")
        assertTrue(refreshedOffEdt.await(3, TimeUnit.SECONDS), "Expected async off-EDT refresh to run")

        // Wait briefly for the IO refresh to finish populating fileToUrl and bump version on EDT
        var resolved: String? = null
        repeat(40) {
            EventQueue.invokeAndWait {
                resolved = ExtensionIcons.iconForFile(PluginLoadState.normalizePath(pluginPath))
            }
            if (resolved != null) return@repeat
            Thread.sleep(25)
        }
        assertEquals(iconUrl, resolved)

        // Uninstalling the plugin must prune the stale fileToUrl entry on refresh
        installed.set(emptyArray())
        assertTrue(ExtensionIcons.refreshInstalled())
        EventQueue.invokeAndWait {
            resolved = ExtensionIcons.iconForFile(pluginPath)
        }
        assertNull(resolved, "Uninstalled plugin must not retain stale icon mapping")
    }
}
