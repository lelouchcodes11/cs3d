package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.TextNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.WebCookies
import com.lagradost.desktop.runtime.web.WebRuntime
import com.lagradost.nicehttp.requestCreator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/**
 * The app's side of the extension sandbox: starts the sandbox process ([ExtensionWorker] in a Windows AppContainer), keeps it running, loads the
 * extensions into it and carries the app's calls (search, load a title, get links) over the pipe. One process holds all the sandboxed extensions, so
 * extractors of one are found by the others, as in the app.
 *
 * Nothing the sandbox sends is trusted: what it asks of the app ([serve]) is checked here, and what it returns is parsed by [IsolationSerde].
 */
object IsolatedHost {
    private const val TAG = "IsolatedHost"
    internal const val CONTAINER = "CloudStream.Extensions"
    private const val MEMORY_LIMIT = WorkerResourceBudget.NORMAL_JOB_MEMORY_LIMIT_BYTES

    /** What an extension in the sandbox is made of: where its file is, and what the repository calls it */
    class Spec(val path: String, val internalName: String, val url: String?, val version: Int = -1)

    internal class DynamicPermitGate(private val limitProvider: () -> Int) {
        private val lock = Mutex()
        private var active = 0
        private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

        suspend fun <T> withPermit(block: suspend () -> T): T {
            acquire()
            return try {
                block()
            } finally {
                withContext(NonCancellable) { release() }
            }
        }

        private suspend fun acquire() {
            var deferred: CompletableDeferred<Unit>? = null
            lock.withLock {
                val limit = limitProvider().coerceAtLeast(1)
                if (active < limit) {
                    active++
                } else {
                    deferred = CompletableDeferred<Unit>().also { waiters.addLast(it) }
                }
            }
            val wait = deferred ?: return
            try {
                wait.await()
            } catch (t: Throwable) {
                val needsRelease = withContext(NonCancellable) {
                    lock.withLock { !waiters.remove(wait) }
                }
                if (needsRelease) withContext(NonCancellable) { release() }
                throw t
            }
        }

        private suspend fun release() {
            lock.withLock {
                val limit = limitProvider().coerceAtLeast(1)
                if (active - 1 < limit) {
                    while (waiters.isNotEmpty()) {
                        val next = waiters.removeFirst()
                        if (next.complete(Unit)) return
                    }
                }
                active = (active - 1).coerceAtLeast(0)
            }
        }
    }

    private val startLock = Mutex()
    private val loaded = LinkedHashMap<String, Spec>()
    internal val browserGate = DynamicPermitGate { WebRuntime.policy.headlessConcurrencyLimit }
    private const val MAX_VISITED_HOSTS = 32

    init {
        if (System.getProperty("cloudstream.worker") == null) {
            com.lagradost.desktop.runtime.web.CloudflareGate.onClearRetryCooldowns = {
                cooldownEpoch.incrementAndGet()
                rpcOrNull()?.let { rpc ->
                    startScope.launch { runCatching { syncCooldowns(rpc) } }
                }
            }
        }
    }

    private val activeWebviews = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
    private val cooldownEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val cooldownSync = Mutex()
    @Volatile private var sentCooldownEpoch = 0L

