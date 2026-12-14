package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getMalId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import kotlinx.coroutines.runBlocking
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExtensionWorkerBootstrapTest {
    private var prevTable: com.lagradost.desktop.runtime.res.ResourceTable? = null
    private var prevAppliedDns: Int = -1
    private var prevPluginContext: android.content.Context? = null
    private var prevDnsKey: String? = null
    private var prevHadDnsKey: Boolean = false
    private var prevDnsValue: Int = 0
    private var savedPrefixes: Boolean = false
    private var prevMalPrefix: String = ""
    private var prevKitsuPrefix: String = ""
    private var prevAniListPrefix: String = ""
    private var prevSimklPrefix: String = ""
    private var savedDownloader: Boolean = false
    private var prevDownloader: Downloader? = null

    @AfterTest
    fun tearDown() {
        prevDnsKey?.let { key ->
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
            prefs.edit().apply {
                if (prevHadDnsKey) putInt(key, prevDnsValue) else remove(key)
            }.apply()
        }
        if (savedPrefixes) {
            LoadResponse.malIdPrefix = prevMalPrefix
            LoadResponse.kitsuIdPrefix = prevKitsuPrefix
            LoadResponse.aniListIdPrefix = prevAniListPrefix
            LoadResponse.simklIdPrefix = prevSimklPrefix
        }
        if (savedDownloader) {
            NewPipe.init(prevDownloader)
        }
        ExtensionWorker.appliedDns = prevAppliedDns
        ExtensionWorker.pluginContext = prevPluginContext
        prevTable?.let {
            ContextImpl.appResourceTable = it
            ContextImpl.invalidateResources()
        }
    }

    private fun testDataDir(): File = if (AndroidRuntime.isInitialized) {
        AndroidRuntime.dataDir
    } else {
        File.createTempFile("worker-boot", "").also {
            it.delete()
            it.mkdirs()
            it.deleteOnExit()
        }
    }

    @Test
    fun workerBootstrapDefersResourceTableAndClientInitUntilSettingsRpc() = runBlocking {
        prevTable = ContextImpl.appResourceTable
        prevAppliedDns = ExtensionWorker.appliedDns
        prevPluginContext = ExtensionWorker.pluginContext
        prevMalPrefix = LoadResponse.malIdPrefix
        prevKitsuPrefix = LoadResponse.kitsuIdPrefix
        prevAniListPrefix = LoadResponse.aniListIdPrefix
        prevSimklPrefix = LoadResponse.simklIdPrefix
        savedPrefixes = true
        prevDownloader = NewPipe.getDownloader()
        savedDownloader = true

        LoadResponse.malIdPrefix = ""
        LoadResponse.kitsuIdPrefix = ""
        LoadResponse.aniListIdPrefix = ""
        LoadResponse.simklIdPrefix = ""
        NewPipe.init(null)

        val dataDir = testDataDir()

        val activity = DesktopBootstrap.initWorker(dataDir)
        ExtensionWorker.pluginContext = activity
        DesktopBootstrap.onCreateWorker(activity)
        ExtensionWorker.appliedDns = -1

        assertTrue(
            ContextImpl.appResourceTable is com.lagradost.desktop.runtime.res.LazyResourceTable,
            "initWorker and onCreateWorker must keep LazyResourceTable instead of blocking synchronously on IndexedResourceTable",
        )
        assertEquals(-1, ExtensionWorker.appliedDns, "HTTP clients must not be initialized before initial settings RPC")

        // Sync prefixes must be initialized before rpc.start()
        assertTrue(LoadResponse.malIdPrefix.isNotBlank(), "malIdPrefix must be initialized in onCreateWorker")
        assertTrue(LoadResponse.kitsuIdPrefix.isNotBlank(), "kitsuIdPrefix must be initialized in onCreateWorker")
        assertTrue(LoadResponse.aniListIdPrefix.isNotBlank(), "aniListIdPrefix must be initialized in onCreateWorker")
        assertTrue(LoadResponse.simklIdPrefix.isNotBlank(), "simklIdPrefix must be initialized in onCreateWorker")
        assertEquals(AccountManager.malApi.idPrefix, LoadResponse.malIdPrefix)
        assertEquals(AccountManager.kitsuApi.idPrefix, LoadResponse.kitsuIdPrefix)
        assertEquals(AccountManager.aniListApi.idPrefix, LoadResponse.aniListIdPrefix)
        assertEquals(AccountManager.simklApi.idPrefix, LoadResponse.simklIdPrefix)

        // addMalId / addImdbId must populate valid non-empty keys in syncData
        val testApi = object : MainAPI() {
            override var name = "WorkerBootstrapSyncTestApi"
        }
        val response = testApi.newMovieLoadResponse(
            name = "Test Movie",
            url = "https://example.com/movie",
            type = TvType.Movie,
            data = "https://example.com/movie/data",
        ) {
            addMalId(12345)
            addImdbId("tt1234567")
        }
        assertFalse(response.syncData.containsKey(""), "syncData must not write into empty key")
        assertEquals("12345", response.syncData[LoadResponse.malIdPrefix], "addMalId must populate malIdPrefix key")
        assertEquals("12345", response.getMalId(), "getMalId must read back MAL ID")
        assertNotNull(response.syncData[LoadResponse.simklIdPrefix], "addImdbId must populate simklIdPrefix key")
        assertEquals("tt1234567", response.getImdbId(), "getImdbId must read back IMDb ID")

        // NewPipe downloader must be initialized before rpc.start()
        assertNotNull(NewPipe.getDownloader(), "NewPipe downloader must be initialized in onCreateWorker before rpc.start()")

        // Start RpcPeer before warmup and verify ping is answered immediately
        val hostToWorkerIn = PipedInputStream(64 * 1024)
        val hostToWorkerOut = PipedOutputStream(hostToWorkerIn)
        val workerToHostIn = PipedInputStream(64 * 1024)
        val workerToHostOut = PipedOutputStream(workerToHostIn)

        val workerPeer = RpcPeer("worker-boot-test", hostToWorkerIn, workerToHostOut) { ExtensionWorker.handle(it) }
        val hostPeer = RpcPeer("host-boot-test", workerToHostIn, hostToWorkerOut) { null }
        workerPeer.start()
        hostPeer.start()

        try {
            val clientBeforePing = app.baseClient
            val pong = hostPeer.call("ping", null, 5_000)
            assertTrue(pong.get("pid").asLong() > 0L, "ping must succeed immediately before settings/warmup")
            assertEquals(-1, ExtensionWorker.appliedDns, "ping must not trigger HTTP client initialization")
            assertSame(clientBeforePing, app.baseClient, "ping must not rebuild HTTP clients")

            // Initial settings RPC initializes HTTP clients once
            val ctx = AndroidRuntime.context
            val dnsKey = ctx.getString(R.string.dns_key)
            val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            prevDnsKey = dnsKey
            prevHadDnsKey = defaultPrefs.contains(dnsKey)
            prevDnsValue = defaultPrefs.getInt(dnsKey, 0)

            val settingsPayload = mapper.createObjectNode().apply {
                val def = mapper.createObjectNode()
                def.set<com.fasterxml.jackson.databind.JsonNode>(
                    dnsKey,
                    mapper.createObjectNode().put("t", "i").put("v", 2),
                )
                set<com.fasterxml.jackson.databind.JsonNode>("default", def)
            }
            hostPeer.call("settings", settingsPayload, 10_000)
            val clientAfterInitialSettings = app.baseClient
            assertEquals(2, ExtensionWorker.appliedDns, "initial settings RPC must apply DNS setting")
            assertNotSame(clientBeforePing, clientAfterInitialSettings, "initial settings RPC must initialize HTTP client")

            // Repeating the same settings RPC must not rebuild HTTP clients again
            hostPeer.call("settings", settingsPayload, 10_000)
            assertSame(clientAfterInitialSettings, app.baseClient, "identical settings RPC must not re-initialize HTTP client")

            // Tiered binary resource loading: applySettings must not load any style chunks
            val indexed = ContextImpl.appResourceTable?.unwrap() as? com.lagradost.desktop.runtime.res.IndexedResourceTable
            assertNotNull(indexed, "Expected IndexedResourceTable behind LazyResourceTable")
            assertTrue(indexed.isBinaryMode, "Worker must use compiled binary resource table")
            assertTrue(
                indexed.styleChunkLoadCounts().isEmpty(),
                "ExtensionWorker ping + applySettings must not load any style chunks, loaded: ${indexed.styleChunkLoadCounts().keys}",
            )
        } finally {
            hostPeer.close("test done")
            workerPeer.close("test done")
        }
    }

    @Test
    fun warmWorkerAsyncDoesNotDropProvidersAddedViaPluginMapping() {
        prevTable = ContextImpl.appResourceTable
        prevAppliedDns = ExtensionWorker.appliedDns
        prevPluginContext = ExtensionWorker.pluginContext

        val activity = DesktopBootstrap.initWorker(testDataDir())
        ExtensionWorker.pluginContext = activity
        DesktopBootstrap.onCreateWorker(activity)

        val pluginProvider = object : MainAPI() {
            override var name = "WarmWorkerRaceTestProvider"
            override var mainUrl = "https://warm-worker-race.example.com"
        }

        try {
            val warmupThread = DesktopBootstrap.warmWorkerAsync(activity)
            APIHolder.addPluginMapping(pluginProvider)
            warmupThread.join(15_000)
            assertFalse(warmupThread.isAlive, "warmWorkerAsync should finish within timeout")

            assertTrue(
                ContextImpl.appResourceTable is com.lagradost.desktop.runtime.res.LazyResourceTable,
                "warmWorkerAsync must leave LazyResourceTable in place instead of eagerly forcing resourceIndex()",
            )
            assertTrue(
                APIHolder.apis.contains(pluginProvider),
                "warmWorkerAsync must not overwrite APIHolder.apis and drop providers registered via addPluginMapping",
            )
            assertSame(
                pluginProvider,
                APIHolder.getApiFromNameNull(pluginProvider.name),
                "provider registered via addPluginMapping must remain resolvable after warmWorkerAsync",
            )
        } finally {
            APIHolder.removePluginMapping(pluginProvider)
        }
    }
}
