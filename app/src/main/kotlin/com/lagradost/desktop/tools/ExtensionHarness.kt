package com.lagradost.desktop.tools

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.ErrorEvent
import com.lagradost.cloudstream3.ui.player.StatusEvent
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.DesktopPlatform
import com.lagradost.desktop.player.Mpv
import com.lagradost.desktop.player.MpvPlayer
import com.lagradost.desktop.player.VideoProxyRouter
import com.lagradost.desktop.runtime.LogBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.awt.GraphicsEnvironment
import java.io.File
import java.net.URI
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end test harness of the extension system: downloads real plugins from repositories through
 * the ported RepositoryManager/PluginManager and exercises their providers, settings pages,
 * loopback proxies, and bounded headless playback.
 *
 * Usage: ExtensionHarness <dataDir> <repos: official,phisher,megix,cnc,raghav|local|all> [load|full|audit|settings|live|episodes] [pluginFilter...]
 */
object ExtensionHarness {
    val REPOS = linkedMapOf(
        "official" to "https://raw.githubusercontent.com/recloudstream/extensions/master/repo.json",
        "phisher" to "https://raw.githubusercontent.com/phisher98/cloudstream-extensions-phisher/refs/heads/builds/repo.json",
        "megix" to "https://raw.githubusercontent.com/SaurabhKaperwan/CSX/builds/CS.json",
        "cnc" to "https://raw.githubusercontent.com/NivinCNC/CNCVerse-Cloud-Stream-Extension/refs/heads/builds/CNC.json",
        "raghav" to "https://raw.githubusercontent.com/KSHITIJ8473/raghav/builds/repo.json",
    )

    data class ProviderResult(
        val name: String,
        var mainPage: String = "-",
        var search: String = "-",
        var load: String = "-",
        var links: String = "-",
        var play: String = "-",
        var mpv: String = "-",
    )

    private val mpvProbeSemaphore = Semaphore(2)

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val runStartMs = System.currentTimeMillis()
        MpvPlayer.headless = true
        val dataDir = File(args.getOrNull(0) ?: "build/harness-data")
        val repoKeys = (args.getOrNull(1) ?: "all").let { if (it == "all") REPOS.keys.toList() else it.split(",") }
        val mode = args.getOrNull(2) ?: "load"
        val filters = args.drop(3).map { it.lowercase() }
        val budgetSeconds = System.getProperty("harness.budgetSeconds")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val deadlineMs = if (budgetSeconds > 0L) runStartMs + budgetSeconds * 1000L else Long.MAX_VALUE
        val timedOut = AtomicBoolean(false)

        val activity = DesktopBootstrap.init(dataDir)
        DesktopBootstrap.onCreate(activity, loadPlugins = false, activityLifecycle = false)

        val runtime = HarnessRuntimeSnapshot(
            os = System.getProperty("os.name") ?: "unknown",
            isWindows = DesktopPlatform.isWindows,
            pluginSandboxState = com.lagradost.desktop.sandbox.PluginSandbox.state.toString(),
            isolationEnabled = com.lagradost.desktop.isolate.Isolation.enabledSetting(),
            fallbackAllowed = com.lagradost.desktop.isolate.Isolation.fallbackAllowed(),
            appContainerAvailable = com.lagradost.desktop.isolate.AppContainerLauncher.available,
            awtHeadless = GraphicsEnvironment.isHeadless(),
            mpvAvailable = Mpv.unavailableReason == null,
        )
        println(
            "== Runtime: PluginSandbox=${runtime.pluginSandboxState}, Isolation=${runtime.isolationEnabled}, " +
                "FallbackAllowed=${runtime.fallbackAllowed}, AppContainer=${runtime.appContainerAvailable}, " +
                "AwtHeadless=${runtime.awtHeadless}, MpvAvailable=${runtime.mpvAvailable}"
        )

