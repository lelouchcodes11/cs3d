package com.lagradost.desktop.net

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProviderMetadataAndOnlineTest {
    private val savedApp = app
    private var savedDataDir: File? = null
    private var tempDataDir: File? = null
    private val registeredApis = ArrayList<MainAPI>()

    @BeforeTest
    fun setUp() {
        savedDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("provider-meta-online-test").toFile().also {
            AndroidRuntime.init(it)
        }
        PluginLoadState.resetForTest()
        Online.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        app = savedApp
        synchronized(APIHolder.allProviders) {
            APIHolder.allProviders.removeAll(registeredApis)
        }
        registeredApis.clear()
        PluginLoadState.resetForTest()
        Online.resetForTest()
        savedDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir?.deleteRecursively()
        tempDataDir = null
    }

    private fun registerProvider(api: MainAPI): MainAPI {
        synchronized(APIHolder.allProviders) {
            APIHolder.allProviders.add(api)
        }
        registeredApis.add(api)
        return api
    }

    @Test
    fun loadCacheSyncMergesWithAlreadyFinishedStartupPlugin() {
        val dir = requireNotNull(tempDataDir)
        val fastPath = PluginLoadState.normalizePath(File(dir, "ext/fast.cs3").path)
        val slowPath = PluginLoadState.normalizePath(File(dir, "ext/slow.cs3").path)
        val persisted = listOf(
            CachedProvider("FastOld", fastPath, "en", listOf("Movie"), hasMainPage = true),
            CachedProvider("SlowProvider", slowPath, "ja", listOf("Anime"), hasMainPage = true),
        )
        File(dir, "provider_catalog.json").writeText(PluginLoadState.serializeCatalog(persisted))

        val liveFast = registerProvider(object : MainAPI() {
            override var name = "FastLive"
            override var mainUrl = "https://fast.example.invalid"
            override var lang = "en"
            override val hasMainPage = true
            override val supportedTypes = setOf(TvType.Movie)
        }.apply { sourcePlugin = fastPath })

        PluginLoadState.beginStartupLoad(setOf(fastPath, slowPath))
        // Fast plugin finishes BEFORE loadCacheSync() reads provider_catalog.json
        PluginLoadState.onPluginFinished(fastPath)
        assertEquals(listOf(liveFast.name), PluginLoadState.state.value.cachedProviders.map { it.name })

        PluginLoadState.loadCacheSync()
        val cached = PluginLoadState.state.value.cachedProviders
        assertTrue(cached.any { it.name == "FastLive" && it.pluginPath == fastPath }, "Live metadata must be preserved")
        assertTrue(cached.any { it.name == "SlowProvider" && it.pluginPath == slowPath }, "Persisted metadata for still-loading plugins must be merged, not discarded")
        assertFalse(cached.any { it.name == "FastOld" }, "Stale persisted entry for already-loaded path must not overwrite live provider")
    }

    @Test
    fun activeProvidersOfHostMatchesCaseInsensitivelyAndSubdomains() {
        registerProvider(object : MainAPI() {
            override var name = "MixedCaseSite"
            override var mainUrl = "https://WWW.ExampleStream.ORG/home"
        })

        assertTrue("MixedCaseSite" in ActiveProviders.ofHost("examplestream.org"))
        assertTrue("MixedCaseSite" in ActiveProviders.ofHost("CDN.ExampleStream.org"))
        assertTrue("MixedCaseSite" in ActiveProviders.ofHost("www.EXAMPLESTREAM.ORG"))
        assertFalse("MixedCaseSite" in ActiveProviders.ofHost("otherstream.org"))
    }

    @Test
    fun onlineCheckShortCircuitsFirstSuccessAndRebuildsClientOnBaseChange() = runBlocking {
        val secondProbeStarted = CountDownLatch(1)
        val secondProbeCanceled = AtomicBoolean(false)

        val fastClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val host = chain.request().url.host
                if (host.contains("gstatic")) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    secondProbeStarted.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < deadline) {
                        if (chain.call().isCanceled()) {
                            secondProbeCanceled.set(true)
                            throw IOException("canceled")
                        }
                        try {
                            Thread.sleep(15)
                        } catch (_: InterruptedException) {
                            secondProbeCanceled.set(true)
                            throw IOException("interrupted")
                        }
                    }
                    throw IOException("timed out waiting for cancellation")
                }
            })
            .build()
        app = Requests(baseClient = fastClient, responseParser = savedApp.responseParser)

        val startNs = System.nanoTime()
        assertTrue(Online.check(force = true))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue(elapsedMs < 2_000L, "Online.check should short-circuit on first responding probe, took ${elapsedMs}ms")
        if (secondProbeStarted.await(500, TimeUnit.MILLISECONDS)) {
            val waitUntil = System.currentTimeMillis() + 1_000L
            while (!secondProbeCanceled.get() && System.currentTimeMillis() < waitUntil) {
                delay(15)
            }
            assertTrue(secondProbeCanceled.get(), "Sibling probe should be canceled once first probe succeeds")
        }

        // Swapping app.baseClient (e.g. DNS/proxy reconfiguration) must rebuild Online's derived client
        val failingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw IOException("network down") })
            .build()
        app = Requests(baseClient = failingClient, responseParser = savedApp.responseParser)
        assertFalse(Online.check(), "A changed app.baseClient must invalidate a fresh result")
        assertTrue(Online.offline)
    }

    @Test
    fun simultaneousEmptySectionsShareOnePairOfProbes() = runBlocking {
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor {
                calls.incrementAndGet()
                throw IOException("offline")
            }.build()
        app = Requests(baseClient = client, responseParser = savedApp.responseParser)
        val sections = List(12) { async { Online.check() } }
        sections.forEach { assertFalse(it.await()) }
        assertEquals(2, calls.get())
        assertFalse(Online.check(force = true))
        assertEquals(4, calls.get())
    }

    @Test
    fun onlineCheckCancelsUnderlyingCallsWhenCoroutineIsCancelled() = runBlocking {
        val started = CountDownLatch(1)
        val canceled = CountDownLatch(1)

        val hangingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                started.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < deadline) {
                    if (chain.call().isCanceled()) {
                        canceled.countDown()
                        throw IOException("canceled")
                    }
                    try {
                        Thread.sleep(15)
                    } catch (_: InterruptedException) {
                        canceled.countDown()
                        throw IOException("interrupted")
                    }
                }
                throw IOException("timeout")
            })
            .build()
        app = Requests(baseClient = hangingClient, responseParser = savedApp.responseParser)

        val job = async(Dispatchers.IO) { Online.check(force = true) }
        assertTrue(started.await(3, TimeUnit.SECONDS), "Expected probe call to start")
        job.cancel()
        assertTrue(canceled.await(3, TimeUnit.SECONDS), "Cancelling Online.check must cancel underlying OkHttp calls")
    }
}
