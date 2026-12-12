package com.lagradost.desktop.net

import android.content.Context
import android.webkit.WebView
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.isolate.CheckDialog
import com.lagradost.desktop.isolate.RemoteBrowserHost
import java.awt.EventQueue
import java.io.File
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewTeardownOrderTest {
    private lateinit var root: File

    private class TrackingWebView(context: Context, private val events: MutableList<String>) : WebView(context) {
        override fun destroy() {
            events.add("destroy")
            super.destroy()
        }
    }

    @BeforeTest
    fun setUp() {
        root = File.createTempFile("wv-teardown", "").also { it.delete(); it.mkdirs() }
        DesktopBootstrap.init(root)
    }

    @AfterTest
    fun tearDown() {
        RemoteBrowserHost.closeFor("test-teardown-ext.cs3")
        EventQueue.invokeAndWait {}
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test
    fun checkWindowPageCloseDestroysWebViewBeforeDismissingCheckDialog() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        EventQueue.invokeAndWait {
            val view = TrackingWebView(DesktopBootstrap.activity, events)
            val page = CheckWindow.Page.forTest("example.com", view)
            assertTrue(page.show("TestExtension"), "CheckDialog should show for test page")
            val dialog = requireNotNull(page.dialog)
            assertTrue(dialog.isShowing())
            dialog.setOnDismissListener { events.add("dismiss") }

            page.close()

            assertNull(page.dialog)
            assertFalse(dialog.isShowing())
            assertEquals(listOf("destroy", "dismiss"), events, "CheckWindow.Page.close() must destroy WebView before dismissing CheckDialog")

            // Second close (e.g. supervise() finally) is idempotent and does not dismiss again
            page.close()
            assertEquals(listOf("destroy", "dismiss", "destroy"), events)
        }
    }

    @Test
    fun remoteBrowserHostCloseDestroysWebViewBeforeDismissingCheckDialog() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val extPath = "test-teardown-ext.cs3"
        lateinit var dialog: CheckDialog

        EventQueue.invokeAndWait {
            val view = TrackingWebView(DesktopBootstrap.activity, events)
            dialog = CheckDialog(
                DesktopBootstrap.activity,
                extension = "TestExtension",
                url = { "https://example.com" },
                ownWindow = true,
            )
            dialog.setContentView(view)
            dialog.setOnDismissListener { events.add("dismiss") }
            dialog.show()
            assertTrue(dialog.isShowing())
            RemoteBrowserHost.registerPageForTest("r999999", extPath, view, dialog)
        }

        RemoteBrowserHost.closeFor(extPath)
        // Wait for the main.post teardown task queued by RemoteBrowserHost.close() to execute
        EventQueue.invokeAndWait {}

        assertFalse(dialog.isShowing(), "CheckDialog should be dismissed after RemoteBrowserHost.close()")
        assertEquals(listOf("destroy", "dismiss"), events, "RemoteBrowserHost.close() must destroy WebView before dismissing CheckDialog")
    }
}
