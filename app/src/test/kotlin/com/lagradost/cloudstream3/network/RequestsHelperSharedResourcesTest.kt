package com.lagradost.cloudstream3.network

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.ImageLoader
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.net.CacheFileSystem
import com.lagradost.desktop.net.CloudflarePass
import com.lagradost.desktop.platform.MultiInstance
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.nicehttp.Requests
import com.sun.net.httpserver.HttpServer
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RequestsHelperSharedResourcesTest {
    private class IsolatedTestContext(
        base: Context,
        private val customCacheDir: File,
        private val customPrefs: SharedPreferences,
    ) : ContextWrapper(base) {
        override fun getCacheDir(): File = customCacheDir
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = customPrefs
    }

    private fun ensureBootstrapped(): Context {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = Files.createTempDirectory("cs3d-requests-helper-bootstrap").toFile().apply { deleteOnExit() }
            DesktopBootstrap.init(dir)
        }
        return AndroidRuntime.context
    }

    private fun withIsolatedContext(block: (ctx: Context, cacheRoot: File, prefs: SharedPreferences) -> Unit) {
        val base = ensureBootstrapped()
        val root = Files.createTempDirectory("cs3d-http-cache-test").toFile()
        val cacheRoot = File(root, "cache").apply { mkdirs() }
        val prefs = SharedPreferencesImpl(File(root, "prefs.xml"))
        val ctx = IsolatedTestContext(base, cacheRoot, prefs)
        try {
            block(ctx, cacheRoot, prefs)
        } finally {
            closeSharedResourcesForTest(File(cacheRoot, "http_cache"))
            for (n in 2..5) {
                closeSharedResourcesForTest(File(cacheRoot, "http_cache_w$n"))
            }
            root.deleteRecursively()
        }
    }

    private fun setMultiInstanceNumber(value: Int) {
        val field = MultiInstance::class.java.getDeclaredField("number")
        field.isAccessible = true
        field.setInt(MultiInstance, value)
    }

    @Test
    fun appAndInsecureAppShareCachePoolAndDispatcherWhileKeepingSslSeparate() = withIsolatedContext { ctx, _, _ ->
        val secureReq = Requests()
        val insecureReq = Requests()

        secureReq.initClient(ctx, ignoreSSL = false)
        insecureReq.initClient(ctx, ignoreSSL = true)

        val secureClient = secureReq.baseClient
        val insecureClient = insecureReq.baseClient

        assertNotSame(secureClient, insecureClient, "app and insecureApp must have distinct OkHttpClient instances")
        assertNotNull(secureClient.cache, "shared HTTP cache must be attached")
        assertSame(secureClient.cache, insecureClient.cache, "app and insecureApp must share the same Cache")
        assertSame(secureClient.connectionPool, insecureClient.connectionPool, "app and insecureApp must share the same ConnectionPool")
        assertSame(secureClient.dispatcher, insecureClient.dispatcher, "app and insecureApp must share the same Dispatcher")
        assertEquals(128, secureClient.dispatcher.maxRequests, "shared Dispatcher should allow higher concurrent requests")
        assertEquals(16, secureClient.dispatcher.maxRequestsPerHost, "shared Dispatcher should avoid 5-per-host serialization")

        // SSL settings must remain strictly separate so ignoreSSL=true never leaks into app
        assertNotSame(secureClient.hostnameVerifier, insecureClient.hostnameVerifier, "hostnameVerifier must stay separate")
        assertNotSame(secureClient.x509TrustManager, insecureClient.x509TrustManager, "x509TrustManager must stay separate")

        // Verify CacheFileSystem remains attached as defense-in-depth (DiskLruCache wraps it in a ForwardingFileSystem)
        val internalCacheField = secureClient.cache!!::class.java.getDeclaredField("cache")
        internalCacheField.isAccessible = true
        val diskLruCache = internalCacheField.get(secureClient.cache)
        val fsField = diskLruCache::class.java.getDeclaredField("fileSystem")
        fsField.isAccessible = true
        var fileSystem: Any? = fsField.get(diskLruCache)
        while (fileSystem is okio.ForwardingFileSystem && fileSystem !is CacheFileSystem) {
            fileSystem = fileSystem.delegate
        }
        assertTrue(fileSystem is CacheFileSystem, "shared Cache must use CacheFileSystem, found ${fileSystem?.javaClass?.name}")
    }

    @Test
    fun repeatedDnsRebuildsReturnNewClientsPreserveSharedResourcesAndEvictIdleConnections() = withIsolatedContext { ctx, _, prefs ->
        val req = Requests()
        req.initClient(ctx, ignoreSSL = false)
        val firstClient = req.baseClient
        val sharedCache = assertNotNull(firstClient.cache)
        val sharedPool = firstClient.connectionPool
        val sharedDispatcher = firstClient.dispatcher

        // Open a real keep-alive connection against a local loopback server so the shared pool has an idle connection
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ping") { exchange ->
            val body = "pong".toByteArray()
            exchange.responseHeaders.add("Connection", "keep-alive")
            exchange.responseHeaders.add("Cache-Control", "max-age=60")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/ping"
            firstClient.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("pong", resp.body.string())
            }
            assertTrue(sharedPool.idleConnectionCount() >= 1, "expected at least one idle keep-alive connection before DNS rebuild")

            // Switch DNS preference and rebuild repeatedly
            val dnsKey = ctx.getString(R.string.dns_key)
            prefs.edit().putInt(dnsKey, 2).apply()
            req.initClient(ctx, ignoreSSL = false)
            val secondClient = req.baseClient

            assertNotSame(firstClient, secondClient, "DNS rebuild must produce a new OkHttpClient instance")
            assertSame(sharedCache, secondClient.cache, "DNS rebuild must preserve the shared Cache")
            assertSame(sharedPool, secondClient.connectionPool, "DNS rebuild must preserve the shared ConnectionPool")
            assertSame(sharedDispatcher, secondClient.dispatcher, "DNS rebuild must preserve the shared Dispatcher")
            assertEquals(0, sharedPool.idleConnectionCount(), "replacing an existing client must evict idle connections")
            assertFalse(sharedDispatcher.executorService.isShutdown, "shared Dispatcher must not be shut down on DNS rebuild")

            // Switch DNS back to system (0) and verify cache + dispatcher remain usable
            prefs.edit().putInt(dnsKey, 0).apply()
            req.initClient(ctx, ignoreSSL = false)
            val thirdClient = req.baseClient

            assertNotSame(secondClient, thirdClient, "second DNS rebuild must produce another new OkHttpClient instance")
            assertSame(sharedCache, thirdClient.cache)
            assertSame(sharedPool, thirdClient.connectionPool)
            assertSame(sharedDispatcher, thirdClient.dispatcher)

            // Cache must still be open and functional after rebuilds
            thirdClient.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("pong", resp.body.string())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun purgeOldPagesRunsBeforeCreatingSharedCacheAndNeverDeletesOpenCache() = withIsolatedContext { ctx, cacheRoot, prefs ->
        val httpCacheDir = File(cacheRoot, "http_cache").apply { mkdirs() }
        val staleFile = File(httpCacheDir, "stale-old-page.0").apply { writeText("<html>old</html>") }
        assertTrue(staleFile.exists())
        assertFalse(prefs.getBoolean("desktop_http_cache_pages_purged", false))

        val first = buildDefaultClient(ctx, ignoreSSL = false)
        assertFalse(staleFile.exists(), "purgeOldPages must remove pre-existing stale files before opening Cache")
        assertTrue(prefs.getBoolean("desktop_http_cache_pages_purged", false))

        // Marker created inside the open cache directory must not be deleted by subsequent buildDefaultClient calls
        val liveMarker = File(httpCacheDir, "live-marker").apply { parentFile?.mkdirs(); writeText("keep") }
        val second = buildDefaultClient(ctx, ignoreSSL = true)
        assertSame(first.cache, second.cache)
        assertTrue(liveMarker.exists(), "subsequent buildDefaultClient calls must not purge an already-open cache")
    }

    @Test
    fun coilOkHttpClientDisablesOkHttpCacheAndPreservesDispatcherAndInterceptors() = withIsolatedContext { ctx, _, _ ->
        val defaultClient = buildDefaultClient(ctx, ignoreSSL = false)
        val coilClient = ImageLoader.buildCoilOkHttpClient(ctx, light = false, highPerformance = false)

        assertNull(coilClient.cache, "Coil OkHttpClient must explicitly disable OkHttp disk cache via .cache(null)")
        assertSame(defaultClient.connectionPool, coilClient.connectionPool, "Coil client should reuse the shared ConnectionPool")
        assertNotSame(defaultClient.dispatcher, coilClient.dispatcher, "Coil client must keep its own custom Dispatcher")
        assertEquals(64, coilClient.dispatcher.maxRequests, "Coil custom Dispatcher maxRequests must be preserved")
        assertTrue(
            coilClient.interceptors.any { it === CloudflarePass.pictures },
            "Coil client must preserve CloudflarePass.pictures interceptor",
        )
    }

    @Test
    fun secondaryDesktopWindowUsesIsolatedHttpCacheDirectory() = withIsolatedContext { ctx, cacheRoot, _ ->
        val previousInstance = MultiInstance.number
        try {
            setMultiInstanceNumber(1)
            val window1Client = buildDefaultClient(ctx, ignoreSSL = false)
            val window1Dir = assertNotNull(window1Client.cache).directory.canonicalFile

            setMultiInstanceNumber(2)
            val window2Client = buildDefaultClient(ctx, ignoreSSL = false)
            val window2Dir = assertNotNull(window2Client.cache).directory.canonicalFile

            assertEquals(File(cacheRoot, "http_cache").canonicalFile, window1Dir)
            assertEquals(File(cacheRoot, "http_cache_w2").canonicalFile, window2Dir)
            assertNotEquals(window1Dir, window2Dir, "secondary window must isolate its HTTP cache directory")
            assertNotSame(window1Client.cache, window2Client.cache, "different windows must not share a DiskLruCache")
        } finally {
            setMultiInstanceNumber(previousInstance)
        }
    }
}
