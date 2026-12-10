package com.lagradost.cloudstream3.ui.settings.extensions

import androidx.lifecycle.Observer
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.awt.EventQueue
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginsViewModelTest {
    private lateinit var server: HttpServer
    private lateinit var prevAllowedHosts: Set<String>
    private val trackedUrls = mutableListOf<String>()

    private fun ensureBootstrap() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val freshDir = if (AndroidRuntime.isInitialized) {
                AndroidRuntime.dataDir
            } else {
                File.createTempFile("plugins-vm-test", "").also {
                    it.delete()
                    it.mkdirs()
                    it.deleteOnExit()
                }
            }
            DesktopBootstrap.init(freshDir)
        }
    }

    private fun flushMainThread() {
        // Double invokeAndWait ensures any Handler.post queued onto EDT has executed
        EventQueue.invokeAndWait {}
        EventQueue.invokeAndWait {}
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server.address.port}"

    private fun repoJson(name: String, pluginListUrl: String? = null): String {
        val lists = if (pluginListUrl != null) """["$pluginListUrl"]""" else "[]"
        return """{"iconUrl":null,"name":"$name","description":"test","manifestVersion":1,"pluginLists":$lists}"""
    }

    private fun pluginListJson(vararg names: String): String =
        names.joinToString(prefix = "[", postfix = "]") { name ->
            """{"url":"https://example.invalid/$name.cs3","status":1,"version":1,"apiVersion":1,"name":"$name","internalName":"$name","authors":["tester"],"description":"desc","repositoryUrl":"https://example.invalid","tvTypes":["Movie"],"language":"en","iconUrl":null,"fileSize":100,"fileHash":null}"""
        }

    private fun sendJson(ex: com.sun.net.httpserver.HttpExchange, code: Int, body: String, cacheControl: String? = null) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        if (cacheControl != null) {
            ex.responseHeaders.add("Cache-Control", cacheControl)
        }
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun repo(name: String, path: String): RepositoryData {
        val url = "${baseUrl()}$path"
        trackedUrls += url
        return RepositoryData(null, name, url)
    }

    @BeforeTest
    fun setUp() {
        ensureBootstrap()
        prevAllowedHosts = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        PluginsViewModel.clearCache()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
    }

    @AfterTest
    fun tearDown() {
        try {
            server.stop(0)
        } finally {
            trackedUrls.forEach { RepositoryManager.problems.remove(it) }
            trackedUrls.clear()
            PluginsViewModel.clearCache()
            PrivateNetworkGuard.testAllowedHosts = prevAllowedHosts
        }
    }

    @Test
    fun supersededFetchIsCancelledAndCannotOverwriteActiveTab() = runBlocking {
        val slowStarted = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)

        server.createContext("/slow/repo.json") { ex ->
            slowStarted.countDown()
            releaseSlow.await(5, TimeUnit.SECONDS)
            sendJson(ex, 200, repoJson("Slow", "${baseUrl()}/slow/plugins.json"))
        }
        server.createContext("/slow/plugins.json") { ex ->
            sendJson(ex, 200, pluginListJson("SlowPlugin"))
        }
        server.createContext("/fast/repo.json") { ex ->
            sendJson(ex, 200, repoJson("Fast", "${baseUrl()}/fast/plugins.json"))
        }
        server.createContext("/fast/plugins.json") { ex ->
            sendJson(ex, 200, pluginListJson("FastPlugin"))
        }
        server.start()

        val vm = PluginsViewModel()
        val ctx = AndroidRuntime.context
        val slowRepo = repo("Slow", "/slow/repo.json")
        val fastRepo = repo("Fast", "/fast/repo.json")

        val slowJob = vm.updatePluginList(ctx, listOf(slowRepo))
        assertTrue(slowStarted.await(5, TimeUnit.SECONDS), "slow fetch did not start")

        val fastJob = vm.updatePluginList(ctx, listOf(fastRepo))
        assertTrue(slowJob.isCancelled, "superseded fetch job should be cancelled")

        releaseSlow.countDown()
        fastJob.join()
        slowJob.join()
        flushMainThread()

        assertEquals(PluginLoadState.Ready, vm.loadState.value)
        assertEquals(
            listOf("FastPlugin"),
            vm.filteredPlugins.value?.second?.map { it.pluginWrapper.plugin.internalName },
        )
        assertNull(
            RepositoryManager.problems[slowRepo.url],
            "cancelling an in-flight fetch must not record a repository problem",
        )
    }

    @Test
    fun tabSwitchEmitsLoadingImmediatelyAndResetQueryDoesNotPostStaleItems() = runBlocking {
        val bStarted = CountDownLatch(1)
        val releaseB = CountDownLatch(1)

        server.createContext("/a/repo.json") { ex ->
            sendJson(ex, 200, repoJson("RepoA", "${baseUrl()}/a/plugins.json"))
        }
        server.createContext("/a/plugins.json") { ex ->
            sendJson(ex, 200, pluginListJson("AlphaPlugin"))
        }
        server.createContext("/b/repo.json") { ex ->
            bStarted.countDown()
            releaseB.await(5, TimeUnit.SECONDS)
            sendJson(ex, 200, repoJson("RepoB", "${baseUrl()}/b/plugins.json"))
        }
        server.createContext("/b/plugins.json") { ex ->
            sendJson(ex, 200, pluginListJson("BetaPlugin"))
        }
        server.start()

        val vm = PluginsViewModel()
        val ctx = AndroidRuntime.context
        val repoA = repo("RepoA", "/a/repo.json")
        val repoB = repo("RepoB", "/b/repo.json")

        vm.updatePluginList(ctx, listOf(repoA)).join()
        flushMainThread()
        assertEquals(PluginLoadState.Ready, vm.loadState.value)

        vm.search("Alpha")
        flushMainThread()

        val filteredEmissions = CopyOnWriteArrayList<PluginViewDataUpdate>()
        val filteredObserver = Observer<PluginViewDataUpdate> { filteredEmissions.add(it) }
        val stateEmissions = CopyOnWriteArrayList<PluginLoadState>()
        val stateObserver = Observer<PluginLoadState> { stateEmissions.add(it) }

        EventQueue.invokeAndWait {
            vm.filteredPlugins.observeForever(filteredObserver)
            vm.loadState.observeForever(stateObserver)
        }
        try {
            filteredEmissions.clear()
            stateEmissions.clear()

            vm.resetQuery()
            flushMainThread()
            assertTrue(filteredEmissions.isEmpty(), "resetQuery must not post stale items")

            val jobB = vm.updatePluginList(ctx, listOf(repoB))
            assertTrue(bStarted.await(5, TimeUnit.SECONDS), "RepoB fetch did not start")
            flushMainThread()

            assertEquals(PluginLoadState.Loading, vm.loadState.value)
            assertTrue(stateEmissions.contains(PluginLoadState.Loading))

            releaseB.countDown()
            jobB.join()
            flushMainThread()

            assertEquals(PluginLoadState.Ready, vm.loadState.value)
            assertEquals(
                listOf("BetaPlugin"),
                vm.filteredPlugins.value?.second?.map { it.pluginWrapper.plugin.internalName },
            )
        } finally {
            releaseB.countDown()
            EventQueue.invokeAndWait {
                vm.filteredPlugins.removeObserver(filteredObserver)
                vm.loadState.removeObserver(stateObserver)
            }
        }
    }

    @Test
    fun errorAndEmptyRepositoryAreDifferentiated() = runBlocking {
        server.createContext("/gone/repo.json") { ex ->
            sendJson(ex, 404, "not found")
        }
        server.createContext("/broken/repo.json") { ex ->
            sendJson(ex, 200, "<html>not a repo</html>")
        }
        server.createContext("/empty/repo.json") { ex ->
            sendJson(ex, 200, repoJson("EmptyRepo", null))
        }
        server.start()

        val vm = PluginsViewModel()
        val ctx = AndroidRuntime.context

        vm.updatePluginList(ctx, listOf(repo("Gone", "/gone/repo.json"))).join()
        flushMainThread()
        val goneState = assertIs<PluginLoadState.Error>(vm.loadState.value)
        assertEquals("gone", goneState.problem)
        assertTrue(vm.filteredPlugins.value?.second.orEmpty().isEmpty())

        vm.updatePluginList(ctx, listOf(repo("Broken", "/broken/repo.json"))).join()
        flushMainThread()
        val brokenState = assertIs<PluginLoadState.Error>(vm.loadState.value)
        assertEquals("broken", brokenState.problem)
        assertTrue(vm.filteredPlugins.value?.second.orEmpty().isEmpty())

        vm.updatePluginList(ctx, listOf(repo("Empty", "/empty/repo.json"))).join()
        flushMainThread()
        assertEquals(PluginLoadState.Ready, vm.loadState.value)
        assertTrue(vm.filteredPlugins.value?.second.orEmpty().isEmpty())
    }

    @Test
    fun forceRefreshBypassesCacheAndRecoversAfterError() = runBlocking {
        val repoHits = AtomicInteger(0)
        server.createContext("/flaky/repo.json") { ex ->
            if (repoHits.incrementAndGet() == 1) {
                sendJson(ex, 404, "temporarily missing", cacheControl = "max-age=3600")
            } else {
                sendJson(ex, 200, repoJson("Flaky", "${baseUrl()}/flaky/plugins.json"), cacheControl = "max-age=3600")
            }
        }
        server.createContext("/flaky/plugins.json") { ex ->
            sendJson(ex, 200, pluginListJson("RecoveredPlugin"))
        }
        server.start()

        val vm = PluginsViewModel()
        val ctx = AndroidRuntime.context
        val flakyRepo = repo("Flaky", "/flaky/repo.json")

        vm.updatePluginList(ctx, listOf(flakyRepo)).join()
        flushMainThread()
        val err = assertIs<PluginLoadState.Error>(vm.loadState.value)
        assertEquals("gone", err.problem)
        assertEquals(1, repoHits.get())

        vm.updatePluginList(ctx, listOf(flakyRepo), forceRefresh = true).join()
        flushMainThread()
        assertEquals(2, repoHits.get(), "forceRefresh must bypass HTTP cache")
        assertEquals(PluginLoadState.Ready, vm.loadState.value)
        assertEquals(
            listOf("RecoveredPlugin"),
            vm.filteredPlugins.value?.second?.map { it.pluginWrapper.plugin.internalName },
        )
        assertNull(RepositoryManager.problems[flakyRepo.url])
    }

    @Test
    fun partialFailureInMultiRepoLoadStillRendersSuccessfulPluginsAsReady() = runBlocking {
        server.createContext("/gone/repo.json") { ex ->
            sendJson(ex, 404, "not found")
        }
        server.createContext("/ok/repo.json") { ex ->
            sendJson(ex, 200, repoJson("Ok", "${baseUrl()}/ok/plugins.json"))
        }
        server.createContext("/ok/plugins.json") { ex ->
            sendJson(ex, 200, pluginListJson("WorkingPlugin"))
        }
        server.start()

        val vm = PluginsViewModel()
        val ctx = AndroidRuntime.context
        val goneRepo = repo("Gone", "/gone/repo.json")
        val okRepo = repo("Ok", "/ok/repo.json")

        vm.updatePluginList(ctx, listOf(goneRepo, okRepo)).join()
        flushMainThread()

        assertEquals(PluginLoadState.Ready, vm.loadState.value)
        assertEquals(
            listOf("WorkingPlugin"),
            vm.filteredPlugins.value?.second?.map { it.pluginWrapper.plugin.internalName },
        )
    }

    @Test
    fun cancelLoadCancelsInFlightFetchWithoutPopulatingResults() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        server.createContext("/cancel/repo.json") { ex ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            sendJson(ex, 200, repoJson("Cancel", "${baseUrl()}/cancel/plugins.json"))
        }
        server.createContext("/cancel/plugins.json") { ex ->
            sendJson(ex, 200, pluginListJson("CancelledPlugin"))
        }
        server.start()

        val vm = PluginsViewModel()
        val ctx = AndroidRuntime.context
        val cancelRepo = repo("Cancel", "/cancel/repo.json")

        val job = vm.updatePluginList(ctx, listOf(cancelRepo))
        assertTrue(started.await(5, TimeUnit.SECONDS))

        vm.cancelLoad()
        assertTrue(job.isCancelled)

        release.countDown()
        job.join()
        flushMainThread()

        assertFalse(
            vm.filteredPlugins.value?.second.orEmpty().any { it.pluginWrapper.plugin.internalName == "CancelledPlugin" },
            "cancelled fetch must not populate filteredPlugins",
        )
    }
}
