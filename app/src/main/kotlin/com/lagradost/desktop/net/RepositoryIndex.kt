package com.lagradost.desktop.net

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** The repository installer in a worker can only edit its own preferences. Import the
 * public index in the host without granting plugins write access to host preferences. */
internal object RepositoryIndex {
    private const val BASE = "https://raw.githubusercontent.com/self-similarity/MegaRepo/builds/"
    private const val INDEX = "https://raw.githubusercontent.com/recloudstream/cs-repos/master/repos-db.json"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    val revision = MutableStateFlow(0)

    @Synchronized
    fun onAdded(url: String?) {
        val canonical = url?.replace("/refs/heads/", "/")
        if (canonical != BASE + "repo.json" && canonical != BASE + "MegaProvider.cs3") return
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                val existing = RepositoryManager.getRepositories().map { it.url }.toSet()
                val slots = Semaphore(5)
                val indexText = app.get(INDEX, timeout = 15).text
                ensureActive()
                val additions = supervisorScope {
                    parse(indexText).filterNot { it in existing }.map { repoUrl ->
                        async {
                            slots.withPermit {
                                try {
                                    if (!PrivateNetworkGuard.isAllowed(repoUrl)) return@withPermit null
                                    val repo = RepositoryManager.parseRepository(repoUrl) ?: return@withPermit null
                                    RepositoryData(repo.iconUrl, repo.name, repoUrl)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
                ensureActive()
                if (additions.isNotEmpty()) {
                    RepositoryManager.addMissing(additions)
                    revision.update { it + 1 }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("RepositoryIndex", "Could not load the repository list", e)
            }
        }
    }

    internal fun parse(text: String): List<String> {
        val root = mapper.readTree(text)?.takeIf { it.isArray } ?: return emptyList()
        return root.mapNotNull { (if (it.isObject) it.get("url") else it)?.textValue() }
            .filter { it.startsWith("https://") }.distinct().take(150)
    }
}
