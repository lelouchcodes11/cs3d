package com.lagradost.cloudstream3.plugins

import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.dex.DexCache
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import dalvik.system.PathClassLoader
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginManagerLoaderLeakTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        val freshDir = if (AndroidRuntime.isInitialized) null else File.createTempFile("pm-leak", "").also {
            it.delete()
            it.mkdirs()
            it.deleteOnExit()
        }
        if (!AndroidRuntime.isInitialized || ContextImpl.appResourceTable == null) {
            DesktopBootstrap.init(freshDir ?: AndroidRuntime.dataDir)
        }
        tempDir = File.createTempFile("pm-cs3", "").also {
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

    private fun createCs3(name: String, manifestJson: String?): File {
        val file = File(tempDir, name)
        ZipOutputStream(file.outputStream()).use { zos ->
            if (manifestJson != null) {
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifestJson.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            } else {
                zos.putNextEntry(ZipEntry("dummy.txt"))
                zos.write("hello".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun sandboxedLoadNeverConstructsPathClassLoaderOrWritesHostDexCache() = runBlocking {
        val cs3 = createCs3(
            "sandboxed.cs3",
            """{"name":"SandboxedTest","version":3,"pluginClassName":"com.example.FakePlugin","requiresResources":false}""",
        )
        val constructed = AtomicInteger(0)
        PluginManager.pathClassLoaderFactory = { path, parent ->
            constructed.incrementAndGet()
            PathClassLoader(path, parent)
        }
        PluginManager.tryLoadPlugin = { _, _ -> true }

        val dexDir = DexCache.cacheDir()
        val beforeFiles = dexDir.listFiles()?.map { it.name }?.toSet().orEmpty()

        val loaded = PluginManager.loadPluginFile(
            AndroidRuntime.context,
            cs3,
            PluginData("SandboxedTest-${System.nanoTime()}", "https://example.invalid/sandboxed.cs3", true, cs3.absolutePath, -1),
        )
        assertTrue(loaded, "sandboxed load should succeed")
        assertEquals(0, constructed.get(), "PathClassLoader must never be constructed for sandboxed loads")

        val afterFiles = dexDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(beforeFiles, afterFiles, "sandboxed load must write zero JARs to host code_cache/dex-jvm")
    }

    @Test
    fun missingManifestAndDuplicateTwinNeverConstructPathClassLoader() = runBlocking {
        val noManifest = createCs3("no-manifest.cs3", null)
        assertNull(PluginManager.readManifestFromArchive(noManifest))

        val constructed = AtomicInteger(0)
        PluginManager.pathClassLoaderFactory = { path, parent ->
            constructed.incrementAndGet()
            PathClassLoader(path, parent)
        }
        PluginManager.tryLoadPlugin = { _, _ -> true }

        val missingResult = PluginManager.loadPluginFile(
            AndroidRuntime.context,
            noManifest,
            PluginData("MissingManifest-${System.nanoTime()}", "https://example.invalid/missing.cs3", true, noManifest.absolutePath, -1),
        )
        assertFalse(missingResult, "archive without manifest.json must return false")
        assertEquals(0, constructed.get(), "PathClassLoader must not be constructed when manifest.json is missing")

        // Load version 5 into sandbox, then attempt to load a lower-version twin (version 2)
        val twinName = "TwinDedup-${System.nanoTime()}"
        val v5 = createCs3(
            "twin-v5.cs3",
            """{"name":"$twinName","version":5,"pluginClassName":"com.example.TwinPlugin","requiresResources":false}""",
        )
        val v2 = createCs3(
            "twin-v2.cs3",
            """{"name":"$twinName","version":2,"pluginClassName":"com.example.TwinPlugin","requiresResources":false}""",
        )
        assertNotNull(PluginManager.readManifestFromArchive(v5))
        assertTrue(PluginManager.loadPluginFile(AndroidRuntime.context, v5, PluginData(twinName, "https://a.invalid/v5.cs3", true, v5.absolutePath, -1)))

        // Even if tryLoadPlugin would return false, duplicate twin skips before PathClassLoader
        PluginManager.tryLoadPlugin = { _, _ -> false }
        assertTrue(PluginManager.loadPluginFile(AndroidRuntime.context, v2, PluginData(twinName, "https://b.invalid/v2.cs3", true, v2.absolutePath, -1)))
        assertEquals(0, constructed.get(), "duplicate twin skip must not construct PathClassLoader")
    }

    @Test
    fun failedInAppLoadClosesPathClassLoader() = runBlocking {
        val cs3 = createCs3(
            "broken-in-app.cs3",
            """{"name":"BrokenInApp","version":1,"pluginClassName":"com.example.DoesNotExistPlugin","requiresResources":false}""",
        )
        val closed = AtomicBoolean(false)
        val constructed = AtomicInteger(0)
        PluginManager.tryLoadPlugin = { _, _ -> false }
        PluginManager.pathClassLoaderFactory = { path, parent ->
            constructed.incrementAndGet()
            object : PathClassLoader(path, parent) {
                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }
        }

        val loaded = PluginManager.loadPluginFile(
            AndroidRuntime.context,
            cs3,
            PluginData("BrokenInApp-${System.nanoTime()}", "https://example.invalid/broken.cs3", true, cs3.absolutePath, -1),
        )
        assertFalse(loaded, "missing plugin class should fail to load")
        assertEquals(1, constructed.get(), "in-app load should construct PathClassLoader once")
        assertTrue(closed.get(), "failed in-app load must close PathClassLoader")
    }
}
