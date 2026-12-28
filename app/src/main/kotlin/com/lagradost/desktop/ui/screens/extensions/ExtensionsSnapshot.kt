package com.lagradost.desktop.ui.screens.extensions

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginWrapper
import com.lagradost.cloudstream3.ui.settings.extensions.PluginViewData
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.net.ExtensionIcons
import com.lagradost.desktop.sandbox.PluginSandbox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private val EXTENSION_SUFFIX_REGEX = Regex("""(\.-?\d+)?\.(cs3|jar)$""", RegexOption.IGNORE_CASE)

/** Strips trailing `.cs3` / `.jar` (and optional numeric hash suffix like `.-2008229843.cs3`) from a plugin display name. */
internal fun stripExtensionDisplayName(name: String): String =
    name.replace(EXTENSION_SUFFIX_REGEX, "")

/** Normalizes a plugin name for duplicate-install detection across repositories. */
internal fun normalizedExtensionIdentity(name: String): String =
    stripExtensionDisplayName(name).trim().lowercase()

/** Maps normalized extension names to how many distinct installed plugin files share that name (entries >= 2 are duplicates). */
internal fun duplicateInstalledCounts(installedPlugins: List<PluginData>?): Map<String, Int> {
    if (installedPlugins.isNullOrEmpty()) return emptyMap()
    val filesByName = HashMap<String, HashSet<String>>()
    for (data in installedPlugins) {
        val key = normalizedExtensionIdentity(data.internalName)
        if (key.isEmpty()) continue
        filesByName.getOrPut(key) { HashSet(2) }.add(data.filePath.lowercase())
    }
    return buildMap {
        for ((k, files) in filesByName) {
            if (files.size >= 2) put(k, files.size)
        }
    }
}

/** Precomputed immutable presentation model for a single extension card, built on [Dispatchers.IO]. */
internal data class PluginCardUiModel(
    val item: PluginViewData,
    val key: String,
    val displayName: String,
    val about: String,
    val iconUrl: String?,
    val installedData: PluginData?,
    val installedFile: File?,
    val isTrusted: Boolean,
    val syncData: PluginData?,
    val sandboxedPath: String?,
    val hasSettings: Boolean,
    val sandboxPlacement: Isolation.Where?,
    val reasonInApp: String?,
    val sourceCount: Int,
    val duplicateCount: Int = 0,
)

/** Precomputed immutable snapshot for [ExtensionsScreen], built off the Compose UI thread. */
internal data class ExtensionsScreenSnapshot(
    val selected: String? = null,
    val installedCount: Int? = null,
    val cards: List<PluginCardUiModel> = emptyList(),
)

/** Injectable collaborators for [buildExtensionsSnapshot] so unit tests can run without global runtime state. */
internal class ExtensionsSnapshotDependencies(
    val getPluginsOnline: () -> Array<PluginData> = { PluginManager.getPluginsOnline() },
    val getPluginsLocal: () -> Array<PluginData> = { PluginManager.getPluginsLocal() },
    val isTrusted: (PluginData, File?) -> Boolean = { data, file -> PluginSandbox.isTrusted(data, file) },
    val sandboxedPathFor: (String) -> String? = { urlOrPath -> Isolation.sandboxedPathFor(urlOrPath) },
    val hasSandboxedSettings: (String) -> Boolean = { path -> Isolation.hasSettings(path) },
    val hasInAppSettings: (String) -> Boolean = { url ->
        runCatching {
            val instance = (PluginManager.urlPlugins[url] ?: PluginManager.plugins[url]) as? Plugin
            instance?.openSettings != null
        }.getOrDefault(false)
    },
    val whereIs: (String) -> Isolation.Where? = { path -> Isolation.whereIs(path) },
    val reasonInApp: (String) -> String? = { path -> Isolation.reasonInApp(path) },
    val isolationEnabled: () -> Boolean = { Isolation.enabledSetting() },
    val sourceCountsByPlugin: () -> Map<String, Int> = {
        runCatching {
            APIHolder.allProviders.toList()
                .mapNotNull { it.sourcePlugin }
                .groupingBy { it }
                .eachCount()
        }.getOrDefault(emptyMap())
    },
    val isWindows: () -> Boolean = { DesktopPlatform.isWindows },
    val iconForFile: (String) -> String? = { filePath -> ExtensionIcons.iconForFile(filePath) },
) {
    companion object {
        val Default = ExtensionsSnapshotDependencies()
    }
}