    internal fun hostOfUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        return uri.host?.lowercase()?.takeIf { it.isNotBlank() }
    }

    internal fun cookiesForVisitedHosts(
        visitedHosts: Set<String>,
        allCookies: List<com.lagradost.desktop.runtime.web.WebCookie> = WebCookies.all(),
    ): List<com.lagradost.desktop.runtime.web.WebCookie> {
        if (visitedHosts.isEmpty()) return emptyList()
        val normalized = visitedHosts.map { it.lowercase() }
        return allCookies.filter { c ->
            val d = c.domain.trimStart('.').lowercase()
            d.isNotEmpty() && normalized.any { h -> h == d || h.endsWith(".$d") }
        }
    }

    internal suspend fun syncCooldowns(rpc: RpcPeer) = cooldownSync.withLock {
        val target = cooldownEpoch.get()
        if (sentCooldownEpoch >= target) return@withLock
        rpc.call("clearCooldowns", mapper.createObjectNode(), 10_000)
        sentCooldownEpoch = target
    }

    internal suspend fun awaitCloudflareEligibility(
        host: String,
        maxWaitMs: Long = 180_000L,
        pollMs: Long = 1_000L,
    ): Boolean {
        if (!com.lagradost.desktop.runtime.web.CloudflareGate.allowsSolvingPolicy(host)) return false
        val until = System.currentTimeMillis() + maxWaitMs
        while (!com.lagradost.desktop.runtime.web.CloudflareGate.inUseHost(host) && System.currentTimeMillis() < until) {
            if (!com.lagradost.desktop.runtime.web.CloudflareGate.allowsSolvingPolicy(host)) return false
            kotlinx.coroutines.delay(pollMs)
        }
        return com.lagradost.desktop.runtime.web.CloudflareGate.allowsSolving(host)
    }

    @Volatile private var process: AppContainerLauncher.Isolated? = null
    private class Connection(val rpc: RpcPeer, val settings: SettingsSync = SettingsSync(mutationEpoch = ::settingsMutationEpoch))
    @Volatile private var connection: Connection? = null
    private var peer: RpcPeer?
        get() = connection?.rpc
        set(value) { connection = value?.let { Connection(it) } }
    // only published after ping, settings sync, and extension reload finish so concurrent callers wait on starting instead of using a half-started sandbox
    @Volatile private var ready: RpcPeer? = null
    @Volatile var lastError: String? = null
        private set

    private var failedStarts = 0
    private var lastFailedStart = 0L

    private fun pauseAfterFailure(): Long = when (failedStarts) { 1 -> 15_000L; 2 -> 60_000L; else -> 5 * 60_000L }

    /** Why the sandbox is not running, when it was asked to start and could not (null: it runs, or nobody asked yet) */
    fun startFailure(): String? = if (failedStarts > 0) lastError else null

    /** What the sandbox program printed last (the Java runtime says why it cannot start before it ends) */
    private val recentOutput = java.util.ArrayDeque<String>()

    private fun noteOutput(line: String) = synchronized(recentOutput) { recentOutput.addLast(line.take(300)); while (recentOutput.size > 40) recentOutput.removeFirst() }

    /** The thread that reads the sandbox's standard error, and its temporary folder (where the Java runtime writes hs_err_<pid>.log when it crashes) */
    @Volatile private var outputReader: Thread? = null
    @Volatile private var workerTmp: File? = null
    /** [stop] was asked for: the end that follows is not a crash */
    @Volatile private var stopping = false

    /** Lines of the sandbox's standard error that mean it is going down: logged as errors so that Copy diagnostics (warnings and errors only) has them */
    private val fatalOutput = Regex("^(Exception in thread|Error occurred during initialization|Error: )|OutOfMemoryError|StackOverflowError|^#\\s+(A fatal error|EXCEPTION_|SIGSEGV)")

    private fun diagnose(child: AppContainerLauncher.Isolated): String {
        child.waitFor(2_000)
        // what it printed last is read by another thread: given a moment to arrive
        outputReader?.join(250)
        val code = child.exitCode()
        val said = synchronized(recentOutput) { recentOutput.toList().takeLast(6).joinToString(" | ") }
        return "the sandbox program ended" + (code?.let { " (exit code 0x" + Integer.toHexString(it).uppercase() + ")" } ?: "") + (if (said.isNotBlank()) ": $said" else "")
    }

    /**
     * The sandbox ended by itself. It was destroyed at once before, which cut off what it was still printing about why, and its exit code and the
     * Java runtime's crash file were never looked at: an extension that took it down left only "the sandbox ended: the pipe is closed".
     */
    private fun reportEnd(child: AppContainerLauncher.Isolated, reason: String) {
        if (stopping) { child.destroy(); return }
        Thread({
            val why = diagnose(child)
            val crash = workerTmp?.let { File(it, "hs_err_${child.pid}.log") }?.takeIf { it.isFile }
                ?.let { f -> runCatching { f.useLines { lines -> lines.filter { it.startsWith("# ") && it.length > 3 }.take(6).joinToString(" | ") } }.getOrNull() }
            Log.w(TAG, "the sandbox ended ($reason): $why" + (crash?.takeIf { it.isNotBlank() }?.let { "; crash report: $it" } ?: ""))
            child.destroy()
        }, "worker-end").apply { isDaemon = true }.start()
    }

    fun running(): Boolean = peer?.isClosed == false && process?.isAlive() == true

    /** The pipe to the sandbox while it runs (the pages of its extensions' browsers send their events through it) */
    internal fun rpcOrNull(): RpcPeer? = peer?.takeIf { !it.isClosed }

    fun owns(path: String): Boolean = synchronized(loaded) { path in loaded }

    private val loading = HashSet<String>()

    /** Whether the extension of this file is in the sandbox or is being loaded there (its load code may already ask the app for a page: StreamPlay's Enma opens one at once) */
    fun ownsOrLoads(path: String): Boolean = synchronized(loaded) { path in loaded } || synchronized(loading) { path in loading }

    fun specOf(path: String): Spec? = synchronized(loaded) { loaded[path] }

    private val settingsPaths = HashSet<String>()

    /** Whether the extension of this file has a settings page of its own (it is opened in the app: see Isolation.openSettings) */
    fun hasSettings(path: String): Boolean = synchronized(settingsPaths) { path in settingsPaths }

    /** The file of the sandboxed extension that was installed from [urlOrPath] (the Extensions page knows an extension by its address) */
    fun pathOfUrl(urlOrPath: String): String? = synchronized(loaded) { loaded.values.firstOrNull { it.url == urlOrPath || it.path == urlOrPath }?.path }

    private val workerRoot: File get() = File(AndroidRuntime.dataDir, "isolation").also { it.mkdirs() }

    // ---- start-up ------------------------------------------------------------------------------------------------------------------------------

    /**
     * Starts are not done in the coroutine of whoever asked: a search that was given up (a new letter typed, the page left) cancelled the start half way.
     * The cancellation was taken for a failed start: the process policies were dropped for the rest of the session, a second program was started,
     * every extension got "the sandbox could not start" for 15 s, and a sandbox whose extensions had not been loaded again was handed out.
     * The start now runs on its own; whoever asks only waits for it, and giving up the wait leaves it running for the next one.
     */
    private val startScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var starting: kotlinx.coroutines.Deferred<RpcPeer?>? = null

    // ---- idle eviction & active-work tracking --------------------------------------------------------------------------------------------------

    internal const val DEFAULT_IDLE_TIMEOUT_MS = WorkerResourceBudget.NORMAL_IDLE_TIMEOUT_MS
    internal const val DEFAULT_PLAYBACK_IDLE_TIMEOUT_MS = WorkerResourceBudget.NORMAL_PLAYBACK_IDLE_TIMEOUT_MS
    internal const val DEFAULT_IDLE_CHECK_INTERVAL_MS = 15_000L

    @Volatile internal var budgetProvider: () -> WorkerResourceBudget = { WorkerResourceBudget.current() }

    internal fun currentBudget(): WorkerResourceBudget = budgetProvider()

    internal fun configuredIdleTimeoutMs(budget: WorkerResourceBudget = currentBudget()): Long =
        System.getProperty("cloudstream.worker.idleMs")?.toLongOrNull() ?: budget.idleTimeoutMs

    internal fun configuredPlaybackIdleTimeoutMs(budget: WorkerResourceBudget = currentBudget()): Long =
        System.getProperty("cloudstream.worker.playbackIdleMs")?.toLongOrNull() ?: budget.playbackIdleTimeoutMs

    @Volatile internal var idleTimeoutMs: Long =
        configuredIdleTimeoutMs(WorkerResourceBudget.atStart())

    @Volatile internal var playbackIdleTimeoutMs: Long =
        configuredPlaybackIdleTimeoutMs(WorkerResourceBudget.atStart())

    @Volatile internal var idleCheckIntervalMs: Long =
        System.getProperty("cloudstream.worker.idleCheckMs")?.toLongOrNull() ?: DEFAULT_IDLE_CHECK_INTERVAL_MS

    internal fun applyResourceBudget(budget: WorkerResourceBudget = currentBudget()) {
        idleTimeoutMs = configuredIdleTimeoutMs(budget)
        playbackIdleTimeoutMs = configuredPlaybackIdleTimeoutMs(budget)
        if (ready != null || peer != null) {
            startIdleMonitor()
        }
    }

    /** Updates active idle eviction timers immediately when Settings > Performance mode changes. */
    fun onPerformanceModeChanged(lowEnd: Boolean = com.lagradost.desktop.ui.fluent.Appearance.light) {
        applyResourceBudget(WorkerResourceBudget.forMode(lowEnd))
    }

    @Volatile internal var clock: () -> Long = System::currentTimeMillis

    private val defaultDirectPlaybackActive: () -> Boolean = {
        runCatching {
            val p = com.lagradost.desktop.player.MpvPlayer.active
            p?.getIsPlaying() == true && !p.hasActiveRemoteInterceptor()
        }.getOrDefault(false)
    }

    private val defaultInterceptedPlaybackActive: () -> Boolean = {
        runCatching {
            com.lagradost.desktop.player.MpvPlayer.active?.hasActiveRemoteInterceptor() == true
        }.getOrDefault(false)
    }

    @Volatile internal var isDirectPlaybackActive: () -> Boolean = defaultDirectPlaybackActive

    @Volatile internal var isInterceptedPlaybackActive: () -> Boolean = defaultInterceptedPlaybackActive

    internal fun isAnyPlaybackActive(): Boolean = isDirectPlaybackActive() || isInterceptedPlaybackActive()

    /** Optional test hook to supply a worker [RpcPeer] without launching a Windows AppContainer process. */
    @Volatile internal var startWorkerOverride: (suspend () -> RpcPeer)? = null

    private val inFlightRpcs = java.util.concurrent.atomic.AtomicInteger(0)
    private val activePrepares = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeInterceptorStreams: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val activeVerifiers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var lastActivityAt: Long = System.currentTimeMillis()
    @Volatile private var idleMonitorJob: kotlinx.coroutines.Job? = null

    internal fun touchActivity() {
        lastActivityAt = clock()
    }

    internal fun beginPrepare() {
        activePrepares.incrementAndGet()
        touchActivity()
    }

    internal fun endPrepare() {
        activePrepares.updateAndGet { if (it > 0) it - 1 else 0 }
        touchActivity()
    }

    internal fun onInterceptorOpened(id: Long) {
        activeInterceptorStreams.add(id)
        touchActivity()
    }

    internal fun onInterceptorClosed(id: Long) {
        activeInterceptorStreams.remove(id)
        touchActivity()
    }

    internal fun onVerifierStarted(id: String) {
        activeVerifiers.add(id)
        touchActivity()
    }

    internal fun onVerifierStopped(id: String) {
        activeVerifiers.remove(id)
        touchActivity()
    }

    internal fun isIdleEligible(): Boolean {
        val activePeer = ready ?: peer ?: return false
        if (activePeer.isClosed) return false
        if (inFlightRpcs.get() > 0) return false
        if (activePrepares.get() > 0) return false
        if (activeInterceptorStreams.isNotEmpty()) return false
        if (isInterceptedPlaybackActive()) return false
        if (activeVerifiers.isNotEmpty()) return false
        if (activeWebviews.isNotEmpty()) return false
        if (synchronized(loading) { loading.isNotEmpty() }) return false
        if (RemoteBrowserHost.activePageCount() > 0) return false
        if (activePeer.activeCallCount() > 0) return false
        return true
    }

    internal fun effectiveIdleTimeoutMs(): Long =
        if (!isInterceptedPlaybackActive() && isDirectPlaybackActive()) playbackIdleTimeoutMs else idleTimeoutMs

    /**
     * Stops the worker when it has been idle longer than [effectiveIdleTimeoutMs] with zero active RPCs,
     * interceptors, verifiers, remote browser pages, or update preparations.
     * @return true if the worker was evicted.
     */
    internal fun maybeEvictIdle(): Boolean {
        val timeout = effectiveIdleTimeoutMs()
        if (timeout <= 0L) return false
        if (!isIdleEligible()) return false
        val idleFor = clock() - lastActivityAt
        if (idleFor < timeout) return false
        if (!startLock.tryLock()) return false
        try {
            val currentTimeout = effectiveIdleTimeoutMs()
            if (currentTimeout <= 0L || !isIdleEligible()) return false
            val elapsed = clock() - lastActivityAt
            if (elapsed < currentTimeout) return false
            Log.i(TAG, "stopping idle extension sandbox after ${elapsed / 1000}s (playback=${isDirectPlaybackActive()})")
            stop()
            return true
        } finally {
            startLock.unlock()
        }
    }

    private fun startIdleMonitor() {
        val interval = idleCheckIntervalMs
        if (interval <= 0L || (idleTimeoutMs <= 0L && playbackIdleTimeoutMs <= 0L)) return
        synchronized(this) {
            if (idleMonitorJob?.isActive == true) return
            idleMonitorJob = startScope.launch {
                while (true) {
                    kotlinx.coroutines.delay(idleCheckIntervalMs.coerceAtLeast(100L))
                    if (ready == null && peer == null) break
                    if (maybeEvictIdle()) break
                }
            }
        }
    }

    private fun cancelIdleMonitor() {
        synchronized(this) {
            idleMonitorJob?.cancel()
            idleMonitorJob = null
        }
    }

    internal fun resetIdleStateForTest() {
        stop()
        synchronized(loaded) { loaded.clear() }
        synchronized(loading) { loading.clear() }
        synchronized(settingsPaths) { settingsPaths.clear() }
        inFlightRpcs.set(0)
        activePrepares.set(0)
        activeInterceptorStreams.clear()
        activeVerifiers.clear()
        failedStarts = 0
        lastFailedStart = 0L
        lastError = null
        idleTimeoutMs = DEFAULT_IDLE_TIMEOUT_MS
        playbackIdleTimeoutMs = DEFAULT_PLAYBACK_IDLE_TIMEOUT_MS
        idleCheckIntervalMs = DEFAULT_IDLE_CHECK_INTERVAL_MS
        budgetProvider = { WorkerResourceBudget.current() }
        clock = System::currentTimeMillis
        isDirectPlaybackActive = defaultDirectPlaybackActive
        isInterceptedPlaybackActive = defaultInterceptedPlaybackActive
        startWorkerOverride = null
        touchActivity()
    }

    private fun isWorkerAlive(p: RpcPeer?): Boolean {
        if (p == null || p.isClosed) return false
        return if (startWorkerOverride != null) true else process?.isAlive() == true
    }

    /** Starts the sandbox process in the background ahead of the first extension load so worker boot overlaps with engine setup. */
    fun prewarmAsync() {
        if (!AppContainerLauncher.available) return
        if (!currentBudget().allowPrewarm) return
        if (ready?.takeIf { isWorkerAlive(it) } != null) return
        startScope.launch { runCatching { ensureRunning() } }
    }

    /** The sandbox process, started (or started again after it ended). Null when it cannot be started here: the extensions then run in the app. */
    private suspend fun ensureRunning(): RpcPeer? {
        ready?.takeIf { isWorkerAlive(it) }?.let { return it }
        val start = synchronized(this) {
            starting?.takeIf { it.isActive } ?: startScope.async { startLock.withLock { startAndReload() } }.also { starting = it }
        }
        return start.await()
    }

    private suspend fun startAndReload(): RpcPeer? {
        ready?.takeIf { isWorkerAlive(it) }?.let { return it }
        // a start that just failed is not repeated for every extension that loads (twenty of them made twenty processes that died the same way): it is tried again after a pause
        if (failedStarts > 0 && System.currentTimeMillis() - lastFailedStart < pauseAfterFailure()) return null
        val started = try {
            val override = startWorkerOverride
            if (override != null) {
                stopping = false
                val rpc = override()
                rpc.onClosed = { _ ->
                    if (peer === rpc) peer = null
                    if (ready === rpc) ready = null
                    activeInterceptorStreams.clear()
                    activeVerifiers.clear()
                    RemoteBrowserHost.closeFor(null)
                }
                peer = rpc
                sentCooldownEpoch = cooldownEpoch.get()
                rpc
            } else {
                start()
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            failedStarts++
            lastFailedStart = System.currentTimeMillis()
            lastError = t.message ?: t.javaClass.simpleName
            Log.e(TAG, "the sandbox did not start ($failedStarts): ${t.message}")
            return null
        }
        failedStarts = 0
        lastError = null
        // after a restart the extensions that were in it are loaded again (bounded concurrency instead of strictly sequential IPC)
        val specs = synchronized(loaded) { loaded.values.toList() }
        if (specs.isNotEmpty()) {
            val reloadLimit = Semaphore(currentBudget().maxReloadConcurrency)
            kotlinx.coroutines.coroutineScope {
                for (spec in specs) {
                    launch {
                        reloadLimit.withPermit {
                            try {
                                started.call("loadPlugin", loadBody(spec), 120_000)
                            } catch (c: kotlinx.coroutines.CancellationException) {
                                throw c
                            } catch (t: Throwable) {
                                Log.w(TAG, "${spec.internalName} did not load again: $t")
                            }
                        }
                    }
                }
            }
        }
        // it died while the extensions were loaded again (one of them takes it down): a failed start, so the pause applies; before, every request
        // started it twice more at once, for ever
        if (started.isClosed) {
            failedStarts++
            lastFailedStart = System.currentTimeMillis()
            lastError = "the sandbox stopped while its extensions were loaded again"
            Log.e(TAG, "the sandbox ended while reloading its extensions ($failedStarts)")
            return null
        }
        ready = started
        touchActivity()
        startIdleMonitor()
        return started
    }

    /** A Windows that starts the program with the extra process policies and then lets it die (some do): it is started without them from then on */
    @Volatile private var policiesBroken = false

    private suspend fun start(): RpcPeer {
        try {
            return startOnce(!policiesBroken)
        } catch (t: Throwable) {
            // a start that was called off says nothing about the policies
            if (policiesBroken || t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "the sandbox did not start with the process policies (${t.message}): trying without")
            policiesBroken = true
            return startOnce(false)
        }
    }

    private suspend fun startOnce(policies: Boolean): RpcPeer {
        stopping = false
        val (child, rpc) = launch(workerRoot, policies)
        process = child
        rpc.onClosed = { reason ->
            if (peer === rpc) peer = null
            if (ready === rpc) ready = null
            activeInterceptorStreams.clear()
            activeVerifiers.clear()
            RemoteBrowserHost.closeFor(null)
            reportEnd(child, reason)
        }
        peer = rpc
        sentCooldownEpoch = cooldownEpoch.get()
        try {
            rpc.call("ping", null, 60_000)
            syncSettings(rpc)
        } catch (c: kotlinx.coroutines.CancellationException) {
            runCatching { rpc.close("the start was called off") }
            runCatching { child.destroy() }
            if (peer === rpc) peer = null
            if (ready === rpc) ready = null
            throw c
        } catch (t: Throwable) {
            val why = diagnose(child)
            runCatching { rpc.close("it did not answer") }
            runCatching { child.destroy() }
            if (peer === rpc) peer = null
            if (ready === rpc) ready = null
            throw IllegalStateException(why, t)
        }
        Log.i(TAG, "the sandbox runs (pid ${child.pid})")
        return rpc
    }

    internal fun buildWorkerJvmOptions(
        dataDir: File,
        tmpDir: File,
        nativeDir: File,
        javaHome: File,
        classpath: List<String>,
        budget: WorkerResourceBudget = currentBudget(),
        workerDebug: Boolean = System.getProperty("cloudstream.workerdebug") != null,
        workerProbe: Boolean = System.getProperty("cloudstream.workerprobe") != null,
        extraJvmArgs: String? = System.getProperty("cloudstream.workerjvm"),
    ): List<String> = buildList {
        // give memory back after a busy spell, as the app does: with the defaults (70 % free allowed) the heap kept what a search across all
        // extensions had grown it to (298 MB held for 128 MB used). Owner's extensions, 4 searches, idle: 484/462 -> 433/425 MB in memory
        addAll(budget.jvmMemoryFlags())
        add("--enable-native-access=ALL-UNNAMED")
        add("--add-opens=java.base/java.lang=ALL-UNNAMED")
        add("-Djava.awt.headless=true")
        add("-Dfile.encoding=UTF-8")
        add("-Dcloudstream.worker=true")
        add("-XX:ErrorFile=" + File(tmpDir, "hs_err_%p.log").absolutePath)
        add("-XX:-CreateCoredumpOnCrash")
        add("-Dcloudstream.data=" + dataDir.absolutePath)
        add("-Djava.io.tmpdir=" + tmpDir.absolutePath)
        add("-Djna.tmpdir=" + tmpDir.absolutePath)
        add("-Duser.home=" + dataDir.absolutePath)
        add("-Djna.boot.library.path=" + nativeDir.absolutePath)
        add("-Djna.nounpack=true")
        add("-Dskiko.library.path=" + nativeDir.absolutePath)
        add("-Djava.library.path=" + listOf(nativeDir, File(javaHome, "bin")).joinToString(File.pathSeparator) { it.absolutePath })
        if (workerDebug) {
            add("-Djna.debug_load=true")
            add("-Djna.debug_load.jna=true")
        }
        if (workerProbe) {
            add("-Dcloudstream.workerprobe=1")
        }
        // tests: more options for the sandbox's Java (-Dcloudstream.workerjvm=-XX:A,-XX:B), after the ones above so they win
        extraJvmArgs?.split(',')?.filter { it.isNotBlank() }?.forEach { add(it) }
        add("-cp")
        add(classpath.joinToString(File.pathSeparator))
        add("com.lagradost.desktop.isolate.ExtensionWorker")
    }

    /** Starts the sandbox process with its files under [root] and connects to it (also used by the tests, which have no app around them) */
    internal fun launch(root: File, policies: Boolean = true): Pair<AppContainerLauncher.Isolated, RpcPeer> {
        check(AppContainerLauncher.available) { "no AppContainer here" }
        val workerRoot = root
        val data = File(workerRoot, "worker").also { it.mkdirs() }
        val tmp = File(data, "tmp").also { it.mkdirs() }
        workerTmp = tmp
        // crash files of the Java runtime are kept for a week (each is ~100 KB and they were never removed)
        val weekAgo = System.currentTimeMillis() - 7 * 24 * 3600_000L
        tmp.listFiles { f -> f.name.startsWith("hs_err_") && f.lastModified() < weekAgo }?.forEach { runCatching { it.delete() } }
        val container = AppContainerLauncher.container(CONTAINER)
        // what the program may use: the Java runtime and the app's own files (read), and its own folder (write)
        val javaHome = File(System.getProperty("java.home"))
        // Gradle test workers load application classes through a separate class loader.
        val classpathText = System.getProperty("cloudstream.worker.classpathFile")?.let { File(it).readText() }
            ?: System.getProperty("java.class.path").orEmpty()
        val classpath = classpathText.split(File.pathSeparator).filter { it.isNotBlank() }
        fun grantOnce(f: File, write: Boolean): Boolean = AppContainerLauncher.hasAccess(container, f, write) || AppContainerLauncher.grant(container, f, write)
        runCatching { File(workerRoot, "granted.txt").delete() } // the list of an earlier version
        // the program files of Windows already let every app container read; elsewhere the user owns the folder and can grant
        ensureReadableAccess(
            javaHome = javaHome,
            classpath = classpath,
            appOwnedRoots = defaultAppOwnedRoots(javaHome),
            hasAccess = { f, write -> AppContainerLauncher.hasAccess(container, f, write) },
            grant = { f, write -> AppContainerLauncher.grant(container, f, write) },
            onWarn = { msg -> Log.w(TAG, msg) },
        )
        check(grantOnce(data, true)) { "the sandbox's folder could not be opened for it" }

        // JNA, Skiko, and Conscrypt native files are staged read-only for the container using metadata/stamp checks
        // and stream copies so unchanged binaries are never re-read into heap byte arrays on repeated launches.
        val nativeDir = File(workerRoot, "native").also { it.mkdirs() }
        val skikoDir = System.getProperty("skiko.library.path")?.let { File(it) }
        stageNativeFiles(nativeDir = nativeDir, skikoDir = skikoDir)
        grantOnce(nativeDir, false)

        val budget = currentBudget()
        val argFile = File(workerRoot, "worker.args")
        // the program's options with [d] as its data folder and [t] as its temporary one (the start-up archive is made with the same ones, see WorkerCds)
        fun options(d: File, t: File): List<String> = buildWorkerJvmOptions(
            dataDir = d,
            tmpDir = t,
            nativeDir = nativeDir,
            javaHome = javaHome,
            classpath = classpath,
            budget = budget,
        )
        // the start-up archive, when the app has made one for this version and profile: read only for the sandbox (it lies outside the sandbox's own folder)
        val cds = WorkerCds.archive(workerRoot, javaHome, classpath, budget.profileKey)?.takeIf { grantOnce(it.parentFile, false) }
        val cdsOptions = if (cds != null) listOf("-XX:SharedArchiveFile=" + cds.absolutePath, "-Xshare:auto") else emptyList()
        // an argument file: one quoted option per line, a backslash written twice; the JVM's own messages go to standard error (standard output is the channel to the app)
        fun q(s: String) = "\"" + s.replace("\\", "\\\\") + "\""
        argFile.writeText((cdsOptions + WorkerCds.quietLog + options(data, tmp)).joinToString("\n") { if (it.startsWith("-") && !it.contains(File.separatorChar) && !it.contains(' ')) it else q(it) })
        AppContainerLauncher.grant(container, argFile, write = false)
        // the app's own runtime (jlink) has javaw.exe and no java.exe; javaw has no console window, and the pipes are its standard streams all the same
        val javaExe = listOf("bin/java.exe", "bin/javaw.exe").map { File(javaHome, it) }.firstOrNull { it.isFile } ?: error("no java.exe or javaw.exe in $javaHome")
        val systemRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
        // the program gets a small environment of its own: the app's variables may hold keys and tokens
        val env = linkedMapOf("SystemRoot" to systemRoot, "windir" to systemRoot, "TEMP" to tmp.absolutePath, "TMP" to tmp.absolutePath, "PATH" to "$systemRoot\\system32",
            // Windows does not start an AppContainer program without this variable
            "LOCALAPPDATA" to data.absolutePath)
        if (cds == null && budget.allowCdsTraining && !isAnyPlaybackActive()) {
            WorkerCds.trainLater(
                root = workerRoot,
                javaHome = javaHome,
                javaExe = javaExe,
                classpath = classpath,
                env = env,
                args = ::options,
                budget = budget,
                isPlaybackActive = ::isAnyPlaybackActive,
                currentBudget = ::currentBudget,
            )
        } else if (cds != null) {
            Log.i(TAG, "the sandbox starts with its start-up archive (${cds.name})")
        }
        val child = AppContainerLauncher.launch(container, "\"${javaExe.absolutePath}\" @\"${argFile.absolutePath}\"", data, env, budget.jobMemoryLimitBytes, policies)
        outputReader = Thread({
            runCatching {
                child.stderr.bufferedReader().forEachLine {
                    noteOutput(it)
                    if (fatalOutput.containsMatchIn(it)) Log.e("worker", it.take(500)) else Log.i("worker", it.take(500))
                }
            }
        }, "worker-log").apply { isDaemon = true; start() }

        val rpc = RpcPeer("host", child.stdout, child.stdin) { serve(it) }
        rpc.start()
        return child to rpc
    }

    fun stop() {
        stopping = true
        cancelIdleMonitor()
        // cancel any in-flight start so it cannot finish after stop() and leave a sandbox running
        synchronized(this) { starting?.cancel(); starting = null }
        peer?.close("the app stops it")
        process?.destroy()
        peer = null
        ready = null
        process = null
        activeInterceptorStreams.clear()
        activeVerifiers.clear()
    }

    // ---- pre-launch ACL deduplication & native staging helpers ---------------------------------------------------------------------------------

    private const val NATIVE_STAMP_FILE = ".native-stamp-v1"

    internal fun defaultAppOwnedRoots(javaHome: File): Set<File> {
        val roots = LinkedHashSet<File>()
        runCatching { roots += javaHome.canonicalFile }
        runCatching {
            val codeSource = IsolatedHost::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { File(it).canonicalFile }
            if (codeSource != null) {
                val base = if (codeSource.isDirectory) codeSource else codeSource.parentFile
                if (base != null) {
                    roots += base
                    // Packaged installs typically place JARs under <install>/app or <install>/lib
                    base.parentFile?.takeIf {
                        base.name.equals("lib", ignoreCase = true) ||
                            base.name.equals("libs", ignoreCase = true) ||
                            base.name.equals("app", ignoreCase = true)
                    }?.let { roots += it }
                }
            }
        }
        return roots
    }

    private fun isUnderRoot(dir: File, roots: Set<File>): Boolean {
        val path = runCatching { dir.canonicalFile.toPath() }.getOrNull() ?: return false
        return roots.any { root ->
            val rootPath = runCatching { root.canonicalFile.toPath() }.getOrNull() ?: return@any false
            path.startsWith(rootPath)
        }
    }

    /**
     * Verifies and grants read-only AppContainer ACLs for [javaHome] and [classpath] without running
     * per-JAR `GetNamedSecurityInfoW` loops on verified app-owned library directories.
     *
     * For any verified app-owned directory containing 2+ classpath JARs, checks the directory and one
     * sentinel JAR inside it; if the sentinel still lacks read access (e.g. broken inheritance), falls back
     * to checking every JAR in that directory individually. OS DACLs are always queried live (never cached).
     */
    internal fun ensureReadableAccess(
        javaHome: File,
        classpath: List<String>,
        appOwnedRoots: Set<File>,
        hasAccess: (File, Boolean) -> Boolean,
        grant: (File, Boolean) -> Boolean,
        onWarn: (String) -> Unit = { Log.w(TAG, it) },
    ) {
        fun grantOnce(f: File): Boolean = hasAccess(f, false) || grant(f, false)
        fun warnIfDenied(f: File) {
            if (!f.invariantSeparatorsPath.startsWith("C:/Program Files", ignoreCase = true)) {
                onWarn("no read access could be granted on ${f.path}")
            }
        }

        val checkedDirs = LinkedHashSet<File>()
        val javaCanonical = runCatching { javaHome.canonicalFile }.getOrDefault(javaHome)
        checkedDirs += javaCanonical
        if (!grantOnce(javaHome)) warnIfDenied(javaHome)

        val entries = LinkedHashSet<File>()
        classpath.forEach { entries += File(it) }

        val jarsByParent = LinkedHashMap<File, MutableList<File>>()
        val standalone = ArrayList<File>()
        for (entry in entries) {
            val parent = entry.parentFile?.let { runCatching { it.canonicalFile }.getOrDefault(it) }
            if (entry.isFile && entry.extension.equals("jar", ignoreCase = true) && parent != null && isUnderRoot(parent, appOwnedRoots)) {
                jarsByParent.getOrPut(parent) { ArrayList() }.add(entry)
            } else {
                standalone += entry
            }
        }

        for ((dir, jars) in jarsByParent) {
            if (jars.size < 2) {
                standalone += jars
                continue
            }
            val dirAccessible = if (dir in checkedDirs) true else {
                checkedDirs += dir
                grantOnce(dir)
            }
            val sentinel = jars.first()
            if (dirAccessible && hasAccess(sentinel, false)) {
                continue
            }
            // Fallback: inheritance may be broken on this directory; verify each JAR individually.
            for (jar in jars) {
                if (!grantOnce(jar)) warnIfDenied(jar)
            }
        }

        for (entry in standalone) {
            val canonical = runCatching { entry.canonicalFile }.getOrDefault(entry)
            if (entry.isDirectory && canonical in checkedDirs) continue
            if (entry.isDirectory) checkedDirs += canonical
            if (!grantOnce(entry)) warnIfDenied(entry)
        }
    }

    internal data class NativeSource(
        val name: String,
        val size: Long,
        val signature: String,
        val openStream: () -> java.io.InputStream,
    )

    private fun resolveResourceSource(name: String, resourcePath: String, classLoader: ClassLoader): NativeSource? {
        val url = classLoader.getResource(resourcePath.removePrefix("/")) ?: return null
        val (size, stamp) = when (url.protocol.lowercase(java.util.Locale.ROOT)) {
            "jar" -> {
                val conn = url.openConnection() as? java.net.JarURLConnection
                val entry = conn?.jarEntry
                if (entry != null && entry.size >= 0L) {
                    entry.size to "jar:${entry.size}:${entry.crc}:${conn.lastModified}"
                } else {
                    val len = conn?.contentLengthLong ?: -1L
                    len to "jar:$len:${conn?.lastModified ?: 0L}"
                }
            }
            "file" -> {
                val file = runCatching { File(url.toURI()) }.getOrNull()
                if (file != null && file.isFile) {
                    file.length() to "file:${file.length()}:${file.lastModified()}"
                } else {
                    -1L to "file:-1:0"
                }
            }
            else -> {
                val conn = url.openConnection()
                conn.contentLengthLong to "url:${conn.contentLengthLong}:${conn.lastModified}"
            }
        }
        return NativeSource(name, size, stamp) {
            classLoader.getResourceAsStream(resourcePath.removePrefix("/"))
                ?: url.openStream()
        }
    }

    private fun resolveFileSource(name: String, file: File): NativeSource? {
        if (!file.isFile) return null
        val len = file.length()
        return NativeSource(name, len, "fs:$len:${file.lastModified()}") { file.inputStream() }
    }

    private fun readNativeStamp(stampFile: File): MutableMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!stampFile.isFile) return map
        runCatching {
            stampFile.forEachLine(Charsets.UTF_8) { line ->
                val idx = line.indexOf('=')
                if (idx > 0) map[line.substring(0, idx)] = line.substring(idx + 1)
            }
        }
        return map
    }

    private fun writeNativeStamp(stampFile: File, map: Map<String, String>) {
        val content = map.entries.joinToString("\n") { "${it.key}=${it.value}" }
        val tmp = File(stampFile.parentFile, stampFile.name + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
        runCatching {
            java.nio.file.Files.move(tmp.toPath(), stampFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }.onFailure {
            stampFile.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun streamCopyTo(source: NativeSource, target: File) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            source.openStream().use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 16 * 1024)
                }
            }
            runCatching {
                java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }.onFailure {
                // Fallback if move fails on a locked/unreplaceable target
                source.openStream().use { input ->
                    target.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                }
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    internal fun stageNativeSources(nativeDir: File, sources: List<NativeSource>): Set<String> {
        nativeDir.mkdirs()
        val stampFile = File(nativeDir, NATIVE_STAMP_FILE)
        val stamps = readNativeStamp(stampFile)
        val copied = LinkedHashSet<String>()
        var stampDirty = false
        for (source in sources) {
            val target = File(nativeDir, source.name)
            val matches = source.size >= 0L &&
                target.isFile &&
                target.length() == source.size &&
                stamps[source.name] == source.signature
            if (matches) continue
            streamCopyTo(source, target)
            val recordedSignature = if (source.size >= 0L) source.signature else "len:${target.length()}"
            stamps[source.name] = recordedSignature
            copied += source.name
            stampDirty = true
        }
        if (stampDirty) writeNativeStamp(stampFile, stamps)
        return copied
    }

    internal fun stageNativeFiles(
        nativeDir: File,
        skikoDir: File?,
        classLoader: ClassLoader = IsolatedHost::class.java.classLoader,
    ): Set<String> {
        val sources = ArrayList<NativeSource>(4)
        sources += resolveResourceSource("jnidispatch.dll", "/com/sun/jna/win32-x86-64/jnidispatch.dll", classLoader)
            ?: error("no JNA library in the app")
        for (name in listOf("skiko-windows-x64.dll", "icudtl.dat")) {
            val src = resolveResourceSource(name, "/$name", classLoader)
                ?: skikoDir?.let { resolveFileSource(name, File(it, name)) }
                ?: continue
            sources += src
        }
        val conscrypt = resolveResourceSource("conscrypt_openjdk_jni-windows-x86_64.dll", "/META-INF/native/conscrypt_openjdk_jni-windows-x86_64.dll", classLoader)
        if (conscrypt != null) {
            sources += conscrypt
        } else {
            Log.w(TAG, "no Conscrypt library in the app: the sandbox uses the Java TLS")
        }
        return stageNativeSources(nativeDir, sources)
    }

    // ---- the app's settings that extensions read ------------------------------------------------------------------------------------------------

    private val preferenceFileName = Regex("[A-Za-z0-9._-]{1,120}")
    private val sensitive = Regex("token|secret|password|passwd|credential|cookie|session|pin\\b|auth", RegexOption.IGNORE_CASE)

    private val appStoreKey = Regex("^(\\d+/|data_store_helper|BACKUP_|download|auth_|subs_|seen_providers|result_|mal_|anilist_|simkl_|kitsu_|oauth)|token|secret|password|passwd|credential|cookie|session|account|\\bpin\\b", RegexOption.IGNORE_CASE)

    private fun typed(values: Map<String, *>, keep: (String) -> Boolean): JsonNode {
        val node = mapper.createObjectNode()
        for ((key, value) in values) {
            if (!keep(key)) continue
            val entry = mapper.createObjectNode()
            when (value) {
                is String -> entry.put("t", "s").put("v", value)
                is Int -> entry.put("t", "i").put("v", value)
                is Long -> entry.put("t", "l").put("v", value)
                is Float -> entry.put("t", "f").put("v", value)
                is Boolean -> entry.put("t", "b").put("v", value)
                is Set<*> -> {
                    entry.put("t", "set")
                    val arr = entry.putArray("v")
                    for (item in value) arr.add(item.toString())
                }
                else -> continue
            }
            node.set<JsonNode>(key, entry)
        }
        return node
    }

    /**
     * What the sandbox gets of the app's data so that the extensions work there as they do in the app: the settings of the app that extensions read (without
     * the app's own look and anything that looks like a credential), the data store keys that are an extension's (its provider switches), the extensions' own
     * preference files (what is changed on an extension's settings page) and the browser's user agent. Sent again when it changed.
     */
    internal fun settingsSnapshot(): JsonNode {
        val ctx = AndroidRuntime.context
        val defaultStore = androidx.preference.PreferenceManager.getDefaultSharedPreferencesName(ctx)
        val defaultKeys = ExtensionKeyRegistry.registeredKeys(defaultStore)
        val storeKeys = ExtensionKeyRegistry.registeredKeys(ExtensionKeyRegistry.DATA_STORE)
        val root = mapper.createObjectNode()
        root.set<JsonNode>("default", typed(androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx).all) {
            (it in defaultKeys && !ExtensionKeyRegistry.isAppReserved(it)) || (!it.startsWith("desktop_", ignoreCase = true) && !sensitive.containsMatchIn(it))
        })
        root.set<JsonNode>("store", typed(ctx.getSharedPreferences("rebuild_preference", 0).all) {
            !ExtensionKeyRegistry.isAppReserved(it) && (it in storeKeys || !appStoreKey.containsMatchIn(it))
        })
        val files = mapper.createObjectNode()
        AndroidRuntime.sharedPrefsDir().listFiles { f -> f.isFile && f.name.endsWith(".xml", ignoreCase = true) }?.forEach { f ->
            val name = f.name.dropLast(4)
            if (!com.lagradost.desktop.runtime.SharedPreferencesImpl.isHostPreferenceName(name) && preferenceFileName.matches(name)) {
                files.set<JsonNode>(name, typed(ctx.getSharedPreferences(name, 0).all) { true })
            }
        }
        root.set<JsonNode>("files", files)
        root.put("userAgent", runCatching { WebViewResolver.webViewUserAgent ?: com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent }.getOrNull())
        return root
    }

    internal fun settingsDelta(old: JsonNode?, new: JsonNode): JsonNode {
        if (old == null) return new
        fun diff(o: JsonNode?, n: JsonNode?): com.fasterxml.jackson.databind.node.ObjectNode {
            val r = mapper.createObjectNode()
            n?.fields()?.forEach { (k, v) -> if (o?.get(k) != v) r.set<JsonNode>(k, v) }
            val gone = o?.fieldNames()?.asSequence()?.filter { k -> n?.has(k) != true }?.toList().orEmpty()
            // most of a file gone at once is a file that could not be read this time (it happened to the app's own settings once), not the user
            // clearing them: nothing is removed then
            if (gone.size > 10 && gone.size * 2 > (o?.size() ?: 0)) Log.w(TAG, "${gone.size} settings missing at once: not removed in the sandbox")
            else gone.forEach { k -> r.set<JsonNode>(k, mapper.createObjectNode().put("t", "rm")) }
            return r
        }
        val out = mapper.createObjectNode()
        out.set<JsonNode>("default", diff(old.get("default"), new.get("default")))
        out.set<JsonNode>("store", diff(old.get("store"), new.get("store")))
        val files = mapper.createObjectNode()
        val names = (old.get("files")?.fieldNames()?.asSequence().orEmpty() + new.get("files")?.fieldNames()?.asSequence().orEmpty()).toSet()
        for (name in names) diff(old.get("files")?.get(name), new.get("files")?.get(name)).takeIf { it.size() > 0 }?.let { files.set<JsonNode>(name, it) }
        out.set<JsonNode>("files", files)
        new.get("userAgent")?.let { out.set<JsonNode>("userAgent", it) }
        return out
    }

    /** Fast O(1) epoch combining sync-relevant SharedPreferences mutations, external disk refreshes, and browser User-Agent changes so watch-position/UI writes don't trigger full pref snapshots. */
    private fun settingsMutationEpoch(): Long {
        val prefEpoch = ExtensionKeyRegistry.syncRelevantEpoch.get() +
            com.lagradost.desktop.runtime.SharedPreferencesImpl.externalMutationEpoch.get()
        val uaHash = runCatching {
            (WebViewResolver.webViewUserAgent ?: com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent)?.hashCode() ?: 0
        }.getOrDefault(0)
        return (prefEpoch shl 20) xor (uaHash.toLong() and 0xFFFFFL)
    }

    /** A restarted worker needs its own full snapshot even if the previous RPC is still returning. */
    internal class SettingsSync(
        private val nanoTime: () -> Long = System::nanoTime,
        private val mutationEpoch: (() -> Long)? = null,
    ) {
        private val lock = Mutex()
        private val revision = java.util.concurrent.atomic.AtomicLong()
        @Volatile private var checkedRevision = -1L
        @Volatile private var checkedEpoch = Long.MIN_VALUE
        @Volatile private var checkedAt = 0L
        private var sent: JsonNode? = null

        fun invalidate() { revision.incrementAndGet() }

        private fun fresh(): Boolean {
            if (checkedRevision != revision.get()) return false
            val age = nanoTime() - checkedAt
            val epochFn = mutationEpoch
            return if (epochFn != null) {
                if (checkedEpoch != epochFn()) false
                else age < 30_000_000_000L
            } else {
                age < 1_500_000_000L
            }
        }

        suspend fun sync(snapshot: () -> JsonNode, send: suspend (JsonNode) -> Unit) {
            if (fresh()) return
            lock.withLock {
                if (fresh()) return
                val current = revision.get()
                val epoch = mutationEpoch?.invoke() ?: Long.MIN_VALUE
                val next = snapshot()
                // Compare the trees directly. A serialized hash can miss changes and allocates the whole payload.
                if (current != checkedRevision || next != sent) {
                    send(settingsDelta(sent, next))
                    sent = next
                }
                checkedAt = nanoTime()
                checkedEpoch = epoch
                checkedRevision = current
            }
        }
    }

    fun notifySettingsChanged() {
        val current = connection ?: return
        current.settings.invalidate()
        startScope.launch { runCatching { syncSettings(current.rpc) } }
    }

    private suspend fun syncSettings(rpc: RpcPeer) {
        val current = connection ?: return
        if (rpc !== current.rpc || rpc.isClosed) return
        current.settings.sync(::settingsSnapshot) { delta ->
            val reply = rpc.call("settings", delta, 30_000)
            if (rpc === peer) applyProviderMainPages(reply)
        }
    }

    internal fun applyProviderMainPages(reply: JsonNode?) {
        val providersNode = reply?.get("providers")?.takeIf { it.isArray } ?: return
        val byKey = HashMap<Pair<String, String>, List<com.lagradost.cloudstream3.MainPageData>>()
        for (entry in providersNode.take(256)) {
            val path = entry.get("path")?.asText()?.takeIf { it.isNotBlank() } ?: continue
            val name = entry.get("name")?.asText()?.takeIf { it.isNotBlank() } ?: continue
            val pagesNode = entry.get("mainPage")?.takeIf { it.isArray } ?: continue
            val pages = pagesNode.take(256).mapNotNull { node ->
                runCatching {
                    val desc = mapper.treeToValue(node, ProviderDescriptor.MainPageDescriptor::class.java)
                    com.lagradost.cloudstream3.MainPageData(desc.name, desc.data, desc.horizontal)
                }.getOrNull()
            }
            byKey[path to name] = pages
        }
        if (byKey.isEmpty()) return
        for (api in com.lagradost.cloudstream3.APIHolder.allProviders.toList()) {
            if (api !is RemoteMainAPI) continue
            val updated = byKey[api.providerPath to api.providerName]
                ?: api.cloneParentName?.let { parent -> byKey[api.providerPath to parent] }
                ?: continue
            api.updateMainPage(updated)
        }
    }

    // ---- extensions --------------------------------------------------------------------------------------------------------------------------------

    private fun loadBody(spec: Spec) = mapper.createObjectNode().put("path", spec.path).put("internalName", spec.internalName).put("url", spec.url).put("version", spec.version)

    /** The result of loading an extension into the sandbox */
    sealed class Loaded {
        class Providers(val providers: List<RemoteMainAPI.Meta>, val hasSettings: Boolean, val extractors: List<RemoteExtractorApi.Meta> = emptyList()) : Loaded()
        /** The extension has something that only the app's own window can do (video actions of its own): it runs in the app */
        class NeedsApp(val reasons: List<String>) : Loaded()
        object Unavailable : Loaded()

        /** The sandbox works, the extension did not load in it */
        class Failed(val reason: String) : Loaded()
    }

    suspend fun loadPlugin(spec: Spec): Loaded {
        inFlightRpcs.incrementAndGet()
        touchActivity()
        synchronized(loading) { loading += spec.path }
        try {
            return loadPluginNow(spec)
        } finally {
            synchronized(loading) { loading -= spec.path }
            inFlightRpcs.updateAndGet { if (it > 0) it - 1 else 0 }
            touchActivity()
        }
    }

    private suspend fun loadPluginNow(spec: Spec): Loaded {
        var attempt = 0
        var reply: JsonNode
        while (true) {
            val rpc = ensureRunning() ?: return Loaded.Unavailable
            // the container may read this file and nothing else of the extension folders
            if (startWorkerOverride == null) {
                val container = AppContainerLauncher.container(CONTAINER)
                if (!AppContainerLauncher.hasAccess(container, File(spec.path), false)) AppContainerLauncher.grant(container, File(spec.path), write = false)
            }
            try {
                reply = rpc.call("loadPlugin", loadBody(spec), 180_000)
                break
            } catch (t: Throwable) {
                Log.w(TAG, "${spec.internalName} did not load in the sandbox: $t")
                // the program ended while it was loading this (a crash of the Java runtime in it): it is started again, once, and this extension is asked for again
                if (attempt++ < 1 && rpc.isClosed) continue
                return if (rpc.isClosed) Loaded.Unavailable else Loaded.Failed(t.message ?: t.javaClass.simpleName)
            }
        }
        reply.get("needsApp")?.takeIf { it.isArray }?.let { return Loaded.NeedsApp(it.map { r -> r.asText() }) }
        // the extension's own code failed to load in the sandbox (the same would happen in the app): the sandbox is working
        if (reply.get("loaded")?.asBoolean() != true) return Loaded.Failed("the extension did not load")
        synchronized(loaded) { loaded[spec.path] = spec }
        val hasSettings = reply.get("hasSettings")?.asBoolean() == true
        synchronized(settingsPaths) { if (hasSettings) settingsPaths += spec.path else settingsPaths -= spec.path }
        return Loaded.Providers(reply.get("providers").map { RemoteMainAPI.Meta.from(spec.path, it) }, hasSettings, reply.get("extractors")?.map { RemoteExtractorApi.Meta.from(it) }.orEmpty())
    }

    /** The sandbox converts the code of an extension file ahead of loading it (see Isolation.prepareUpdate); nothing happens when it is not running */
    suspend fun prepare(path: String) {
        val rpc = peer?.takeIf { !it.isClosed } ?: return
        inFlightRpcs.incrementAndGet()
        touchActivity()
        try {
            if (startWorkerOverride == null) {
                val container = AppContainerLauncher.container(CONTAINER)
                if (!AppContainerLauncher.hasAccess(container, File(path), false)) AppContainerLauncher.grant(container, File(path), write = false)
            }
            rpc.call("prepare", mapper.createObjectNode().put("path", path), 120_000)
        } finally {
            inFlightRpcs.updateAndGet { if (it > 0) it - 1 else 0 }
            touchActivity()
        }
    }

    suspend fun unloadPlugin(path: String) {
        synchronized(loaded) { loaded.remove(path) }
        synchronized(settingsPaths) { settingsPaths -= path }
        RemoteBrowserHost.closeFor(path)
        val rpc = peer?.takeIf { !it.isClosed } ?: return
        inFlightRpcs.incrementAndGet()
        touchActivity()
        try {
            runCatching { rpc.call("unloadPlugin", mapper.createObjectNode().put("path", path), 30_000) }
        } finally {
            inFlightRpcs.updateAndGet { if (it > 0) it - 1 else 0 }
            touchActivity()
        }
    }

    /** Sends [op] only when the sandbox process is currently running (used for cleanup like `verifierStop` so a dead sandbox is not restarted). */
    internal suspend fun callIfRunning(op: String, body: Any, timeoutMs: Long): JsonNode? {
        val rpc = peer?.takeIf { !it.isClosed } ?: return null
        inFlightRpcs.incrementAndGet()
        touchActivity()
        try {
            return rpc.call(op, body, timeoutMs)
        } finally {
            inFlightRpcs.updateAndGet { if (it > 0) it - 1 else 0 }
            touchActivity()
        }
    }

    /** A call for an extension in the sandbox; [onEvent] gets what it sends while the call is open (a link, a subtitle) */
    suspend fun call(op: String, body: Any, timeoutMs: Long, onEvent: ((String, JsonNode) -> Unit)? = null): JsonNode {
        inFlightRpcs.incrementAndGet()
        touchActivity()
        try {
            var attempt = 0
            // what the first try already handed over (links, subtitles) would come a second time from a retry: the source list showed them twice
            val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
            val events: ((String, JsonNode) -> Unit)? = onEvent?.let { handler -> { op, node -> delivered.set(true); handler(op, node) } }
            while (true) {
                val rpc = ensureRunning() ?: throw IllegalStateException("the extension sandbox is not available")
                try {
                    if (startWorkerOverride == null) {
                        syncCooldowns(rpc)
                        syncSettings(rpc)
                    }
                    return rpc.call(op, body, timeoutMs, events)
                } catch (t: IllegalStateException) {
                    // the process ended while it was working (a crash of the Java runtime in it): it is started again, with its extensions, and the request is made once more
                    if (attempt++ >= 1 || !rpc.isClosed || delivered.get()) throw t
                    Log.w(TAG, "the sandbox ended during $op: starting it again")
                }
            }
        } finally {
            inFlightRpcs.updateAndGet { if (it > 0) it - 1 else 0 }
            touchActivity()
        }
    }

    // ---- what the sandbox may ask of the app ------------------------------------------------------------------------------------------------

    private suspend fun serve(req: RpcPeer.Incoming): JsonNode? {
        touchActivity()
        val b = req.body
        return when (req.op) {
            "toast" -> {
                com.lagradost.desktop.ui.Toasts.show(b.get("text")?.asText().orEmpty().take(300), b.get("long")?.asBoolean() == true)
                null
            }
            // an extension has no business opening the user's browser or programs on its own: refused (the sandbox holds popups the same way)
            "openUrl" -> {
                Log.w(TAG, "an extension asked to open ${b.get("url")?.asText()?.take(200)}: not allowed")
                mapper.valueToTree<JsonNode>(false)
            }
            "webview" -> webview(req)
            "webviewStop" -> {
                val id = b.get("resolveId")?.asText().orEmpty()
                if (id.isNotEmpty()) activeWebviews[id]?.invoke()
                null
            }
            // a page of a site whose Cloudflare check was passed, fetched by the app's browser (see BrowserFetch)
            "fetch" -> BrowserFetch.serve(b)
            // a request of an extension that Cloudflare refused in the sandbox, made by the app with the pass its browser holds (see net/CloudflarePass.kt)
            "cfFetch" -> com.lagradost.desktop.net.CloudflarePass.serve(b)
            // the pages of the browsers that extensions in the sandbox build (see RemoteBrowserHost) and the window for one of them
            "wv" -> RemoteBrowserHost.serve(b)
            "dialogShow" -> mapper.valueToTree<JsonNode>(RemoteBrowserHost.dialogShow(b))
            "dialogHide" -> { RemoteBrowserHost.dialogHide(b); null }
            "needsApp" -> {
                // only an extension that is in the sandbox can be moved out of it
                val path = b.get("path")?.asText().orEmpty()
                if (owns(path)) Isolation.moveToApp(path, b.get("reason")?.asText().orEmpty().take(80))
                null
            }
            else -> error("unknown request ${req.op}")
        }
    }

    private const val MAX_WEBVIEW_BODY_BYTES = 1_048_576
    private const val MAX_WEBVIEW_BODY_BASE64_CHARS = 1_400_000

    private fun requestNode(r: Request): JsonNode =
        mapper.createObjectNode().put("url", r.url.toString()).put("method", r.method).also { n ->
            n.set<JsonNode>("headers", mapper.valueToTree(r.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }))
            r.body?.takeIf { !it.isOneShot() }?.let { reqBody ->
                val declared = runCatching { reqBody.contentLength() }.getOrDefault(-1L)
                if (declared in 0L..MAX_WEBVIEW_BODY_BYTES.toLong() && !reqBody.isDuplex()) {
                    val buf = okio.Buffer()
                    if (runCatching { reqBody.writeTo(buf) }.isSuccess && buf.size <= MAX_WEBVIEW_BODY_BYTES) {
                        val bytes = buf.readByteArray()
                        if (bytes.isNotEmpty()) {
                            n.put("body", java.util.Base64.getEncoder().encodeToString(bytes))
                        }
                        reqBody.contentType()?.toString()?.let { n.put("contentType", it) }
                    }
                }
            }
        }

    internal enum class ClearanceProbeResult { ACCEPTED, CHALLENGED, ERROR }

    @Volatile internal var clearancePollMs: Long = 500L

    internal fun buildClearanceProbeRequest(request: Request, cookieHeader: String, userAgent: String): Request {
        val method = when {
            request.method.equals("GET", ignoreCase = true) -> "GET"
            request.method.equals("HEAD", ignoreCase = true) -> "HEAD"
            else -> "GET"
        }
        val downgraded = !request.method.equals(method, ignoreCase = true)
        val builder = Request.Builder().url(request.url)
        for (i in 0 until request.headers.size) {
            val name = request.headers.name(i)
            if (name.equals("Host", true) ||
                name.equals("Content-Length", true) ||
                name.equals("Accept-Encoding", true) ||
                name.equals("Connection", true) ||
                name.equals("Cookie", true) ||
                name.equals("User-Agent", true) ||
                (downgraded && name.equals("Content-Type", true))
            ) {
                continue
            }
            runCatching { builder.addHeader(name, request.headers.value(i)) }
        }
        builder.header("Cookie", com.lagradost.desktop.net.CloudflarePass.merge(request.header("Cookie"), cookieHeader))
        if (userAgent.isNotBlank()) builder.header("User-Agent", userAgent)
        builder.method(method, null)
        return com.lagradost.desktop.net.CloudflarePass.tagInitialHost(builder, request.url.host).build()
    }

    internal suspend fun probeClearance(
        request: Request,
        cookieHeader: String,
        userAgent: String,
    ): ClearanceProbeResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val probeRequest = buildClearanceProbeRequest(request, cookieHeader, userAgent)
        val call = com.lagradost.desktop.net.CloudflarePass.publicClient().newCall(probeRequest)
        try {
            kotlinx.coroutines.suspendCancellableCoroutine<ClearanceProbeResult> { cont ->
                cont.invokeOnCancellation { runCatching { call.cancel() } }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        if (cont.isActive) cont.resumeWith(Result.success(ClearanceProbeResult.ERROR))
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        val result = response.use { r ->
                            val challenged = com.lagradost.desktop.net.CloudflarePass.challenged(r) ||
                                (probeRequest.method == "HEAD" &&
                                    (r.code == 403 || r.code == 503) &&
                                    r.header("Server")?.contains("cloudflare", ignoreCase = true) == true)
                            if (challenged) ClearanceProbeResult.CHALLENGED else ClearanceProbeResult.ACCEPTED
                        }
                        if (cont.isActive) cont.resumeWith(Result.success(result))
                    }
                })
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            ClearanceProbeResult.ERROR
        }
    }

    internal fun buildWebviewInitialRequest(b: JsonNode, url: String): Request {
        val headers = b.get("headers")?.fields()?.asSequence()?.associate { it.key to it.value.asText() }.orEmpty()
        val method = b.get("method")?.asText()?.trim()?.uppercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "GET"
        require(method in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")) { "unsupported method" }
        val rawBody = b.get("body")?.takeIf { !it.isNull && it.isTextual }?.asText()
        val bodyBytes = rawBody?.let { encoded ->
            require(encoded.length <= MAX_WEBVIEW_BODY_BASE64_CHARS) { "request body too large" }
            val decoded = java.util.Base64.getDecoder().decode(encoded)
            require(decoded.size <= MAX_WEBVIEW_BODY_BYTES) { "request body too large" }
            decoded
        }
        val rawContentType = b.get("contentType")?.takeIf { !it.isNull && it.isTextual }?.asText()?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 256 && it.none { c -> c.code < 0x20 || c.code == 0x7F } }
            ?: headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) {
            runCatching { builder.header(k, v) }
        }
        val mediaType = rawContentType?.let { okhttp3.MediaType.run { it.toMediaTypeOrNull() } }
        val reqBody = when {
            bodyBytes != null && okhttp3.internal.http.HttpMethod.permitsRequestBody(method) ->
                okhttp3.RequestBody.run { bodyBytes.toRequestBody(mediaType) }
            okhttp3.internal.http.HttpMethod.requiresRequestBody(method) ->
                okhttp3.RequestBody.run { ByteArray(0).toRequestBody(mediaType) }
            else -> null
        }
        return builder.method(method, reqBody).build()
    }

    /** A hidden browser for the sandbox: opened here, with the app's cookies, and only for http(s) pages; what it sees goes back as events */
    internal suspend fun webview(req: RpcPeer.Incoming): JsonNode = webview(req.body) { op, body -> req.emit(op, body) }

    internal suspend fun webview(b: JsonNode, emitEvent: (String, Any?) -> Unit = { _, _ -> }): JsonNode {
        val url = b.get("url")?.asText().orEmpty()
        require(url.length <= 8_000 && (url.startsWith("https://") || url.startsWith("http://"))) { "not a web address" }
        // the hidden browser may not be used to reach this PC or its network (pre-resolved off the UI thread)
        require(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.lagradost.desktop.runtime.web.PrivateNetworkGuard.isAllowed(url) }) { "that address is not allowed" }
        val intercept = b.get("intercept")?.asText().orEmpty()
        val additional = b.get("additional")?.map { it.asText() }.orEmpty()
        require(intercept.length <= 600 && additional.size <= 12 && additional.all { it.length <= 600 }) { "patterns too long" }
        // the page of a Cloudflare check (the pattern the extension's CloudflareKiller uses) is not waited for as long as another page: see CloudflareGate.UNATTENDED_MS
        val cloudflareSolve = intercept == ".^"
        val timeout = (b.get("timeout")?.asLong() ?: WebViewResolver.DEFAULT_TIMEOUT).coerceIn(1_000L, 90_000L).let { if (cloudflareSolve) com.lagradost.desktop.net.CheckWindow.ATTENDED_MS + 30_000 else it }
        val request = buildWebviewInitialRequest(b, url)
        val host = request.url.host
        val userAgent = runCatching { WebViewResolver.webViewUserAgent ?: com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent }.getOrNull()
        val resolveId = b.get("resolveId")?.asText()?.takeIf { it.isNotBlank() }

        // Pre-check: if the host already holds cf_clearance for this host, validate it on the host before opening WebViewResolver.
        if (cloudflareSolve) {
            runCatching { WebCookies.freshHeader(url) }
            val existingClearance = cookiesForVisitedHosts(setOf(host)).filter { it.name == "cf_clearance" }
            val cookieHeader = WebCookies.header(url).orEmpty()
            if (existingClearance.isNotEmpty() && cookieHeader.split("; ").any { it.startsWith("cf_clearance=") }) {
                val probeUa = runCatching { com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent }.getOrNull().orEmpty()
                when (probeClearance(request, cookieHeader, probeUa)) {
                    ClearanceProbeResult.ACCEPTED -> {
                        val scopedCookies = cookiesForVisitedHosts(setOf(host))
                        val latestUserAgent = runCatching { WebViewResolver.webViewUserAgent ?: userAgent }.getOrNull()
                        Log.i(TAG, "host already holds valid cf_clearance for $host: skipping WebViewResolver")
                        return mapper.createObjectNode().also { n ->
                            n.putNull("final")
                            n.set<JsonNode>("cookies", mapper.valueToTree(scopedCookies))
                            n.set<JsonNode>("hosts", mapper.valueToTree(listOf(host)))
                            n.put("userAgent", latestUserAgent)
                        }
                    }
                    ClearanceProbeResult.CHALLENGED -> {
                        for (stale in existingClearance) {
                            runCatching {
                                WebCookies.dropCloudflareCookies(host, onlyClearance = true, onlyValue = stale.value)
                            }
                        }
                    }
                    ClearanceProbeResult.ERROR -> Unit
                }
            }
        }

        // the page of a Cloudflare check (the pattern the extension's CloudflareKiller uses) is opened only when the solvers are on, the user did not just cancel that site, and the
        // extension that owns the site is the one in use: an extension that checks its site while it loads (AnimePahe) must not put a window up for someone on another one.
        // Until then the answer is held (the extension waits, as in the app).
        if (cloudflareSolve && !awaitCloudflareEligibility(host)) {
            return mapper.createObjectNode().also { it.putNull("final"); it.set<JsonNode>("cookies", mapper.createArrayNode()); it.put("userAgent", userAgent) }
        }
        val resolver = WebViewResolver(
            Regex(intercept), additional.map { Regex(it) }, b.get("userAgent")?.asText()?.takeIf { it.isNotBlank() }, b.get("useOkhttp")?.asBoolean() ?: true,
            b.get("script")?.asText()?.takeIf { it.isNotBlank() }, { text -> emitEvent("script", TextNode(text)) }, timeout,
        )
        resolver.urlGuard = com.lagradost.desktop.runtime.web.PrivateNetworkGuard::isAllowed
        resolver.okHttpClientProvider = { com.lagradost.desktop.net.CloudflarePass.publicClient() }
        val visitedHosts = LinkedHashSet<String>().apply { add(host.lowercase()) }
        resolver.onAllowedNavigation = { navUrl ->
            hostOfUrl(navUrl)?.let { h ->
                synchronized(visitedHosts) {
                    if (visitedHosts.size < MAX_VISITED_HOSTS) visitedHosts.add(h)
                }
            }
        }
        val solve: com.lagradost.desktop.runtime.web.CloudflareGate.Solve? = if (cloudflareSolve) {
            // the bar with a Cancel button shows while the page works
            com.lagradost.desktop.runtime.web.CloudflareGate.beginSolve(host) { resolver.cancel() }
        } else null
        if (resolveId != null) {
            activeWebviews[resolveId] = { resolver.cancel() }
        }
        // the clearance the browser held before the page was opened: only a new validated one ends the check (the sandbox's copy of the jar has nothing of it until this call returns)
        fun currentVisitedHosts(): Set<String> = synchronized(visitedHosts) { visitedHosts.toSet() }
        fun clearanceMap(hosts: Set<String>): Map<String, String> =
            cookiesForVisitedHosts(hosts).filter { it.name == "cf_clearance" }.associate { it.key to it.value }
        try {
            return browserGate.withPermit {
                // re-validate and pre-resolve off the UI thread right before WebView navigation
                require(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.lagradost.desktop.runtime.web.PrivateNetworkGuard.isAllowed(url) }) { "that address is not allowed" }
                runCatching { WebCookies.freshHeader(url) }
                val cookiesBefore = WebCookies.all().associateBy { it.key }
                val clearanceBefore = if (cloudflareSolve) {
                    cookiesBefore.values.filter { it.name == "cf_clearance" }.associate { it.key to it.value }
                } else emptyMap()
                val watcher = if (!cloudflareSolve) null else kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    val tested = HashSet<String>()
                    while (true) {
                        kotlinx.coroutines.delay(clearancePollMs)
                        val hostsNow = currentVisitedHosts()
                        for (h in hostsNow) runCatching { WebCookies.freshHeader("https://$h/") }
                        val nowMap = runCatching { clearanceMap(hostsNow) }.getOrNull().orEmpty()
                        val candidates = nowMap.filter { (k, v) -> clearanceBefore[k] != v && v !in tested }
                        if (candidates.isEmpty()) continue
                        candidates.values.forEach { tested.add(it) }
                        val cookieHeader = runCatching { WebCookies.header(url) }.getOrNull()
                            .orEmpty()
                        if (cookieHeader.isBlank()) continue
                        val probeUa = runCatching { com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent }.getOrNull().orEmpty()
                        if (probeClearance(request, cookieHeader, probeUa) == ClearanceProbeResult.ACCEPTED) {
                            Log.i(TAG, "the clearance of ${hostsNow.joinToString()} passed validation: the check is over")
                            resolver.cancel()
                            break
                        }
                    }
                }
                // a check that does not pass by itself is shown to the user (a box to tick); one nobody can see ends at the unattended limit (see CheckWindow)
                val window = if (!cloudflareSolve || WebViewResolver.remote != null) null else kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    com.lagradost.desktop.net.CheckWindow.supervise(url, host, userAgent = b.get("userAgent")?.asText()?.takeIf { it.isNotBlank() }, stop = { resolver.cancel() })
                }
                val (final, _) = try { resolver.resolveUsingWebView(request) { r -> emitEvent("request", requestNode(r)); false } } finally { watcher?.cancel(); window?.cancel() }
                if (final != null) {
                    val finalUrl = final.url.toString()
                    val finalAllowed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.lagradost.desktop.runtime.web.PrivateNetworkGuard.isAllowed(finalUrl)
                    }
                    if (finalAllowed) {
                        synchronized(visitedHosts) {
                            if (visitedHosts.size < MAX_VISITED_HOSTS) visitedHosts.add(final.url.host.lowercase())
                        }
                    }
                }
                val hostsFinal = currentVisitedHosts()
                for (h in hostsFinal) runCatching { WebCookies.freshHeader("https://$h/") }
                val initialCookies = cookiesForVisitedHosts(setOf(host))
                val redirectCookies = cookiesForVisitedHosts(hostsFinal - host.lowercase()).filter {
                    cookiesBefore[it.key] != it
                }
                val cookies = (initialCookies + redirectCookies).distinctBy { it.key }
                if (cloudflareSolve) {
                    // no clearance at all (a clearance that was already there and is still good gives none that is new, and is no failure)
                    if (clearanceMap(hostsFinal).isEmpty()) {
                        solve?.let { com.lagradost.desktop.runtime.web.CloudflareGate.markFailed(it) }
                            ?: com.lagradost.desktop.runtime.web.CloudflareGate.markFailed(host)
                    }
                }
                val latestUserAgent = runCatching { WebViewResolver.webViewUserAgent ?: userAgent }.getOrNull()
                mapper.createObjectNode().also { n ->
                    n.set<JsonNode>("final", final?.let { requestNode(it) })
                    n.set<JsonNode>("cookies", mapper.valueToTree(cookies))
                    n.set<JsonNode>("hosts", mapper.valueToTree(listOf(host)))
                    n.put("userAgent", latestUserAgent)
                }
            }
        } finally {
            if (resolveId != null) activeWebviews.remove(resolveId)
            solve?.let { com.lagradost.desktop.runtime.web.CloudflareGate.endSolve(it) }
            // the sandbox gave up on this (a request it wanted came, or its caller was cancelled): the page is closed
            resolver.cancel()
        }
    }
}
