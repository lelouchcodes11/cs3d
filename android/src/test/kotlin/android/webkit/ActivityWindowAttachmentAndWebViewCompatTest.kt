package android.webkit

import android.app.Activity
import android.app.Application
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivityWindowAttachmentAndWebViewCompatTest {
    private var prevFactory: RemoteBrowserFactory? = null

    @Before
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            val dir = Files.createTempDirectory("cs3d-android-wv-test").toFile()
            dir.deleteOnExit()
            AndroidRuntime.init(dir)
        }
        prevFactory = RemoteBrowsers.factory
    }

    @After
    fun tearDown() {
        RemoteBrowsers.factory = prevFactory
    }

    @Test
    fun attachedActivityContentHierarchySupportsWebViewAttachLayoutPostAndCompatApis() {
        val ops = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        RemoteBrowsers.factory = object : RemoteBrowserFactory {
            override fun create(id: String, view: WebView): RemoteBrowser = object : RemoteBrowser {
                override fun op(op: String, args: JSONObject) {
                    ops += op to args
                }

                override fun evaluate(script: String, callback: (String?) -> Unit) {
                    callback("\"ok\"")
                }
            }
        }

        val app = Application().apply { attach(ContextImpl.create()) }
        val activity = Activity().apply {
            attach(ContextImpl.create(), app)
            performStart()
        }

        val parent = activity.findViewById<FrameLayout>(android.R.id.content)
        assertNotNull(parent, "android.R.id.content must exist on Activity")
        assertTrue(parent.isAttachedToWindow(), "android.R.id.content must report attached to window")
        assertNotNull(parent.getWindowToken(), "attached android.R.id.content must have a non-null windowToken")
        assertTrue(parent.getWidth() > 0 && parent.getHeight() > 0, "attached decorView must have non-zero viewport")

        val webView = WebView(activity)
        val postedLatch = CountDownLatch(1)
        webView.post { postedLatch.countDown() }

        parent.addView(
            webView,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        assertTrue(webView.isAttachedToWindow(), "WebView added to android.R.id.content must attach immediately")
        assertNotNull(webView.getWindowToken(), "Attached WebView must expose non-null windowToken")
        assertEquals(parent.getWidth(), webView.getWidth(), "MATCH_PARENT WebView must inherit laid-out width")
        assertEquals(parent.getHeight(), webView.getHeight(), "MATCH_PARENT WebView must inherit laid-out height")
        assertTrue(postedLatch.await(5, TimeUnit.SECONDS), "Runnable posted to attached WebView must execute")

        assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO))

        WebViewCompat.setAudioMuted(webView, true)
        assertTrue(WebViewCompat.isAudioMuted(webView))
        WebViewCompat.setAudioMuted(webView, false)
        assertFalse(WebViewCompat.isAudioMuted(webView))

        val handle = WebViewCompat.addDocumentStartJavaScript(webView, "window.__probe = 1;", setOf("*"))
        val addOp = ops.lastOrNull { it.first == "addDocScript" }
        assertNotNull(addOp, "addDocumentStartJavaScript must forward addDocScript over RemoteBrowser")
        assertEquals("window.__probe = 1;", addOp.second.getString("script"))

        handle.remove()
        val removeOp = ops.lastOrNull { it.first == "removeDocScript" }
        assertNotNull(removeOp, "ScriptHandler.remove() must forward removeDocScript")
        assertEquals(addOp.second.getString("key"), removeOp.second.getString("key"))

        parent.removeView(webView)
        assertFalse(webView.isAttachedToWindow(), "Removing WebView must detach it")
        assertNull(webView.getWindowToken(), "Detached WebView must have null windowToken")

        activity.performDestroy()
        assertFalse(parent.isAttachedToWindow(), "performDestroy must detach decorView")
        assertNull(parent.getWindowToken(), "Destroyed Activity decorView must have null windowToken")
    }

    @Test
    fun wrapDocumentStartScriptRespectsWildcardAndScopedOriginRules() {
        val raw = "window.__test = true;"
        assertEquals(raw, WebViewBackend.wrapDocumentStartScript(raw, setOf("*")))
        val scoped = WebViewBackend.wrapDocumentStartScript(raw, setOf("https://*.example.com"))
        assertTrue(scoped.contains("https://*.example.com"))
        assertTrue(scoped.contains(raw))
    }
}