/**
 * Builds an immutable [ExtensionsScreenSnapshot] on [dispatcher] (default [Dispatchers.IO]).
 *
 * Installed plugins are fetched and indexed once per snapshot build rather than once per card.
 * Checks coroutine cancellation between cards so superseded jobs stop promptly.
 */
internal suspend fun buildExtensionsSnapshot(
    items: List<PluginViewData>,
    selected: String?,
    local: Boolean,
    deps: ExtensionsSnapshotDependencies = ExtensionsSnapshotDependencies.Default,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): ExtensionsScreenSnapshot = withContext(dispatcher) {
    currentCoroutineContext().ensureActive()

    val installedPlugins = runCatching {
        val online = deps.getPluginsOnline()
        val localPlugins = deps.getPluginsLocal()
        ArrayList<PluginData>(online.size + localPlugins.size).apply {
            addAll(online)
            addAll(localPlugins)
        }
    }.getOrNull()

    val installedCount = installedPlugins?.mapTo(HashSet(installedPlugins.size)) { it.filePath }?.size

    val installedByKey = if (installedPlugins != null) {
        HashMap<String, PluginData>(installedPlugins.size * 2).apply {
            for (data in installedPlugins) {
                putIfAbsent(data.filePath, data)
                val url = data.url
                if (url != null) putIfAbsent(url, data)
            }
        }
    } else {
        emptyMap()
    }

    if (items.isEmpty()) {
        return@withContext ExtensionsScreenSnapshot(
            selected = selected,
            installedCount = installedCount,
            cards = emptyList(),
        )
    }

    val isolationEnabled = deps.isolationEnabled()
    val windows = deps.isWindows()
    val sourceCounts = deps.sourceCountsByPlugin()
    val duplicateCounts = duplicateInstalledCounts(installedPlugins)

    val cards = ArrayList<PluginCardUiModel>(items.size)
    for (item in items) {
        currentCoroutineContext().ensureActive()
        val p = item.pluginWrapper.plugin
        val installedData = if (item.isDownloaded) installedByKey[p.url] else null
        val installedFile = installedData?.filePath?.let(::File)
        val sandboxed = if (item.isDownloaded) deps.sandboxedPathFor(p.url) else null
        val hasSettings = item.isDownloaded && (
            deps.hasInAppSettings(p.url) ||
                (sandboxed != null && deps.hasSandboxedSettings(sandboxed))
            )
        val isSyncExtension = (installedData?.internalName ?: p.internalName).equals("ultima", ignoreCase = true)
        val isTrusted = installedData != null && deps.isTrusted(installedData, installedFile)
        val syncData = installedData?.takeIf {
            item.isDownloaded && isSyncExtension && !isTrusted && windows && isolationEnabled
        }
        val effectivePath = installedData?.filePath ?: sandboxed ?: p.url
        val sandboxPlacement = if (item.isDownloaded) deps.whereIs(effectivePath) else null
        val reasonInApp = if (item.isDownloaded && sandboxPlacement != Isolation.Where.Sandbox) {
            deps.reasonInApp(effectivePath)
        } else {
            null
        }
        val about = p.description
            ?.takeIf { it.isNotBlank() && !it.endsWith(".cs3", true) && !it.endsWith(".jar", true) }
            ?: (p.tvTypes?.take(5)?.joinToString(" · ") ?: "")
        val iconUrl = p.iconUrl?.replace("%size%", "128")?.replace("%exact_size%", "128")
            ?: if (local) deps.iconForFile(p.url) else null

        cards.add(
            PluginCardUiModel(
                item = item,
                key = if (selected == ALL_REPOS) "${item.pluginWrapper.repositoryData.url}|${p.url}|${p.internalName}" else "${p.url}|${p.internalName}",
                displayName = stripExtensionDisplayName(p.name),
                about = about,
                iconUrl = iconUrl,
                installedData = installedData,
                installedFile = installedFile,
                isTrusted = isTrusted,
                syncData = syncData,
                sandboxedPath = sandboxed,
                hasSettings = hasSettings,
                sandboxPlacement = sandboxPlacement,
                reasonInApp = reasonInApp,
                sourceCount = if (item.isDownloaded) sourceCounts[p.url] ?: 0 else 0,
                duplicateCount = if (item.isDownloaded) {
                    duplicateCounts[normalizedExtensionIdentity(installedData?.internalName ?: p.internalName)] ?: 0
                } else 0,
            ),
        )
    }

    ExtensionsScreenSnapshot(
        selected = selected,
        installedCount = installedCount,
        cards = cards,
    )
}

