package com.lagradost.desktop

import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import dalvik.system.PathClassLoader
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.Provider
import java.security.Security
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DesktopBootstrapLazyBouncyCastleTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = File.createTempFile("bc-lazy-test", "").also {
            it.delete()
            it.mkdirs()
        }
    }

    @AfterTest
    fun tearDown() {
        PluginManager.pathClassLoaderFactory = { path, parent -> PathClassLoader(path, parent) }
        PluginManager.tryLoadPlugin = { file, data -> Isolation.tryLoad(file, data) }
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    private fun testDataDir(): File = if (AndroidRuntime.isInitialized) {
        AndroidRuntime.dataDir
    } else {
        File(tempDir, "data").also { it.mkdirs() }
    }

    private fun ensureRuntimeInitialized() {
        if (!AndroidRuntime.isInitialized || ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(testDataDir())
        }
    }

    private fun createCs3(name: String, manifestJson: String): File {
        val file = File(tempDir, name)
        ZipOutputStream(file.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return file
    }

    private fun assertAesPkcs7RoundTrip() {
        val key = SecretKeySpec(ByteArray(16) { (it + 1).toByte() }, "AES")
        val iv = IvParameterSpec(ByteArray(16) { (it + 17).toByte() })
        val plaintext = "CloudStream BouncyCastle PKCS7 round trip".toByteArray(Charsets.UTF_8)

        // AES/CBC/PKCS7Padding (default lookup)
        val cbcEnc = Cipher.getInstance("AES/CBC/PKCS7Padding").apply {
            init(Cipher.ENCRYPT_MODE, key, iv)
        }.doFinal(plaintext)
        val cbcDec = Cipher.getInstance("AES/CBC/PKCS7Padding").apply {
            init(Cipher.DECRYPT_MODE, key, iv)
        }.doFinal(cbcEnc)
        assertContentEquals(plaintext, cbcDec, "AES/CBC/PKCS7Padding round trip must match plaintext")

        // Explicit "BC" provider lookup
        val bcEnc = Cipher.getInstance("AES/CBC/PKCS7Padding", "BC").apply {
            init(Cipher.ENCRYPT_MODE, key, iv)
        }.doFinal(plaintext)
        val bcDec = Cipher.getInstance("AES/CBC/PKCS7Padding", "BC").apply {
            init(Cipher.DECRYPT_MODE, key, iv)
        }.doFinal(bcEnc)
        assertContentEquals(plaintext, bcDec, "Explicit BC provider round trip must match plaintext")

        // AES/ECB/PKCS7Padding
        val ecbEnc = Cipher.getInstance("AES/ECB/PKCS7Padding").apply {
            init(Cipher.ENCRYPT_MODE, key)
        }.doFinal(plaintext)
        val ecbDec = Cipher.getInstance("AES/ECB/PKCS7Padding").apply {
            init(Cipher.DECRYPT_MODE, key)
        }.doFinal(ecbEnc)
        assertContentEquals(plaintext, ecbDec, "AES/ECB/PKCS7Padding round trip must match plaintext")
    }

    @Test
    fun hostBootstrapDoesNotRegisterBouncyCastleWhenNoInProcessPluginsLoad() {
        val prevProp = System.getProperty("cloudstream.data")
        val prevDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        val isolatedDir = File(tempDir, "host-bootstrap-data").also { it.mkdirs() }
        System.setProperty("cloudstream.data", isolatedDir.absolutePath)
        try {
            Security.removeProvider("BC")
            assertNull(Security.getProvider("BC"))

            DesktopBootstrap.prepareWindowProviders()
            assertEquals("Conscrypt", Security.getProviders().first().name, "Conscrypt must be installed at position 1")
            assertNull(Security.getProvider("BC"), "prepareWindowProviders must not register BouncyCastle")

            DesktopBootstrap.init(isolatedDir)
            assertNull(Security.getProvider("BC"), "DesktopBootstrap.init must not register BouncyCastle eagerly")

            DesktopBootstrap.startEngine()
            assertTrue(DesktopBootstrap.engineReady.isCompleted, "startEngine must complete engineReady")
            assertNull(Security.getProvider("BC"), "Host startEngine with no in-process plugins must not register BouncyCastle")
        } finally {
            if (prevProp == null) System.clearProperty("cloudstream.data") else System.setProperty("cloudstream.data", prevProp)
            if (prevDir != null) AndroidRuntime.init(prevDir)
        }
    }

    @Test
    fun ensurePluginCryptoProviderIsThreadSafeAndIdempotent() {
        Security.removeProvider("BC")
        assertNull(Security.getProvider("BC"))

        val threads = 8
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threads)
        val errors = AtomicReference<Throwable?>(null)

        repeat(threads) {
            Thread {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    DesktopBootstrap.ensurePluginCryptoProvider()
                } catch (t: Throwable) {
                    errors.compareAndSet(null, t)
                } finally {
                    doneGate.countDown()
                }
            }.start()
        }

        startGate.countDown()
        assertTrue(doneGate.await(15, TimeUnit.SECONDS), "All concurrent callers must complete")
        assertNull(errors.get(), "Concurrent ensurePluginCryptoProvider calls must not throw: ${errors.get()}")

        val bcProviders = Security.getProviders().filter { it.name == "BC" }
        assertEquals(1, bcProviders.size, "Exactly one BC provider must be registered")
        val firstProvider = bcProviders.single()

        // Calling again must be idempotent and keep the same provider instance
        DesktopBootstrap.ensurePluginCryptoProvider()
        assertSame(firstProvider, Security.getProvider("BC"))
    }

    @Test
    fun sandboxedPluginLoadDoesNotRegisterBouncyCastle(): Unit = runBlocking {
        ensureRuntimeInitialized()
        Security.removeProvider("BC")
        assertNull(Security.getProvider("BC"))

        val cs3 = createCs3(
            "sandboxed-bc-check.cs3",
            """{"name":"SandboxedBcCheck","version":1,"pluginClassName":"com.example.FakePlugin","requiresResources":false}""",
        )
        PluginManager.tryLoadPlugin = { _, _ -> true }

        val loaded = PluginManager.loadPluginFile(
            AndroidRuntime.context,
            cs3,
            PluginData("SandboxedBcCheck-${System.nanoTime()}", "https://example.invalid/sandboxed-bc.cs3", true, cs3.absolutePath, -1),
        )
        assertTrue(loaded, "Sandboxed plugin load should succeed")
        assertNull(Security.getProvider("BC"), "Sandboxed plugin load must not register BouncyCastle on the host")
    }

    @Test
    fun inProcessPluginLoadRegistersBouncyCastleBeforePathClassLoaderAndSupportsPkcs7(): Unit = runBlocking {
        ensureRuntimeInitialized()
        Security.removeProvider("BC")
        assertNull(Security.getProvider("BC"))

        val cs3 = createCs3(
            "in-process-bc-check.cs3",
            """{"name":"InProcessBcCheck","version":1,"pluginClassName":"com.example.DoesNotExistPlugin","requiresResources":false}""",
        )
        val providerAtLoaderCreation = AtomicReference<Provider?>(null)
        PluginManager.tryLoadPlugin = { _, _ -> false }
        PluginManager.pathClassLoaderFactory = { path, parent ->
            providerAtLoaderCreation.set(Security.getProvider("BC"))
            PathClassLoader(path, parent)
        }

        PluginManager.loadPluginFile(
            AndroidRuntime.context,
            cs3,
            PluginData("InProcessBcCheck-${System.nanoTime()}", "https://example.invalid/in-process-bc.cs3", true, cs3.absolutePath, -1),
        )

        assertNotNull(
            providerAtLoaderCreation.get(),
            "BouncyCastle must be registered before PathClassLoader is constructed for in-process plugins",
        )
        assertNotNull(Security.getProvider("BC"))
        assertAesPkcs7RoundTrip()
    }

    @Test
    fun settingsOnlyInstanceResultRegistersBouncyCastleBeforePathClassLoader(): Unit = runBlocking {
        ensureRuntimeInitialized()
        Security.removeProvider("BC")
        assertNull(Security.getProvider("BC"))

        val cs3 = createCs3(
            "settings-only-bc-check.cs3",
            """{"name":"SettingsOnlyBcCheck","version":1,"pluginClassName":"com.example.DoesNotExistSettingsPlugin","requiresResources":false}""",
        )
        val providerAtLoaderCreation = AtomicReference<Provider?>(null)
        PluginManager.pathClassLoaderFactory = { path, parent ->
            providerAtLoaderCreation.set(Security.getProvider("BC"))
            PathClassLoader(path, parent)
        }

        PluginManager.settingsOnlyInstanceResult(AndroidRuntime.context, cs3)

        assertNotNull(
            providerAtLoaderCreation.get(),
            "BouncyCastle must be registered before PathClassLoader is constructed for settings-only plugins",
        )
        assertNotNull(Security.getProvider("BC"))
    }

    @Test
    fun workerBootstrapRegistersBouncyCastleAndPassesPkcs7RoundTrip() {
        Security.removeProvider("BC")
        assertNull(Security.getProvider("BC"))

        DesktopBootstrap.initWorker(testDataDir())
        assertEquals("Conscrypt", Security.getProviders().first().name, "Conscrypt must remain at position 1 in worker")

        DesktopBootstrap.awaitCryptoProvider()
        assertNotNull(Security.getProvider("BC"), "Worker initWorker + awaitCryptoProvider must register BouncyCastle")
        assertAesPkcs7RoundTrip()
    }
}