        val pluginChecks = installPluginsDetailed(activity, repoKeys, filters)
        println()
        println("== Plugin load results")
        pluginChecks.sortedBy { it.key }.forEach { println("   ${it.key}: ${it.status} (${it.detail})") }
        val failed = pluginChecks.count { it.status != "OK" }
        println("   loaded ${pluginChecks.size - failed}/${pluginChecks.size}, providers: ${APIHolder.apis.size}, extractors: ${com.lagradost.cloudstream3.utils.extractorApis.size}")

        val settingsChecks = if (mode == "audit" || mode == "settings") {
            testSettingsPages(activity, dataDir, deadlineMs, timedOut)
        } else {
            emptyList()
        }
        val providerChecks = if (mode == "full" || mode == "audit") {
            testProviders(APIHolder.apis.toList(), deadlineMs, timedOut)
        } else {
            emptyList()
        }
        if (mode == "live") liveScan(APIHolder.apis.toList())
        if (mode == "episodes") episodeDump(APIHolder.apis.toList())

        val sandboxEvents = com.lagradost.desktop.sandbox.PluginSandbox.events()
        println()
        println("== PluginSandbox events (${sandboxEvents.size})")
        for (ev in sandboxEvents) {
            println("   [${if (ev.blocked) "BLOCKED" else "AUDIT"}] ${ev.plugin}: ${ev.what}")
        }

        val logs = LogBuffer.snapshot()
        File(dataDir, "harness-log.txt").writeText(logs.joinToString("\n"))
        println("Log written to ${File(dataDir, "harness-log.txt").absolutePath}")

        val report = HarnessInvariants.buildReport(
            repoKeys = repoKeys,
            mode = mode,
            filters = filters,
            durationMs = System.currentTimeMillis() - runStartMs,
            timedOut = timedOut.get(),
            runtime = runtime,
            plugins = pluginChecks,
            settings = settingsChecks,
            providers = providerChecks,
            logLines = logs,
        )

        val jsonOut = System.getProperty("harness.jsonOut")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(dataDir, "harness-report.json")
        val junitOut = System.getProperty("harness.junitOut")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(dataDir, "harness-junit.xml")
        HarnessReportWriter.writeJson(report, jsonOut)
        HarnessReportWriter.writeJunitXml(report, junitOut)
        println("JSON report written to ${jsonOut.absolutePath}")
        println("JUnit XML written to ${junitOut.absolutePath}")