/**
 * Coordinates async trust identity resolution and persistence on [ioDispatcher] with a per-card
 * in-flight guard so duplicate concurrent clicks on the same card are ignored.
 */
internal class TrustActionController(
    private val identityFor: (PluginData, File?) -> PluginSandbox.TrustedExtension? = { data, file ->
        PluginSandbox.identityFor(data, file)
    },
    private val trust: (PluginData, File?) -> PluginSandbox.TrustedExtension? = { data, file ->
        PluginSandbox.trust(data, file)
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val inFlightCards = ConcurrentHashMap<String, Any>()

    fun isInFlight(cardKey: String): Boolean = inFlightCards.containsKey(cardKey)

    private fun <T> runGuarded(
        cardKey: String,
        scope: CoroutineScope,
        work: () -> T,
        deliver: (T) -> Unit,
    ): Boolean {
        val token = Any()
        if (inFlightCards.putIfAbsent(cardKey, token) != null) return false
        scope.launch(mainDispatcher) {
            val result = withContext(ioDispatcher) { work() }
            // A dialog callback may immediately start the next action for this card.
            inFlightCards.remove(cardKey, token)
            deliver(result)
        }.invokeOnCompletion {
            // Also handles cancellation before launch, without clearing a newer action.
            inFlightCards.remove(cardKey, token)
        }
        return true
    }

    /**
     * Resolves the extension's verified identity on [ioDispatcher], then invokes [onShowConfirmation]
     * on [mainDispatcher] with the formatted source label. Returns `false` if a trust operation is
     * already in flight for [cardKey].
     */
    fun requestTrust(
        cardKey: String,
        syncData: PluginData,
        installedFile: File?,
        scope: CoroutineScope,
        onShowConfirmation: (sourceLabel: String) -> Unit,
    ): Boolean = runGuarded(cardKey, scope, { identityFor(syncData, installedFile) }) { identity ->
        val sourceLabel = identity?.url
            ?: identity?.sha256?.let { "SHA-256: ${it.take(16)}…" }
            ?: syncData.filePath
        onShowConfirmation(sourceLabel)
    }

    /**
     * Persists trust for [syncData] on [ioDispatcher] after user confirmation, then invokes
     * [onTrusted] or [onVerificationFailed] on [mainDispatcher]. Returns `false` if a trust
     * operation is already in flight for [cardKey].
     */
    fun confirmTrust(
        cardKey: String,
        syncData: PluginData,
        installedFile: File?,
        scope: CoroutineScope,
        onTrusted: (PluginSandbox.TrustedExtension) -> Unit,
        onVerificationFailed: () -> Unit,
    ): Boolean = runGuarded(cardKey, scope, { trust(syncData, installedFile) }) { entry ->
        if (entry != null) onTrusted(entry) else onVerificationFailed()
    }
}

/**
 * Coordinates screen-level extension mutations ("Update all", per-repository "Install all", and
 * per-card install/uninstall) with concurrency guards, Compose-observable busy state, and header
 * stats refresh on completion.
 */
internal class ExtensionsActionController(
    private val updateAllPlugins: suspend () -> Unit = {},
    private val downloadAllForRepo: (RepositoryData) -> Job = { CompletableDeferred(Unit) },
    private val runPluginAction: (List<RepositoryData>, PluginWrapper, Boolean) -> Job = { _, _, _ -> CompletableDeferred(Unit) },
    private val loadStats: () -> Unit = {},
    private val onError: (Throwable) -> Unit = { logError(it) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val updatingAllGuard = AtomicBoolean(false)
    private val installingReposGuard = ConcurrentHashMap.newKeySet<String>()
    private val busyCardsGuard = ConcurrentHashMap.newKeySet<String>()

    var isUpdatingAll by mutableStateOf(false)
        private set

    private var installingRepos by mutableStateOf<Set<String>>(emptySet())
    private var busyCards by mutableStateOf<Set<String>>(emptySet())

    fun isInstallingRepo(repoUrl: String): Boolean = repoUrl in installingRepos

    fun isCardBusy(cardKey: String): Boolean = cardKey in busyCards

    /**
     * Runs a serialized "Update all" pass on [ioDispatcher], then refreshes stats and invokes
     * [onAfterUpdate] on [mainDispatcher]. Returns `false` if an update is already running.
     */
    fun updateAll(
        scope: CoroutineScope,
        onAfterUpdate: () -> Unit = {},
    ): Boolean {
        if (!scope.isActive || !updatingAllGuard.compareAndSet(false, true)) return false
        isUpdatingAll = true
        scope.launch(mainDispatcher) {
            try {
                withContext(ioDispatcher) {
                    updateAllPlugins()
                }
                loadStats()
                onAfterUpdate()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onError(t)
            } finally {
                updatingAllGuard.set(false)
                isUpdatingAll = false
            }
        }
        return true
    }

    /**
     * Runs a per-repository "Install all" batch job, waits for it to finish, and refreshes header
     * stats. Returns `false` if an install batch is already running for [repo].
     */
    fun installAll(
        repo: RepositoryData,
        scope: CoroutineScope,
    ): Boolean {
        val repoUrl = repo.url
        if (!scope.isActive || !installingReposGuard.add(repoUrl)) return false
        installingRepos = installingReposGuard.toSet()
        scope.launch(mainDispatcher) {
            try {
                val job = withContext(ioDispatcher) {
                    downloadAllForRepo(repo)
                }
                job.join()
                loadStats()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onError(t)
            } finally {
                installingReposGuard.remove(repoUrl)
                installingRepos = installingReposGuard.toSet()
            }
        }
        return true
    }

    /**
     * Runs a per-card install or uninstall job, waits for completion, and refreshes header stats.
     * Returns `false` if an action is already running for [cardKey].
     */
    fun runCardAction(
        cardKey: String,
        repos: List<RepositoryData>,
        pluginWrapper: PluginWrapper,
        local: Boolean,
        scope: CoroutineScope,
    ): Boolean {
        if (!scope.isActive || !busyCardsGuard.add(cardKey)) return false
        busyCards = busyCardsGuard.toSet()
        scope.launch(mainDispatcher) {
            try {
                val job = withContext(ioDispatcher) {
                    runPluginAction(repos, pluginWrapper, local)
                }
                job.join()
                loadStats()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onError(t)
            } finally {
                busyCardsGuard.remove(cardKey)
                busyCards = busyCardsGuard.toSet()
            }
        }
        return true
    }
}
