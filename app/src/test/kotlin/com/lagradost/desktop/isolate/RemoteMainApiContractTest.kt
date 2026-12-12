package com.lagradost.desktop.isolate

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.metaproviders.SyncRedirector
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteMainApiContractTest {
    private val peers = mutableListOf<RpcPeer>()
    private val registeredApis = mutableListOf<MainAPI>()

    @AfterTest
    fun tearDown() {
        WorkerVerifiers.stopAll()
        WorkerVerifiers.maxActivePerPlugin = WorkerVerifiers.DEFAULT_MAX_ACTIVE_PER_PLUGIN
        peers.forEach { it.close("test over") }
        peers.clear()
        for (api in registeredApis) {
            APIHolder.allProviders.remove(api)
        }
        registeredApis.clear()
    }

    private fun connectToWorker(serve: suspend (RpcPeer.Incoming) -> JsonNode? = ExtensionWorker::handle): RpcPeer {
        val toServer = PipedOutputStream()
        val serverIn = PipedInputStream(toServer, 1 shl 16)
        val toCaller = PipedOutputStream()
        val callerIn = PipedInputStream(toCaller, 1 shl 16)
        val caller = RpcPeer("caller", callerIn, toServer) { null }
        val server = RpcPeer("server", serverIn, toCaller, serve = serve)
        peers += caller
        peers += server
        caller.start()
        server.start()
        return caller
    }

    private fun registerWorkerProvider(path: String, api: MainAPI): MainAPI {
        api.sourcePlugin = path
        APIHolder.allProviders.add(api)
        registeredApis += api
        return api
    }

    private fun remoteFor(path: String, api: MainAPI, rpc: RpcPeer): RemoteMainAPI {
        val descriptor = ProviderDescriptor.from(
            api = api,
            hasInterceptor = ExtensionWorker.overridesInterceptor(api),
            hasVerifier = ExtensionWorker.overridesVerifier(api),
        )
        val meta = RemoteMainAPI.Meta.from(path, descriptor.toJson())
        return RemoteMainAPI(
            meta = meta,
            rpcCall = { op, body, timeoutMs, onEvent -> rpc.call(op, body, timeoutMs, onEvent) },
            rpcCallIfRunning = { op, body, timeoutMs -> if (rpc.isClosed) null else rpc.call(op, body, timeoutMs) },
        )
    }

    private open class PlainProvider : MainAPI() {
        override var name = "PlainProvider"
        override var mainUrl = "https://plain.test"
    }

    private open class FullContractProvider : MainAPI() {
        override var name = "FullProvider"
        override var mainUrl = "https://full.test"
        override var lang = "ja"
        override val hasMainPage = true
        override val hasQuickSearch = true
        override val usesWebView = true
        override val instantLinkLoading = true
        override val hasChromecastSupport = false
        override val hasDownloadSupport = false
        override val vpnStatus = VPNStatus.MightBeNeeded
        override val providerType = ProviderType.MetaProvider
        override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)
        override val supportedSyncNames = setOf(SyncIdName.MyAnimeList, SyncIdName.Anilist)
        override val mainPage = listOf(MainPageData("Top", "/top", true))
        override var sequentialMainPage = true
        override var sequentialMainPageDelay = 750L
        override var sequentialMainPageScrollDelay = 1_250L
        override val loadLinksTimeoutMs = 420_000L
        override val getMainPageTimeoutMs = 150_000L
        override val searchTimeoutMs = 30_000L
        override val quickSearchTimeoutMs = 15_000L
        override val loadTimeoutMs = 180_000L

        override suspend fun getLoadUrl(name: SyncIdName, id: String): String? = when (name) {
            SyncIdName.MyAnimeList -> "$mainUrl/mal/$id"
            SyncIdName.Anilist -> null
            else -> null
        }

        override suspend fun extractorVerifierJob(extractorData: String?) {
            awaitCancellation()
        }
    }

    @Test
    fun providerDescriptorRoundTripsAllMetadataAndPreservesClones() {
        val provider = FullContractProvider()
        assertFalse(ExtensionWorker.overridesVerifier(PlainProvider()))
        assertTrue(ExtensionWorker.overridesVerifier(provider))

        val descriptor = ProviderDescriptor.from(
            api = provider,
            hasInterceptor = ExtensionWorker.overridesInterceptor(provider),
            hasVerifier = ExtensionWorker.overridesVerifier(provider),
        )
        val json = descriptor.toJson()
        val meta = RemoteMainAPI.Meta.from("/plugins/full.cs3", json)
        val remote = RemoteMainAPI(meta)

        assertEquals("FullProvider", remote.name)
        assertEquals("https://full.test", remote.mainUrl)
        assertEquals("ja", remote.lang)
        assertEquals(setOf(TvType.Anime, TvType.AnimeMovie), remote.supportedTypes)
        assertEquals(setOf(SyncIdName.MyAnimeList, SyncIdName.Anilist), remote.supportedSyncNames)
        assertTrue(remote.hasMainPage)
        assertTrue(remote.hasQuickSearch)
        assertTrue(remote.usesWebView)
        assertTrue(remote.instantLinkLoading)
        assertFalse(remote.hasChromecastSupport)
        assertFalse(remote.hasDownloadSupport)
        assertEquals(VPNStatus.MightBeNeeded, remote.vpnStatus)
        assertEquals(ProviderType.MetaProvider, remote.providerType)
        assertEquals(listOf(MainPageData("Top", "/top", true)), remote.mainPage)
        assertTrue(remote.sequentialMainPage)
        assertEquals(750L, remote.sequentialMainPageDelay)
        assertEquals(1_250L, remote.sequentialMainPageScrollDelay)
        assertEquals(420_000L, remote.loadLinksTimeoutMs)
        assertEquals(150_000L, remote.getMainPageTimeoutMs)
        assertEquals(30_000L, remote.searchTimeoutMs)
        assertEquals(15_000L, remote.quickSearchTimeoutMs)
        assertEquals(180_000L, remote.loadTimeoutMs)
        assertTrue(meta.hasVerifier)
        assertTrue(remote.canBeOverridden)

        val nonOverridable = object : PlainProvider() {
            override var canBeOverridden = false
        }
        val nonOverridableRemote = RemoteMainAPI(
            RemoteMainAPI.Meta.from(
                "/plugins/no-override.cs3",
                ProviderDescriptor.from(nonOverridable, hasInterceptor = false, hasVerifier = false).toJson(),
            ),
        )
        assertFalse(nonOverridableRemote.canBeOverridden, "canBeOverridden=false must propagate from ProviderDescriptor to RemoteMainAPI")

        val clone = remote.cloned("FullClone", "https://clone.test/", "en")
        assertEquals("FullClone", clone.name)
        assertEquals("https://clone.test", clone.mainUrl)
        assertEquals("en", clone.lang)
        assertTrue(clone.isClone)
        assertFalse(clone.canBeOverridden)
        assertTrue(clone.sequentialMainPage)
        assertEquals(750L, clone.sequentialMainPageDelay)
        assertEquals(1_250L, clone.sequentialMainPageScrollDelay)
        assertEquals(420_000L, clone.loadLinksTimeoutMs)
        assertEquals(150_000L, clone.getMainPageTimeoutMs)
        assertEquals(30_000L, clone.searchTimeoutMs)
        assertEquals(15_000L, clone.quickSearchTimeoutMs)
        assertEquals(180_000L, clone.loadTimeoutMs)
    }

    @Test
    fun remoteMainApiInitAppliesOverrideDataByMetaClassName() {
        val previousOverrideData = MainAPI.overrideData
        try {
            val descriptor = ProviderDescriptor(
                name = "OriginalName",
                mainUrl = "https://old.example",
                lang = "en",
                className = "RealProviderClass",
                canBeOverridden = true,
            )
            val remote = RemoteMainAPI(RemoteMainAPI.Meta.from("/plugins/test.cs3", descriptor))
            val clone = remote.cloned("ClonedName", "https://clone.example", "en")

            MainAPI.overrideData = hashMapOf(
                "RealProviderClass" to com.lagradost.cloudstream3.ProvidersInfoJson(
                    name = "OverriddenName",
                    url = "https://new.example",
                    credentials = "cred-123",
                    status = 1,
                ),
            )

            remote.init()
            assertEquals("OverriddenName", remote.name)
            assertEquals("https://new.example", remote.mainUrl)
            assertEquals("cred-123", remote.storedCredentials)

            // Clones have canBeOverridden = false and must not be modified by init()
            clone.init()
            assertEquals("ClonedName", clone.name)
            assertEquals("https://clone.example", clone.mainUrl)
        } finally {
            MainAPI.overrideData = previousOverrideData
        }
    }

    @Test
    fun rpcTimeoutsAreClampedToApiRepositoryBounds() = runBlocking {
        val headroom = RemoteMainAPI.IPC_TIMEOUT_HEADROOM_MS
        assertEquals(5_000L + headroom, RemoteMainAPI.rpcTimeoutMs(100L, 90_000L))
        assertEquals(480_000L + headroom, RemoteMainAPI.rpcTimeoutMs(999_999L, 90_000L))
        assertEquals(90_000L, RemoteMainAPI.rpcTimeoutMs(null, 90_000L))
        assertEquals(45_000L + headroom, RemoteMainAPI.rpcTimeoutMs(45_000L, 90_000L))

        val recorded = CopyOnWriteArrayList<Pair<String, Long>>()
        val descriptor = ProviderDescriptor(
            name = "Timed",
            mainUrl = "https://timed.test",
            getMainPageTimeoutMs = 1_000L, // clamped up to 5_000 + headroom
            searchTimeoutMs = 35_000L,
            quickSearchTimeoutMs = 12_000L,
            loadTimeoutMs = 900_000L, // clamped down to 480_000 + headroom
            loadLinksTimeoutMs = 450_000L,
        )
        val remote = RemoteMainAPI(
            meta = RemoteMainAPI.Meta.from("/plugins/timed.cs3", descriptor),
            rpcCall = { op, _, timeoutMs, _ ->
                recorded += op to timeoutMs
                if (op == "loadLinks") mapper.createObjectNode().put("ok", true) else mapper.nullNode()
            },
            rpcCallIfRunning = { _, _, _ -> null },
        )

        remote.getMainPage(1, MainPageRequest("Home", "/", false))
        remote.search("query", 1)
        remote.quickSearch("query")
        remote.load("https://timed.test/item")
        remote.loadLinks("data", false, {}, {})

        assertEquals(
            listOf(
                "mainPage" to 5_000L + headroom,
                "search" to 35_000L + headroom,
                "quickSearch" to 12_000L + headroom,
                "load" to 480_000L + headroom,
                "loadLinks" to 450_000L + headroom,
            ),
            recorded.toList(),
        )
    }

    @Test
    fun getLoadUrlForwardsSyncNameAndIdOverRpcAndWorksWithSyncRedirector() = runBlocking {
        val path = "/plugins/sync.cs3"
        val workerProvider = registerWorkerProvider(path, FullContractProvider())
        val rpc = connectToWorker()
        val remote = remoteFor(path, workerProvider, rpc)

        assertEquals("https://full.test/mal/12345", remote.getLoadUrl(SyncIdName.MyAnimeList, "12345"))
        assertNull(remote.getLoadUrl(SyncIdName.Anilist, "999"))

        // SyncRedirector passes the matched regex value (e.g. "myanimelist.net/anime/54321")
        val redirected = SyncRedirector.redirect("https://myanimelist.net/anime/54321", remote)
        assertEquals("https://full.test/mal/myanimelist.net/anime/54321", redirected)

        // When moved into the app, calls go directly to the moved provider
        val movedTarget = object : MainAPI() {
            override suspend fun getLoadUrl(name: SyncIdName, id: String): String = "https://moved.test/${name.name}/$id"
        }
        remote.moved = movedTarget
        assertEquals("https://moved.test/MyAnimeList/77", remote.getLoadUrl(SyncIdName.MyAnimeList, "77"))
    }

    @Test
    fun extractorVerifierJobThrowsLocallyWhenNotOverridden() = runBlocking {
        var rpcInvoked = false
        val descriptor = ProviderDescriptor.from(PlainProvider(), hasInterceptor = false, hasVerifier = false)
        val remote = RemoteMainAPI(
            meta = RemoteMainAPI.Meta.from("/plugins/plain.cs3", descriptor),
            rpcCall = { _, _, _, _ ->
                rpcInvoked = true
                mapper.nullNode()
            },
            rpcCallIfRunning = { _, _, _ -> null },
        )

        assertFailsWith<NotImplementedError> {
            remote.extractorVerifierJob("token")
        }
        assertFalse(rpcInvoked, "No RPC should be made when hasVerifier is false")
    }

    @Test
    fun extractorVerifierJobStartsSuspendsAndStopsCleanlyOnCancellation() = runBlocking {
        val path = "/plugins/verifier.cs3"
        val started = CompletableDeferred<String?>()
        val cancelled = CompletableDeferred<Unit>()
        val workerProvider = registerWorkerProvider(
            path,
            object : MainAPI() {
                override var name = "VerifierProvider"
                override var mainUrl = "https://verifier.test"
                override suspend fun extractorVerifierJob(extractorData: String?) {
                    started.complete(extractorData)
                    try {
                        awaitCancellation()
                    } catch (c: CancellationException) {
                        cancelled.complete(Unit)
                        throw c
                    }
                }
            },
        )
        val rpc = connectToWorker()
        val remote = remoteFor(path, workerProvider, rpc)

        val hostJob = launch(Dispatchers.IO) {
            remote.extractorVerifierJob("stream-token-42")
        }

        assertEquals("stream-token-42", withTimeout(5_000) { started.await() })
        assertEquals(1, WorkerVerifiers.activeCount(path))

        hostJob.cancel()
        hostJob.join()

        withTimeout(5_000) { cancelled.await() }
        assertEquals(0, WorkerVerifiers.activeCount(path))
    }

    @Test
    fun earlyVerifierStopPreventsOrphanedJobWhenCancellationRacesStart() = runBlocking {
        val path = "/plugins/race.cs3"
        var launched = false
        val api = object : MainAPI() {
            override var name = "RaceProvider"
            override suspend fun extractorVerifierJob(extractorData: String?) {
                launched = true
                awaitCancellation()
            }
        }

        // Simulate host cancellation sending verifierStop before verifierStart is processed by worker
        WorkerVerifiers.stop("race-handle-1")
        val reply = WorkerVerifiers.start(path, api, "data", requestedId = "race-handle-1")

        assertEquals("race-handle-1", reply.get("id").asText())
        assertEquals(0, WorkerVerifiers.activeCount(path))
        assertFalse(launched, "Job must not launch if verifierStop already arrived for its handle")
    }

    @Test
    fun workerVerifiersCapsConcurrentJobsPerPlugin() = runBlocking {
        WorkerVerifiers.maxActivePerPlugin = 2
        val path = "/plugins/capped.cs3"
        val api = object : MainAPI() {
            override var name = "CappedProvider"
            override suspend fun extractorVerifierJob(extractorData: String?) {
                awaitCancellation()
            }
        }

        val id1 = WorkerVerifiers.start(path, api, "a").get("id").asText()
        val id2 = WorkerVerifiers.start(path, api, "b").get("id").asText()
        assertEquals(2, WorkerVerifiers.activeCount(path))

        assertFailsWith<IllegalStateException> {
            WorkerVerifiers.start(path, api, "c")
        }
        assertEquals(2, WorkerVerifiers.activeCount(path))

        WorkerVerifiers.stop(id1)
        assertEquals(1, WorkerVerifiers.activeCount(path))
        val id3 = WorkerVerifiers.start(path, api, "c").get("id").asText()
        assertEquals(2, WorkerVerifiers.activeCount(path))

        WorkerVerifiers.stop(id2)
        WorkerVerifiers.stop(id3)
        assertEquals(0, WorkerVerifiers.activeCount(path))
    }

    @Test
    fun unloadPluginCancelsOnlyThatPluginsActiveVerifierJobs() = runBlocking {
        val pathA = "/plugins/a.cs3"
        val pathB = "/plugins/b.cs3"
        val startedA = CompletableDeferred<Unit>()
        val cancelledA = CompletableDeferred<Unit>()
        val startedB = CompletableDeferred<Unit>()
        var cancelledB = false

        val apiA = registerWorkerProvider(
            pathA,
            object : MainAPI() {
                override var name = "PluginA"
                override suspend fun extractorVerifierJob(extractorData: String?) {
                    startedA.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (c: CancellationException) {
                        cancelledA.complete(Unit)
                        throw c
                    }
                }
            },
        )
        val apiB = registerWorkerProvider(
            pathB,
            object : MainAPI() {
                override var name = "PluginB"
                override suspend fun extractorVerifierJob(extractorData: String?) {
                    startedB.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (c: CancellationException) {
                        cancelledB = true
                        throw c
                    }
                }
            },
        )

        val rpc = connectToWorker()
        WorkerVerifiers.start(pathA, apiA, "a-data")
        WorkerVerifiers.start(pathB, apiB, "b-data")
        withTimeout(5_000) { startedA.await(); startedB.await() }
        assertEquals(1, WorkerVerifiers.activeCount(pathA))
        assertEquals(1, WorkerVerifiers.activeCount(pathB))

        rpc.call("unloadPlugin", mapper.createObjectNode().put("path", pathA), 10_000)

        withTimeout(5_000) { cancelledA.await() }
        assertEquals(0, WorkerVerifiers.activeCount(pathA))
        assertEquals(1, WorkerVerifiers.activeCount(pathB))
        assertFalse(cancelledB, "Unloading PluginA must not cancel PluginB's verifier job")
    }

    @Test
    fun emptyMainPageRemainsEmptyWithoutBlankFallback() {
        val emptyProvider = object : PlainProvider() {
            override val mainPage: List<MainPageData> = emptyList()
        }
        val descriptor = ProviderDescriptor.from(emptyProvider, hasInterceptor = false, hasVerifier = false)
        val remote = RemoteMainAPI(RemoteMainAPI.Meta.from("/plugins/empty.cs3", descriptor.toJson()))
        assertTrue(remote.mainPage.isEmpty(), "Empty mainPage must stay empty instead of emitting MainPageData(\"\", \"\", false)")
    }

    @Test
    fun settingsRpcRefreshesDynamicProviderMainPageAndApiRepositoryDynamically() = runBlocking {
        val freshDir = if (com.lagradost.desktop.runtime.AndroidRuntime.isInitialized) null
        else java.io.File.createTempFile("dynamic-mainpage", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
        if (!com.lagradost.desktop.runtime.AndroidRuntime.isInitialized || com.lagradost.desktop.runtime.ContextImpl.appResourceTable == null) {
            com.lagradost.desktop.DesktopBootstrap.init(freshDir ?: com.lagradost.desktop.runtime.AndroidRuntime.dataDir)
        }

        val path = "/plugins/ultima.cs3"
        val sectionsKey = "ultima_sections_test_key"
        val dynamicProvider = object : PlainProvider() {
            override var name = "UltimaDynamic"
            override val hasMainPage = true
            override val mainPage: List<MainPageData>
                get() {
                    val raw = com.lagradost.cloudstream3.CloudStreamApp.getKey<String>(sectionsKey).orEmpty()
                    if (raw.isBlank()) return emptyList()
                    return raw.split(",").map { part ->
                        val (label, url) = part.split("|")
                        MainPageData(label, url, false)
                    }
                }
        }
        try {
            com.lagradost.desktop.runtime.WipeGuard.allow {
                com.lagradost.cloudstream3.CloudStreamApp.removeKey(sectionsKey)
            }
            registerWorkerProvider(path, dynamicProvider)
            val rpc = connectToWorker()
            val remote = remoteFor(path, dynamicProvider, rpc)
            val clone = remote.cloned("UltimaClone", "https://clone.test", "en")
            APIHolder.allProviders.add(remote)
            APIHolder.allProviders.add(clone)
            registeredApis += remote
            registeredApis += clone

            val repo = com.lagradost.cloudstream3.ui.APIRepository(remote)
            assertTrue(remote.mainPage.isEmpty(), "Initial dynamic mainPage should be empty")
            assertTrue(repo.mainPage.isEmpty(), "APIRepository.mainPage should initially be empty")

            // Simulate settings RPC pushing new section config into worker
            val payload = mapper.createObjectNode().apply {
                val store = mapper.createObjectNode()
                store.set<JsonNode>(
                    sectionsKey,
                    mapper.createObjectNode().put("t", "s").put("v", "\"Trending|/trending,New|/new\""),
                )
                set<JsonNode>("store", store)
            }
            val reply = rpc.call("settings", payload, 10_000)
            IsolatedHost.applyProviderMainPages(reply)

            val expected = listOf(
                MainPageData("Trending", "/trending", false),
                MainPageData("New", "/new", false),
            )
            assertEquals(expected, remote.mainPage, "RemoteMainAPI.mainPage must reflect updated sections without restart")
            assertEquals(expected, repo.mainPage, "APIRepository.mainPage must dynamically reflect updated RemoteMainAPI.mainPage")
            assertEquals(expected, clone.mainPage, "Cloned RemoteMainAPI must also reflect updated parent sections")

            // Removing all sections must clear mainPage back to empty (no blank fallback)
            val clearPayload = mapper.createObjectNode().apply {
                val store = mapper.createObjectNode()
                store.set<JsonNode>(sectionsKey, mapper.createObjectNode().put("t", "rm"))
                set<JsonNode>("store", store)
            }
            val clearReply = rpc.call("settings", clearPayload, 10_000)
            IsolatedHost.applyProviderMainPages(clearReply)

            assertTrue(remote.mainPage.isEmpty(), "Cleared dynamic mainPage must remain empty")
            assertTrue(repo.mainPage.isEmpty(), "APIRepository.mainPage must reflect cleared empty list")
        } finally {
            com.lagradost.desktop.runtime.WipeGuard.allow {
                com.lagradost.cloudstream3.CloudStreamApp.removeKey(sectionsKey)
            }
        }
    }
}