        if (report.invariants.isNotEmpty()) {
            println()
            println("== Desktop invariant failures (${report.invariants.size})")
            for (inv in report.invariants) {
                println("   [${inv.code}] ${inv.message}")
            }
            kotlin.system.exitProcess(1)
        }
        kotlin.system.exitProcess(0)
    }

    private suspend fun testSettingsPages(
        activity: com.lagradost.cloudstream3.MainActivity,
        dataDir: File,
        deadlineMs: Long,
        timedOut: AtomicBoolean,
    ): List<SettingsCheckResult> {
        val extDir = File(dataDir, "files/Extensions")
        val cs3Files = extDir.walkTopDown().filter { it.isFile && it.extension.equals("cs3", ignoreCase = true) }.sortedBy { it.name }.toList()
        println()
        println("== Settings-only instance checks under PluginSandbox (${cs3Files.size} plugins)")
        var okCount = 0
        var hasSettingsCount = 0
        var skippedCount = 0
        var failCount = 0
        val results = mutableListOf<SettingsCheckResult>()
        for (f in cs3Files) {
            if (System.currentTimeMillis() >= deadlineMs) {
                timedOut.set(true)
                println("   [budget reached] stopping remaining settings checks")
                break
            }
            val name = f.nameWithoutExtension.replace(Regex("[.]-?[0-9]+$"), "")
            val where = com.lagradost.desktop.isolate.Isolation.whereIs(f.absolutePath)?.name
                ?: "InApp(${com.lagradost.desktop.isolate.Isolation.reasonInApp(f.absolutePath)})"
            val beforeEvents = com.lagradost.desktop.sandbox.PluginSandbox.events().size
            val outcome = withTimeoutOrNull(30_000) { PluginManager.settingsOnlyInstanceResult(activity, f) }
            val afterEvents = com.lagradost.desktop.sandbox.PluginSandbox.events()
            val newEvents = if (afterEvents.size > beforeEvents) afterEvents.subList(beforeEvents, afterEvents.size) else emptyList()
            val evStrings = newEvents.map { "${it.plugin}: ${it.what}" }
            val evNote = if (evStrings.isEmpty()) "" else " SANDBOX=[${evStrings.joinToString("; ")}]"
            when (outcome) {
                is PluginManager.SettingsOnlyResult.Loaded -> {
                    okCount++
                    val has = outcome.plugin.openSettings != null
                    if (has) hasSettingsCount++
                    println("   $name [where=$where]: OK (openSettings=$has)$evNote")
                    results += SettingsCheckResult(name, "OK", has, where, null, evStrings)
                }
                is PluginManager.SettingsOnlyResult.Skipped -> {
                    skippedCount++
                    println("   $name [where=$where]: SKIPPED (${outcome.reason})$evNote")
                    results += SettingsCheckResult(name, "SKIPPED", false, where, outcome.reason, evStrings)
                }
                is PluginManager.SettingsOnlyResult.Failed -> {
                    failCount++
                    val reason = "${outcome.error.javaClass.simpleName}: ${outcome.error.message?.take(120) ?: ""}".trimEnd(':', ' ')
                    println("   $name [where=$where]: FAILED ($reason)$evNote")
                    results += SettingsCheckResult(name, "FAILED", false, where, reason, evStrings)
                }
                null -> {
                    failCount++
                    println("   $name [where=$where]: FAILED (timeout)$evNote")
                    results += SettingsCheckResult(name, "FAILED", false, where, "timeout", evStrings)
                }
            }
        }
        println("   settingsOnlyInstance: $okCount/${cs3Files.size} OK ($hasSettingsCount with openSettings), $skippedCount SKIPPED, $failCount FAILED")
        return results
    }

    /** Downloads and loads the plugins of [repoKeys] whose name contains one of [filters] (all when empty); name -> status */
    suspend fun installPlugins(activity: com.lagradost.cloudstream3.MainActivity, repoKeys: List<String>, filters: List<String>): ConcurrentHashMap<String, String> {
        val detailed = installPluginsDetailed(activity, repoKeys, filters)
        return ConcurrentHashMap<String, String>().apply {
            detailed.forEach { put(it.key, "${it.status} (${it.detail})") }
        }
    }

    private suspend fun installPluginsDetailed(
        activity: com.lagradost.cloudstream3.MainActivity,
        repoKeys: List<String>,
        filters: List<String>,
    ): List<PluginCheckResult> = kotlinx.coroutines.coroutineScope {
        val results = java.util.Collections.synchronizedList(mutableListOf<PluginCheckResult>())
        for (key in repoKeys) {
            if (key == "local") {
                val extDir = File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "files/Extensions")
                val files = extDir.walkTopDown().filter { it.isFile && it.extension.equals("cs3", ignoreCase = true) }.sortedBy { it.name }.toList()
                println("== Local Extensions: ${files.size} files in ${extDir.absolutePath}")
                for (f in files) {
                    val name = f.nameWithoutExtension.replace(Regex("[.]-?[0-9]+$"), "")
                    if (filters.isNotEmpty() && filters.none { name.lowercase().contains(it) }) continue
                    val start = System.currentTimeMillis()
                    val data = com.lagradost.cloudstream3.plugins.PluginData(name, "local://$name", true, f.absolutePath, 1)
                    var errText: String? = null
                    val ok = try {
                        PluginManager.loadPluginFile(activity, f, data)
                    } catch (t: Throwable) {
                        errText = "${t.javaClass.simpleName}: ${t.message}"
                        println("   ! $name: $t")
                        false
                    }
                    val where = com.lagradost.desktop.isolate.Isolation.whereIs(f.absolutePath)?.name
                        ?: "InApp(${com.lagradost.desktop.isolate.Isolation.reasonInApp(f.absolutePath)})"
                    val elapsed = System.currentTimeMillis() - start
                    results += PluginCheckResult(
                        key = "local/$name",
                        status = if (ok) "OK" else "FAILED",
                        detail = if (errText != null) "$where, $elapsed ms, $errText" else "$where, $elapsed ms",
                        where = where,
                        durationMs = elapsed,
                    )
                }
                continue
            }
            val url = REPOS[key] ?: error("Unknown repo $key")
            val repo = RepositoryManager.parseRepository(url)
            println("== Repository $key: ${repo?.name} (${repo?.pluginLists?.size} lists)")
            val data = RepositoryData(repo?.iconUrl, repo?.name ?: key, url)
            RepositoryManager.addRepository(data)
            val plugins = RepositoryManager.getRepoPlugins(data) ?: emptyList()
            println("   ${plugins.size} plugins")
            val selected = plugins.filter { w ->
                filters.isEmpty() || filters.any { f -> w.plugin.internalName.lowercase().contains(f) }
            }
            val semaphore = Semaphore(6)
            selected.map { w ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val start = System.currentTimeMillis()
                        var errText: String? = null
                        val ok = try {
                            PluginManager.downloadPlugin(
                                activity,
                                w.plugin.url,
                                w.plugin.fileHash,
                                w.plugin.internalName,
                                url,
                                true
                            )
                        } catch (t: Throwable) {
                            errText = "${t.javaClass.simpleName}: ${t.message}"
                            println("   ! ${w.plugin.internalName}: $t")
                            false
                        }
                        val elapsed = System.currentTimeMillis() - start
                        val sandboxedPath = com.lagradost.desktop.isolate.Isolation.sandboxedPathFor(w.plugin.url)
                        val where = if (sandboxedPath != null) {
                            com.lagradost.desktop.isolate.Isolation.whereIs(sandboxedPath)?.name ?: "Sandbox"
                        } else {
                            "InApp"
                        }
                        results += PluginCheckResult(
                            key = "$key/${w.plugin.internalName}",
                            status = if (ok) "OK" else "FAILED",
                            detail = buildString {
                                append("$elapsed ms, status=${w.plugin.status}, where=$where")
                                if (errText != null) append(", $errText")
                            },
                            where = where,
                            durationMs = elapsed,
                        )
                    }
                }
            }.awaitAll()
        }

        results.toList()
    }

    /**
     * What an extension sends per episode of one title: JAVA_TOOL_OPTIONS=-Dharness.q=When+Life+Gives+You+Tangerines (+ = space),
     * mode "episodes", the plugin filter as usual. Prints season/episode, name, poster, description and the episode's data.
     */
    private suspend fun episodeDump(apis: List<MainAPI>) {
        val q = (System.getProperty("harness.q") ?: "love").replace('+', ' ')
        for (api in apis) {
            println("== episodes: ${api.name} q=$q")
            val hit = runCatching { api.search(q, 1)?.items?.firstOrNull() }.getOrNull()
            if (hit == null) { println("   no search result"); continue }
            println("   ${hit.name} ${hit.url}")
            val res = runCatching { api.load(hit.url) }.onFailure { println("   load threw $it") }.getOrNull() ?: continue
            println("   ${res.javaClass.simpleName} name=${res.name} poster=${res.posterUrl} bg=${res.backgroundPosterUrl}")
            val eps = when (res) {
                is TvSeriesLoadResponse -> res.episodes
                is AnimeLoadResponse -> res.episodes.values.flatten()
                else -> emptyList()
            }
            println("   ${eps.size} episodes")
            for (e in eps) println("   S${e.season}E${e.episode} name=${e.name} poster=${e.posterUrl} score=${e.score} rt=${e.runTime} date=${e.date} desc=${e.description?.take(60)?.replace('\n', ' ')} data=${e.data.take(90)}")
        }
    }

    /** Every event of the live providers: what kind of link, DRM, and does the address answer */
    private suspend fun liveScan(apis: List<MainAPI>) {
        for (api in apis.filter { it.hasMainPage }) {
            println("== live scan: ${api.name}")
            var total = 0
            val tally = java.util.TreeMap<String, Int>()
            for (section in api.mainPage.take(3)) {
                val items = runCatching { api.getMainPage(1, MainPageRequest(section.name, section.data, section.horizontalImages))?.items?.flatMap { it.list } }.getOrNull().orEmpty().take(25)
                for (item in items) {
                    total++
                    val line = withTimeoutOrNull(40_000) {
                        val response = runCatching { api.load(item.url) }.getOrNull()
                        val data = (response as? LiveStreamLoadResponse)?.dataUrl ?: (response as? MovieLoadResponse)?.dataUrl ?: return@withTimeoutOrNull "no data"
                        val links = mutableListOf<ExtractorLink>()
                        runCatching { api.loadLinks(data, false, {}, { synchronized(links) { links.add(it) } }) }
                        if (links.isEmpty()) return@withTimeoutOrNull "no links"
                        links.take(3).joinToString(" | ") { l ->
                            val drm = (l as? com.lagradost.cloudstream3.utils.DrmExtractorLink)?.let { d -> if (d.uuid == com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID) "ClearKey" else "DRM " + d.uuid.toString().take(8) } ?: "clear"
                            "${l.type} $drm: ${probe(l)}"
                        }
                    } ?: "timeout"
                    val kind = when { line.contains("DRM ") -> "other DRM (no player support)"; line.contains("ClearKey") -> "ClearKey"; line.contains("no links") || line.contains("no data") || line == "timeout" -> line; line.contains("HTTP 4") || line.contains("ERR") -> "link answers with error"; else -> "ok" }
                    tally.merge(kind, 1, Int::plus)
                    println("   ${item.name.take(40)}: $line")
                }
            }
            println("   -- ${api.name}: $total events: $tally")
        }
    }

    private suspend fun testProviders(
        apis: List<MainAPI>,
        deadlineMs: Long,
        timedOut: AtomicBoolean,
    ): List<ProviderCheckResult> = kotlinx.coroutines.coroutineScope {
        println()
        println("== Provider tests (${apis.size})")
        val semaphore = Semaphore(8)
        val done = AtomicInteger()
        val results = apis.map { api ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val r = ProviderResult(api.name)
                    val remaining = deadlineMs - System.currentTimeMillis()
                    if (remaining <= 5_000L) {
                        timedOut.set(true)
                        r.links = "SKIPPED(budget)"
                    } else {
                        val perProviderTimeout = minOf(120_000L, remaining)
                        withTimeoutOrNull(perProviderTimeout) { testProvider(api, r) } ?: run { r.links += " (timeout)" }
                    }
                    println("   [${done.incrementAndGet()}/${apis.size}] ${r.name}: home=${r.mainPage} search=${r.search} load=${r.load} links=${r.links} play=${r.play} mpv=${r.mpv}")
                    ProviderCheckResult(
                        name = r.name,
                        mainPage = r.mainPage,
                        search = r.search,
                        load = r.load,
                        links = r.links,
                        play = r.play,
                        mpv = r.mpv,
                    )
                }
            }
        }.awaitAll()
        val ok = results.count { it.links.startsWith("OK") }
        println("   providers with playable links: $ok/${results.size}")
        results
    }

    private suspend fun testProvider(api: MainAPI, r: ProviderResult) {
        var firstUrl: String? = null
        if (api.hasMainPage && api.mainPage.isNotEmpty()) {
            r.mainPage = try {
                val data = api.mainPage.first()
                val page = api.getMainPage(1, MainPageRequest(data.name, data.data, data.horizontalImages))
                val items = page?.items?.sumOf { it.list.size } ?: 0
                firstUrl = page?.items?.firstOrNull { it.list.isNotEmpty() }?.list?.firstOrNull()?.url
                if (items > 0 && firstUrl.isNullOrBlank()) println("   ! ${api.name}: the home page has $items items but the first has no address: ${page?.items?.firstOrNull { it.list.isNotEmpty() }?.list?.firstOrNull()}")
                if (items > 0) "OK($items)" else "EMPTY"
            } catch (t: Throwable) {
                "ERR(${t.javaClass.simpleName}: ${t.message?.take(80)})"
            }
        }
        // Same entry point as the app's search page
        r.search = when (val res = com.lagradost.cloudstream3.ui.APIRepository(api).search("love", 1)) {
            is com.lagradost.cloudstream3.mvvm.Resource.Success -> {
                val items = res.value.items
                if (firstUrl == null) firstUrl = items.firstOrNull()?.url
                if (items.isNotEmpty()) "OK(${items.size})" else "EMPTY"
            }
            is com.lagradost.cloudstream3.mvvm.Resource.Failure -> "ERR(${res.errorString.take(80)})"
            else -> "LOADING"
        }
        val url = firstUrl ?: return
        val loadResponse = try {
            api.load(url).also { r.load = if (it != null) "OK(${it.javaClass.simpleName})" else "NULL" }
        } catch (t: Throwable) {
            r.load = "ERR(${t.javaClass.simpleName}: ${t.message?.take(80)})"
            null
        } ?: return
        val data = when (loadResponse) {
            is MovieLoadResponse -> loadResponse.dataUrl
            is TvSeriesLoadResponse -> loadResponse.episodes.firstOrNull()?.data
            is AnimeLoadResponse -> loadResponse.episodes.values.firstOrNull()?.firstOrNull()?.data
            is LiveStreamLoadResponse -> loadResponse.dataUrl
            else -> null
        } ?: run {
            r.links = "NO_DATA"
            return
        }
        val links = mutableListOf<ExtractorLink>()
        var subs = 0
        r.links = try {
            api.loadLinks(data, false, { subs++ }, { synchronized(links) { links.add(it) } })
            if (links.isNotEmpty()) {
                // Probe distinct links through the desktop VideoProxyRouter (HlsProxy / DashProxy / RangeProxy)
                val sample = synchronized(links) { links.distinctBy { it.name }.take(4) }
                val probed = sample.map { l -> l to probe(l) }
                r.play = probed.joinToString(" | ") { (l, status) -> l.name.take(18) + ": " + status }
                val mpvEnabled = System.getProperty("harness.mpvProbe")?.toBooleanStrictOrNull() ?: true
                val firstHealthy = probed.firstOrNull { (_, status) ->
                    status.startsWith("OK") || status.startsWith("m3u8 ok") || status.startsWith("dash ok") || status.startsWith("media")
                }?.first
                if (mpvEnabled && firstHealthy != null) {
                    r.mpv = mpvProbe(firstHealthy)
                }
            }
            if (links.isNotEmpty()) "OK(${links.size} links, $subs subs)" else "EMPTY"
        } catch (t: Throwable) {
            if (links.isNotEmpty()) "OK(${links.size} links, $subs subs, then ${t.javaClass.simpleName})"
            else "ERR(${t.javaClass.simpleName}: ${t.message?.take(80)})"
        }
    }

    private val loopbackProbeClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .readTimeout(Duration.ofSeconds(15))
            .callTimeout(Duration.ofSeconds(20))
            .build()
    }

    private class Fetched(val code: Int, val type: String, val bytes: ByteArray)

    /** Reads at most [limit] bytes from a local loopback proxy URL wrapped by [VideoProxyRouter]. */
    private fun fetchLoopback(url: String, range: Boolean, limit: Int = 4096): Fetched {
        val req = Request.Builder().url(url).get()
        if (range) req.header("Range", "bytes=0-${limit - 1}")
        loopbackProbeClient.newCall(req.build()).execute().use { r ->
            val src = r.body.source()
            src.request(limit.toLong())
            val bytes = src.buffer.readByteArray(minOf(src.buffer.size, limit.toLong()))
            return Fetched(r.code, r.header("content-type") ?: "", bytes)
        }
    }

    /**
     * Routes [link] through [VideoProxyRouter.wrap] (matching real playback across HlsProxy, DashProxy,
     * RangeProxy, normalized headers, and extension video interceptors) and verifies the proxied response.
     */
    internal fun probe(link: ExtractorLink): String {
        var wrapped: String? = null
        return try {
            wrapped = VideoProxyRouter.wrap(link)
            val isHls = VideoProxyRouter.isHls(link)
            val isDash = VideoProxyRouter.isDash(link)
            val r = fetchLoopback(wrapped, range = !isHls && !isDash, limit = if (isHls || isDash) 262_144 else 4096)
            val head = String(r.bytes.copyOf(minOf(r.bytes.size, 256)), Charsets.ISO_8859_1)
            val type = r.type
            when {
                r.code !in 200..299 -> "HTTP ${r.code}"
                head.startsWith("#EXTM3U") -> {
                    val text = String(r.bytes, Charsets.UTF_8)
                    val seg = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    if (seg == null) "m3u8 (no entries)"
                    else {
                        val abs = URI.create(wrapped).resolve(seg).toString()
                        val s = fetchLoopback(abs, range = !seg.contains(".m3u8", ignoreCase = true), limit = 4096)
                        if (s.code !in 200..299) "m3u8, segment HTTP ${s.code}"
                        else "m3u8 ok" + if (text.contains("#EXT-X-STREAM-INF")) " (master)" else ""
                    }
                }
                isDash || head.contains("<MPD", ignoreCase = true) -> {
                    if (head.contains("<MPD", ignoreCase = true) || String(r.bytes, Charsets.UTF_8).contains("<MPD", ignoreCase = true)) {
                        "dash ok"
                    } else {
                        "dash invalid (${r.bytes.size}b)"
                    }
                }
                head.contains("<html", true) || head.contains("<!doctype", true) -> "HTML page, not media"
                type.contains("video") || type.contains("audio") || type.contains("octet") || type.contains("mpegurl") || type.contains("dash") || r.bytes.size >= 1024 -> "media ($type)"
                else -> "? $type ${r.bytes.size}b"
            }
        } catch (t: Throwable) {
            "ERR ${t.javaClass.simpleName}: ${t.message?.take(60)}"
        } finally {
            VideoProxyRouter.cancel(wrapped)
        }
    }

    /** Bounded headless [MpvPlayer] playback probe modeled on [LinkLab.mpvProbe]. */
    internal suspend fun mpvProbe(link: ExtractorLink, openTimeoutMs: Long = 15_000L, playWaitMs: Long = 1_500L): String {
        val unavailable = Mpv.unavailableReason
        if (unavailable != null) return "SKIP(libmpv unavailable)"
        return mpvProbeSemaphore.withPermit {
            MpvPlayer.headless = true
            val player = MpvPlayer()
            val outcome = CompletableDeferred<String>()
            player.initCallbacks({ event ->
                when (event) {
                    is StatusEvent -> if (event.isPlaying == CSPlayerLoading.IsPlaying) outcome.complete("opened")
                    is ErrorEvent -> outcome.complete("ERR ${event.error.message}")
                    else -> {}
                }
            })
            try {
                player.loadPlayer(DesktopBootstrap.activity, false, link, null, null, emptySet(), null, true, false)
                val first = withTimeoutOrNull(openTimeoutMs) { outcome.await() } ?: "TIMEOUT opening"
                if (first != "opened") first else {
                    delay(playWaitMs)
                    val pos = player.getMpvPropertyString("time-pos")?.toDoubleOrNull() ?: 0.0
                    val codec = player.getMpvPropertyString("video-format")
                        ?: player.getMpvPropertyString("audio-codec-name")
                        ?: "-"
                    if (pos > 0.1) "PLAY $codec t=${"%.1f".format(java.util.Locale.US, pos)}"
                    else "OPENED ($codec t=$pos)"
                }
            } catch (t: Throwable) {
                "EXC ${t.javaClass.simpleName}: ${t.message?.take(60)}"
            } finally {
                runCatching { player.release() }
            }
        }
    }
}
