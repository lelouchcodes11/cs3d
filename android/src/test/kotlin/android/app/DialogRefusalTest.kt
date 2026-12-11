package android.app

import android.content.DialogInterface
import android.webkit.WebView
import androidx.preference.PreferenceManager
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.CloudflareGate
import java.awt.EventQueue
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DialogRefusalTest {
    private var prevAppContext: android.content.Context? = null
    private var prevApisOfLoader: (ClassLoader?) -> Set<String> = CloudflareGate.apisOfLoader
    private var prevActiveApis: () -> Set<String>? = CloudflareGate.activeApis
    private var prevActiveApisForWindows: () -> Set<String> = CloudflareGate.activeApisForWindows
    private var prevManagingExtensions: () -> Boolean = CloudflareGate.managingExtensions

    class FakePluginInvoker : Consumer<Dialog> {
        override fun accept(dialog: Dialog) {
            dialog.show()
        }
    }

    private class IsolatedPluginClassLoader(parent: ClassLoader) : ClassLoader(parent) {
        fun loadIsolated(clazz: Class<*>): Class<*> {
            val resource = clazz.name.replace('.', '/') + ".class"
            val bytes = parent.getResourceAsStream(resource)!!.readBytes()
            return defineClass(clazz.name, bytes, 0, bytes.size)
        }
    }

    @BeforeTest
    fun setUp() {
        val dir = Files.createTempDirectory("dialog-refusal-test").toFile()
        dir.deleteOnExit()
        AndroidRuntime.init(dir)
        prevAppContext = AndroidRuntime.applicationContext
        if (AndroidRuntime.applicationContext == null) {
            AndroidRuntime.applicationContext = ContextImpl.create()
        }

        prevApisOfLoader = CloudflareGate.apisOfLoader
        prevActiveApis = CloudflareGate.activeApis
        prevActiveApisForWindows = CloudflareGate.activeApisForWindows
        prevManagingExtensions = CloudflareGate.managingExtensions
        CloudflareGate.clearRetryCooldowns()
        setSolversOn(true)
    }

    @AfterTest
    fun tearDown() {
        setSolversOn(true)
        AndroidRuntime.applicationContext = prevAppContext
        CloudflareGate.apisOfLoader = prevApisOfLoader
        CloudflareGate.activeApis = prevActiveApis
        CloudflareGate.activeApisForWindows = prevActiveApisForWindows
        CloudflareGate.managingExtensions = prevManagingExtensions
        CloudflareGate.clearRetryCooldowns()
    }

    private fun setSolversOn(enabled: Boolean) {
        val ctx = AndroidRuntime.applicationContext ?: return
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().putBoolean(CloudflareGate.KEY, enabled).commit()
    }

    private fun newPluginInvoker(): Pair<ClassLoader, Consumer<Dialog>> {
        val loader = IsolatedPluginClassLoader(DialogRefusalTest::class.java.classLoader)
        val cls = loader.loadIsolated(FakePluginInvoker::class.java)
        @Suppress("UNCHECKED_CAST")
        val invoker = cls.getDeclaredConstructor().newInstance() as Consumer<Dialog>
        return loader to invoker
    }

    @Test
    fun refuseBrowserDialogUsesCallerOwnerBeforeIdlePopupAndNotifiesCancelAndDismiss() {
        val (pluginLoader, invoker) = newPluginInvoker()
        val observedLoaders = mutableListOf<ClassLoader?>()
        CloudflareGate.apisOfLoader = { loader ->
            observedLoaders.add(loader)
            if (loader === pluginLoader) setOf("RaghavAnime") else emptySet()
        }
        // Another extension is active, while managingExtensions is true so refuseIdlePopup would allow it.
        // Because refuseBrowserDialog runs first with mCaller (not Dialog::class.java), it must refuse this WebView dialog.
        CloudflareGate.activeApis = { setOf("OtherExtension") }
        CloudflareGate.activeApisForWindows = { setOf("OtherExtension") }
        CloudflareGate.managingExtensions = { true }

        val cancelCount = AtomicInteger(0)
        val dismissCount = AtomicInteger(0)
        var showing = true

        EventQueue.invokeAndWait {
            val context = ContextImpl.create()
            val dialog = Dialog(context)
            dialog.setContentView(WebView(context))
            dialog.setOnCancelListener(DialogInterface.OnCancelListener { cancelCount.incrementAndGet() })
            dialog.setOnDismissListener(DialogInterface.OnDismissListener { dismissCount.incrementAndGet() })

            invoker.accept(dialog)
            showing = dialog.isShowing()
        }

        assertFalse(showing, "Refused WebView dialog must not be showing")
        assertEquals(1, cancelCount.get(), "OnCancelListener must be invoked once on refuseBrowserDialog")
        assertEquals(1, dismissCount.get(), "OnDismissListener must be invoked once on refuseBrowserDialog")
        assertEquals(
            true,
            observedLoaders.any { it === pluginLoader },
            "CloudflareGate must receive the plugin caller class (mCaller) rather than android.app.Dialog",
        )
    }

    @Test
    fun refuseBrowserDialogWhenSolversOffNotifiesCancelAndDismiss() {
        setSolversOn(false)
        CloudflareGate.apisOfLoader = { emptySet() }

        val cancelCount = AtomicInteger(0)
        val dismissCount = AtomicInteger(0)
        var showing = true

        EventQueue.invokeAndWait {
            val context = ContextImpl.create()
            val dialog = Dialog(context)
            dialog.setContentView(WebView(context))
            dialog.setOnCancelListener(DialogInterface.OnCancelListener { cancelCount.incrementAndGet() })
            dialog.setOnDismissListener(DialogInterface.OnDismissListener { dismissCount.incrementAndGet() })

            dialog.show()
            showing = dialog.isShowing()
        }

        assertFalse(showing, "WebView dialog must not show when Cloudflare solvers are off")
        assertEquals(1, cancelCount.get(), "OnCancelListener must be invoked once when solvers are off")
        assertEquals(1, dismissCount.get(), "OnDismissListener must be invoked once when solvers are off")
    }

    @Test
    fun refuseIdlePopupNotifiesCancelAndDismiss() {
        val (pluginLoader, invoker) = newPluginInvoker()
        CloudflareGate.apisOfLoader = { loader ->
            if (loader === pluginLoader) setOf("RaghavAnimeKitsu") else emptySet()
        }
        CloudflareGate.activeApis = { setOf("OtherExtension") }
        CloudflareGate.activeApisForWindows = { setOf("OtherExtension") }
        CloudflareGate.managingExtensions = { false }

        val cancelCount = AtomicInteger(0)
        val dismissCount = AtomicInteger(0)
        var showing = true

        EventQueue.invokeAndWait {
            val context = ContextImpl.create()
            val dialog = Dialog(context)
            dialog.setOnCancelListener(DialogInterface.OnCancelListener { cancelCount.incrementAndGet() })
            dialog.setOnDismissListener(DialogInterface.OnDismissListener { dismissCount.incrementAndGet() })

            invoker.accept(dialog)
            showing = dialog.isShowing()
        }

        assertFalse(showing, "Refused idle popup dialog must not be showing")
        assertEquals(1, cancelCount.get(), "OnCancelListener must be invoked once on refuseIdlePopup")
        assertEquals(1, dismissCount.get(), "OnDismissListener must be invoked once on refuseIdlePopup")
    }
}
