package com.lagradost.desktop.ui.screens.extensions

import com.lagradost.cloudstream3.PROVIDER_STATUS_OK
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginWrapper
import com.lagradost.cloudstream3.plugins.SitePlugin
import com.lagradost.cloudstream3.ui.settings.extensions.PluginViewData
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.sandbox.PluginSandbox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtensionsSnapshotTest {

    private fun sitePlugin(
        name: String,
        internalName: String = name,
        url: String = "https://repo.example/$internalName.cs3",
        description: String? = null,
        tvTypes: List<String>? = null,
        iconUrl: String? = null,
    ): SitePlugin = SitePlugin(
        url = url,
        status = PROVIDER_STATUS_OK,
        version = 3,
        apiVersion = 1,
        name = name,
        internalName = internalName,
        authors = listOf("Author"),
        description = description,
        repositoryUrl = "https://repo.example/repo.json",
        tvTypes = tvTypes,
        language = "en",
        iconUrl = iconUrl,
        fileSize = 1024L,
        fileHash = null,
    )

    private fun viewData(plugin: SitePlugin, isDownloaded: Boolean = true): PluginViewData =
        PluginViewData(PluginWrapper.getLocalPluginWrapper(plugin), isDownloaded)

    @Test
    fun stripExtensionDisplayNameRemovesCs3JarAndNumericSuffixes() {
        assertEquals("Multi", stripExtensionDisplayName("Multi.cs3"))
        assertEquals("CNCVerse", stripExtensionDisplayName("CNCVerse.-2008229843.cs3"))
        assertEquals("LegacyPlugin", stripExtensionDisplayName("LegacyPlugin.42.JAR"))
        assertEquals("StreamPlay", stripExtensionDisplayName("StreamPlay.CS3"))
        assertEquals("Plain Name v2", stripExtensionDisplayName("Plain Name v2"))
    }

    @Test
    fun installedCountDeduplicatesByFilePathAndFetchesPluginListsOncePerSnapshot() = runBlocking {
        val onlineCalls = AtomicInteger(0)
        val localCalls = AtomicInteger(0)

        val sharedPath = "/data/files/Extensions/repoA/Alpha.cs3"
        val online = arrayOf(
            PluginData("Alpha", "https://repoA/Alpha.cs3", true, sharedPath, 1),
            PluginData("AlphaDup", "https://repoB/Alpha.cs3", true, sharedPath, 1),
            PluginData("Beta", "https://repoA/Beta.cs3", true, "/data/files/Extensions/repoA/Beta.cs3", 2),
        )
        val local = arrayOf(
            PluginData("AlphaLocal", null, false, sharedPath, 1),
            PluginData("Gamma", null, false, "/local/Gamma.cs3", 1),
        )

        val items = listOf(
            viewData(sitePlugin("Alpha.cs3", "Alpha", url = "https://repoA/Alpha.cs3"), isDownloaded = true),
            viewData(sitePlugin("Beta.cs3", "Beta", url = "https://repoA/Beta.cs3"), isDownloaded = true),
            viewData(sitePlugin("Gamma.cs3", "Gamma", url = "/local/Gamma.cs3"), isDownloaded = true),
            viewData(sitePlugin("NotInstalled", "NotInstalled", url = "https://repoA/NotInstalled.cs3"), isDownloaded = false),
        )

        val deps = ExtensionsSnapshotDependencies(
            getPluginsOnline = { onlineCalls.incrementAndGet(); online },
            getPluginsLocal = { localCalls.incrementAndGet(); local },
            isTrusted = { _, _ -> false },
            sandboxedPathFor = { null },
            hasSandboxedSettings = { false },
            hasInAppSettings = { false },
            whereIs = { null },
            reasonInApp = { null },
            isolationEnabled = { true },
            sourceCountsByPlugin = { emptyMap() },
            isWindows = { false },
            iconForFile = { null },
        )

        val snapshot = buildExtensionsSnapshot(
            items = items,
            selected = "__installed__",
            local = true,
            deps = deps,
        )

        assertEquals(1, onlineCalls.get(), "getPluginsOnline() should be called exactly once per snapshot")
        assertEquals(1, localCalls.get(), "getPluginsLocal() should be called exactly once per snapshot")
        assertEquals(3, snapshot.installedCount, "installedCount should deduplicate by filePath")
        assertEquals(4, snapshot.cards.size)
        assertEquals("Alpha", snapshot.cards[0].installedData?.internalName)
        assertEquals("Beta", snapshot.cards[1].installedData?.internalName)
        assertEquals("Gamma", snapshot.cards[2].installedData?.internalName)
        assertNull(snapshot.cards[3].installedData)
    }

    @Test
    fun buildExtensionsSnapshotPopulatesAllCardFieldsOnBackgroundDispatcher() = runBlocking {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-snapshot-io") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val workerThreadName = AtomicReference<String?>()
            val ultimaFile = "/data/files/Extensions/repo/Ultima.cs3"
            val otherFile = "/data/files/Extensions/repo/Other.cs3"
            val ultimaData = PluginData("Ultima", "https://repo.example/Ultima.cs3", true, ultimaFile, 5)
            val otherData = PluginData("Other", "https://repo.example/Other.cs3", true, otherFile, 2)

            val items = listOf(
                viewData(
                    sitePlugin(
                        name = "Ultima.-12345.cs3",
                        internalName = "Ultima",
                        url = "https://repo.example/Ultima.cs3",
                        description = "Ultima.-12345.cs3",
                        tvTypes = listOf("Movie", "TvSeries"),
                        iconUrl = "https://cdn.example/icon-%size%.png",
                    ),
                    isDownloaded = true,
                ),
                viewData(
                    sitePlugin(
                        name = "Other.cs3",
                        internalName = "Other",
                        url = otherFile,
                        description = "Custom provider",
                        iconUrl = null,
                    ),
                    isDownloaded = true,
                ),
            )

            var trustFlag = false
            val deps = ExtensionsSnapshotDependencies(
                getPluginsOnline = {
                    workerThreadName.set(Thread.currentThread().name)
                    arrayOf(ultimaData, otherData)
                },
                getPluginsLocal = { emptyArray() },
                isTrusted = { data, _ -> data.internalName == "Ultima" && trustFlag },
                sandboxedPathFor = { url -> if (url == ultimaData.url) ultimaFile else null },
                hasSandboxedSettings = { path -> path == ultimaFile },
                hasInAppSettings = { url -> url == otherFile },
                whereIs = { path -> if (path == ultimaFile) Isolation.Where.Sandbox else null },
                reasonInApp = { path -> if (path == otherFile) "trusted" else null },
                isolationEnabled = { true },
                sourceCountsByPlugin = { mapOf(ultimaData.url!! to 3, otherFile to 1) },
                isWindows = { true },
                iconForFile = { path -> if (path == otherFile) "https://cdn.example/other.png" else null },
            )

            val untrustedSnapshot = buildExtensionsSnapshot(
                items = items,
                selected = "__installed__",
                local = true,
                deps = deps,
                dispatcher = ioDispatcher,
            )

            assertTrue(workerThreadName.get()?.startsWith("test-snapshot-io") == true)
            assertEquals("__installed__", untrustedSnapshot.selected)
            assertEquals(2, untrustedSnapshot.installedCount)

            val ultimaCard = untrustedSnapshot.cards[0]
            assertEquals("Ultima", ultimaCard.displayName)
            assertEquals("Movie · TvSeries", ultimaCard.about)
            assertEquals("https://cdn.example/icon-128.png", ultimaCard.iconUrl)
            assertFalse(ultimaCard.isTrusted)
            assertEquals(ultimaData, ultimaCard.syncData)
            assertEquals(File(ultimaFile), ultimaCard.installedFile)
            assertEquals(ultimaFile, ultimaCard.sandboxedPath)
            assertTrue(ultimaCard.hasSettings)
            assertEquals(Isolation.Where.Sandbox, ultimaCard.sandboxPlacement)
            assertNull(ultimaCard.reasonInApp)
            assertEquals(3, ultimaCard.sourceCount)

            val otherCard = untrustedSnapshot.cards[1]
            assertEquals("Other", otherCard.displayName)
            assertEquals("Custom provider", otherCard.about)
            assertEquals("https://cdn.example/other.png", otherCard.iconUrl)
            assertNull(otherCard.syncData)
            assertTrue(otherCard.hasSettings)
            assertNull(otherCard.sandboxPlacement)
            assertEquals("trusted", otherCard.reasonInApp)
            assertEquals(1, otherCard.sourceCount)

            // After trusting Ultima, rebuilding the snapshot clears syncData and flips isTrusted to true.
            trustFlag = true
            val trustedSnapshot = buildExtensionsSnapshot(
                items = items,
                selected = "__installed__",
                local = true,
                deps = deps,
                dispatcher = ioDispatcher,
            )
            assertTrue(trustedSnapshot.cards[0].isTrusted)
            assertNull(trustedSnapshot.cards[0].syncData)
        } finally {
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun supersededSnapshotBuildCancelsCleanly() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val cardsVisited = AtomicInteger(0)

        val items = (1..20).map { i ->
            viewData(sitePlugin("Ext$i.cs3", "Ext$i", url = "https://repo.example/Ext$i.cs3"), isDownloaded = true)
        }

        val deps = ExtensionsSnapshotDependencies(
            getPluginsOnline = {
                started.complete(Unit)
                runBlocking { gate.await() }
                emptyArray()
            },
            getPluginsLocal = { emptyArray() },
            isTrusted = { _, _ -> false },
            sandboxedPathFor = {
                cardsVisited.incrementAndGet()
                null
            },
            hasSandboxedSettings = { false },
            hasInAppSettings = { false },
            whereIs = { null },
            reasonInApp = { null },
            isolationEnabled = { true },
            sourceCountsByPlugin = { emptyMap() },
            isWindows = { false },
            iconForFile = { null },
        )

        val job = async(Dispatchers.Default) {
            buildExtensionsSnapshot(items = items, selected = "repoA", local = false, deps = deps)
        }
        withTimeout(2_000) { started.await() }
        job.cancel(CancellationException("superseded"))
        gate.complete(Unit)

        val result = runCatching { job.await() }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(0, cardsVisited.get(), "Cancelled snapshot build should not process cards after cancellation")
    }

    @Test
    fun confirmationStartedByDialogKeepsItsGuardUntilPersistenceEnds() {
        val tasks = java.util.ArrayDeque<Runnable>()
        val dispatcher = java.util.concurrent.Executor { tasks.addLast(it) }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val data = PluginData("Example", null, false, "/ext/Example.cs3", 1)
        val controller = TrustActionController(
            identityFor = { _, _ -> null },
            trust = { _, _ -> null },
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )
        try {
            var started = false
            var complete = false
            assertTrue(controller.requestTrust("card", data, null, scope) {
                started = controller.confirmTrust("card", data, null, scope, {}, {
                    complete = !controller.isInFlight("card")
                })
            })
            tasks.removeFirst().run()
            assertTrue(started)
            assertTrue(controller.isInFlight("card"))
            assertFalse(controller.requestTrust("card", data, null, scope) {})
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            assertTrue(complete)
            scope.cancel()
            controller.requestTrust("card", data, null, scope) { error("cancelled") }
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            assertFalse(controller.isInFlight("card"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun trustActionControllerOffloadsIdentityAndPersistenceWithPerCardGuard() = runBlocking {
        val ioExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "test-trust-io") }
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-trust-main") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val identityGate = CompletableDeferred<Unit>()
            val trustGate = CompletableDeferred<Unit>()
            val identityCalls = AtomicInteger(0)
            val trustCalls = AtomicInteger(0)
            val identityThread = AtomicReference<String?>()
            val dialogThread = AtomicReference<String?>()
            val trustThread = AtomicReference<String?>()
            val callbackThread = AtomicReference<String?>()
            val trustRevision = AtomicInteger(0)

            val syncData = PluginData("Ultima", "https://repo.example/Ultima.cs3", true, "/ext/Ultima.cs3", 1)
            val otherData = PluginData("Ultima", null, false, "/ext/UltimaLocal.cs3", 1)
            val expectedEntry = PluginSandbox.TrustedExtension("Ultima", url = syncData.url)
            val localHashEntry = PluginSandbox.TrustedExtension("Ultima", sha256 = "0123456789abcdef0123456789abcdef")

            val controller = TrustActionController(
                identityFor = { data, _ ->
                    identityCalls.incrementAndGet()
                    identityThread.set(Thread.currentThread().name)
                    if (data == syncData) {
                        runBlocking { identityGate.await() }
                        expectedEntry
                    } else {
                        localHashEntry
                    }
                },
                trust = { data, _ ->
                    trustCalls.incrementAndGet()
                    trustThread.set(Thread.currentThread().name)
                    if (data == syncData) {
                        runBlocking { trustGate.await() }
                        expectedEntry
                    } else {
                        null
                    }
                },
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
            )

            val dialogShown = CompletableDeferred<String>()
            assertTrue(
                controller.requestTrust("card-1", syncData, File(syncData.filePath), scope) { label ->
                    dialogThread.set(Thread.currentThread().name)
                    dialogShown.complete(label)
                },
            )
            assertTrue(controller.isInFlight("card-1"))
            // Duplicate concurrent click on same card is ignored
            assertFalse(controller.requestTrust("card-1", syncData, File(syncData.filePath), scope) {})

            // A different card is NOT blocked by card-1
            val otherDialogShown = CompletableDeferred<String>()
            assertTrue(
                controller.requestTrust("card-2", otherData, File(otherData.filePath), scope) { label ->
                    otherDialogShown.complete(label)
                },
            )
            assertEquals("SHA-256: 0123456789abcdef…", withTimeout(2_000) { otherDialogShown.await() })
            assertFalse(controller.isInFlight("card-2"))

            // Release card-1 identity lookup
            identityGate.complete(Unit)
            assertEquals("https://repo.example/Ultima.cs3", withTimeout(2_000) { dialogShown.await() })
            assertTrue(identityThread.get()?.startsWith("test-trust-io") == true)
            assertTrue(dialogThread.get()?.startsWith("test-trust-main") == true)
            assertFalse(controller.isInFlight("card-1"))

            // Confirm trust on card-1
            val trustedDone = CompletableDeferred<Unit>()
            assertTrue(
                controller.confirmTrust(
                    cardKey = "card-1",
                    syncData = syncData,
                    installedFile = File(syncData.filePath),
                    scope = scope,
                    onTrusted = {
                        callbackThread.set(Thread.currentThread().name)
                        trustRevision.incrementAndGet()
                        trustedDone.complete(Unit)
                    },
                    onVerificationFailed = {},
                ),
            )
            assertTrue(controller.isInFlight("card-1"))
            // Duplicate concurrent confirmation on same card is ignored
            assertFalse(controller.confirmTrust("card-1", syncData, File(syncData.filePath), scope, {}, {}))

            trustGate.complete(Unit)
            withTimeout(2_000) { trustedDone.await() }
            assertTrue(trustThread.get()?.startsWith("test-trust-io") == true)
            assertTrue(callbackThread.get()?.startsWith("test-trust-main") == true)
            assertEquals(1, trustRevision.get())
            assertEquals(2, identityCalls.get())
            assertEquals(1, trustCalls.get())
            assertFalse(controller.isInFlight("card-1"))

            // Verification failure on card-2 calls onVerificationFailed without incrementing trustRevision
            val failedDone = CompletableDeferred<Unit>()
            assertTrue(
                controller.confirmTrust(
                    cardKey = "card-2",
                    syncData = otherData,
                    installedFile = File(otherData.filePath),
                    scope = scope,
                    onTrusted = { trustRevision.incrementAndGet() },
                    onVerificationFailed = { failedDone.complete(Unit) },
                ),
            )
            withTimeout(2_000) { failedDone.await() }
            assertEquals(1, trustRevision.get(), "trustRevision must not increment when trust verification fails")
            assertFalse(controller.isInFlight("card-2"))
        } finally {
            scope.cancel()
            ioDispatcher.close()
            mainDispatcher.close()
            ioExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun extensionsActionControllerSerializesUpdateAllAndRefreshesStats() = runBlocking {
        val ioExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "test-ext-io") }
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-ext-main") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val updateGate = CompletableDeferred<Unit>()
            val updateStarted = CompletableDeferred<Unit>()
            val updateCalls = AtomicInteger(0)
            val statsCalls = AtomicInteger(0)
            val afterUpdateCalls = AtomicInteger(0)
            val updateThread = AtomicReference<String?>()
            val afterUpdateDone = CompletableDeferred<Unit>()

            val controller = ExtensionsActionController(
                updateAllPlugins = {
                    updateCalls.incrementAndGet()
                    updateThread.set(Thread.currentThread().name)
                    updateStarted.complete(Unit)
                    updateGate.await()
                },
                loadStats = { statsCalls.incrementAndGet() },
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
            )

            assertFalse(controller.isUpdatingAll)
            assertTrue(
                controller.updateAll(scope) {
                    afterUpdateCalls.incrementAndGet()
                    afterUpdateDone.complete(Unit)
                },
            )
            assertTrue(controller.isUpdatingAll)
            withTimeout(2_000) { updateStarted.await() }

            // Duplicate concurrent click must be ignored while update is running
            assertFalse(controller.updateAll(scope) { afterUpdateCalls.incrementAndGet() })
            assertEquals(1, updateCalls.get())

            updateGate.complete(Unit)
            withTimeout(2_000) { afterUpdateDone.await() }
            // Wait for finally block on mainDispatcher
            withTimeout(2_000) { scope.launch(mainDispatcher) {}.join() }

            assertFalse(controller.isUpdatingAll)
            assertEquals(1, updateCalls.get())
            assertEquals(1, statsCalls.get())
            assertEquals(1, afterUpdateCalls.get())
            assertTrue(updateThread.get()?.startsWith("test-ext-io") == true)

            // Subsequent click after completion is accepted again
            val secondDone = CompletableDeferred<Unit>()
            assertTrue(controller.updateAll(scope) { secondDone.complete(Unit) })
            withTimeout(2_000) { secondDone.await() }
            withTimeout(2_000) { scope.launch(mainDispatcher) {}.join() }
            assertFalse(controller.isUpdatingAll)
            assertEquals(2, updateCalls.get())
            assertEquals(2, statsCalls.get())
        } finally {
            scope.cancel()
            ioDispatcher.close()
            mainDispatcher.close()
            ioExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun extensionsActionControllerResetsUpdateAllBusyStateOnFailure() = runBlocking {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-ext-err-io") }
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-ext-err-main") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val errorSeen = CompletableDeferred<Throwable>()
            val statsCalls = AtomicInteger(0)
            val controller = ExtensionsActionController(
                updateAllPlugins = { throw IllegalStateException("network down") },
                loadStats = { statsCalls.incrementAndGet() },
                onError = { errorSeen.complete(it) },
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
            )

            assertTrue(controller.updateAll(scope))
            val err = withTimeout(2_000) { errorSeen.await() }
            withTimeout(2_000) { scope.launch(mainDispatcher) {}.join() }

            assertEquals("network down", err.message)
            assertFalse(controller.isUpdatingAll)
            assertEquals(0, statsCalls.get())
        } finally {
            scope.cancel()
            ioDispatcher.close()
            mainDispatcher.close()
            ioExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun extensionsActionControllerTracksPerRepoInstallAllAndRefreshesStats() = runBlocking {
        val ioExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "test-repo-io") }
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-repo-main") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val repoA = RepositoryData("Repo A", "https://repo-a.example/repo.json")
            val repoB = RepositoryData("Repo B", "https://repo-b.example/repo.json")
            val jobA = CompletableDeferred<Unit>()
            val jobB = CompletableDeferred<Unit>()
            val statsCalls = AtomicInteger(0)
            val downloadCalls = AtomicInteger(0)

            val controller = ExtensionsActionController(
                downloadAllForRepo = { repo ->
                    downloadCalls.incrementAndGet()
                    if (repo.url == repoA.url) jobA else jobB
                },
                loadStats = { statsCalls.incrementAndGet() },
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
            )

            assertTrue(controller.installAll(repoA, scope))
            assertTrue(controller.isInstallingRepo(repoA.url))
            assertFalse(controller.isInstallingRepo(repoB.url))

            // Duplicate click on repoA is ignored
            assertFalse(controller.installAll(repoA, scope))

            // Independent repoB can run concurrently
            assertTrue(controller.installAll(repoB, scope))
            assertTrue(controller.isInstallingRepo(repoB.url))

            // Complete repoB first
            jobB.complete(Unit)
            withTimeout(2_000) {
                while (controller.isInstallingRepo(repoB.url)) {
                    scope.launch(mainDispatcher) {}.join()
                }
            }
            assertFalse(controller.isInstallingRepo(repoB.url))
            assertTrue(controller.isInstallingRepo(repoA.url))
            assertEquals(1, statsCalls.get())

            // Complete repoA
            jobA.complete(Unit)
            withTimeout(2_000) {
                while (controller.isInstallingRepo(repoA.url)) {
                    scope.launch(mainDispatcher) {}.join()
                }
            }
            assertFalse(controller.isInstallingRepo(repoA.url))
            assertEquals(2, statsCalls.get())
            assertEquals(2, downloadCalls.get())
        } finally {
            scope.cancel()
            ioDispatcher.close()
            mainDispatcher.close()
            ioExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun extensionsActionControllerTracksPerCardInstallUninstallAndRefreshesStats() = runBlocking {
        val ioExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "test-card-io") }
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-card-main") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val repo = RepositoryData("Repo", "https://repo.example/repo.json")
            val wrapper1 = PluginWrapper.getLocalPluginWrapper(sitePlugin("Ext1", "Ext1", url = "https://repo.example/Ext1.cs3"))
            val wrapper2 = PluginWrapper.getLocalPluginWrapper(sitePlugin("Ext2", "Ext2", url = "https://repo.example/Ext2.cs3"))
            val job1 = CompletableDeferred<Unit>()
            val job2 = CompletableDeferred<Unit>()
            val statsCalls = AtomicInteger(0)
            val actionCalls = AtomicInteger(0)

            val controller = ExtensionsActionController(
                runPluginAction = { _, wrapper, _ ->
                    actionCalls.incrementAndGet()
                    if (wrapper.plugin.internalName == "Ext1") job1 else job2
                },
                loadStats = { statsCalls.incrementAndGet() },
                ioDispatcher = ioDispatcher,
                mainDispatcher = mainDispatcher,
            )

            assertTrue(controller.runCardAction("card-1", listOf(repo), wrapper1, local = true, scope = scope))
            assertTrue(controller.isCardBusy("card-1"))
            assertFalse(controller.isCardBusy("card-2"))

            // Duplicate click on card-1 is ignored
            assertFalse(controller.runCardAction("card-1", listOf(repo), wrapper1, local = true, scope = scope))

            // card-2 is independent and accepted
            assertTrue(controller.runCardAction("card-2", listOf(repo), wrapper2, local = false, scope = scope))
            assertTrue(controller.isCardBusy("card-2"))

            job1.complete(Unit)
            withTimeout(2_000) {
                while (controller.isCardBusy("card-1")) {
                    scope.launch(mainDispatcher) {}.join()
                }
            }
            assertFalse(controller.isCardBusy("card-1"))
            assertTrue(controller.isCardBusy("card-2"))
            assertEquals(1, statsCalls.get())

            job2.complete(Unit)
            withTimeout(2_000) {
                while (controller.isCardBusy("card-2")) {
                    scope.launch(mainDispatcher) {}.join()
                }
            }
            assertFalse(controller.isCardBusy("card-2"))
            assertEquals(2, statsCalls.get())
            assertEquals(2, actionCalls.get())
        } finally {
            scope.cancel()
            ioDispatcher.close()
            mainDispatcher.close()
            ioExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }
}
