package com.lagradost.desktop.isolate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.widget.FrameLayout
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExtensionWorkerActivityAttachmentTest {
    @Test
    fun workerBootstrapAttachesActivityContentViewAndReplaysLifecycleCallbacks() {
        val prevDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        val tempDir = Files.createTempDirectory("cs3d-worker-act-test").toFile()
        try {
            val act = DesktopBootstrap.initWorker(tempDir)
            DesktopBootstrap.onCreateWorker(act)

            val content = act.findViewById<FrameLayout>(android.R.id.content)
            assertNotNull(content, "Worker MainActivity must provide android.R.id.content FrameLayout")
            assertTrue(content.isAttachedToWindow(), "Worker android.R.id.content must be attached to window")
            assertNotNull(content.getWindowToken(), "Worker android.R.id.content must have a non-null windowToken")
            assertTrue(content.getWidth() > 0 && content.getHeight() > 0, "Worker android.R.id.content must be laid out")

            val app = AndroidRuntime.applicationContext as Application
            val resumedLatch = CountDownLatch(1)
            val resumedAct = AtomicReference<Activity?>()
            val callback = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityResumed(activity: Activity) {
                    resumedAct.set(activity)
                    resumedLatch.countDown()
                }
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            }
            app.registerActivityLifecycleCallbacks(callback)
            try {
                assertTrue(resumedLatch.await(5, TimeUnit.SECONDS), "Worker must replay onActivityResumed for late-registered callbacks")
                assertSame(act, resumedAct.get())
            } finally {
                app.unregisterActivityLifecycleCallbacks(callback)
            }
        } finally {
            if (prevDir != null) AndroidRuntime.init(prevDir)
            tempDir.deleteRecursively()
        }
    }
}
