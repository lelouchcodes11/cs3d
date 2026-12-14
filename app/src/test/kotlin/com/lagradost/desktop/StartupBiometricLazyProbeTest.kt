package com.lagradost.desktop

import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.SettingsAccountScreen
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class StartupBiometricLazyProbeTest {

    @AfterTest
    fun tearDown() {
        DesktopBootstrap.windowsHelloWarmupRunnerForTest = null
        TrustStore.awaitTrustManager()
    }

    @Test
    fun initApplicationDoesNotWarmWindowsHelloWhenAppLockDisabled() {
        val tempDir = Files.createTempDirectory("cs3d-biometric-lazy").toFile()
        val warmupCalls = AtomicInteger(0)
        DesktopBootstrap.windowsHelloWarmupRunnerForTest = { warmupCalls.incrementAndGet() }

        DesktopBootstrap.initApplication(tempDir)
        val ctx = AndroidRuntime.context
        PreferenceManager.getDefaultSharedPreferences(ctx)
            .edit()
            .putBoolean(ctx.getString(R.string.biometric_key), false)
            .commit()

        // Explicit check with biometric_key = false
        assertFalse(DesktopBootstrap.maybeWarmWindowsHello(ctx), "Windows Hello warmup must not schedule when biometric_key is false")
        assertEquals(0, warmupCalls.get(), "WindowsHello.isAvailable must not be invoked when app lock is disabled")
    }

    @Test
    fun maybeWarmWindowsHelloRunsOnlyWhenAppLockEnabled() {
        val tempDir = Files.createTempDirectory("cs3d-biometric-enabled").toFile()
        DesktopBootstrap.initApplication(tempDir)
        val ctx = AndroidRuntime.context
        val latch = CountDownLatch(1)
        val warmupCalls = AtomicInteger(0)
        DesktopBootstrap.windowsHelloWarmupRunnerForTest = {
            warmupCalls.incrementAndGet()
            latch.countDown()
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val key = ctx.getString(R.string.biometric_key)
        try {
            prefs.edit().putBoolean(key, true).commit()
            assertTrue(DesktopBootstrap.maybeWarmWindowsHello(ctx), "Windows Hello warmup should schedule when biometric_key is true")
            assertTrue(latch.await(3, TimeUnit.SECONDS), "Background Windows Hello warmup should run")
            assertEquals(1, warmupCalls.get())
        } finally {
            prefs.edit().putBoolean(key, false).commit()
        }
    }

    @Test
    fun settingsAccountScreenResolvesDeviceSecurityOffCallingThread() {
        val tempDir = Files.createTempDirectory("cs3d-settings-security").toFile()
        DesktopBootstrap.initApplication(tempDir)
        val callerThread = Thread.currentThread().name
        val workerThread = AtomicReference<String?>(null)

        val available = runBlocking {
            SettingsAccountScreen.resolveHasDeviceSecurity(
                context = AndroidRuntime.context,
                checker = {
                    workerThread.set(Thread.currentThread().name)
                    true
                },
            )
        }

        assertTrue(available)
        assertNotEquals(callerThread, workerThread.get(), "deviceHasPasswordPinLock must run off the calling/UI thread")

        val fallbackOnError = runBlocking {
            SettingsAccountScreen.resolveHasDeviceSecurity(
                context = AndroidRuntime.context,
                checker = { error("preview environment") },
            )
        }
        assertFalse(fallbackOnError)
    }
}
